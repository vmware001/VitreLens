package com.vitrelens.app;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;

/**
 * 从 MP4 里读出视频轨 edit list 的起始偏移（微秒）。
 *
 * 动态照片的视频段常常带一条 elst：媒体时间 0 之前还有一段「预卷」，
 * 真正的第 0 帧在 media_time 处。转码时如果不处理这段预卷，它会被当成正片内容，
 * 结果视频相对音频整体超前同样的时长（实测 OPPO 是 100ms）。
 *
 * 只做最小解析：moov → trak（hdlr 为 vide）→ edts/elst 的第一条 + mdia/mdhd 的 timescale。
 * 任何一步不符合预期都返回 0（当作没有 edit list），不影响主流程。
 */
final class Mp4EditList {

    /** 超过这个大小就不解析了，避免把大文件整个读进内存 */
    private static final int MAX_BYTES = 16 << 20;

    private Mp4EditList() {
    }

    /** @return 视频轨要跳过的媒体时间（微秒）；读不到返回 0 */
    static long videoStartUs(File f, long firstPtsUs) {
        byte[] d;
        try (RandomAccessFile input = new RandomAccessFile(f, "r")) {
            d = readMovie(input);
        } catch (IOException e) {
            return 0;
        }
        if (d == null || d.length < 32) return 0;

        int moov = findBox(d, 0, d.length, "moov");
        if (moov < 0) return 0;
        int moovEnd = (int) Math.min(d.length, moov + boxSize(d, moov));

        int p = moov + headerSize(d, moov);
        while (p + 8 <= moovEnd) {
            if ("trak".equals(boxType(d, p))) {
                long us = parseTrak(d, p, moovEnd, firstPtsUs);
                if (us >= 0) return us;
            }
            int next = (int) Math.min(moovEnd, p + boxSize(d, p));
            if (next <= p) break;
            p = next;
        }
        return 0;
    }

    /** @return >=0 表示找到了视频轨的 edit 偏移；-1 表示这条 trak 不是我们要的 */
    private static long parseTrak(byte[] d, int trak, int limit, long firstPtsUs) {
        int end = (int) Math.min(limit, trak + boxSize(d, trak));
        int p = trak + headerSize(d, trak);

        boolean isVideo = false;
        int timescale = 0;
        long mediaTime = -1;
        long firstComposition = 0;
        boolean hasElst = false;

        while (p + 8 <= end) {
            String t = boxType(d, p);
            int bEnd = (int) Math.min(end, p + boxSize(d, p));
            if ("mdia".equals(t)) {
                int q = p + headerSize(d, p);
                while (q + 8 <= bEnd) {
                    String t2 = boxType(d, q);
                    int qEnd = (int) Math.min(bEnd, q + boxSize(d, q));
                    if ("hdlr".equals(t2)) {
                        // version(1) flags(3) pre_defined(4) handler_type(4)
                        int h = q + headerSize(d, q) + 8;
                        if (h + 4 <= qEnd) {
                            isVideo = "vide".equals(new String(d, h, 4, java.nio.charset.StandardCharsets.ISO_8859_1));
                        }
                    } else if ("minf".equals(t2)) {
                        firstComposition = firstCompositionOffset(d, q + headerSize(d, q), qEnd);
                    } else if ("mdhd".equals(t2)) {
                        int m = q + headerSize(d, q);
                        if (m + 24 <= qEnd) {
                            int ver = d[m] & 0xFF;
                            timescale = readInt(d, m + (ver == 1 ? 20 : 12));
                        }
                    }
                    if (qEnd <= q) break;
                    q = qEnd;
                }
            } else if ("edts".equals(t)) {
                int q = p + headerSize(d, p);
                while (q + 8 <= bEnd) {
                    String t2 = boxType(d, q);
                    int qEnd = (int) Math.min(bEnd, q + boxSize(d, q));
                    if ("elst".equals(t2)) {
                        int m = q + headerSize(d, q);
                        if (m + 8 <= qEnd) {
                            int ver = d[m] & 0xFF;
                            long count = readInt(d, m + 4) & 0xFFFFFFFFL;
                            int e = m + 8;
                            // 只看第一条：它是正片起始位置，后面的是后续剪辑段
                            if (count > 0 && e + (ver == 1 ? 20 : 12) <= qEnd) {
                                mediaTime = (ver == 1)
                                        ? readLong(d, e + 8)          // segment_duration(8) media_time(8)
                                        : readInt(d, e + 4);          // segment_duration(4) media_time(4)
                                hasElst = true;
                            }
                        }
                    }
                    if (qEnd <= q) break;
                    q = qEnd;
                }
            }
            if (bEnd <= p) break;
            p = bEnd;
        }

        // media_time = -1 是「空编辑」（该段无媒体），不是我们要的偏移
        if (!isVideo || !hasElst || mediaTime <= 0 || timescale <= 0) return -1;
        if (mediaTime >= 10L * timescale) return -1;
        long editUs = mediaTime * 1_000_000L / timescale;
        long compositionUs = firstComposition * 1_000_000L / timescale;
        return remainingEditUs(editUs, compositionUs, firstPtsUs);
    }

