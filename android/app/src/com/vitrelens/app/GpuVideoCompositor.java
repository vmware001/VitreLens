package com.vitrelens.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.graphics.Rect;
import android.media.Image;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLES11Ext;
import android.util.Log;
import android.view.Surface;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 视频 GPU 合成器。支持外部纹理、YUV 三平面与 CPU 位图输入。
 * 三条路径共享模糊、玻璃、文字覆盖与编码器 Surface。自动文字颜色仅回读 8x4 亮度样本。
 */
final class GpuVideoCompositor {

    private static final String TAG = "VitreLens";

    private static final String VERT = "attribute vec2 a_pos;\n"
            + "varying vec2 v_uv;\n"
            + "void main(){\n"
            + "  v_uv = vec2(a_pos.x*0.5+0.5, 0.5 - a_pos.y*0.5);\n"
            + "  gl_Position = vec4(a_pos,0.0,1.0);\n"
            + "}\n";

    /** 普通拷贝/降采样：把纹理缩到目标 FBO（LINEAR），当模糊层用 */
    private static final String COPY_FRAG = "precision mediump float;\n"
            + "varying vec2 v_uv;\n"
            + "uniform sampler2D u_tex;\n"
            + "void main(){ gl_FragColor = vec4(texture2D(u_tex, vec2(v_uv.x,1.0-v_uv.y)).rgb, 1.0); }\n";

    /** 文字覆盖层：预乘 alpha，直接混合 */
    private static final String OVERLAY_FRAG = "precision mediump float;\n"
            + "varying vec2 v_uv;\n"
            + "uniform sampler2D u_tex;\n"
            + "void main(){ gl_FragColor = texture2D(u_tex, v_uv); }\n";

    private static final String OES_FRAG = "#extension GL_OES_EGL_image_external : require\n"
            + "precision highp float;\n"
            + "varying vec2 v_uv;\n"
            + "uniform samplerExternalOES u_tex;\n"
            + "uniform mat4 u_texMatrix;\n"
            + "void main(){\n"
            + "  gl_FragColor=texture2D(u_tex,(u_texMatrix*vec4(v_uv.x,1.0-v_uv.y,0.0,1.0)).xy);\n"
            + "}\n";

    private static final String LUMA_FRAG = "uniform mat4 u_texMatrix;\n"
            + "uniform vec4 u_panel;\n"
            + "uniform vec2 u_res;\n"
            + "void main(){\n"
            + "  float gx=floor(gl_FragCoord.x);\n"
            + "  float gy=3.0-floor(gl_FragCoord.y);\n"
            + "  float x0=max(0.0,floor(u_panel.x));\n"
            + "  float y0=max(0.0,floor(u_panel.y));\n"
            + "  float x1=min(u_res.x,floor(u_panel.x+u_panel.z));\n"
            + "  float y1=min(u_res.y,floor(u_panel.y+u_panel.w));\n"
            + "  float px=x0+floor((x1-x0)*(2.0*gx+1.0)/16.0);\n"
            + "  float py=y0+floor((y1-y0)*(2.0*gy+1.0)/8.0);\n"
            + "  vec2 uv=(vec2(px,py)+0.5)/u_res;\n"
            + "  gl_FragColor=vec4(texture2D(u_tex,(u_texMatrix*vec4(uv,0.0,1.0)).xy).rgb,1.0);\n"
            + "}\n";

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surf = EGL14.EGL_NO_SURFACE;

    private final int outW, outH;

    private int planeProgram, planeFbo, planePos, planeRows, planeSteps, planeRegion, planeRotation;
    private final int[] planes = new int[3], strides = new int[3], steps = new int[3], heights = new int[3];
    private final float[] rotationMatrix = new float[16];
    private int glassProgram, glassVert, glassFrag;
    private int copyProgram, overlayProgram, lumaProgram;
    private int oesTexture;
    private int lumaTexture, lumaFbo;
    private int uGlassMatrix, uCopyMatrix;
    private int uLumaTex, uLumaPanel, uLumaRes, uLumaMatrix, aLumaPos;
    private final boolean direct;
    private SurfaceTexture decoderTexture;
    private Surface decoderSurface;
    private HandlerThread frameThread;
    private Handler frameHandler;
    private final Object frameLock = new Object();
    private boolean framePending;
    private boolean frameClosed;
    private final float[] oesMatrix = new float[16];
    private final ByteBuffer lumaReadback = ByteBuffer.allocateDirect(4 * 8 * 4)
            .order(ByteOrder.nativeOrder());
    private int quadBuf;
    private FloatBuffer quad;

