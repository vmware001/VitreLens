package com.vitrelens.app;

import android.media.MediaFormat;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs the actual YUV row kernels on the JVM, without creating Android Images. */
public final class YuvRangeTest {
    public static void main(String[] args) throws Exception {
        int failures = 0;
        for (int range : new int[]{MediaFormat.COLOR_RANGE_FULL, MediaFormat.COLOR_RANGE_LIMITED, 0}) {
            YuvConverter converter = new YuvConverter(MediaFormat.COLOR_STANDARD_BT709,
                    MediaFormat.COLOR_TRANSFER_SDR_VIDEO, range);
            boolean full = range == MediaFormat.COLOR_RANGE_FULL;
            for (int level : new int[]{0, 16, 128, 235, 255}) {
                int gray = full ? level : Math.max(0, Math.min(255, Math.round((level - 16) * 255f / 219)));
                int expected = 0xff000000 | gray * 0x010101;
                byte[] luma = new byte[4];
                Arrays.fill(luma, (byte) level);
                ByteBuffer y = ByteBuffer.wrap(luma);
                ByteBuffer u = ByteBuffer.wrap(new byte[]{(byte) 128});
                ByteBuffer v = u.duplicate();
                int[] pixels = new int[4];
                converter.convertRows(y, u, v, 2, 1, 1, 1, 1, 1, pixels, 2, 2, 0, 2);
                int[] preview = new int[1];
                converter.convertRowsScaled(y, u, v, 2, 1, 1, 1, 1, 1, preview,
                        2, 2, 1, 1, 0, 1, new int[]{0}, new int[]{1}, new int[]{512}, 0);
                if (pixels[0] != expected || preview[0] != expected) {
                    System.err.printf("range=%d Y=%d expected=%d native=%d scaled=%d%n",
                            range, level, gray, pixels[0] & 255, preview[0] & 255);
                    failures++;
                }
            }
        }
        if (failures != 0) throw new AssertionError(failures + " incorrect YUV levels");
        System.out.println("YUV range OK (15 cases, original and scaled)");
        int rows = partitions(), chroma = identity();
        System.out.println("6-worker errors=" + rows + ", unscaled preview errors=" + chroma);
        if (rows + chroma != 0) throw new AssertionError("YUV pixel mismatch");
        compareBackdrop();
        compareSdrPaths();
        if (Blur.levels(0, 1.5f) != 0 || Blur.levels(100, 1f) != 0
                || Blur.levels(4, 1.46f) != 1 || Blur.levels(20, 1.46f) != 1
                || Blur.levels(76, 1.4f) != 2 || Blur.levels(50.01f, 1.5f) != 2)
            throw new AssertionError("incorrect blur selection");
        System.out.println("SDR pair conversion, backdrop equivalence and blur selection OK");
        cropAndStride();
        cancellation();
        audioEdit();
        if (Mp4EditList.remainingEditUs(83333, 83333, 0) != 0
                || Mp4EditList.remainingEditUs(83333, 83333, 83333) != 83333
                || Mp4EditList.remainingEditUs(100000, 0, 0) != 100000
                || Mp4EditList.remainingEditUs(183333, 83333, 0) != 100000)
            throw new AssertionError("incorrect edit list compensation");
        System.out.println("Odd crop, padded planes, chroma interpolation, cancellation and MP4 edits OK");
    }

    private static int partitions() throws Exception {
        int w = 1024, h = 1024;
        byte[] y = new byte[w * h], uv = new byte[w * h / 4];
        Arrays.fill(y, (byte) 128);
        Arrays.fill(uv, (byte) 128);
        int[] result = new int[w * h];
        if (!YuvConverter.runRows(h, 6, (start, end) -> SDR.convertRows(ByteBuffer.wrap(y),
                ByteBuffer.wrap(uv), ByteBuffer.wrap(uv), w, 1, w / 2, 1, w / 2, 1,
                result, w, h, start, end))) throw new AssertionError("unexpected interruption");
        int errors = 0;
        for (int i = 0; i < result.length; i++) {
            if (result[i] == 0xff808080) continue;
            if (i % w == 0) System.err.println("unexpected color on row " + i / w);
            errors++;
        }
        return errors;
    }

    private static final YuvConverter SDR = new YuvConverter(MediaFormat.COLOR_STANDARD_BT709,
            MediaFormat.COLOR_TRANSFER_SDR_VIDEO, MediaFormat.COLOR_RANGE_FULL);

