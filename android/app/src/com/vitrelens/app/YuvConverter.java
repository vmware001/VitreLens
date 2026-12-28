package com.vitrelens.app;

import android.graphics.Bitmap;
import android.graphics.Rect;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import android.media.Image;
import android.media.MediaFormat;

import java.nio.ByteBuffer;

/**
 * YUV_420_888 → ARGB，按源视频的真实色彩特性转换。
 *
 * 这里要同时处理两件事，缺一个画面就不对：
 *
 *   1. **矩阵**：BT.601 / BT.709 / BT.2020 的 YCbCr→RGB 系数完全不同。
 *      一直按 BT.601 硬解，遇到 BT.2020 的源就会整体偏色（OPPO 的动态照片正是 BT.2020）。
 *   2. **传输函数**：HLG（transfer=18）和 PQ 是 HDR 的编码曲线，参考白在 75% / 58% 信号处，
 *      直接当 SDR 显示会让整个画面发灰、对比度塌掉。必须解码到线性光、按参考白归一、
 *      再重新编码成 sRGB，才得到正确的 SDR 观感。
 *
 * 矩阵用 1024 定点整数，传输函数用 256 项查找表——每帧上千万像素，不能走浮点。
 */
final class YuvConverter {

    /** 解码后的逐像素转换是 CPU 热点；按行并行，GL 合成仍留在原单线程队列。 */
    private static final java.util.concurrent.ExecutorService CPU_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(
                    Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors())), r -> {
                        Thread t = new Thread(r, "vl-yuv");
                        t.setDaemon(true);
                        return t;
                    });

    // Pool threads live across frames. Keep only their scanline storage, never
    // codec buffers, Images, or per-frame output arrays.
    private static final ThreadLocal<byte[][]> LINES = new ThreadLocal<>();

    private static byte[][] lines(int yLen, int cLen, boolean paired) {
        byte[][] data = LINES.get();
        if (data == null) {
            data = new byte[6][];
            LINES.set(data);
        }
        for (int i = 0; i < (paired ? 6 : 3); i++) {
            int length = i % 3 == 0 ? yLen : cLen;
            if (data[i] == null || data[i].length < length) data[i] = new byte[length];
        }
        return data;
    }

    // MediaFormat.COLOR_STANDARD_* 的取值
    private static final int STD_BT709 = 1;
    private static final int STD_BT601_PAL = 2;
    private static final int STD_BT601_NTSC = 4;
    private static final int STD_BT2020 = 6;

    // MediaFormat.COLOR_TRANSFER_*
    private static final int XFER_LINEAR = 1;
    private static final int XFER_SDR = 3;
    private static final int XFER_ST2084 = 6;   // PQ
    private static final int XFER_HLG = 7;

    private final int yScale;   // 亮度缩放：limited 1192 / full 1024
    private final int yOffset;  // 亮度黑电平：limited 16 / full 0
    private final int rCr, gCb, gCr, bCb;
    private final byte[] lut;   // null 表示源本身就是 SDR，无需转换
    private final boolean gamut2020to709;
    private static final int[] SRGB_TO_LINEAR = buildSrgbToLinear();
    private static final byte[] LINEAR_TO_SRGB = buildLinearToSrgb();

    /** 给人看的描述，写进日志 */
    final String label;
    /** 源是不是 HDR（HLG / PQ），导出提示要用 */
    final boolean hdrSource;

    /** Column-major GLSL matrix using the same fixed-point coefficients as packSdr. */
    float[] sdrMatrix() {
        if (hdrSource || gamut2020to709) throw new IllegalStateException("SDR only");
        return new float[]{yScale, yScale, yScale, 0, -gCb, bCb, rCr, -gCr, 0};
    }

    int sdrOffset() { return yOffset; }

    YuvConverter(int colorStandard, int colorTransfer, int colorRange) {
        this(colorStandard, colorTransfer, colorRange, false);
    }

    /**
     * @param keepHdrSignal true 时不做色调映射，直接输出 HLG / PQ 信号本身。
     *        用于输出 HDR 视频：像素里存的就是 HLG 编码值，配合 HLG 标签交给播放器还原。
     */
    YuvConverter(int colorStandard, int colorTransfer, int colorRange, boolean keepHdrSignal) {
        // Unspecified range keeps the limited-range video default.
        boolean full = colorRange == MediaFormat.COLOR_RANGE_FULL;
        int std = colorStandard;

        // 未标注时按 BT.709 处理：现在绝大多数是 HD 以上素材，
        // 早期按 BT.601 兜底会在 BT.709 的源上产生可见偏色。
        if (std != STD_BT601_PAL && std != STD_BT601_NTSC && std != STD_BT2020) std = STD_BT709;

        yScale = full ? 1024 : 1192;
        yOffset = full ? 0 : 16;

        if (std == STD_BT2020) {
            if (full) { rCr = 1510; gCb = 169; gCr = 585; bCb = 1926; }
            else { rCr = 1719; gCb = 192; gCr = 666; bCb = 2193; }
        } else if (std == STD_BT601_PAL || std == STD_BT601_NTSC) {
            if (full) { rCr = 1436; gCb = 352; gCr = 731; bCb = 1815; }
            else { rCr = 1634; gCb = 401; gCr = 832; bCb = 2065; }
        } else {
            if (full) { rCr = 1613; gCb = 192; gCr = 479; bCb = 1900; }
            else { rCr = 1836; gCb = 218; gCr = 546; bCb = 2163; }
        }

        hdrSource = colorTransfer == XFER_HLG || colorTransfer == XFER_ST2084;
        // lut == null 表示「YUV 转 RGB 之后原样输出」：SDR 源本来就是直通，
        // HDR 源在 keepHdrSignal 时也走这条，从而保住 HDR 信号
        lut = (hdrSource && !keepHdrSignal) ? buildToneMapLut(colorTransfer) : null;
        gamut2020to709 = std == STD_BT2020 && !keepHdrSignal;

        String stdName = std == STD_BT2020 ? "BT.2020"
                : (std == STD_BT601_PAL || std == STD_BT601_NTSC) ? "BT.601" : "BT.709";
        String xferName = colorTransfer == XFER_HLG ? "HLG"
                : colorTransfer == XFER_ST2084 ? "PQ"
                : colorTransfer == XFER_LINEAR ? "linear" : "SDR";
        label = stdName + " / " + xferName + " / " + (full ? "full" : "limited");
    }

    /**
     * 把 HDR 的传输曲线映射到 sRGB。
     *
     * HLG 用 ARIB STD-B67 的反 OETF，参考白取 75% 信号；PQ 用 SMPTE ST 2084，
     * 参考白取 203nit。归一之后做一次软拐点压缩，避免高光直接切平，
     * 最后用 sRGB 曲线重新编码。
     */
    private static byte[] buildToneMapLut(int transfer) {
        final double hlgA = 0.17883277, hlgB = 0.28466892, hlgC = 0.55991073;
        // 白点。HLG 的参考白在 75% 信号（203nit），但直接把它映射到 SDR 的 1.0 会让
        // 整幅画面偏亮约 10 个百分点、高光挤成一片白 —— 实测与标准的 HLG→sRGB 转换对齐后，
        // 白点落在 82% 信号处。低于这个值画面发灰，高于它整体发暗。
        final double hlgWhite = (Math.exp((0.82 - hlgC) / hlgA) + hlgB) / 12.0;
        final double pqM1 = 0.1593017578125, pqM2 = 78.84375;
        final double pqC1 = 0.8359375, pqC2 = 18.8515625, pqC3 = 18.6875;

        byte[] t = new byte[256];
        for (int i = 0; i < 256; i++) {
            double e = i / 255.0;
            double lin;
            if (transfer == XFER_HLG) {
                lin = (e <= 0.5) ? (e * e / 3.0)
                        : ((Math.exp((e - hlgC) / hlgA) + hlgB) / 12.0);
                lin /= hlgWhite;
            } else {
                double p = Math.pow(e, 1.0 / pqM2);
                double den = pqC2 - pqC3 * p;
                double num = Math.max(p - pqC1, 0.0);
                double nits = (den > 1e-9) ? Math.pow(num / den, 1.0 / pqM1) * 10000.0 : 10000.0;
                lin = nits / 203.0;
            }
            if (lin < 0) lin = 0;
            // 软拐点：0.9 以上才收敛，且更平缓。
            // 起点定在 0.8 会把本该还有层次的天空、白墙一并推到纯白。
            if (lin > 0.9) lin = 0.9 + 0.1 * (1.0 - Math.exp(-(lin - 0.9) / 0.35));
            if (lin > 1) lin = 1;

            double s = (lin <= 0.0031308) ? 12.92 * lin
                    : 1.055 * Math.pow(lin, 1 / 2.4) - 0.055;
            int v = (int) Math.round(s * 255.0);
            if (v < 0) v = 0; else if (v > 255) v = 255;
            t[i] = (byte) v;
        }
        return t;
    }

    private static int[] buildSrgbToLinear() {
        int[] t = new int[256];
        for (int i = 0; i < 256; i++) {
            double s = i / 255.0;
            double v = s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
            t[i] = (int) Math.round(v * 4096.0);
        }
        return t;
    }

    private static byte[] buildLinearToSrgb() {
        byte[] t = new byte[4097];
        for (int i = 0; i < t.length; i++) {
            double v = i / 4096.0;
            double s = v <= 0.0031308 ? 12.92 * v : 1.055 * Math.pow(v, 1 / 2.4) - 0.055;
            int n = (int) Math.round(s * 255.0);
            t[i] = (byte) Math.max(0, Math.min(255, n));
        }
        return t;
    }

    /** 在线性光中做 BT.2020 → BT.709 色域转换，定点 12 位，避免浮点热点。 */
    private int gamutPack(int r, int g, int b) {
        int rl = SRGB_TO_LINEAR[r], gl = SRGB_TO_LINEAR[g], bl = SRGB_TO_LINEAR[b];
        int nr = (6801 * rl - 2407 * gl - 298 * bl + 2048) >> 12;
        int ng = (-510 * rl + 4640 * gl - 34 * bl + 2048) >> 12;
        int nb = (-75 * rl - 412 * gl + 4581 * bl + 2048) >> 12;
        nr = Math.max(0, Math.min(4096, nr));
        ng = Math.max(0, Math.min(4096, ng));
        nb = Math.max(0, Math.min(4096, nb));
        return ((LINEAR_TO_SRGB[nr] & 0xFF) << 16)
                | ((LINEAR_TO_SRGB[ng] & 0xFF) << 8) | (LINEAR_TO_SRGB[nb] & 0xFF);
    }

    // Image planes stay valid only until the caller releases the decoder output.
    // Cancellation must wait for every reader, even when interrupted mid-conversion.
    private static void awaitReaders(CountDownLatch done) {
        boolean interrupted = false;
        for (;;) {
            try {
                done.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    interface Rows {
        void convert(int from, int to);
    }

    static boolean runRows(int height, int workers, Rows rows) {
        if (workers == 1) {
            rows.convert(0, height);
            return true;
        }
        CountDownLatch done = new CountDownLatch(workers);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        int submitted = 0;
        try {
            for (; submitted < workers; submitted++) {
                int from = height * submitted / workers;
                int to = height * (submitted + 1) / workers;
                CPU_POOL.execute(() -> {
                    try {
                        rows.convert(from, to);
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                });
            }
        } finally {
            for (int i = submitted; i < workers; i++) done.countDown();
            awaitReaders(done);
        }
        if (failure.get() != null) throw new IllegalStateException("YUV 转换失败", failure.get());
        return !Thread.currentThread().isInterrupted();
    }

    boolean toBitmap(Image img, Rect crop, Bitmap bmp, int[] scratch, int w, int h) {
        Image.Plane[] planes = img.getPlanes();
        if (planes == null || planes.length < 3 || w <= 0 || h <= 0 || crop.isEmpty()
                || crop.left < 0 || crop.top < 0 || crop.right > img.getWidth()
                || crop.bottom > img.getHeight()) return false;

        ByteBuffer y = planes[0].getBuffer().slice();
        ByteBuffer u = planes[1].getBuffer().slice();
        ByteBuffer v = planes[2].getBuffer().slice();
        int yr = planes[0].getRowStride(), yp = planes[0].getPixelStride();
        int ur = planes[1].getRowStride(), up = planes[1].getPixelStride();
        int vr = planes[2].getRowStride(), vp = planes[2].getPixelStride();
        boolean direct = crop.left == 0 && crop.top == 0 && crop.width() == w && crop.height() == h;
        int workers = w * h >= (direct ? 1000000 : 500000) ? Math.max(2, Math.min(6,
                Runtime.getRuntime().availableProcessors())) : 1;
        Rows rows;
        if (direct) {
            rows = (from, to) -> convertRows(y.duplicate(), u.duplicate(), v.duplicate(),
                    yr, yp, ur, up, vr, vp, scratch, w, h, from, to);
        } else {
            // Map in full plane coordinates before subsampling U/V, including odd crop origins.
            int[] x0 = new int[w], x1 = new int[w], fx = new int[w];
            mapColumns(crop.left, crop.width(), w, x0, x1, fx);
            rows = (from, to) -> convertRowsScaled(y.duplicate(), u.duplicate(), v.duplicate(),
                    yr, yp, ur, up, vr, vp, scratch, crop.right, crop.height(), w, h,
                    from, to, x0, x1, fx, crop.top);
        }
        if (!runRows(h, workers, rows)) return false;
        bmp.setPixels(scratch, 0, w, 0, 0, w, h);
        return true;
    }

    /** 每个工作线程只写自己负责的行，读取共享 YUV，写回互不重叠的 ARGB 区域。 */
    void convertRows(ByteBuffer yB, ByteBuffer uB, ByteBuffer vB,
                             int yRow, int yPix, int uRow, int uPix, int vRow, int vPix,
                             int[] scratch, int W, int H, int fromY, int toY) {
        int cw = (W + 1) / 2;
        int yLen = W * yPix;
        int cLen = cw * Math.max(uPix, vPix);
        byte[][] data = lines(yLen, cLen, false);
        byte[] yLine = data[0], uLine = data[1], vLine = data[2];
        final byte[] lut = this.lut;

        for (int y = fromY; y < toY; y++) {
            yB.position(y * yRow);
            int n = Math.min(yLen, yB.remaining());
            yB.get(yLine, 0, n);
            if (y == fromY || (y & 1) == 0) {
                readRow(uB, uRow, y >> 1, uLine, cLen);
                readRow(vB, vRow, y >> 1, vLine, cLen);
            }
            int base = y * W;
            // YUV420 shares one chroma pair across adjacent pixels. Keep the
            // scalar path for HDR, wide gamut, unusual luma strides and odd tails.
            int x = 0;
            if (lut == null && !gamut2020to709 && yPix == 1) {
                for (; x + 1 < W; x += 2) {
                    int d = (uLine[(x >> 1) * uPix] & 255) - 128;
                    int e = (vLine[(x >> 1) * vPix] & 255) - 128;
                    int red = rCr * e, green = -gCb * d - gCr * e, blue = bCb * d;
                    int c0 = yScale * ((yLine[x] & 255) - yOffset) + 512;
                    int c1 = yScale * ((yLine[x + 1] & 255) - yOffset) + 512;
                    scratch[base + x] = packSdr(c0, red, green, blue);
                    scratch[base + x + 1] = packSdr(c1, red, green, blue);
                }
            }
            for (; x < W; x++) {
                int Y = yLine[x * yPix] & 0xFF;
                int ci = (x >> 1) * uPix;
                int U = uLine[ci] & 0xFF;
                int V = vLine[(x >> 1) * vPix] & 0xFF;
                int c = Y - yOffset;
                int d = U - 128;
                int e = V - 128;
                int r = (yScale * c + rCr * e + 512) >> 10;
                int g = (yScale * c - gCb * d - gCr * e + 512) >> 10;
                int b = (yScale * c + bCb * d + 512) >> 10;
                if (r < 0) r = 0; else if (r > 255) r = 255;
                if (g < 0) g = 0; else if (g > 255) g = 255;
                if (b < 0) b = 0; else if (b > 255) b = 255;
                if (lut != null) {
                    r = lut[r] & 0xFF;
                    g = lut[g] & 0xFF;
                    b = lut[b] & 0xFF;
                }
                int packed = gamut2020to709 ? gamutPack(r, g, b) : (r << 16) | (g << 8) | b;
                scratch[base + x] = 0xFF000000 | packed;
            }
        }
    }

    private static int packSdr(int luma, int red, int green, int blue) {
        int r = Math.max(0, Math.min(255, (luma + red) >> 10));
        int g = Math.max(0, Math.min(255, (luma + green) >> 10));
        int b = Math.max(0, Math.min(255, (luma + blue) >> 10));
        return 0xff000000 | r << 16 | g << 8 | b;
    }

    static void mapColumns(int left, int srcW, int dstW, int[] x0, int[] x1, int[] fx) {
        for (int x = 0; x < dstW; x++) {
            float cx = (x + 0.5f) * srcW / dstW - 0.5f;
            int a = (int) Math.floor(cx);
            float f = cx - a;
            x0[x] = left + Math.max(0, Math.min(srcW - 1, a));
            x1[x] = left + Math.max(0, Math.min(srcW - 1, a + 1));
            fx[x] = Math.max(0, Math.min(1024, Math.round(f * 1024)));
        }
    }

    // Match luma weights. Equal weighting bleeds chroma across 2x2 blocks even at 1:1.
    private static int interpolate(byte[] top, byte[] bottom, int a, int b, int fx, int fy) {
        int t = (top[a] & 255) * (1024 - fx) + (top[b] & 255) * fx;
        int u = (bottom[a] & 255) * (1024 - fx) + (bottom[b] & 255) * fx;
        return (t * (1024 - fy) + u * fy + (1 << 19)) >> 20;
    }

    private static void readRow(ByteBuffer b, int stride, int row, byte[] line, int len) {
        b.position(row * stride);
        int n = Math.min(len, b.remaining());
        b.get(line, 0, n);
    }

    void convertRowsScaled(ByteBuffer yB, ByteBuffer uB, ByteBuffer vB,
                                   int yRow, int yPix, int uRow, int uPix, int vRow, int vPix,
                                   int[] scratch, int srcW, int srcH, int dstW, int dstH,
                                   int fromY, int toY, int[] x0, int[] x1, int[] fx, int top) {
        int cw = (srcW + 1) / 2;
        int yLen = srcW * yPix, cLen = cw * Math.max(uPix, vPix);
        byte[][] data = lines(yLen, cLen, true);
        byte[] y0 = data[0], y1 = data[3];
        byte[] u0 = data[1], u1 = data[4];
        byte[] v0 = data[2], v1 = data[5];
        final byte[] lut = this.lut;

        for (int y = fromY; y < toY; y++) {
            float cy = (y + 0.5f) * srcH / dstH - 0.5f;
            int ay = (int) Math.floor(cy);
            float fyf = cy - ay;
            int sy0 = top + Math.max(0, Math.min(srcH - 1, ay));
            int sy1 = top + Math.max(0, Math.min(srcH - 1, ay + 1));
            int fy = Math.max(0, Math.min(1024, Math.round(fyf * 1024)));
            readRow(yB, yRow, sy0, y0, yLen);
            readRow(yB, yRow, sy1, y1, yLen);
            readRow(uB, uRow, sy0 >> 1, u0, cLen);
            readRow(vB, vRow, sy0 >> 1, v0, cLen);
            boolean same = (sy0 >> 1) == (sy1 >> 1);
            if (!same) {
                readRow(uB, uRow, sy1 >> 1, u1, cLen);
                readRow(vB, vRow, sy1 >> 1, v1, cLen);
            }
            byte[] ub = same ? u0 : u1, vb = same ? v0 : v1;

            int base = y * dstW;
            for (int x = 0; x < dstW; x++) {
                int xa = x0[x] * yPix, xb = x1[x] * yPix, f = fx[x];
                int Y = interpolate(y0, y1, xa, xb, f, fy);
                int ca = x0[x] >> 1, cb = x1[x] >> 1;
                int U = interpolate(u0, ub, ca * uPix, cb * uPix, f, fy);
                int V = interpolate(v0, vb, ca * vPix, cb * vPix, f, fy);

                int c = Y - yOffset, d = U - 128, e = V - 128;
                int r = (yScale * c + rCr * e + 512) >> 10;
                int g = (yScale * c - gCb * d - gCr * e + 512) >> 10;
                int b = (yScale * c + bCb * d + 512) >> 10;
                if (r < 0) r = 0; else if (r > 255) r = 255;
                if (g < 0) g = 0; else if (g > 255) g = 255;
                if (b < 0) b = 0; else if (b > 255) b = 255;
                if (lut != null) {
                    r = lut[r] & 0xFF;
                    g = lut[g] & 0xFF;
                    b = lut[b] & 0xFF;
                }
                int packed = gamut2020to709 ? gamutPack(r, g, b) : (r << 16) | (g << 8) | b;
                scratch[base + x] = 0xFF000000 | packed;
            }
        }
    }
}
