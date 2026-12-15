package com.vitrelens.app;

import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.view.View;

/** Sample the same small, frosted image as the window. No offscreen GL render or readback. */
final class GlassCardDrawable extends Drawable {
    private final Paint lens = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint tint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float radius, density;
    private final GlassLens optics;
    private final boolean stage;
    private GlassLens.Scene image;

    GlassCardDrawable(View host, View backdrop, int dp, boolean stage) {
        optics = new GlassLens(host, backdrop);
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

    void update(GlassLens.Scene image) {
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
        lens.setShader(optics.bind(image, 0, 0, w, h, radius, false));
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
        // Thin curved bands give the launch lenses something to bend before media is loaded.
        Path arc = new Path();
        arc.moveTo(-20, 252);
        arc.cubicTo(165, 530, 303, 323, 446, 244);
        ribbon(c, paint, arc, 0xFF65F9F5, 0xFFB4A6FF);
        arc.reset();
        arc.moveTo(118, -35);
        arc.cubicTo(278, -30, 250, 170, 446, 50);
        ribbon(c, paint, arc, 0xFF47C8ED, 0xFF8487FF);
        arc.reset();
        arc.moveTo(-15, 405);
        arc.cubicTo(105, 581, 268, 381, 440, 506);
        ribbon(c, paint, arc, 0xFF40CECD, 0xFF5D7CFF);
        return b;
    }

    private static void ribbon(Canvas c, Paint p, Path path, int start, int end) {
        p.setShader(new LinearGradient(0, 0, c.getWidth(), 0, start, end, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.STROKE);
        // Software Canvas, generated once. Blur the light, keep its narrow core in focus.
        p.setStrokeWidth(28);
        p.setMaskFilter(new BlurMaskFilter(16, BlurMaskFilter.Blur.NORMAL));
        p.setAlpha(84);
        c.drawPath(path, p);
        p.setStrokeWidth(8);
        p.setMaskFilter(new BlurMaskFilter(5, BlurMaskFilter.Blur.NORMAL));
        p.setAlpha(96);
        c.drawPath(path, p);
        p.setMaskFilter(null);
        p.setStrokeWidth(1.6f);
        p.setAlpha(186);
        c.drawPath(path, p);
        p.setAlpha(255);
    }

    private static void glow(Canvas c, Paint p, float x, float y, float size, int color) {
        p.setShader(new RadialGradient(x, y, size, color, color & 0xFFFFFF, Shader.TileMode.CLAMP));
        c.drawCircle(x, y, size, p);
    }
}
