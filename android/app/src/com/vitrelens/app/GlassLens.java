package com.vitrelens.app;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Matrix;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.Log;
import android.view.View;

/** Window-aligned sampling shared by the large panes and the smaller, steeper button lenses. */
final class GlassLens {
    private final View host, backdrop;
    private final int[] origin = new int[2], pos = new int[2];
    private final Matrix transform = new Matrix();
    private boolean useRuntime = Build.VERSION.SDK_INT >= 33;
    private Shader effect;
    private Bitmap image;
    private BitmapShader sample;

    GlassLens(View host, View backdrop) {
        this.host = host;
        this.backdrop = backdrop;
    }

    void clear() {
        image = null;
        sample = null;
        effect = null;
    }

    Shader bind(Bitmap bitmap, float left, float top, float w, float h, float radius, boolean button) {
        if (bitmap == null || backdrop.getWidth() == 0 || backdrop.getHeight() == 0) return null;
        if (image != bitmap) {
            image = bitmap;
            sample = new BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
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
            try {
                float density = host.getResources().getDisplayMetrics().density;
                effect = Refraction.bind(effect, sample, w, h, radius, density, button);
                return effect;
            } catch (IllegalArgumentException e) {
                Log.w("VitreLens", "玻璃折射不受支持，改用放大取样", e);
                useRuntime = false;
            }
        }
        float zoom = button ? 1.19f : 1.08f;
        transform.postScale(zoom, zoom, w / 2, h / 2);
        sample.setLocalMatrix(transform);
        return sample;
    }

    /** Isolate API 33 types so the magnification fallback loads on Android 10–12. */
    private static final class Refraction {
        private static final String SOURCE =
                "uniform shader source; uniform float2 halfSize; uniform float radius; uniform float bevel;"
              + "uniform float button;"
              + "half4 main(float2 p) {"
              + "  float2 q = p - halfSize;"
              + "  float2 d = abs(q) - halfSize + radius;"
              + "  float2 v = max(d, float2(0));"
              + "  float dist = radius - length(v) - min(max(d.x,d.y), 0.0);"
              + "  float edge = 1.0 - smoothstep(0.0, bevel, dist);"
              + "  float2 n = sign(q) * v / max(length(v), 0.01);"
              + "  float2 ray = p - q * (0.04 + 0.08*button) - n * edge * bevel * (1.6 + 1.4*button);"
              + "  half4 bg = source.eval(ray);"
              + "  float light = dot(n, float2(-0.55,-0.83));"
              + "  float shine = edge * (0.08 + 0.26 * max(light, 0.0));"
              + "  if (button > 0.0 && edge > 0.0) {"
              + "    half3 mirror = source.eval(p + n * bevel * 2.0).rgb;"
              + "    bg.rgb = mix(bg.rgb, mirror, half(edge * 0.43));"
              + "    shine += edge * edge * (0.04 + 0.61 * pow(abs(light), 9.0));"
              + "  }"
              + "  return mix(bg, half4(0.81,0.98,1,1), half(shine));"
              + "}";
        static Shader bind(Shader previous, Shader image, float w, float h,
                           float r, float density, boolean button) {
            RuntimeShader fx = previous == null ? new RuntimeShader(SOURCE) : (RuntimeShader) previous;
            fx.setInputShader("source", image);
            fx.setFloatUniform("halfSize", w / 2, h / 2);
            fx.setFloatUniform("radius", Math.min(r, Math.min(w, h) / 2));
            fx.setFloatUniform("bevel", button ? h * .21f : 7 * density);
            fx.setFloatUniform("button", button ? 1f : 0f);
            return fx;
        }
    }
}
