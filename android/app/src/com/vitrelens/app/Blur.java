package com.vitrelens.app;

/**
 * 可分离盒式模糊。3 次迭代已经非常接近高斯，且滑窗实现是 O(1)/像素。
 *
 * <p>导出保留透明度；编辑器的背景始终不透明，使用 Backdrop 加速。
 */
final class Blur {

    // Same mip selection as sampleTransmission in glass_frag_pbr.glsl.
    // Leave a small margin at the level boundary for GPU rounding.
    static int levels(float roughPct, float ior) {
        if (roughPct <= 0 || ior <= 1) return 0;
        return roughPct * Math.min(1f, 2 * ior - 2) < 49.99f ? 1 : 2;
    }

    /** For the opaque, bounded editor backdrop only. Each pass writes its
     * transpose so both passes read contiguous rows with the same kernel. */
    static final class Backdrop {
        private int[] temp = new int[0];
        private int[] quotient;
        private int radius;

        void apply(int[] px, int w, int h, int r) {
            if (r < 1 || w < 2 || h < 2) return;
            // Each unsigned 16-bit lane holds up to 257 samples of one channel.
            if (r > 128) {
                boxBlur(px, w, h, r);
                return;
            }
            if (temp.length < w * h) temp = new int[w * h];
            if (r != radius) {
                int size = 2 * r + 1;
                quotient = new int[255 * size + 1];
                for (int i = 0; i < quotient.length; i++) quotient[i] = i / size;
                radius = r;
            }
            for (int pass = 0; pass < 3; pass++) {
                transpose(px, temp, w, h, r, quotient);
                transpose(temp, px, h, w, r, quotient);
            }
        }

        private static void transpose(int[] src, int[] dst, int w, int h, int r, int[] avg) {
            for (int y = 0; y < h; y++) {
                int base = y * w;
                int rb = 0, green = 0;
                for (int i = -r; i <= r; i++) {
                    int c = src[base + clamp(i, w)];
                    rb += c & 0x00ff00ff;
                    green += (c >> 8) & 255;
                }
                for (int x = 0, j = y; x < w; x++, j += h) {
                    dst[j] = 0xff000000 | avg[rb >>> 16] << 16 | avg[green] << 8 | avg[rb & 65535];
                    int out = src[base + Math.max(0, x - r)];
                    int in = src[base + Math.min(w - 1, x + r + 1)];
                    rb += (in & 0x00ff00ff) - (out & 0x00ff00ff);
                    green += ((in >> 8) & 255) - ((out >> 8) & 255);
                }
            }
        }
    }

    private Blur() {
    }

    /** 3 次可分离盒式 ≈ 高斯。宽度 w0 = 2r+1 时 sigma ≈ w0/2。 */
    static void boxBlur(int[] px, int w, int h, int r) {
        if (r < 1 || w < 2 || h < 2) return;
        int[] line = new int[Math.max(w, h)];
        for (int pass = 0; pass < 3; pass++) {
            blurH(px, line, w, h, r);
            blurV(px, line, w, h, r);
        }
    }

    private static void blurH(int[] px, int[] line, int w, int h, int r) {
        final int div = 2 * r + 1;
        for (int y = 0; y < h; y++) {
            final int base = y * w;
            int a = 0, cr = 0, cg = 0, cb = 0;
            for (int i = -r; i <= r; i++) {
                int c = px[base + clamp(i, w)];
                a += c >>> 24; cr += (c >> 16) & 0xFF; cg += (c >> 8) & 0xFF; cb += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                line[x] = ((a / div) << 24) | ((cr / div) << 16) | ((cg / div) << 8) | (cb / div);
                int out = px[base + clamp(x - r, w)];
                int in = px[base + clamp(x + r + 1, w)];
                a += (in >>> 24) - (out >>> 24);
                cr += ((in >> 16) & 0xFF) - ((out >> 16) & 0xFF);
                cg += ((in >> 8) & 0xFF) - ((out >> 8) & 0xFF);
                cb += (in & 0xFF) - (out & 0xFF);
            }
            System.arraycopy(line, 0, px, base, w);
        }
    }

    private static void blurV(int[] px, int[] line, int w, int h, int r) {
        final int div = 2 * r + 1;
        for (int x = 0; x < w; x++) {
            int a = 0, cr = 0, cg = 0, cb = 0;
            for (int i = -r; i <= r; i++) {
                int c = px[clamp(i, h) * w + x];
                a += c >>> 24; cr += (c >> 16) & 0xFF; cg += (c >> 8) & 0xFF; cb += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                line[y] = ((a / div) << 24) | ((cr / div) << 16) | ((cg / div) << 8) | (cb / div);
                int out = px[clamp(y - r, h) * w + x];
                int in = px[clamp(y + r + 1, h) * w + x];
                a += (in >>> 24) - (out >>> 24);
                cr += ((in >> 16) & 0xFF) - ((out >> 16) & 0xFF);
                cg += ((in >> 8) & 0xFF) - ((out >> 8) & 0xFF);
                cb += (in & 0xFF) - (out & 0xFF);
            }
            for (int y = 0; y < h; y++) px[y * w + x] = line[y];
        }
    }

    private static int clamp(int v, int n) {
        return v < 0 ? 0 : (v >= n ? n - 1 : v);
    }
}
