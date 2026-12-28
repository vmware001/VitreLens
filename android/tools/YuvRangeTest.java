package com.vitrelens.app;

import android.media.MediaFormat;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Runs the actual YUV row kernels on the JVM, without creating Android Images. */
public final class YuvRangeTest {
    public static void main(String[] args) {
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
                        2, 2, 1, 1, 0, 1, new int[]{0}, new int[]{1}, new int[]{512});
                if (pixels[0] != expected || preview[0] != expected) {
                    System.err.printf("range=%d Y=%d expected=%d native=%d scaled=%d%n",
                            range, level, gray, pixels[0] & 255, preview[0] & 255);
                    failures++;
                }
            }
        }
        if (failures != 0) throw new AssertionError(failures + " incorrect YUV levels");
        System.out.println("YUV range OK (15 cases, original and scaled)");
    }
}
