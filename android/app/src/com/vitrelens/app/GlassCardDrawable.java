package com.vitrelens.app;

import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;

/** Sample the same small, frosted image as the window. No offscreen GL render or readback. */
final class GlassCardDrawable extends Drawable {
    private final Paint lens = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint tint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float radius, density;
    private final View host, backdrop;
    private final boolean stage;
    private Bitmap image;
    private Shader effect;
    private boolean useRuntime = Build.VERSION.SDK_INT >= 33;

    GlassCardDrawable(View host, View backdrop, int dp, boolean stage) {
        this.host = host;
        this.backdrop = backdrop;
        this.stage = stage;
        density = host.getResources().getDisplayMetrics().density;
        radius = dp * density;
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(Math.max(1f, density * .85f));
        host.setBackground(this);
        host.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (l != ol || t != ot) update(image);
        });
    }

    void update(Bitmap image) {
        this.image = image;
        if (!getBounds().isEmpty()) updateLens(getBounds().width(), getBounds().height());
        invalidateSelf();
    }

    @Override protected void onBoundsChange(Rect b) {
        if (b.isEmpty()) return;
        rect.set(b);
        float inset = rim.getStrokeWidth() * .5f;
        rect.inset(inset, inset);
        float w = b.width(), h = b.height();
        tint.setShader(new LinearGradient(0, 0, 0, h,
                stage ? new int[]{0x3318304D, 0x7706162A, 0x370D1F3D}
                      : new int[]{0xB5304359, 0xCA122337, 0xCC0D1A2E},
                new float[]{0, .48f, 1}, Shader.TileMode.CLAMP));
        rim.setShader(new LinearGradient(0, 0, w, h,
                new int[]{0xC5F4FFFF, 0x3BAAEAEA, 0x19C0E4FF, 0x829BCFFF},
                new float[]{0, .28f, .66f, 1}, Shader.TileMode.CLAMP));
        updateLens(w, h);
    }

    private void updateLens(float w, float h) {
        lens.setShader(null);
        if (image == null || backdrop.getWidth() == 0 || backdrop.getHeight() == 0) return;

        int[] origin = new int[2], pos = new int[2];
        backdrop.getLocationInWindow(origin);
        host.getLocationInWindow(pos);
        float scale = Math.max(backdrop.getWidth() / (float) image.getWidth(),
                backdrop.getHeight() / (float) image.getHeight());
        float x = origin[0] - pos[0] + (backdrop.getWidth() - image.getWidth() * scale) / 2;
        float y = origin[1] - pos[1] + (backdrop.getHeight() - image.getHeight() * scale) / 2;
        BitmapShader sample = new BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        Matrix transform = new Matrix();
        transform.setScale(scale, scale);
        transform.postTranslate(x, y);
        sample.setLocalMatrix(transform);
        if (useRuntime && host.isHardwareAccelerated()) {
            try {
                effect = Refraction.bind(effect, sample, w, h, radius, density);
                lens.setShader(effect);
                return;
            } catch (IllegalArgumentException ignored) {
                useRuntime = false; // Driver rejected the effect. Use the magnified glass below.
            }
        }
        transform.postScale(1.08f, 1.08f, w / 2, h / 2);
        sample.setLocalMatrix(transform);
        lens.setShader(sample);
    }

    @Override public void draw(Canvas canvas) {
        if (lens.getShader() != null) canvas.drawRoundRect(rect, radius, radius, lens);
        canvas.drawRoundRect(rect, radius, radius, tint);
        canvas.drawRoundRect(rect, radius, radius, rim);
    }

    @Override public void getOutline(Outline o) { o.setRoundRect(getBounds(), radius); }
    @Override public void setAlpha(int a) {
        tint.setAlpha(a);
        lens.setAlpha(a);
        rim.setAlpha(a);
        invalidateSelf();
    }
    @Override public void setColorFilter(ColorFilter f) {
        tint.setColorFilter(f);
        lens.setColorFilter(f);
        rim.setColorFilter(f);
        invalidateSelf();
    }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }

    /** Keep API 33 classes isolated from the Android 10–12 verifier. */
    private static final class Refraction {
        private static final String SOURCE =
                "uniform shader source; uniform float2 halfSize; uniform float radius; uniform float bevel;"
              + "half4 main(float2 p) {"
              + "  float2 q = p - halfSize;"
              + "  float2 d = abs(q) - halfSize + radius;"
              + "  float2 v = max(d, float2(0));"
              + "  float dist = radius - length(v) - min(max(d.x,d.y), 0.0);"
              + "  float edge = 1.0 - smoothstep(0.0, bevel, dist);"
              + "  float2 n = sign(q) * v / max(length(v), 0.01);"
              + "  half4 bg = source.eval(p - q * 0.04 - n * edge * bevel * 1.6);"
              + "  float light = max(dot(n, float2(-0.55,-0.83)), 0.0);"
              + "  return mix(bg, half4(0.81,0.98,1,1), half(edge*(0.08+0.26*light)));"
              + "}";
        static Shader bind(Shader previous, Shader image, float w, float h, float r, float density) {
            RuntimeShader fx = previous == null ? new RuntimeShader(SOURCE) : (RuntimeShader) previous;
            fx.setInputShader("source", image);
            fx.setFloatUniform("halfSize", w / 2, h / 2);
            fx.setFloatUniform("radius", Math.min(r, Math.min(w, h) / 2));
            fx.setFloatUniform("bevel", 7 * density);
            return fx;
        }
    }

    /** Low-resolution launch artwork shared by every pane. */
    static Bitmap aurora() {
        Bitmap b = Bitmap.createBitmap(420, 840, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(0xFF0A1733);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        glow(c, paint, 40, 160, 260, 0xFF158790);
        glow(c, paint, 390, 370, 300, 0xFF6551C0);
        glow(c, paint, 30, 640, 260, 0xFF236190);
        for (int i = 0; i < 3; i++) {
            Path wave = new Path();
            wave.moveTo(0, 140 + i * 51);
            wave.cubicTo(155, 80 + i * 150, 255, 440 - i * 75, 420, 235 - i * 62);
            wave.lineTo(420, 790);
            wave.lineTo(0, 790);
            wave.close();
            paint.setShader(new LinearGradient(30, 145 + i * 65, 330, 300 + i * 40,
                    new int[]{0x9160FFF3, 0x122093E1, 0x786E93FF, 0x21926BFE},
                    null, Shader.TileMode.CLAMP));
            c.drawPath(wave, paint);
        }
        paint.setShader(new LinearGradient(0, 345, 0, 760, 0x000A1733, 0xFF0A1733,
                Shader.TileMode.CLAMP));
        c.drawRect(0, 345, 420, 840, paint);
        glow(c, paint, 210, 245, 142, 0xCB092445);
        return b;
    }

    private static void glow(Canvas c, Paint p, float x, float y, float size, int color) {
        p.setShader(new RadialGradient(x, y, size, color, color & 0xFFFFFF, Shader.TileMode.CLAMP));
        c.drawCircle(x, y, size, p);
    }
}
