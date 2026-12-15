package com.vitrelens.app;

/** Shared pixel budgets for previews, thumbnails and full-resolution output. */
final class ImageSize {
    private ImageSize() {}

    static int[] fit(int w, int h, int maxEdge, long pixels) {
        if (w <= 0 || h <= 0 || maxEdge <= 0 || pixels <= 0) {
            throw new IllegalArgumentException("无效的图片尺寸");
        }
        double scale = Math.min(1, Math.min(maxEdge / (double) Math.max(w, h),
                Math.sqrt(pixels / ((double) w * h))));
        int width = Math.max(1, (int) (w * scale));
        int height = Math.max(1, (int) (h * scale));
        if ((long) width * height > pixels) {
            if (width > height) width = (int) (pixels / height);
            else height = (int) (pixels / width);
        }
        return new int[]{width, height};
    }

    /** BitmapFactory rounds down to powers of two. Keep enough samples for the target. */
    static int sample(int width, int height, int[] target) {
        return Math.max(1, Integer.highestOneBit(Math.max(width, height)
                / Math.max(target[0], target[1])));
    }
}
