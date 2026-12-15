package com.vitrelens.app;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.OvershootInterpolator;
import android.widget.LinearLayout;

/** One lens glides behind the labels. Dragging previews a choice; release commits it. */
public final class GlassTabs extends LinearLayout {
    private GlassPill lens;
    private int selected;
    private float center, downX, stretch;
    private final int slop;
    private boolean dragging;
    private ValueAnimator slide;

    public GlassTabs(Context context, AttributeSet attrs) {
        super(context, attrs);
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    void bind(GlassPill.Group group) {
        lens = new GlassPill(group, this, GlassPill.Kind.TAB);
    }

    private float middle(int i) {
        View v = getChildAt(i);
        return (v.getLeft() + v.getRight()) * .5f;
    }

    void select(int index) {
        selected = index;
        if (isLaidOut()) settle();
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (getChildCount() > 0 && !dragging && (changed || slide == null || !slide.isRunning())) {
            if (slide != null) slide.cancel();
            center = middle(selected);
            stretch = 0;
        }
    }

    private float clamp(float x) {
        float first = middle(0), last = middle(getChildCount() - 1);
        return Math.max(Math.min(first, last), Math.min(Math.max(first, last), x));
    }

    private void settle() {
        if (slide != null) slide.cancel();
        float start = center, end = middle(selected), initial = stretch;
        if (!ValueAnimator.areAnimatorsEnabled() || (start == end && initial == 0)) {
            center = end;
            stretch = 0;
            invalidate();
            return;
        }
        slide = ValueAnimator.ofFloat(0, 1);
        slide.setDuration(330);
        slide.setInterpolator(new OvershootInterpolator(.9f));
        slide.addUpdateListener(a -> {
            float progress = (float) a.getAnimatedValue();
            center = clamp(start + (end - start) * progress);
            stretch = (1 - progress) * (initial + .70f * progress);
            invalidate();
        });
        slide.start();
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            dragging = false;
        } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE
                && Math.abs(event.getX() - downX) > slop) {
            if (slide != null) slide.cancel();
            dragging = true;
            moveTo(event.getX());
            return true;
        }
        return false;
    }

    private void moveTo(float x) {
        center = clamp(x);
        stretch = ValueAnimator.areAnimatorsEnabled() ? .10f : 0;
        invalidate();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!dragging) return super.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                moveTo(event.getX());
                break;
            case MotionEvent.ACTION_UP:
                dragging = false;
                int target = selected;
                for (int i = 0; i < getChildCount(); i++) {
                    if (Math.abs(middle(i) - event.getX()) < Math.abs(middle(target) - event.getX())) {
                        target = i;
                    }
                }
                if (target == selected || event.getY() < -slop || event.getY() > getHeight() + slop) {
                    settle();
                } else {
                    getChildAt(target).performClick();
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                settle();
                break;
        }
        return true;
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        if (lens != null && getChildCount() > 0) {
            View tab = getChildAt(selected);
            int half = Math.round(tab.getWidth() * (.5f + stretch * .5f));
            int x = Math.round(center);
            int extra = Math.round(tab.getHeight() * stretch * .18f);
            lens.setBounds(Math.max(1, x - half), tab.getTop() - extra,
                    Math.min(getWidth() - 1, x + half), tab.getBottom() + extra);
            lens.draw(canvas);
        }
        super.dispatchDraw(canvas);
    }

    @Override protected boolean drawChild(Canvas canvas, View child, long time) {
        float mid = (child.getLeft() + child.getRight()) * .5f;
        float proximity = Math.max(0, 1 - Math.abs(mid - center) / Math.max(1, child.getWidth()));
        float zoom = 1 + proximity * (.046f + stretch * .4f);
        canvas.save();
        canvas.scale(zoom, zoom, mid, getHeight() / 2f);
        boolean result = super.drawChild(canvas, child, time);
        canvas.restore();
        return result;
    }

    @Override protected void onDetachedFromWindow() {
        if (slide != null) slide.cancel();
        super.onDetachedFromWindow();
    }
}
