package com.vitrelens.app;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Matrix;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.Log;
import android.view.View;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Window-aligned sampling shared by the large panes and the smaller, steeper button lenses. */
final class GlassLens {
    static final class Scene {
        final Bitmap frost, detail;

        Scene(Bitmap frost, Bitmap detail) {
            this.frost = frost;
            this.detail = detail;
        }

        // Only for a stale preview that was never published to any View.
        void discard() {
            if (detail != frost) detail.recycle();
            frost.recycle();
        }
    }

    private final View host, backdrop;
    private final int[] origin = new int[2], pos = new int[2];
    private final Matrix transform = new Matrix();
    private boolean useRuntime = Build.VERSION.SDK_INT >= 33;
    private Shader effect;
    private Scene scene;
    private BitmapShader sample, detail;
    private float lift;

    GlassLens(View host, View backdrop) {
        this.host = host;
        this.backdrop = backdrop;
    }

    void clear() {
        scene = null;
        sample = detail = null;
        lift = 0;
        effect = null;
    }

    Shader bind(Scene next, float left, float top, float w, float h, float radius, boolean button) {
        if (next == null || backdrop.getWidth() == 0 || backdrop.getHeight() == 0) return null;
        Bitmap image = next.frost;
        if (scene != next) {
            scene = next;
            sample = new BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            detail = next.detail == image ? sample
                    : new BitmapShader(next.detail, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            if (useRuntime) Refraction.filter(sample, detail);
        }
        backdrop.getLocationInWindow(origin);
        host.getLocationInWindow(pos);
        float scale = Math.max(backdrop.getWidth() / (float) image.getWidth(),
                backdrop.getHeight() / (float) image.getHeight());
        float x = origin[0] - pos[0] - left + (backdrop.getWidth() - image.getWidth() * scale) / 2;
        float y = origin[1] - pos[1] - top + (backdrop.getHeight() - image.getHeight() * scale) / 2;
        transform.setScale(scale, scale);
        transform.postTranslate(x, y);
        if (useRuntime && host.isHardwareAccelerated()) {
            sample.setLocalMatrix(transform);
            if (sample != detail) detail.setLocalMatrix(transform);
            try {
                float density = host.getResources().getDisplayMetrics().density;
                effect = Refraction.bind(host.getResources(), effect, sample, detail,
                        w, h, radius, density, button);
                return effect;
            } catch (IllegalArgumentException | IOException e) {
                Log.w("VitreLens", "玻璃折射不受支持，改用放大取样", e);
                useRuntime = false;
            }
        }
        float zoom = button ? 1.19f : 1.08f;
        transform.postScale(zoom, zoom, w / 2, h / 2);
        sample.setLocalMatrix(transform);
        return sample;
    }

    void setLift(float value) {
        if (useRuntime && effect != null && value != lift) {
            lift = value;
            Refraction.setLift(effect, value);
        }
    }

    /** Keep API 33 classes isolated so the fallback loads on Android 10–12. */
    private static final class Refraction {
        private static String source;

        private static String program(Resources resources) throws IOException {
            if (source == null) {
                try (InputStreamReader reader = new InputStreamReader(
                        resources.openRawResource(R.raw.ui_glass), StandardCharsets.UTF_8)) {
                    StringBuilder body = new StringBuilder();
                    char[] buffer = new char[2048];
                    int n;
                    while ((n = reader.read(buffer)) != -1) body.append(buffer, 0, n);
                    source = body.toString();
                }
            }
            return source;
        }

        static void filter(BitmapShader frost, BitmapShader detail) {
            frost.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
            if (detail != frost) detail.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        }

        static void setLift(Shader effect, float value) {
            ((RuntimeShader) effect).setFloatUniform("lift", value);
        }

        static Shader bind(Resources res, Shader previous, BitmapShader frost, BitmapShader detail,
                           float w, float h, float r, float density, boolean button) throws IOException {
            RuntimeShader fx = previous == null ? new RuntimeShader(program(res)) : (RuntimeShader) previous;
            fx.setInputShader("frost", frost);
            fx.setInputShader("detail", detail);
            float radius = Math.min(r, Math.min(w, h) / 2);
            fx.setFloatUniform("halfSize", w / 2, h / 2);
            fx.setFloatUniform("radius", radius);
            fx.setFloatUniform("bevel", Math.min(radius, button ? h * .26f : 10 * density));
            if (previous == null) {
                fx.setFloatUniform("button", button ? 1f : 0f);
                setLift(fx, 0);
            }
            return fx;
        }
    }
}