    private int texPhoto, texBlur1, texBlur2, texOverlay;
    private int blur1W = -1, blur1H = -1, blur2W = -1, blur2H = -1;
    private int photoW = -1, photoH = -1;
    private int overlayW = -1, overlayH = -1;
    /** 上一次上传的覆盖层位图对象；Composer 换了新位图（同尺寸）也要重传 */
    private Bitmap overlayRef;
    private boolean overlaySet;

    private int fbo1, fbo2;

    // glass shader 的 uniform 位置
    private int uPhoto, uBlur, uBlur2, uRes, uPanel, uCrop, uRadius, uDepth, uThickness;
    private int uIor, uRough, uRefl, uTrans, uDisp, uWarp, uEdge, uSegments;
    private int uTint, uTintOn, uScale, uShadow, uWhite, uOpaque, uGloss;
    private int aPos;

    private int uCopyTex, uOverlayTex;
    private int aCopyPos, aOverlayPos;

    /** 上一帧已经设置过的面板参数；style 不变时省掉重复 uniform 调用（很小，但顺手） */
    private boolean uniformsReady;

    /** 分阶段累计耗时（纳秒），release 时打印一次，用于定位瓶颈 */
    private long upNs, blurNs, glassNs, overlayNs, swapNs, surfaceNs, lumaNs;
    private int frames;
    /** 调试开关：打印 GPU 合成各阶段耗时 */
    private static final boolean TIMING = false;
    /** GPU 渲染器型号（例如 Adreno (TM) 740） */
    private final String rendererName;
    /** 转码过程中滚动更新的实时统计（供进度框显示） */
    private volatile String liveLine = "";

    static boolean isSupported() {
        // 简单探测：能创建 EGL14 就认为可用；真正的失败在构造时抛异常，由调用方回退
        try {
            EGLDisplay d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            return d != EGL14.EGL_NO_DISPLAY;
        } catch (Throwable t) {
            return false;
        }
    }

    GpuVideoCompositor(Context ctx, Surface encoderSurface, int outW, int outH, boolean direct) throws Exception {
        this.direct = direct;
        this.outW = Math.max(2, outW);
        this.outH = Math.max(2, outH);
        String vert = readRaw(ctx, R.raw.glass_vert);
        String frag = readRaw(ctx, R.raw.glass_frag_pbr);
        initEgl(encoderSurface);
        try {
            String r = GLES20.glGetString(GLES20.GL_RENDERER);
            rendererName = r == null ? "unknown" : r;
            buildGlassProgram(vert, direct ? "#define EXTERNAL_PHOTO\n" + frag : frag);
            buildAuxPrograms();
            createTextures();
        } catch (Throwable t) {
            release();
            throw new Exception("GPU 合成器初始化失败：" + t.getMessage(), t);
        }
    }

    String backendLabel() {
        return "GPU合成(" + rendererName + ")";
    }

    /** CPU 侧调用墙钟时间，包含驱动同步等待。 */
    String statsLine() {
        int n = Math.max(1, frames);
        return String.format(java.util.Locale.US,
                "GL 调用墙钟 %s（ms/帧）：上传及转色 %.1f，Surface 等帧 %.1f，亮度采样 %.1f，模糊 %.1f，玻璃 %.1f，覆盖 %.1f，交换 %.1f。系统 GPU 利用率未提供",
                rendererName, upNs / 1e6 / n, surfaceNs / 1e6 / n, lumaNs / 1e6 / n,
                blurNs / 1e6 / n, glassNs / 1e6 / n, overlayNs / 1e6 / n, swapNs / 1e6 / n);
    }

    /** 转码中的实时一行统计 */
    String liveLine() {
        return liveLine;
    }

    // ───────────────────────── EGL ─────────────────────────