    // The first sample has DTS zero. A positive CTTS offset often compensates
    // for B-frame reordering. Only subtract time not already removed by the extractor.
    static long remainingEditUs(long editUs, long compositionUs, long firstPtsUs) {
        if (firstPtsUs < 0 || compositionUs <= firstPtsUs) return editUs;
        long remaining = editUs - (compositionUs - firstPtsUs);
        return remaining <= 1 ? 0 : remaining;
    }

    private static long firstCompositionOffset(byte[] d, int start, int end) {
        for (String type : new String[]{"stbl", "ctts"}) {
            int box = findBox(d, start, end, type);
            if (box < 0) return 0;
            long size = boxSize(d, box);
            if (size > end - box || size < headerSize(d, box)) return 0;
            start = box + headerSize(d, box);
            end = box + (int) size;
        }
        if (end - start < 16 || readInt(d, start + 4) == 0 || readInt(d, start + 8) == 0) return 0;
        int offset = readInt(d, start + 12);
        return d[start] == 0 ? offset & 0xffffffffL : offset;
    }

    /* ── box 基础读取 ── */

    private static String boxType(byte[] d, int o) {
        return new String(d, o + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private static long boxSize(byte[] d, int o) {
        long sz = readInt(d, o) & 0xFFFFFFFFL;
        if (sz == 1) {
            sz = readLong(d, o + 8);
        } else if (sz == 0) {
            sz = d.length - o;   // 延伸到文件末尾
        }
        return sz;
    }

    private static int headerSize(byte[] d, int o) {
        return (readInt(d, o) & 0xFFFFFFFFL) == 1 ? 16 : 8;
    }

    private static int readInt(byte[] d, int o) {
        if (o < 0 || o + 4 > d.length) return 0;
        return ((d[o] & 0xFF) << 24) | ((d[o + 1] & 0xFF) << 16)
                | ((d[o + 2] & 0xFF) << 8) | (d[o + 3] & 0xFF);
    }

    private static long readLong(byte[] d, int o) {
        if (o < 0 || o + 8 > d.length) return 0;
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (d[o + i] & 0xFFL);
        return v;
    }

    private static int findBox(byte[] d, int from, int to, String type) {
        int p = from;
        while (p + 8 <= to) {
            long sz = boxSize(d, p);
            if (sz < 8) return -1;
            if (type.equals(boxType(d, p))) return p;
            int next = (int) Math.min(to, p + sz);
            if (next <= p) return -1;
            p = next;
        }
        return -1;
    }

    // Skip media payloads, including extended-size mdat. On success the cursor
    // is at the end of moov, where MediaMuxer usually leaves a free box.
    private static byte[] readMovie(RandomAccessFile file) throws IOException {
        long end = file.length();
        for (long pos = 0; pos <= end - 8;) {
            file.seek(pos);
            long size = file.readInt() & 0xffffffffL;
            int type = file.readInt();
            if (size == 1 && end - pos >= 16) {
                size = file.readLong();
                if (size < 16) return null;
            }
            if (size < 8 || size > end - pos) return null;
            if (type == 0x6d6f6f76) { // moov
                if (size > MAX_BYTES) return null;
                byte[] data = new byte[(int) size];
                file.seek(pos);
                file.readFully(data);
                return data;
            }
            pos += size;
        }
        return null;
    }

    // Only accept complete, standard-size children for the optional AAC repair.
    private static int child(byte[] d, int parent, String name, int minSize) {
        if (parent < 0) return -1;
        int end = parent + readInt(d, parent);
        int box = findBox(d, parent + 8, end, name);
        if (box < 0) return -1;
        int size = readInt(d, box);
        return size >= minSize && size <= end - box ? box : -1;
    }

    private static int track(byte[] d, String handler) {
        int found = -1;
        for (int p = 8; p <= d.length - 8;) {
            int size = readInt(d, p);
            if (size < 8 || size > d.length - p) return -1;
            if ("trak".equals(boxType(d, p))) {
                int h = child(d, child(d, p, "mdia", 8), "hdlr", 20);
                if (h >= 0 && handler.equals(boxType(d, h + 12))) {
                    if (found >= 0) return -1;
                    found = p;
                }
            }
            p += size;
        }
        return found;
    }

    // AAC packets are copied verbatim. Preserve a single unit-rate priming edit
    // only if both sample tables describe the same packet count and time base.
    static boolean restoreAudioEdit(File source, File output, int packets) throws IOException {
        byte[] src;
        try (RandomAccessFile input = new RandomAccessFile(source, "r")) {
            src = readMovie(input);
        }
        if (src == null || readInt(src, 0) != src.length || packets <= 0) return false;
        int audio = track(src, "soun");
        int edit = child(src, child(src, audio, "edts", 8), "elst", 28);
        int movie = child(src, 0, "mvhd", 28);
        if (edit < 0 || movie < 0 || src[movie + 8] != 0 || src[edit + 8] != 0
                || readInt(src, edit + 12) != 1 || readInt(src, edit + 24) != 65536) return false;
        int length = readInt(src, edit + 16), delay = readInt(src, edit + 20);
        int scale = readInt(src, movie + 20), rate = audioRate(src, audio, packets);
        if (length <= 0 || delay <= 0 || delay > 4096 || scale <= 0 || rate <= 0) return false;

        try (RandomAccessFile file = new RandomAccessFile(output, "rw")) {
            byte[] dst = readMovie(file);
            if (dst == null || readInt(dst, 0) != dst.length) return false;
            long end = file.getFilePointer();
            int a = track(dst, "soun");
            int ah = child(dst, a, "tkhd", 32);
            int vh = child(dst, track(dst, "vide"), "tkhd", 32);
            int mh = child(dst, 0, "mvhd", 28);
            if (ah < 0 || vh < 0 || mh < 0 || dst[ah + 8] != 0 || dst[vh + 8] != 0
                    || dst[mh + 8] != 0 || child(dst, a, "edts", 8) >= 0
                    || audioRate(dst, a, packets) != rate) return false;
            int newScale = readInt(dst, mh + 20);
            long ticks = ((long) length * newScale + scale / 2) / scale;
            int videoTicks = readInt(dst, vh + 28);
            if (newScale <= 0 || ticks <= 0 || ticks > Integer.MAX_VALUE || videoTicks <= 0
                    || ticks > readInt(dst, ah + 28)) return false;

            // Keep every chunk offset unchanged. Never shift or overwrite mdat.
            final int extra = 36;
            int free = 0;
            if (end != file.length()) {
                if (file.length() - end < extra + 8) return false;
                free = file.readInt();
                if (file.readInt() != 0x66726565 || free < extra + 8 || free > file.length() - end)
                    return false;
            }
            ByteBuffer data = ByteBuffer.wrap(dst);
            data.putInt(0, dst.length + extra);
            data.putInt(a, readInt(dst, a) + extra);
            data.putInt(ah + 28, (int) ticks);
            data.putInt(mh + 24, Math.max(videoTicks, (int) ticks));
            int insert = ah + readInt(dst, ah);
            file.seek(end - dst.length);
            file.write(dst, 0, insert);
            file.writeInt(extra);
            file.writeBytes("edts");
            file.writeInt(28);
            file.writeBytes("elst");
            file.writeInt(0);
            file.writeInt(1);
            file.writeInt((int) ticks);
            file.writeInt(delay);
            file.writeInt(65536);
            file.write(dst, insert, dst.length - insert);
            if (free > 0) {
                file.writeInt(free - extra);
                file.writeBytes("free");
            }
            return true;
        }
    }

    private static int audioRate(byte[] data, int track, int packets) {
        int media = child(data, track, "mdia", 8);
        int header = child(data, media, "mdhd", 28);
        int table = child(data, child(data, media, "minf", 8), "stbl", 8);
        int sizes = child(data, table, "stsz", 20);
        if (header < 0 || data[header + 8] != 0 || sizes < 0 || readInt(data, sizes + 16) != packets)
            return -1;
        return readInt(data, header + 20);
    }
}