    // Four distinct chroma blocks. No resizing must preserve every block boundary.
    private static int identity() {
        ByteBuffer y = ByteBuffer.allocate(16);
        Arrays.fill(y.array(), (byte) 128);
        ByteBuffer u = ByteBuffer.wrap(new byte[]{96, -96, 96, -96});
        ByteBuffer v = ByteBuffer.wrap(new byte[]{96, 96, -96, -96});
        int[] direct = new int[16], scaled = new int[16];
        SDR.convertRows(y, u, v, 4, 1, 2, 1, 2, 1, direct, 4, 4, 0, 4);
        SDR.convertRowsScaled(y, u, v, 4, 1, 2, 1, 2, 1, scaled, 4, 4, 4, 4,
                0, 4, new int[]{0,1,2,3}, new int[]{1,2,3,3}, new int[4], 0);
        int errors = 0;
        for (int i = 0; i < direct.length; i++) if (direct[i] != scaled[i]) errors++;
        return errors;
    }

    private static void compareBackdrop() {
        Blur.Backdrop filter = new Blur.Backdrop();
        java.util.Random rng = new java.util.Random(9);
        for (int[] dims : new int[][]{{384,216,6}, {21,31,2}, {3,2,3}, {9,13,128}, {216,384,6}}) {
            int w = dims[0], h = dims[1], r = dims[2];
            int[] original = new int[w * h];
            for (int i = 0; i < original.length; i++)
                original[i] = 0xff000000 | rng.nextInt();
            int[] result = original.clone();
            Blur.boxBlur(original, w, h, r);
            filter.apply(result, w, h, r);
            if (!Arrays.equals(original, result)) throw new AssertionError("backdrop pixel mismatch");
        }
    }

    // Compare the adjacent-pixel path against the scalar path, including the
    // odd last pixel, nonzero start row, interleaved chroma and reused lines.
    private static void compareSdrPaths() {
        java.util.Random rng = new java.util.Random(259);
        for (int standard : new int[]{MediaFormat.COLOR_STANDARD_BT709, MediaFormat.COLOR_STANDARD_BT601_PAL}) {
            for (int range : new int[]{MediaFormat.COLOR_RANGE_FULL, MediaFormat.COLOR_RANGE_LIMITED}) {
                YuvConverter converter = new YuvConverter(standard, MediaFormat.COLOR_TRANSFER_SDR_VIDEO, range);
                for (int w : new int[]{512, 97, 1, 255}) {
                    int h = 11, stride = (w + 1) / 2 * 2;
                    byte[] luma = new byte[w * h], spaced = new byte[2 * w * h];
                    byte[] u = new byte[stride * 6], v = new byte[stride * 6];
                    rng.nextBytes(luma);
                    rng.nextBytes(u);
                    rng.nextBytes(v);
                    for (int i = 0; i < luma.length; i++) spaced[2 * i] = luma[i];
                    int[] fast = new int[w * h], reference = new int[w * h];
                    converter.convertRows(ByteBuffer.wrap(luma), ByteBuffer.wrap(u), ByteBuffer.wrap(v),
                            w, 1, stride, 2, stride, 2, fast, w, h, 1, h);
                    converter.convertRows(ByteBuffer.wrap(spaced), ByteBuffer.wrap(u), ByteBuffer.wrap(v),
                            2 * w, 2, stride, 2, stride, 2, reference, w, h, 1, h);
                    if (!Arrays.equals(fast, reference)) throw new AssertionError("SDR conversion mismatch");
                    // Mirror the column-major matrix and rounding used by video_yuv.glsl.
                    float[] matrix = converter.sdrMatrix();
                    for (int i = w; i < fast.length; i++) {
                        int ci = (i / w / 2) * stride + (i % w / 2) * 2;
                        int y = (luma[i] & 255) - converter.sdrOffset();
                        int cb = (u[ci] & 255) - 128, cr = (v[ci] & 255) - 128;
                        int pixel = 0xff000000;
                        for (int k = 0; k < 3; k++) {
                            float value = matrix[k] * y + matrix[k + 3] * cb + matrix[k + 6] * cr;
                            int channel = (int)Math.floor((value + 512f) / 1024f);
                            pixel |= Math.max(0, Math.min(255, channel)) << (16 - 8 * k);
                        }
                        if (pixel != reference[i]) throw new AssertionError("GPU matrix mismatch");
                    }
                }
            }
        }
    }