    private void initEgl(Surface encoderSurface) {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (dpy == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay 失败");
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw new RuntimeException("eglInitialize 失败");

        int[] cfgAttr = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 0,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] cfg = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfg, 0, 1, n, 0) || n[0] == 0) {
            throw new RuntimeException("没有支持 RECORDABLE 的 EGL config");
        }
        int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
        surf = EGL14.eglCreateWindowSurface(dpy, cfg[0], encoderSurface, new int[]{EGL14.EGL_NONE}, 0);
        if (surf == null || surf == EGL14.EGL_NO_SURFACE) throw new RuntimeException("eglCreateWindowSurface 失败");
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new RuntimeException("eglMakeCurrent 失败");
    }

    // ───────────────────────── 初始化 ─────────────────────────

    private static String readRaw(Context ctx, int id) throws Exception {
        InputStream in = ctx.getResources().openRawResource(id);
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line).append('\n');
        r.close();
        return sb.toString();
    }

    private int compile(int type, String src) {
        int sh = GLES20.glCreateShader(type);
        GLES20.glShaderSource(sh, src);
        GLES20.glCompileShader(sh);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(sh);
            GLES20.glDeleteShader(sh);
            throw new RuntimeException("shader 编译失败：" + log);
        }
        return sh;
    }

    private int link(int vs, int fs) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (ok[0] == 0) throw new RuntimeException("program link 失败：" + GLES20.glGetProgramInfoLog(p));
        return p;
    }

    private void buildGlassProgram(String vert, String frag) {
        glassVert = compile(GLES20.GL_VERTEX_SHADER, vert);
        glassFrag = compile(GLES20.GL_FRAGMENT_SHADER, frag);
        glassProgram = link(glassVert, glassFrag);
        glassVert = glassFrag = 0;
        aPos = GLES20.glGetAttribLocation(glassProgram, "a_pos");
        uGlassMatrix = GLES20.glGetUniformLocation(glassProgram, "u_texMatrix");
        uPhoto = GLES20.glGetUniformLocation(glassProgram, "u_photo");
        uBlur = GLES20.glGetUniformLocation(glassProgram, "u_blur");
        uBlur2 = GLES20.glGetUniformLocation(glassProgram, "u_blur2");
        uRes = GLES20.glGetUniformLocation(glassProgram, "u_res");
        uPanel = GLES20.glGetUniformLocation(glassProgram, "u_panel");
        uCrop = GLES20.glGetUniformLocation(glassProgram, "u_crop");
        uRadius = GLES20.glGetUniformLocation(glassProgram, "u_radius");
        uDepth = GLES20.glGetUniformLocation(glassProgram, "u_depth");
        uThickness = GLES20.glGetUniformLocation(glassProgram, "u_thickness");
        uIor = GLES20.glGetUniformLocation(glassProgram, "u_ior");
        uRough = GLES20.glGetUniformLocation(glassProgram, "u_rough");
        uRefl = GLES20.glGetUniformLocation(glassProgram, "u_refl");
        uTrans = GLES20.glGetUniformLocation(glassProgram, "u_trans");
        uDisp = GLES20.glGetUniformLocation(glassProgram, "u_disp");
        uWarp = GLES20.glGetUniformLocation(glassProgram, "u_warp");
        uEdge = GLES20.glGetUniformLocation(glassProgram, "u_edge");
        uSegments = GLES20.glGetUniformLocation(glassProgram, "u_segments");
        uTint = GLES20.glGetUniformLocation(glassProgram, "u_tint");
        uTintOn = GLES20.glGetUniformLocation(glassProgram, "u_tintOn");
        uScale = GLES20.glGetUniformLocation(glassProgram, "u_scale");
        uShadow = GLES20.glGetUniformLocation(glassProgram, "u_shadow");
        uWhite = GLES20.glGetUniformLocation(glassProgram, "u_white");
        uOpaque = GLES20.glGetUniformLocation(glassProgram, "u_opaque");
        uGloss = GLES20.glGetUniformLocation(glassProgram, "u_gloss");
    }

    private void buildAuxPrograms() {
        int v1 = compile(GLES20.GL_VERTEX_SHADER, VERT);
        int f1 = compile(GLES20.GL_FRAGMENT_SHADER, direct ? OES_FRAG : COPY_FRAG);
        copyProgram = link(v1, f1);
        aCopyPos = GLES20.glGetAttribLocation(copyProgram, "a_pos");
        uCopyMatrix = GLES20.glGetUniformLocation(copyProgram, "u_texMatrix");
        uCopyTex = GLES20.glGetUniformLocation(copyProgram, "u_tex");

        int v2 = compile(GLES20.GL_VERTEX_SHADER, VERT);
        int f2 = compile(GLES20.GL_FRAGMENT_SHADER, OVERLAY_FRAG);
        overlayProgram = link(v2, f2);
        aOverlayPos = GLES20.glGetAttribLocation(overlayProgram, "a_pos");
        uOverlayTex = GLES20.glGetUniformLocation(overlayProgram, "u_tex");

        float[] q = {-1, -1, 1, -1, -1, 1, -1, 1, 1, -1, 1, 1};
        quad = ByteBuffer.allocateDirect(q.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(q).position(0);
        int[] b = new int[1];
        GLES20.glGenBuffers(1, b, 0);
        quadBuf = b[0];
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, q.length * 4, quad, GLES20.GL_STATIC_DRAW);

        int[] f = new int[2];
        GLES20.glGenFramebuffers(2, f, 0);
        fbo1 = f[0];
        fbo2 = f[1];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    private void buildSurfacePrograms() {
        int v4 = compile(GLES20.GL_VERTEX_SHADER, VERT);
        String header = direct
                ? "#extension GL_OES_EGL_image_external : require\nprecision highp float;\nuniform samplerExternalOES u_tex;\n"
                : "precision highp float;\nuniform sampler2D u_tex;\n";
        int f4 = compile(GLES20.GL_FRAGMENT_SHADER, header + LUMA_FRAG);
        lumaProgram = link(v4, f4);
        aLumaPos = GLES20.glGetAttribLocation(lumaProgram, "a_pos");
        uLumaTex = GLES20.glGetUniformLocation(lumaProgram, "u_tex");
        uLumaPanel = GLES20.glGetUniformLocation(lumaProgram, "u_panel");
        uLumaRes = GLES20.glGetUniformLocation(lumaProgram, "u_res");
        uLumaMatrix = GLES20.glGetUniformLocation(lumaProgram, "u_texMatrix");

        int[] t = new int[2];
        GLES20.glGenTextures(2, t, 0);
        oesTexture = t[0];
        lumaTexture = t[1];
        bindLinear(lumaTexture);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 8, 4, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        int[] f = new int[1];
        GLES20.glGenFramebuffers(1, f, 0);
        lumaFbo = f[0];
        if (!direct) return;
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    void preparePlanes(Context context, YuvConverter color, int rotation) throws Exception {
        buildSurfacePrograms();
        planeProgram = link(compile(GLES20.GL_VERTEX_SHADER, VERT),
                compile(GLES20.GL_FRAGMENT_SHADER, readRaw(context, R.raw.video_yuv)));
        GLES20.glUseProgram(planeProgram);
        planePos = GLES20.glGetAttribLocation(planeProgram, "a_pos");
        planeRows = GLES20.glGetUniformLocation(planeProgram, "u_rows");
        planeSteps = GLES20.glGetUniformLocation(planeProgram, "u_steps");
        planeRegion = GLES20.glGetUniformLocation(planeProgram, "u_region");
        planeRotation = GLES20.glGetUniformLocation(planeProgram, "u_rotation");
        android.opengl.Matrix.setRotateM(rotationMatrix, 0, -rotation, 0f, 0f, 1f);
        GLES20.glUniformMatrix4fv(planeRotation, 1, false, rotationMatrix, 0);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(planeProgram, "u_output"), outW, outH);
        GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(planeProgram, "u_coeff"),
                1, false, color.sdrMatrix(), 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(planeProgram, "u_black"), color.sdrOffset());
        GLES20.glGenTextures(3, planes, 0);
        String[] names = {"u_y", "u_u", "u_v"};
        for (int i = 0; i < 3; i++) {
            GLES20.glUniform1i(GLES20.glGetUniformLocation(planeProgram, names[i]), i);
            bindLinear(planes[i]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPhoto);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, outW, outH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        int[] f = new int[1];
        GLES20.glGenFramebuffers(1, f, 0);
        planeFbo = f[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, planeFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, texPhoto, 0);
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("GPU YUV framebuffer unavailable");
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    void uploadPlanes(Image image) {
        long start = System.nanoTime();
        if (image == null || image.getFormat() != android.graphics.ImageFormat.YUV_420_888)
            throw new IllegalArgumentException("Expected 8-bit YUV420");
        Rect crop = image.getCropRect();
        Image.Plane[] data = image.getPlanes();
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        for (int i = 0; i < 3; i++) {
            ByteBuffer bytes = data[i].getBuffer().duplicate();
            int stride = data[i].getRowStride();
            steps[i] = data[i].getPixelStride();
            int h = i == 0 ? crop.bottom : (crop.bottom + 1) / 2;
            int width = i == 0 ? crop.right : (crop.right + 1) / 2;
            int tail = (width - 1) * steps[i] + 1;
            if (!bytes.isDirect() || tail > stride || (long)(h - 1) * stride + tail > bytes.remaining())
                throw new IllegalArgumentException("Unsupported YUV plane layout");
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, planes[i]);
            if (strides[i] != stride || heights[i] != h) {
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, stride, h, 0,
                        GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null);
                strides[i] = stride;
                heights[i] = h;
            }
            // Android only guarantees bytes through the last pixel, not final row padding.
            int rows = bytes.remaining() >= (long)stride * h ? h : h - 1;
            if (rows > 0) GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, stride, rows,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bytes);
            if (rows < h) {
                bytes.position(bytes.position() + rows * stride);
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, rows, tail, 1,
                        GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bytes);
            }
        }
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, planeFbo);
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glUseProgram(planeProgram);
        GLES20.glUniform3f(planeRows, strides[0], strides[1], strides[2]);
        GLES20.glUniform3f(planeSteps, steps[0], steps[1], steps[2]);
        GLES20.glUniform4f(planeRegion, crop.left, crop.top, crop.width(), crop.height());
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glEnableVertexAttribArray(planePos);
        GLES20.glVertexAttribPointer(planePos, 2, GLES20.GL_FLOAT, false, 0, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (GLES20.glGetError() != GLES20.GL_NO_ERROR) throw new RuntimeException("GPU YUV conversion failed");
        upNs += System.nanoTime() - start;
    }

    private void createTextures() {
        int[] t = new int[4];
        GLES20.glGenTextures(4, t, 0);
        texPhoto = t[0];
        texBlur1 = t[1];
        texBlur2 = t[2];
        texOverlay = t[3];
        bindLinear(texPhoto);
        bindLinear(texBlur1);
        bindLinear(texBlur2);
        bindLinear(texOverlay);
    }

    private static void bindLinear(int tex) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    // ───────────────────────── 每帧 ─────────────────────────

    /** Create the decoder input Surface; call before configuring and starting the decoder. */
    synchronized Surface createDecoderSurface(int width, int height) {
        if (decoderSurface != null) throw new IllegalStateException("decoder surface already created");
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("invalid decoder size");
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new RuntimeException("eglMakeCurrent 失败");
        buildSurfacePrograms();
        decoderTexture = new SurfaceTexture(oesTexture);
        decoderTexture.setDefaultBufferSize(width, height);
        frameThread = new HandlerThread("vl-surface-frame");
        frameThread.start();
        frameHandler = new Handler(frameThread.getLooper());
        decoderTexture.setOnFrameAvailableListener(st -> {
            synchronized (frameLock) {
                framePending = true;
                frameLock.notifyAll();
            }
        }, frameHandler);
        decoderSurface = new Surface(decoderTexture);
        return decoderSurface;
    }

    /** Wait for one decoder output, then latch it on the EGL/GL owner thread. */
    synchronized void awaitSurfaceFrame(int rotation) throws InterruptedException {
        if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270)
            throw new IllegalArgumentException("rotation must be 0/90/180/270");
        SurfaceTexture st = decoderTexture;
        if (st == null) throw new IllegalStateException("decoder surface not created");
        long startNs = System.nanoTime();
        long deadline = android.os.SystemClock.elapsedRealtime() + 5000;
        synchronized (frameLock) {
            while (!framePending && !frameClosed) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0) throw new RuntimeException("decoder SurfaceTexture frame timeout");
                frameLock.wait(remaining);
            }
            if (frameClosed) throw new IllegalStateException("decoder surface is closed");
            framePending = false;
        }
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new RuntimeException("eglMakeCurrent 失败");
        st.updateTexImage();
        st.getTransformMatrix(oesMatrix);
        // Top-left image coordinates → rotated decoder UV → SurfaceTexture crop.
        // Share this transform across the glass, blur and luma draws.
        android.opengl.Matrix.translateM(oesMatrix, 0, 0.5f, 0.5f, 0f);
        if (rotation != 0) android.opengl.Matrix.rotateM(oesMatrix, 0, rotation, 0f, 0f, 1f);
        android.opengl.Matrix.scaleM(oesMatrix, 0, 1f, -1f, 1f);
        android.opengl.Matrix.translateM(oesMatrix, 0, -0.5f, -0.5f, 0f);
        surfaceNs += System.nanoTime() - startNs;
    }

    private void bindSource(int sampler, int transform) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        if (direct) {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
            GLES20.glUniformMatrix4fv(transform, 1, false, oesMatrix, 0);
        } else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPhoto);
        }
        GLES20.glUniform1i(sampler, 0);
    }

    /** Match WatermarkPainter.measureLum with only a 4x8 RGBA readback. */
    float measureSurfaceLum(WatermarkPainter.Layout layout) {
        if (layout == null) return 0f;
        long startNs = System.nanoTime();
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new RuntimeException("eglMakeCurrent 失败");
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, lumaFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, lumaTexture, 0);
        GLES20.glViewport(0, 0, 8, 4);
        GLES20.glUseProgram(lumaProgram);
        bindSource(uLumaTex, uLumaMatrix);
        if (!direct) {
            android.opengl.Matrix.setIdentityM(oesMatrix, 0);
            GLES20.glUniformMatrix4fv(uLumaMatrix, 1, false, oesMatrix, 0);
        }
        GLES20.glUniform4f(uLumaPanel, layout.panel.x, layout.panel.y, layout.panel.w, layout.panel.h);
        GLES20.glUniform2f(uLumaRes, outW, outH);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glEnableVertexAttribArray(aLumaPos);
        GLES20.glVertexAttribPointer(aLumaPos, 2, GLES20.GL_FLOAT, false, 0, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
        lumaReadback.clear();
        GLES20.glReadPixels(0, 0, 8, 4, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lumaReadback);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        long sum = 0;
        for (int i = 0; i < 32; i++) {
            int r = lumaReadback.get(i * 4) & 0xff;
            int g = lumaReadback.get(i * 4 + 1) & 0xff;
            int b = lumaReadback.get(i * 4 + 2) & 0xff;
            sum += (long) (0.2126 * r + 0.7152 * g + 0.0722 * b);
        }
        lumaNs += System.nanoTime() - startNs;
        return sum / (32f * 255f);
    }

    /** Render a latched surface frame through the existing blur/glass/overlay stages. */
    void drawSurfaceFrame(WatermarkPainter.Panel panel, WatermarkPainter.Style style,
                          Bitmap overlay, int overlayX, int overlayY, long ptsUs) {
        drawPhotoTexture(panel, style, overlay, overlayX, overlayY, ptsUs);
    }

    private void drawPhotoTexture(WatermarkPainter.Panel panel, WatermarkPainter.Style style,
                                  Bitmap overlay, int overlayX, int overlayY, long ptsUs) {
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new RuntimeException("eglMakeCurrent 失败");
        long t0 = System.nanoTime();
        int levels = Blur.levels(style.roughPct, style.ior);
        if (levels >= 1) renderBlur(fbo1, texBlur1, Math.max(8, outW / 22), Math.max(8, outH / 22), 1);
        if (levels == 2) renderBlur(fbo2, texBlur2, Math.max(6, outW / 72), Math.max(6, outH / 72), 2);
        long t1 = System.nanoTime();

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glUseProgram(glassProgram);
        bindSource(uPhoto, uGlassMatrix);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        // External and 2D samplers cannot alias unit 0, even for an inactive blur level.
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, direct && levels < 1 ? lumaTexture : texBlur1);
        GLES20.glUniform1i(uBlur, direct || levels >= 1 ? 1 : 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, direct && levels < 2 ? lumaTexture : texBlur2);
        GLES20.glUniform1i(uBlur2, direct || levels == 2 ? 2 : 0);
        bindQuadAndSetupCommon(panel, style);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
        long t2 = System.nanoTime();

        if (overlay != null && overlay.getWidth() > 0 && overlay.getHeight() > 0) {
            if (!overlaySet || overlay != overlayRef
                    || overlayW != overlay.getWidth() || overlayH != overlay.getHeight()) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texOverlay);
                android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlay, 0);
                overlayW = overlay.getWidth();
                overlayH = overlay.getHeight();
                overlayRef = overlay;
                overlaySet = true;
            }
            drawOverlayQuad(overlayX, overlayY, overlayW, overlayH);
        }
        if ((direct || planeProgram != 0) && GLES20.glGetError() != GLES20.GL_NO_ERROR)
            throw new RuntimeException("OES frame rendering failed");
        long t3 = System.nanoTime();
        EGLExt.eglPresentationTimeANDROID(dpy, surf, ptsUs * 1000L);
        if (!EGL14.eglSwapBuffers(dpy, surf)) throw new RuntimeException("eglSwapBuffers 失败");
        long t4 = System.nanoTime();
        blurNs += t1 - t0;
        glassNs += t2 - t1;
        overlayNs += t3 - t2;
        swapNs += t4 - t3;
        frames++;
        if ((frames & 7) == 0) {
            liveLine = String.format(java.util.Locale.US,
                    "GL 调用墙钟 %.1fms/帧（交换 %.1fms）· 第 %d 帧",
                    (upNs + surfaceNs + lumaNs + blurNs + glassNs + overlayNs) / 1e6 / frames,
                    swapNs / 1e6 / frames, frames);
        }
    }

    /**
     * 画一帧：上传照片纹理 → 两趟降采样出模糊层 → 玻璃整帧渲染 → 文字覆盖 → 送编码器。
     *
     * @param frame     已经由 CPU 合成好「照片（含旋转/降尺度）」的位图，尺寸必须是 outW×outH
     * @param overlay   文字/Logo 覆盖层（透明底，预乘 alpha）；null 表示没有
     * @param overlayX  覆盖层左上角在输出坐标里的 x
     * @param overlayY  覆盖层左上角在输出坐标里的 y
     */
    void drawFrame(Bitmap frame,
                   WatermarkPainter.Panel panel,
                   WatermarkPainter.Style st,
                   Bitmap overlay, int overlayX, int overlayY,
                   long ptsUs) {
        if (frame == null) throw new RuntimeException("GPU 合成收到空帧");
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new RuntimeException("eglMakeCurrent 失败");
        if (frame.getWidth() != outW || frame.getHeight() != outH) {
            throw new RuntimeException("GPU 合成帧尺寸不符：" + frame.getWidth() + "x" + frame.getHeight()
                    + " != " + outW + "x" + outH);
        }

        // 1) 上传原图（尺寸固定，用 texSubImage2D 原地更新）
        long t0 = System.nanoTime();
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPhoto);
        if (photoW != outW || photoH != outH) {
            android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, frame, 0);
            photoW = outW;
            photoH = outH;
        } else {
            android.opengl.GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, frame);
        }
        long t1 = System.nanoTime();
        upNs += t1 - t0;

        drawPhotoTexture(panel, st, overlay, overlayX, overlayY, ptsUs);
    }

    private void bindQuadAndSetupCommon(WatermarkPainter.Panel p, WatermarkPainter.Style st) {
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, 0);

        GLES20.glUniform2f(uRes, outW, outH);
        GLES20.glUniform4f(uPanel, p.x, p.y, p.w, p.h);
        GLES20.glUniform4f(uCrop, 0, 0, 1, 1);
        GLES20.glUniform1f(uRadius, p.r);
        float uu = st.pixelUnits ? 1.0f : outW / 1000f;
        GLES20.glUniform1f(uWhite, st.whitePct / 100f);
        boolean darkTone = st.frostTone == 1 || (st.frostTone == 0 && st.themeDark);
        if (darkTone) GLES20.glUniform3f(uOpaque, 0.07f, 0.07f, 0.08f);
        else GLES20.glUniform3f(uOpaque, 0.97f, 0.97f, 0.98f);
        GLES20.glUniform1f(uIor, st.ior);
        float depthPx = st.pixelUnits
                ? Math.max(2f, st.depthPct)
                : Math.max(2f, p.h * 0.5f * (st.depthPct / 100f));
        GLES20.glUniform1f(uDepth, depthPx);
        GLES20.glUniform1f(uEdge, st.pixelUnits
                ? Math.max(0f, st.edgePct)
                : Math.min(Math.max(0f, st.edgePct / 100f) * depthPx * 2.0f, p.h * 0.45f));
        GLES20.glUniform1f(uThickness, st.pixelUnits
                ? Math.max(1f, st.thicknessPct)
                : Math.max(1f, st.thicknessPct / 100f * p.h * 1.1f));
        GLES20.glUniform1f(uRough, st.roughPct / 100f);
        GLES20.glUniform1f(uDisp, st.dispPct / 100f);
        GLES20.glUniform1f(uWarp, st.warpPct / 100f);
        GLES20.glUniform1f(uRefl, st.reflPct / 100f);
        GLES20.glUniform1f(uTrans, st.transPct / 100f);
        GLES20.glUniform1f(uSegments, Math.max(4, st.segments));
        GLES20.glUniform3f(uTint, 0.99f, 0.99f, 1.0f);
        GLES20.glUniform1f(uTintOn, st.tintOn ? 1f : 0f);
        GLES20.glUniform1f(uGloss, st.glossPct / 100f);
        GLES20.glUniform1f(uShadow, st.shadowPct / 100f);
        GLES20.glUniform1f(uScale, uu);
    }

    /** 每帧把最新原图缩进模糊层；只有尺寸变化时才重新分配纹理/FBO。 */
    private void renderBlur(int fbo, int tex, int w, int h, int which) {
        boolean sizeChanged = which == 1 ? (blur1W != w || blur1H != h) : (blur2W != w || blur2H != h);
        if (sizeChanged) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, tex, 0);
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                    != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                throw new RuntimeException("模糊 FBO 不完整");
            }
            if (which == 1) {
                blur1W = w;
                blur1H = h;
            } else {
                blur2W = w;
                blur2H = h;
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glViewport(0, 0, w, h);
        GLES20.glUseProgram(copyProgram);
        bindSource(uCopyTex, uCopyMatrix);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glEnableVertexAttribArray(aCopyPos);
        GLES20.glVertexAttribPointer(aCopyPos, 2, GLES20.GL_FLOAT, false, 0, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    private void drawOverlayQuad(int x, int y, int w, int h) {
        // 视图矩形换算到窗口坐标（GL 原点在左下，图像 y 轴朝下）
        int vx = Math.max(0, Math.min(outW - 1, x));
        int vy = Math.max(0, Math.min(outH - 1, outH - (y + h)));
        int vw = Math.max(1, Math.min(outW - vx, w));
        int vh = Math.max(1, Math.min(outH - vy, h));
        GLES20.glViewport(vx, vy, vw, vh);
        GLES20.glUseProgram(overlayProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texOverlay);
        GLES20.glUniform1i(uOverlayTex, 0);
        GLES20.glEnable(GLES20.GL_BLEND);
        // Canvas 生成的位图是预乘 alpha
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glEnableVertexAttribArray(aOverlayPos);
        GLES20.glVertexAttribPointer(aOverlayPos, 2, GLES20.GL_FLOAT, false, 0, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    // ───────────────────────── 释放 ─────────────────────────

    synchronized void release() {
        if (dpy == EGL14.EGL_NO_DISPLAY) return;
        synchronized (frameLock) {
            frameClosed = true;
            framePending = false;
            frameLock.notifyAll();
        }
        if (frameThread != null) {
            frameThread.quitSafely();
            try { frameThread.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            frameThread = null;
            frameHandler = null;
        }
        if (decoderTexture != null) {
            try { decoderTexture.setOnFrameAvailableListener(null); } catch (Throwable ignored) { }
            try { decoderTexture.release(); } catch (Throwable ignored) { }
            decoderTexture = null;
        }
        if (decoderSurface != null) {
            try { decoderSurface.release(); } catch (Throwable ignored) { }
            decoderSurface = null;
        }
        if (TIMING && frames > 0) {
            Log.i(TAG, String.format(java.util.Locale.US,
                    "GPU合成均耗时：帧=%d 上传=%.2fms 模糊=%.2fms 玻璃=%.2fms 覆盖=%.2fms 交换=%.2fms",
                    frames, upNs / 1e6 / frames, blurNs / 1e6 / frames,
                    glassNs / 1e6 / frames, overlayNs / 1e6 / frames, swapNs / 1e6 / frames));
        }
        try {
            EGL14.eglMakeCurrent(dpy, surf, surf, ctx);
            int[] t = {texPhoto, texBlur1, texBlur2, texOverlay, oesTexture, lumaTexture};
            GLES20.glDeleteTextures(6, t, 0);
            int[] f = {fbo1, fbo2, lumaFbo};
            GLES20.glDeleteFramebuffers(3, f, 0);
            if (planeProgram != 0) GLES20.glDeleteProgram(planeProgram);
            if (planeFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{planeFbo}, 0);
            GLES20.glDeleteTextures(3, planes, 0);
            if (glassProgram != 0) GLES20.glDeleteProgram(glassProgram);
            if (copyProgram != 0) GLES20.glDeleteProgram(copyProgram);
            if (overlayProgram != 0) GLES20.glDeleteProgram(overlayProgram);
            if (lumaProgram != 0) GLES20.glDeleteProgram(lumaProgram);
            if (quadBuf != 0) {
                int[] b = {quadBuf};
                GLES20.glDeleteBuffers(1, b, 0);
            }
        } catch (Throwable t) {
            Log.w(TAG, "GPU 合成器清理 GL 资源失败", t);
        }
        try {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
            EGL14.eglTerminate(dpy);
        } catch (Throwable ignored) {
        }
        dpy = EGL14.EGL_NO_DISPLAY;
        surf = EGL14.EGL_NO_SURFACE;
        ctx = EGL14.EGL_NO_CONTEXT;
        photoW = photoH = -1;
        blur1W = blur1H = blur2W = blur2H = -1;
        overlaySet = false;
        overlayW = overlayH = -1;
    }
}
