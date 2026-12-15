package com.vitrelens.app;

import android.animation.ValueAnimator;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.OvershootInterpolator;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;

/** A refracting capsule behind a native button. Text, icons and touch semantics stay on the View. */
final class GlassPill extends Drawable {
    static final class Kind {
        static final int CLEAR = 0, PRIMARY = 1, FLOATING = 2, OPTION = 3, TAB = 4;
    }

    /** All buttons in the editor share the same small background, including the moving tab. */
    static final class Group {
        private final View backdrop;
        private final ArrayList<GlassPill> pills = new ArrayList<>();
        private GlassLens.Scene image;
        private final Runnable settled = () -> {
            for (GlassPill pill : pills) {
                if (pill.kind == Kind.OPTION && pill.host.isShown()) pill.resample();
            }
        };

        Group(View backdrop, ScrollView scroll) {
            this.backdrop = backdrop;
            scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
                v.removeCallbacks(settled);
                v.postDelayed(settled, 85);
            });
        }

        void update(GlassLens.Scene image) {
            this.image = image;
            for (GlassPill pill : pills) {
                if (!pill.host.isShown()) {
                    pill.lens.setShader(null);
                    pill.optics.clear();
                }
                pill.resample();
            }
        }

        void attach(TextView v, int kind) {
            GlassPill pill = new GlassPill(this, v, kind);
            v.setBackground(pill);
            v.setFocusable(true);
            if (kind != Kind.PRIMARY) {
                v.setShadowLayer(1.4f * pill.density, 0, .6f * pill.density, 0xA6001326);
            }
            v.setElevation((kind == Kind.OPTION ? 1 : 3) * pill.density);
            v.setAccessibilityDelegate(new ButtonSemantics());
            v.setOnTouchListener(pill::touch);
            v.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> pill.resample());
        }
    }

    private static final class ButtonSemantics extends View.AccessibilityDelegate {
        @Override public void onInitializeAccessibilityNodeInfo(View host,
                android.view.accessibility.AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(host, info);
            info.setClassName(android.widget.Button.class.getName());
        }
    }

    private final int kind;
    private final Group group;
    private final View host;
    private final GlassLens optics;
    private final float density;
    private final Paint lens = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix light = new Matrix();
    private final RectF rect = new RectF();
    private boolean dirty = true, selected, focused, pressed;
    private int alpha = 255;
    private float downX, downY, pullX, pullY, spotX, spotY, lift;
    private ValueAnimator spring;

    GlassPill(Group group, View host, int kind) {
        this.group = group;
        this.host = host;
        this.kind = kind;
        density = host.getResources().getDisplayMetrics().density;
        optics = new GlassLens(host, group.backdrop);
        group.pills.add(this);
        rim.setStyle(Paint.Style.STROKE);
    }

    private void resample() {
        dirty = true;
        host.invalidate();
    }

    @Override protected void onBoundsChange(Rect b) {
        dirty = true;
        if (b.isEmpty()) return;
        if (rect.width() == b.width() && rect.height() == b.height()) return;
        rect.set(0, 0, b.width(), b.height());
        spotX = rect.width() * .32f;
        spotY = rect.height() * .25f;
        if (kind != Kind.TAB) {
            glint.setShader(new RadialGradient(0, 0, rect.height() * 1.25f,
                    0xB0ECFFFF, 0x00D7FEFF, Shader.TileMode.CLAMP));
        }
        if (fill.getShader() == null) setMaterial();
        else fitMaterial();
    }

    private void setMaterial() {
        float w = rect.width(), h = rect.height();
        if (w <= 0 || h <= 0) return;
        boolean accent = kind == Kind.PRIMARY || kind == Kind.TAB || selected;
        int[] body;
        if (kind == Kind.PRIMARY) {
            body = new int[]{0x71DFFFFF, 0xD57FF6EA, 0xC765DFE3, 0x65A8FCFF};
        } else if (accent) {
            body = new int[]{0x497DFFF4, 0xAD1D8D96, 0xBE0C5E72, 0x4854D6E4};
        } else if (kind == Kind.FLOATING) {
            body = new int[]{0xB05B7184, 0xCB162E42, 0xD9071423, 0xB4355567};
        } else {
            body = new int[]{0x27CBEDFF, 0x81163155, 0x90071D38, 0x257ED6E7};
        }
        fill.setShader(new LinearGradient(0, 0, 0, 1, body,
                new float[]{0, .19f, .82f, 1}, Shader.TileMode.CLAMP));
        int bright = accent ? 0xFFCCFFFA : 0xF5FFFFFF;
        int soft = accent ? 0x8881FDF3 : 0x44C3E6FF;
        rim.setShader(new LinearGradient(0, 0, 1, 0,
                new int[]{soft, bright, soft, 0x409CDAFF, soft, bright, soft},
                new float[]{0, .12f, .34f, .50f, .66f, .88f, 1}, Shader.TileMode.CLAMP));
        fitMaterial();
    }

    // Stretch the existing gradients with the sliding lens, without allocating new stops.
    private void fitMaterial() {
        float w = rect.width(), h = rect.height();
        light.setScale(1, h);
        fill.getShader().setLocalMatrix(light);
        float diagonal = (float) Math.hypot(w, h);
        light.setSinCos(h / diagonal, w / diagonal);
        light.postScale(diagonal, diagonal);
        rim.getShader().setLocalMatrix(light);
    }

    @Override public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        if (bounds.isEmpty()) return;
        float h = rect.height(), r = h / 2;
        if (dirty) {
            lens.setShader(optics.bind(group.image, bounds.left, bounds.top, rect.width(), h, r, true));
            dirty = false;
        }
        canvas.save();
        canvas.translate(bounds.left, bounds.top);
        if (lens.getShader() != null) {
            optics.setLift(lift);
            lens.setAlpha(Math.round(alpha * (kind == Kind.OPTION ? .53f : .86f)));
            canvas.drawRoundRect(rect, r, r, lens);
        }
        fill.setAlpha(alpha);
        canvas.drawRoundRect(rect, r, r, fill);
        if (glint.getShader() != null && (lift > 0 || focused)) {
            light.setTranslate(spotX, spotY);
            glint.getShader().setLocalMatrix(light);
            glint.setAlpha(Math.round(alpha * (focused ? .36f : .37f * lift)));
            canvas.drawRoundRect(rect, r, r, glint);
        }
        float stroke = density * (focused ? 2 : kind == Kind.OPTION && !selected ? .8f : 1.1f);
        rim.setStrokeWidth(stroke);
        rim.setAlpha(alpha);
        float inset = stroke / 2;
        canvas.drawRoundRect(inset, inset, rect.width() - inset, h - inset, r, r, rim);
        canvas.restore();
    }

    @Override public boolean isStateful() { return true; }

    @Override protected boolean onStateChange(int[] state) {
        boolean on = false, focus = false, down = false, enabled = false;
        for (int attr : state) {
            if (attr == android.R.attr.state_selected) on = true;
            if (attr == android.R.attr.state_focused) focus = true;
            if (attr == android.R.attr.state_pressed) down = true;
            if (attr == android.R.attr.state_enabled) enabled = true;
        }
        if (on != selected) {
            selected = on;
            setMaterial();
        }
        focused = focus;
        if (pressed != (down && enabled)) {
            pressed = down && enabled;
            animateLift(pressed);
        }
        return true;
    }

    /** Observe the gesture without consuming clicks, long presses or vertical scrolls. */
    private boolean touch(View v, MotionEvent event) {
        if (!v.isEnabled()) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getRawX();
                downY = event.getRawY();
                spotX = event.getX();
                spotY = event.getY();
                break;
            case MotionEvent.ACTION_MOVE:
                if (!pressed || !ValueAnimator.areAnimatorsEnabled()) break;
                float range = density * (kind == Kind.OPTION ? 3 : 6);
                pullX = range * (float) Math.tanh((event.getRawX() - downX) / (range * 5));
                pullY = range * (float) Math.tanh((event.getRawY() - downY) / (range * 5));
                spotX = event.getX();
                spotY = event.getY();
                transform();
                break;
        }
        return false;
    }

    private void animateLift(boolean down) {
        if (spring != null) spring.cancel();
        if (!host.isShown() || !ValueAnimator.areAnimatorsEnabled()) {
            lift = down ? 1 : 0;
            pullX = pullY = 0;
            transform();
            return;
        }
        // A tap can end before the first display frame. Still show a short recoil.
        if (!down) lift = Math.max(lift, .45f);
        float x = pullX, y = pullY;
        spring = ValueAnimator.ofFloat(lift, down ? 1f : 0f);
        spring.setInterpolator(new OvershootInterpolator(down ? .8f : 1.8f));
        spring.setDuration(down ? 150 : 330);
        spring.addUpdateListener(a -> {
            lift = (float) a.getAnimatedValue();
            if (!down) {
                pullX = x * (1 - a.getAnimatedFraction());
                pullY = y * (1 - a.getAnimatedFraction());
            }
            transform();
        });
        spring.start();
    }

    private void transform() {
        host.setTranslationX(pullX);
        host.setTranslationY(pullY);
        host.setScaleX(1 + lift * Math.min(.047f, (kind == Kind.OPTION ? 3 : 6) * density / Math.max(1, host.getWidth()))
                + Math.abs(pullX) / Math.max(1, host.getWidth()));
        host.setScaleY(1 + lift * .066f + Math.abs(pullY) / Math.max(1, host.getHeight()));
        invalidateSelf();
    }

    @Override public void getOutline(Outline o) { o.setRoundRect(getBounds(), getBounds().height() / 2f); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public void setAlpha(int a) { alpha = a; invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter f) {
        lens.setColorFilter(f);
        fill.setColorFilter(f);
        rim.setColorFilter(f);
        invalidateSelf();
    }
}