    private static void cropAndStride() {
        // 6x6 with row padding and no trailing padding after the final sample.
        ByteBuffer y = ByteBuffer.allocate(46), u = ByteBuffer.allocate(17), v = ByteBuffer.allocate(21);
        for (int i = 0; i < 6; i++) for (int j = 0; j < 6; j++) y.put(i * 8 + j, (byte) (90 + i + j));
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
            u.put(i * 6 + j * 2, (byte) (100 + j * 20));
            v.put(i * 8 + j * 2, (byte) (100 + i * 20));
        }
        int[] full = new int[36], cropped = new int[25];
        SDR.convertRows(y, u, v, 8, 1, 6, 2, 8, 2, full, 6, 6, 0, 6);
        int[] left = new int[5], right = new int[5], weight = new int[5];
        YuvConverter.mapColumns(1, 5, 5, left, right, weight);
        SDR.convertRowsScaled(y, u, v, 8, 1, 6, 2, 8, 2, cropped,
                6, 5, 5, 5, 0, 5, left, right, weight, 1);
        for (int i = 0; i < 25; i++) {
            int x = i % 5 + 1, row = i / 5 + 1;
            int r = (1024 * (90 + x + row) + 1613 * (row / 2 * 20 - 28) + 512) >> 10;
            if (cropped[i] != full[row * 6 + x] || ((cropped[i] >> 16) & 255) != r)
                throw new AssertionError("crop/stride mismatch at " + i);
        }
        // 5 -> 2: second output column lands at 3.25, crossing a chroma boundary.
        YuvConverter.mapColumns(0, 5, 2, left, right, weight);
        SDR.convertRowsScaled(y, u, v, 8, 1, 6, 2, 8, 2, cropped,
                5, 5, 2, 2, 0, 2, left, right, weight, 0);
        int expected = 97 + ((1900 * (125 - 128) + 512) >> 10);
        if ((cropped[3] & 255) != expected) throw new AssertionError("fractional chroma");
    }

    private static void cancellation() throws Exception {
        CountDownLatch started = new CountDownLatch(2), release = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        Thread owner = new Thread(() -> {
            boolean ok = YuvConverter.runRows(2, 2, (start, end) -> {
                started.countDown();
                try { release.await(); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            });
            cancelled.set(!ok && Thread.currentThread().isInterrupted());
        });
        owner.start();
        try {
            if (!started.await(3, TimeUnit.SECONDS)) throw new AssertionError("worker start");
            owner.interrupt();
            owner.join(100);
            if (!owner.isAlive()) throw new AssertionError("released live image");
        } finally {
            release.countDown();
        }
        owner.join(3000);
        if (!cancelled.get()) throw new AssertionError("lost cancellation");
    }

    private static byte[] box(String name, byte[]... children) {
        int length = 8;
        for (byte[] child : children) length += child.length;
        ByteBuffer buffer = ByteBuffer.allocate(length);
        buffer.putInt(length).put(name.getBytes(StandardCharsets.US_ASCII));
        for (byte[] child : children) buffer.put(child);
        return buffer.array();
    }

    private static byte[] ints(int... values) {
        ByteBuffer buffer = ByteBuffer.allocate(values.length * 4);
        for (int value : values) buffer.putInt(value);
        return buffer.array();
    }

    private static byte[] movie(boolean edited) {
        int duration = edited ? 2000 : 2027;
        byte[] audio = box("trak", box("tkhd", ints(0,0,0,2,0,duration)),
                edited ? box("edts", box("elst", ints(0,1,2000,1024,65536))) : new byte[0],
                box("mdia", box("hdlr", ints(0,0,0x736f756e)), box("mdhd", ints(0,0,0,48000,97280)),
                        box("minf", box("stbl", box("stsz", ints(0,6,95))))));
        byte[] video = box("trak", box("tkhd", ints(0,0,0,1,0,2000)),
                box("mdia", box("hdlr", ints(0,0,0x76696465))));
        return box("moov", box("mvhd", ints(0,0,0,1000,duration)), video, audio);
    }

    private static void audioEdit() throws Exception {
        Path source = Files.createTempFile("vl-src", ".mp4");
        Path output = Files.createTempFile("vl-dst", ".mp4");
        try {
            byte[] edited = movie(true), raw = movie(false);
            Files.write(source, edited);
            byte[] media = box("mdat", ints(1,2,3,4));
            byte[] unsafe = ByteBuffer.allocate(raw.length + media.length).put(raw).put(media).array();
            Files.write(output, unsafe);
            if (Mp4EditList.restoreAudioEdit(source.toFile(), output.toFile(), 95)
                    || !Arrays.equals(unsafe, Files.readAllBytes(output)))
                throw new AssertionError("must not move media bytes");
            byte[] free = box("free", new byte[48]);
            Files.write(output, ByteBuffer.allocate(unsafe.length + free.length)
                    .put(raw).put(free).put(media).array());
            if (Mp4EditList.restoreAudioEdit(source.toFile(), output.toFile(), 94)
                    || !Mp4EditList.restoreAudioEdit(source.toFile(), output.toFile(), 95)
                    || Mp4EditList.restoreAudioEdit(source.toFile(), output.toFile(), 95))
                throw new AssertionError("AAC edit eligibility");
            byte[] actual = Files.readAllBytes(output);
            if (!Arrays.equals(edited, Arrays.copyOf(actual, edited.length))
                    || !Arrays.equals(media, Arrays.copyOfRange(actual, raw.length + free.length, actual.length)))
                throw new AssertionError("AAC header or payload mismatch");
        } finally {
            Files.deleteIfExists(source);
            Files.deleteIfExists(output);
        }
    }
}
