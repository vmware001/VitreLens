package com.vitrelens.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.media.MediaPlayer;
import android.view.Surface;
import android.view.TextureView;
import android.widget.ImageView;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements SeekBar.OnSeekBarChangeListener {

    private static final int REQ_PICK = 1001;
    private static final int REQ_LOGO = 1002;
    private static final int REQ_VIDEO = 1003;
    // 预览上限不再写死 2000：按预览 View 的实际像素取 1.25×，夹在 1200~2000。
    // 2000 在 1080p 手机上相当于 2× 过采样，逐帧合成/拖动要白付一倍以上像素。
    private static final int PREVIEW_MIN = 1200;
    private static final int PREVIEW_CAP = 2000;
    private GlassCardDrawable[] panels;
    private GlassPill.Group buttons;
    private int[] backdropPx;
    private final Blur.Backdrop backdropBlur = new Blur.Backdrop();
    private final Paint backdropPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final ExecutorService thumbnails = Executors.newFixedThreadPool(2);
    private volatile int albumId, loadId;
    private int selectedThumb = -1;

    private ImageView preview, backdrop;
    /** 选中的照片列表（支持多选）；只有一个时缩略图条隐藏 */
    private final java.util.List<Uri> photoUris = new java.util.ArrayList<>();
    private int photoIndex = 0;
    /** 多选时按 URI 保存每张照片的 Logo；首次普通切换先作为全局基准。 */
    private final java.util.Map<String, LogoChoice> logoChoices = new java.util.HashMap<>();
    private boolean logoBatchGlobalApplied;
    private HorizontalScrollView filmRow;
    private LinearLayout filmstrip;
    private boolean batching;
    private GlassLens.Scene scene;
    private View hint;
    private TextView status, sizeInfo, btnPick, btnExport, btnDetail;
    private boolean detailMode;
    private float closeUpPan = 0.5f;
    private String versionName = "1.0";
    private boolean checkingUpdate;
    // 拖动液态玻璃的形变（-1~1），由阻尼弹簧弹回 0；导出永远用 0
    private float jellyX, jellyY, jellyVX, jellyVY, jellyTX, jellyTY;
    /** 长按程度 0~1：手指压下去，玻璃整块鼓起 */
    private float jellyP, jellyPV, jellyPT;
    private float jellyDownX, jellyDownY;
    private boolean jellyActive, jellyRunning;
    private long jellyLast;
    private volatile boolean previewBusy;
    private Bitmap lastComposed;
    private TextureView videoView;
    private VideoMarkView videoMark;
    private MediaPlayer player;
    private boolean videoPlaying;
    private TextView btnPlay;
    private Bitmap cropBuf;          // 特写裁剪的复用缓冲，拖动时不重新分配
    private Canvas cropCanvas;
    private float lastTouchX;
    private LinearLayout controls;

    private Uri srcUri;
    private Meta meta;
    private int photoW, photoH;
    private int srcW, srcH;
    private Bitmap previewBase;

    /* 普通视频模式：帧滑块只解码当前帧，导出时才处理整段视频 */
    private VideoClip videoClip;
    private Bitmap videoRawFrame;
    private int videoRawIndex = -1;
    private int videoFrameIndex;
    private volatile int videoPreviewSeq;
    private int backdropIndex = -1;
    private final Runnable videoFrameTask = this::renderVideoPreview;
    private LinearLayout videoFrameBar;
    private SeekBar videoFrameSeek;
    private TextView videoFrameLabel;

    private GlassRenderer glass;
    private Composer composer;
    private String glError;

    private final WatermarkPainter.Style style = new WatermarkPainter.Style();
    private ControlPanel panel;
    private List<Runnable> refreshers;

    private final ExecutorService glQueue = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile int previewSeq = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        preview = findViewById(R.id.preview);
        backdrop = findViewById(R.id.backdrop);
        // 上次运行留下的高质量预览直接删掉，避免占缓存
        clearHqPreview();
        filmRow = findViewById(R.id.filmRow);
        filmstrip = findViewById(R.id.filmstrip);
        videoFrameBar = findViewById(R.id.videoFrameBar);
        videoFrameSeek = findViewById(R.id.videoFrameSeek);
        videoFrameLabel = findViewById(R.id.videoFrameLabel);
        videoFrameSeek.setOnSeekBarChangeListener(this);
        hint = findViewById(R.id.hint);
        status = findViewById(R.id.status);
        sizeInfo = findViewById(R.id.sizeInfo);
        btnPick = findViewById(R.id.btnPick);
        btnExport = findViewById(R.id.btnExport);
        videoView = findViewById(R.id.videoView);
        videoMark = findViewById(R.id.videoMark);
        btnPlay = findViewById(R.id.btnPlay);
        btnPlay.setOnClickListener(v -> toggleVideo());

        btnDetail = findViewById(R.id.btnDetail);
        btnDetail.setOnClickListener(v -> {
            detailMode = !detailMode;
            btnDetail.setSelected(detailMode);
            btnDetail.setText(detailMode ? "全图" : "特写");
            if (videoPlaying) {
                videoMark.setCloseUp(detailMode, closeUpPan);
                syncVideoTransform();
            }
            if (detailMode && lastComposed != null) {
                updateCloseUp();
            } else if (lastComposed != null) {
                preview.setImageBitmap(lastComposed);
            } else {
                schedulePreview();
            }
        });

        // 特写模式下左右拖动可以平移到水印的任意位置
        preview.setOnTouchListener((v, e) -> {
            if (!detailMode) return false;
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    lastTouchX = e.getX();
                    return true;
                case android.view.MotionEvent.ACTION_MOVE: {
                    float dx = e.getX() - lastTouchX;
                    lastTouchX = e.getX();
                    float span = Math.max(1f, v.getWidth() * 0.7f);
                    closeUpPan = Math.max(0f, Math.min(1f, closeUpPan - dx / span));
                    if (videoPlaying) {
                        videoMark.setCloseUp(detailMode, closeUpPan);
                        syncVideoTransform();
                    }
                    updateCloseUp();
                    return true;
                }
                default:
                    return true;
            }
        });
        controls = findViewById(R.id.controls);

        panels = new GlassCardDrawable[]{
                new GlassCardDrawable(findViewById(R.id.stage), backdrop, 26, true),
                new GlassCardDrawable(findViewById(R.id.rail), backdrop, 30, false),
                new GlassCardDrawable(findViewById(R.id.scroll), backdrop, 24, false),
                new GlassCardDrawable(videoFrameBar, backdrop, 18, false)
        };
        buttons = new GlassPill.Group(backdrop, findViewById(R.id.scroll));
        buttons.attach(btnPick, GlassPill.Kind.CLEAR);
        buttons.attach(btnExport, GlassPill.Kind.PRIMARY);
        buttons.attach(findViewById(R.id.pickPhotos), GlassPill.Kind.CLEAR);
        buttons.attach(findViewById(R.id.pickClip), GlassPill.Kind.CLEAR);
        buttons.attach(btnPlay, GlassPill.Kind.FLOATING);
        buttons.attach(btnDetail, GlassPill.Kind.FLOATING);
        findViewById(R.id.pickPhotos).setOnClickListener(v -> pickImage());
        findViewById(R.id.pickClip).setOnClickListener(v -> pickVideo());
        arrangeWorkspace();
        Bitmap aurora = GlassCardDrawable.aurora();
        setBackdrop(new GlassLens.Scene(aurora, aurora));
        btnExport.setAlpha(.48f);
        btnExport.setOnClickListener(v -> export());
        btnExport.setEnabled(false);
        View stage = findViewById(R.id.stage);
        View emblem = findViewById(R.id.emblem);
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                emblem.setVisibility(b - t >= dp(204) ? View.VISIBLE : View.GONE));

        // 在预览上拖动：玻璃被「拉」出形变，松手弹回 —— 水印本身不会真的移动
        findViewById(R.id.stage).setOnTouchListener((v, e) -> {
            if (previewBase == null || videoClip != null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    jellyDownX = e.getX();
                    jellyDownY = e.getY();
                    jellyActive = true;
                    // 按住不动 380ms 视为长按：玻璃被「按」得鼓起
                    ui.removeCallbacks(jellyLongPress);
                    ui.postDelayed(jellyLongPress, 380);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (!jellyActive) return false;
                    float scale = viewToImageScale();
                    if (scale <= 0f) return false;
                    float dx = (e.getX() - jellyDownX) / scale;
                    float dy = (e.getY() - jellyDownY) / scale;
                    // 归一化到「0.6 个水印宽度」：拖到这个距离就是满形变
                    float denom = Math.max(1f,
                            previewBase.getWidth() * (style.widthPct / 100f) * 0.6f);
                    // 手指一旦移动就不再算长按
                    if (Math.hypot(dx, dy) > 10f / Math.max(scale, 1e-4)) {
                        ui.removeCallbacks(jellyLongPress);
                        if (jellyPT > 0f) {
                            jellyPT = 0f;
                        }
                    }
                    jellyTX = Math.max(-1f, Math.min(1f, dx / denom));
                    jellyTY = Math.max(-1f, Math.min(1f, dy / denom));
                    startJelly();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!jellyActive) return false;
                    jellyActive = false;
                    ui.removeCallbacks(jellyLongPress);
                    jellyTX = 0f;
                    jellyTY = 0f;
                    jellyPT = 0f;
                    startJelly();
                    return true;
                default:
                    return false;
            }
        });
        try {
            versionName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
            versionName = "1.0";
        }
        TextView ver = findViewById(R.id.tvVer);
        ver.setText("v" + versionName);
        // 点版本号手动检查更新（不额外占界面）；长按看最近一次导出的诊断数据
        ver.setOnClickListener(v -> checkUpdate(false));
        ver.setOnLongClickListener(v -> {
            showDiagDialog("诊断信息 · v" + versionName);
            return true;
        });

        btnPick.setOnClickListener(v -> pickSource());

        try {
            glass = new GlassRenderer(this);
        } catch (Throwable t) {
            glError = String.valueOf(t.getMessage());
            glass = null;
        }
        composer = new Composer(glass);

        try {
            WatermarkPainter.initFonts(
                    getResources().getFont(R.font.inter),
                    getResources().getFont(R.font.oswald),
                    getResources().getFont(R.font.playfair),
                    getResources().getFont(R.font.jetbrainsmono));
        } catch (Throwable ignored) {
        }

        try {
            int[] ids = {R.drawable.logo_leica, R.drawable.logo_hasselblad,
                    R.drawable.logo_hasselblad_h, R.drawable.logo_zeiss,
                    R.drawable.logo_ricoh, R.drawable.logo_apple};
            Bitmap[] bmps = new Bitmap[ids.length];
            for (int i = 0; i < ids.length; i++) {
                bmps[i] = android.graphics.BitmapFactory.decodeResource(getResources(), ids[i]);
            }
            WatermarkPainter.initLogos(bmps);
        } catch (Throwable ignored) {
        }

        loadCustomLogo();
        panel = new ControlPanel(this, style, this::schedulePreview, buttons);
        refreshers = panel.build(findViewById(R.id.rail), controls, findViewById(R.id.scroll));

        status.setText(glass == null
                ? "液态玻璃初始化失败（" + glError + "），导出将只含水印文字"
                : "支持 JPG、PNG、HEIC、实况照片和 MP4 视频");

        handleIncoming(getIntent());

        // 启动 3 秒后静默查一次；拿不到网络就直接放弃，不弹任何东西
        if (Updater.shouldAutoCheck(this)) {
            ui.postDelayed(() -> checkUpdate(true), 3000);
        }
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        arrangeWorkspace();
    }

    private void arrangeWorkspace() {
        android.content.res.Configuration config = getResources().getConfiguration();
        boolean wide = config.screenWidthDp >= 620 && config.screenWidthDp > config.screenHeightDp;
        LinearLayout root = findViewById(R.id.workspace);
        root.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        for (int id : new int[]{R.id.mediaColumn, R.id.editor}) {
            View column = findViewById(id);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) column.getLayoutParams();
            lp.width = wide ? 0 : LinearLayout.LayoutParams.MATCH_PARENT;
            lp.height = wide ? LinearLayout.LayoutParams.MATCH_PARENT : 0;
            lp.topMargin = !wide && id == R.id.editor ? dp(12) : 0;
            lp.setMarginStart(wide && id == R.id.editor ? dp(12) : 0);
            column.setLayoutParams(lp);
        }
        root.post(() -> {
            refreshGlass();
            if (videoPlaying) syncVideoTransform();
            if (detailMode) updateCloseUp();
        });
    }

    private void setBackdrop(GlassLens.Scene bg) {
        scene = bg;
        backdrop.setImageBitmap(bg.frost);
        refreshGlass();
    }

    private void refreshGlass() {
        for (GlassCardDrawable pane : panels) pane.update(scene);
        buttons.update(scene);
    }

    private void setReady(boolean ready) {
        hint.setVisibility(ready ? View.GONE : View.VISIBLE);
        btnDetail.setVisibility(ready ? View.VISIBLE : View.GONE);
        btnExport.setEnabled(ready && !batching);
        btnExport.setAlpha(btnExport.isEnabled() ? 1f : .48f);
    }

    @Override
    protected void onDestroy() {
        loadId++;
        albumId++;
        previewSeq++;
        videoPreviewSeq++;
        ui.removeCallbacksAndMessages(null);
        thumbnails.shutdownNow();
        stopVideo();
        // Release only after any in-flight render. Never block the main thread on a codec.
        glQueue.execute(() -> {
            VideoFrameDecoder.close();
            if (composer != null) composer.release();
            if (glass != null) glass.release();
        });
        glQueue.shutdown();
        super.onDestroy();
    }

    private static void recycleQuietly(Bitmap b) {
        if (b != null && !b.isRecycled()) {
            try {
                b.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    /* ── 实况照片的动态预览 ── */

    /** 高质量预览：缓存文件 + 生成时的样式签名 */
    private File hqFile;
    private String hqSig;

    /** 样式签名：任何一个会影响水印外观或导出质量的参数变了，缓存就作废 */
    private String styleSig() {
        return styleSig(style);
    }

    private String styleSig(WatermarkPainter.Style s) {
        return s.name + "|" + s.subtitle + "|" + s.params + "|" + s.meta + "|" + s.brand
                + "|" + s.showSubtitle + s.showBrand + s.showParams + s.showMeta
                + "|" + s.widthPct + "|" + s.gapPct + "|" + s.glassHeightPct
                + "|" + s.nameSize + "|" + s.metaSize + "|" + s.font + "|" + s.nameMaterial
                + "|" + s.italic + "|" + s.align + "|" + s.posXPct
                + "|" + s.logoPosPct + "|" + s.logoSizePct + "|" + s.logoRight
                + "|" + s.videoGapShift + "|" + s.videoWidthScale
                + "|" + s.roughPct + "|" + s.thicknessPct + "|" + s.depthPct + "|" + s.ior
                + "|" + s.reflPct + "|" + s.transPct + "|" + s.whitePct + "|" + s.dispPct
                + "|" + s.edgePct + "|" + s.segments + "|" + s.textHue + "|" + s.textSat
                + "|" + s.textVal + "|" + s.frostTone + "|" + s.tintOn
                + "|" + (panel != null && panel.keepOriginalVideo)
                + "|" + getSharedPreferences("vl_video", MODE_PRIVATE).getBoolean("gpu_yuv", true)
                + "|" + getSharedPreferences("vl_video", MODE_PRIVATE).getBoolean("surface_decode", true);
    }

    /** 换图 / 退出应用时把缓存删掉 */
    private void clearHqPreview() {
        hqSig = null;
        try {
            File f = new File(getCacheDir(), "vl_hq.mp4");
            if (f.exists() && !f.delete()) {
                Log.w("VitreLens", "高质量预览缓存没删掉：" + f);
            }
        } catch (Throwable ignored) {
        }
    }

    private void toggleVideo() {
        if (videoPlaying) {
            stopVideo();
            return;
        }
        if (meta == null || meta.trailerVideoLength <= 0 || srcUri == null) {
            toast("这张照片没有动态部分");
            return;
        }

        // 高质量预览：走和导出完全相同的 GL 合成（真的玻璃折射），生成一次后缓存，
        // 样式没变就直接播缓存。换图 / 退出应用会删掉。
        final String sig = styleSig();
        hqFile = new File(getCacheDir(), "vl_hq.mp4");
        if (hqFile.exists() && sig.equals(hqSig)) {
            startPlayer(hqFile, true);
            return;
        }
        buildHighQualityPreview(sig);
    }

    /** 用导出那条路生成一份带真玻璃水印的短视频，作为高质量预览 */
    private void buildHighQualityPreview(final String sig) {
        final Uri uri = srcUri;
        final long skip = meta.eoiEnd + meta.trailerLeadLength;
        final long len = meta.trailerVideoLength;
        final ProgressDialog pd = ProgressDialog.show(this, "", "正在生成高质量预览…", true, false);
        // 必须和正式导出共用同一条 GL 队列。普通线程里 eglMakeCurrent 会失败，
        // 之前失败后静默回退 Canvas，导致所谓「高质量预览」其实还是近似水印。
        glQueue.execute(() -> {
            boolean ok = false;
            try {
                File src = new File(getCacheDir(), "vl_preview.mp4");
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new RuntimeException("无法打开源文件");
                try {
                    VideoWatermark.extractRange(in, skip, len, src);
                } finally {
                    in.close();
                }
                transcodeWithPolicy(src, hqFile, style.copy(), pd, true);
                ok = hqFile.exists() && hqFile.length() > 1024;
            } catch (Throwable t) {
                Log.w("VitreLens", "高质量预览生成失败，回退普通预览", t);
            }
            final boolean good = ok;
            runOnUiThread(() -> {
                if (pd != null && pd.isShowing()) pd.dismiss();
                if (good) {
                    hqSig = sig;
                    startPlayer(hqFile, true);
                } else {
                    startPlainPreview(uri, skip, len);
                }
            });
        });
    }

    /** 回退：直接播原视频，水印用 Canvas 近似 */
    private void startPlainPreview(final Uri uri, final long skip, final long len) {
        toast("正在准备动态部分…");
        new Thread(() -> {
            try {
                File tmp = new File(getCacheDir(), "vl_preview.mp4");
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new RuntimeException("无法打开源文件");
                try {
                    VideoWatermark.extractRange(in, skip, len, tmp);
                } finally {
                    in.close();
                }
                runOnUiThread(() -> startPlayer(tmp, false));
            } catch (Throwable t) {
                runOnUiThread(() -> toast("读取动态部分失败：" + t.getMessage()));
            }
        }).start();
    }

    private void startPlayer(File f, boolean baked) {
        try {
            stopVideo();
            videoView.setVisibility(View.VISIBLE);
            // 高质量预览里水印已经烘焙进画面了，不要再叠 Canvas 那层
            videoMark.setVisibility(baked ? View.GONE : View.VISIBLE);
            preview.setVisibility(View.GONE);
            hint.setVisibility(View.GONE);
            videoMark.setStyle(style);
            videoMark.setCloseUp(detailMode, closeUpPan);

            player = new MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.setLooping(true);
            player.setOnPreparedListener(mp -> {
                // SurfaceTexture 要等 View 真正挂上才有，这里再取
                android.graphics.SurfaceTexture st = videoView.getSurfaceTexture();
                if (st == null) {
                    toast("视频预览初始化失败");
                    stopVideo();
                    return;
                }
                mp.setSurface(new Surface(st));
                // getVideoWidth() 返回的是编码尺寸，竖拍视频常带 90° 旋转标记，
                // 直接用会把画面当成横的 → 拉伸成 1:1。这里按旋转后的显示尺寸来。
                int[] disp = videoDisplaySize(f);
                videoMark.setVideoSize(disp != null ? disp[0] : mp.getVideoWidth(),
                        disp != null ? disp[1] : mp.getVideoHeight());
                mp.start();
                videoPlaying = true;
                btnPlay.setText("停止");
                btnPlay.setSelected(true);
                syncVideoTransform();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                toast("播放失败（" + what + "/" + extra + "）");
                stopVideo();
                return true;
            });
            player.prepareAsync();
        } catch (Throwable t) {
            toast("播放失败：" + t.getMessage());
            stopVideo();
        }
    }

    /** 让 TextureView 的画面跟水印层用同一套缩放/平移 */
    private void syncVideoTransform() {
        if (videoView == null || videoMark == null) return;
        android.graphics.Matrix m = new android.graphics.Matrix();
        videoMark.applyTo(m, videoView.getWidth(), videoView.getHeight());
        videoView.setTransform(m);
    }

    /** 视频旋转之后的显示尺寸（竖拍视频的编码尺寸是横的） */
    private int[] videoDisplaySize(java.io.File f) {
        android.media.MediaMetadataRetriever mm = new android.media.MediaMetadataRetriever();
        try {
            mm.setDataSource(f.getAbsolutePath());
            String ws = mm.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hs = mm.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String rs = mm.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (ws == null || hs == null) return null;
            int w = Integer.parseInt(ws), h = Integer.parseInt(hs);
            int rot = rs == null ? 0 : Integer.parseInt(rs);
            if (rot == 90 || rot == 270) {
                int t = w;
                w = h;
                h = t;
            }
            return new int[]{w, h};
        } catch (Throwable t) {
            return null;
        } finally {
            try { mm.release(); } catch (Throwable ignored) { }
        }
    }

    private void stopVideo() {
        videoPlaying = false;
        if (player != null) {
            try { player.stop(); } catch (Throwable ignored) { }
            try { player.release(); } catch (Throwable ignored) { }
            player = null;
        }
        videoView.setVisibility(View.GONE);
        videoMark.setVisibility(View.GONE);
        preview.setVisibility(View.VISIBLE);
        // 已经加载过照片就不能再把「选择一张照片开始」放出来
        hint.setVisibility(previewBase == null ? View.VISIBLE : View.GONE);
        btnPlay.setText("播放");
        btnPlay.setSelected(false);
    }

    /* ── 自动更新 ── */

    private void checkUpdate(boolean silent) {
        if (checkingUpdate) return;
        checkingUpdate = true;
        if (!silent) toast("正在检查更新…");
        new Thread(() -> {
            try {
                Updater.Info info = Updater.fetchLatest();
                Updater.markChecked(this);
                final boolean newer = Updater.isNewer(info.version, versionName);
                runOnUiThread(() -> {
                    checkingUpdate = false;
                    if (newer) showUpdateDialog(info);
                    else if (!silent) toast("已是最新版本 v" + versionName);
                });
            } catch (Throwable t) {
                Updater.log("检查更新失败：" + t);
                runOnUiThread(() -> {
                    checkingUpdate = false;
                    if (!silent) toast("检查更新失败：" + t.getMessage());
                });
            }
        }).start();
    }

    private void showUpdateDialog(Updater.Info info) {
        StringBuilder m = new StringBuilder();
        m.append("当前 v").append(versionName).append("  →  新版本 v").append(info.version);
        if (Updater.hasBundledLogos(this)) {
            m.append("\n\n注意：GitHub 上的安装包不含品牌官方图标，");
            m.append("更新后将不再自动绘制品牌图标；可重新导入自定义图标。");
        }
        String notes = plainNotes(info.notes);
        // 正文第一行通常就是 "VitreLens 1.39"，标题里已经有了，去掉
        if (notes.startsWith("VitreLens")) {
            int nl = notes.indexOf('\n');
            if (nl > 0) notes = notes.substring(nl + 1).trim();
        }
        if (notes.length() > 400) notes = notes.substring(0, 400) + "…";
        if (!notes.isEmpty()) m.append("\n\n").append(notes);

        new AlertDialog.Builder(this)
                .setTitle("发现新版本")
                .setMessage(m.toString())
                .setPositiveButton("下载并安装", (d, w) -> startUpdate(info))
                .setNegativeButton("稍后", null)
                .show();
    }

    private void startUpdate(Updater.Info info) {
        final ProgressDialog pd = new ProgressDialog(this);
        pd.setTitle("下载 v" + info.version);
        pd.setMessage("正在连接…");
        pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        pd.setMax(100);
        // GitHub 的直链经常不给 Content-Length，先转圈，拿到长度再切成进度条
        pd.setIndeterminate(true);
        pd.setCancelable(false);
        pd.show();

        new Thread(() -> {
            try {
                final java.io.File apk = Updater.download(this, info, (pct, got, total) ->
                        runOnUiThread(() -> {
                            if (total > 0 && pct >= 0) {
                                if (pd.isIndeterminate()) pd.setIndeterminate(false);
                                pd.setProgress(pct);
                                pd.setMessage(fmtSize(got) + " / " + fmtSize(total));
                            } else {
                                pd.setMessage("已下载 " + fmtSize(got));
                            }
                        }));
                runOnUiThread(() -> {
                    pd.dismiss();
                    try {
                        if (!Updater.install(this, apk)) {
                            new AlertDialog.Builder(this)
                                    .setTitle("还差一步")
                                    .setMessage("系统已经打开「安装未知应用」的设置页。\n"
                                            + "给 VitreLens 打开权限后，回来再点一次版本号即可。")
                                    .setPositiveButton("知道了", null)
                                    .show();
                        }
                    } catch (Throwable t) {
                        showUpdateError("安装失败", t);
                    }
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    pd.dismiss();
                    showUpdateError("下载失败", t);
                });
            }
        }).start();
    }

    private void showUpdateError(String title, Throwable t) {
        String msg = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg + "\n\n如果一直失败（国内访问 GitHub 的下载服务器常常不通），"
                        + "可以到 Releases 页面用浏览器下载。")
                .setPositiveButton("用浏览器打开", (d, w) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(
                                "https://github.com/vmware001/VitreLens/releases/latest")));
                    } catch (Throwable ignored) {
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private static String fmtSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1048576) return String.format(Locale.US, "%.0f KB", b / 1024.0);
        return String.format(Locale.US, "%.1f MB", b / 1048576.0);
    }

    /** Release 正文是 Markdown，直接塞进对话框会满屏 ## 和 **，这里去掉最基本的标记 */
    private static String plainNotes(String md) {
        if (md == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String raw : md.split("\n")) {
            String l = raw.trim();
            if (l.isEmpty()) continue;
            l = l.replaceAll("^#{1,6}\\s*", "");
            l = l.replaceAll("^[-*+]\\s+", "· ");
            l = l.replaceAll("^\\d+\\.\\s+", "");
            l = l.replaceAll("^>\\s*", "");
            l = l.replace("**", "").replace("__", "").replace("`", "");
            sb.append(l).append('\n');
        }
        return sb.toString().trim();
    }

    /* ── 外部入口 ── */

    private void handleIncoming(Intent it) {
        if (it == null) return;
        Uri uri = null;
        String action = it.getAction();
        if (Intent.ACTION_VIEW.equals(action)) uri = it.getData();
        else if (Intent.ACTION_SEND.equals(action)) uri = it.getParcelableExtra(Intent.EXTRA_STREAM);
        if (uri == null) {
            // srcPath 支持用 | 分隔多张（外部一次传一批）
            String path = it.getStringExtra("srcPath");
            if (path != null && !path.isEmpty()) {
                String[] parts = path.split("\\|");
                if (parts.length > 1) {
                    photoUris.clear();
                    resetPhotoLogoBatch();
                    for (String one : parts) {
                        if (!one.trim().isEmpty()) {
                            photoUris.add(Uri.fromFile(new java.io.File(one.trim())));
                        }
                    }
                    if (!photoUris.isEmpty()) {
                        photoIndex = 0;
                        loadImage(photoUris.get(0), false);
                        return;
                    }
                }
                uri = Uri.fromFile(new java.io.File(path));
            }
        }
        if (uri == null) return;
        final Uri u = uri;
        String type = it.getType();
        if (type == null) {
            try { type = getContentResolver().getType(u); } catch (Throwable ignored) { }
        }
        String path = u.getPath();
        if ((type != null && type.startsWith("video/"))
                || (path != null && path.toLowerCase(Locale.US).matches(".*\\.(mp4|mov|mkv|webm|m4v)$"))) {
            loadVideo(u);
            return;
        }
        photoUris.clear();
        resetPhotoLogoBatch();
        photoUris.add(u);
        photoIndex = 0;
        int flags = it.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (flags != 0) {
            try { getContentResolver().takePersistableUriPermission(u, flags); } catch (Exception ignored) { }
        }
        loadImage(u);
    }

    private void pickSource() {
        new AlertDialog.Builder(this)
                .setTitle("选择素材")
                .setItems(new String[]{"照片（可多选）", "普通视频"}, (d, which) -> {
                    if (which == 0) pickImage();
                    else pickVideo();
                })
                .show();
    }

    private void pickVideo() {
        Intent i = new Intent(Intent.ACTION_PICK);
        i.setDataAndType(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (i.resolveActivity(getPackageManager()) == null) {
            i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("video/*");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        try {
            startActivityForResult(i, REQ_VIDEO);
        } catch (Throwable t) {
            toast("没有找到可用的视频选择器");
        }
    }

    private void pickImage() {
        // ACTION_OPEN_DOCUMENT 打开的是系统的「文件」界面（按目录浏览），
        // 挑照片要多点好几层。改用相册的 ACTION_PICK：直接是缩略图网格。
        // 没有相册应用时再退回 ACTION_GET_CONTENT（仍然只列图片）。
        Intent i = new Intent(Intent.ACTION_PICK);
        i.setDataAndType(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        if (i.resolveActivity(getPackageManager()) == null) {
            i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            // 相册不认多选时退回系统选择器，那边支持多选
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Throwable t) {
            toast("没有找到可用的图片选择器");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null) {
            java.util.ArrayList<Uri> picked = new java.util.ArrayList<>();
            android.content.ClipData cd = data.getClipData();
            if (cd != null && cd.getItemCount() > 0) {
                for (int k = 0; k < cd.getItemCount(); k++) {
                    Uri u = cd.getItemAt(k).getUri();
                    if (u != null) picked.add(u);
                }
            } else if (data.getData() != null) {
                picked.add(data.getData());
            }
            if (!picked.isEmpty()) {
                photoUris.clear();
                resetPhotoLogoBatch();
                photoUris.addAll(picked);
                photoIndex = 0;
                loadImage(photoUris.get(0), false);
            }
        } else if (req == REQ_VIDEO && res == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri != null) loadVideo(uri);
        } else if (req == REQ_LOGO && res == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri != null) importCustomLogo(uri);
        }
    }

    /* ── 自定义图标 ── */

    void pickCustomLogo() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(i, REQ_LOGO);
    }

    private void loadCustomLogo() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "custom_logo.png");
            if (f.isFile()) {
                Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
                if (b != null) WatermarkPainter.setCustomLogo(b);
            }
        } catch (Throwable ignored) {
        }
    }

    private void importCustomLogo(Uri uri) {
        ProgressDialog pd = ProgressDialog.show(this, "", "读取图标…", true, false);
        new Thread(() -> {
            try {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                InputStream in0 = getContentResolver().openInputStream(uri);
                BitmapFactory.decodeStream(in0, null, bounds);
                if (in0 != null) in0.close();

                int max = 720;
                int sample = 1;
                while (bounds.outWidth / (sample * 2) >= max || bounds.outHeight / (sample * 2) >= max) sample *= 2;

                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = sample;
                o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                InputStream in1 = getContentResolver().openInputStream(uri);
                Bitmap b = BitmapFactory.decodeStream(in1, null, o);
                if (in1 != null) in1.close();
                if (b == null) throw new RuntimeException("无法解码这张图片");

                // 存一份到私有目录，下次启动还能用
                java.io.File f = new java.io.File(getFilesDir(), "custom_logo.png");
                java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                b.compress(Bitmap.CompressFormat.PNG, 100, fo);
                fo.close();

                final Bitmap src = b;
                runOnUiThread(() -> {
                    pd.dismiss();
                    WatermarkPainter.setCustomLogo(src);
                    selectLogo(7);
                    if (refreshers != null) for (Runnable r : refreshers) r.run();
                    schedulePreview();
                    toast("已设为自定义图标");
                });
            } catch (Throwable e) {
                final String msg = String.valueOf(e.getMessage());
                runOnUiThread(() -> {
                    pd.dismiss();
                    toast("导入失败：" + msg);
                });
            }
        }).start();
    }

    /* ── 载入 ── */

    private long maxPixels() {
        long heap = Runtime.getRuntime().maxMemory();
        long pixels = (long) (heap * 0.45 / 4);
        return Math.max(12L * 1000 * 1000, Math.min(pixels, 56L * 1000 * 1000));
    }

    private boolean decodedUpright = true;

    /** 多选时在预览下方显示缩略图条，点一张就切过去 */
    private void buildFilmstrip() {
        if (filmstrip == null || filmRow == null) return;
        if (photoUris.size() <= 1) {
            filmRow.setVisibility(View.GONE);
            return;
        }
        filmRow.setVisibility(View.VISIBLE);
        if (selectedThumb >= 0 && selectedThumb < filmstrip.getChildCount()
                && selectedThumb != photoIndex) {
            filmstrip.getChildAt(selectedThumb).setBackground(thumbBg(false));
        }
        if (photoIndex < filmstrip.getChildCount() && photoIndex >= 0) {
            filmstrip.getChildAt(photoIndex).setBackground(thumbBg(true));
        }
        selectedThumb = photoIndex;
        for (int i = filmstrip.getChildCount(); i < photoUris.size(); i++) {
            final int idx = i;
            // 边框画在外层容器上：直接画在 ImageView 上会被 clipToOutline 裁掉一半
            FrameLayout box = new FrameLayout(this);
            box.setBackground(thumbBg(i == photoIndex));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(44), dp(44));
            lp.rightMargin = dp(6);
            box.setLayoutParams(lp);

            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
            ip.setMargins(dp(2), dp(2), dp(2), dp(2));
            iv.setLayoutParams(ip);
            iv.setBackground(thumbBg(false));
            iv.setClipToOutline(true);
            box.addView(iv);
            box.setOnClickListener(v -> switchTo(idx));
            filmstrip.addView(box);
            loadThumb(iv, photoUris.get(i));
        }
        // 让当前选中那张可见
        final int cur = photoIndex;
        filmRow.post(() -> {
            if (cur >= 0 && cur < filmstrip.getChildCount()) {
                filmRow.smoothScrollTo(filmstrip.getChildAt(cur).getLeft() - dp(24), 0);
            }
        });
    }

    private android.graphics.drawable.Drawable thumbBg(boolean on) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(10));
        g.setColor(0x33FFFFFF);
        g.setStroke(on ? dp(2) : 1, on ? 0xFF8DF8E8 : 0x33FFFFFF);
        return g;
    }

    private void loadThumb(ImageView iv, Uri uri) {
        int id = albumId;
        thumbnails.execute(() -> {
            if (id != albumId) return;
            Bitmap b = null;
            try {
                b = getContentResolver().loadThumbnail(uri, new android.util.Size(132, 132), null);
            } catch (Exception ignored) { }
            if (b == null && id == albumId) {
                try {
                    b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), uri),
                            (decoder, info, source) -> {
                                android.util.Size size = info.getSize();
                                int[] dims = ImageSize.fit(size.getWidth(), size.getHeight(), 132, Long.MAX_VALUE);
                                decoder.setTargetSize(dims[0], dims[1]);
                            });
                } catch (Exception ignored) { }
            }
            final Bitmap thumb = b;
            if (thumb != null) ui.post(() -> {
                if (id == albumId) iv.setImageBitmap(thumb);
            });
        });
    }

    private static class LogoChoice {
        int brand;
        boolean show;
        float sizePct;

        static LogoChoice from(WatermarkPainter.Style st) {
            LogoChoice c = new LogoChoice();
            c.brand = st.brand;
            c.show = st.showBrand;
            c.sizePct = st.logoSizePct;
            return c;
        }

        LogoChoice copy() {
            LogoChoice c = new LogoChoice();
            c.brand = brand;
            c.show = show;
            c.sizePct = sizePct;
            return c;
        }

        void apply(WatermarkPainter.Style st) {
            st.brand = brand;
            st.showBrand = show;
            st.logoSizePct = sizePct;
        }
    }

    private void resetPhotoLogoBatch() {
        albumId++;
        selectedThumb = -1;
        filmstrip.removeAllViews();
        filmRow.setVisibility(View.GONE);
        logoChoices.clear();
        logoBatchGlobalApplied = false;
    }

    private String currentPhotoKey() {
        if (photoIndex < 0 || photoIndex >= photoUris.size()) return null;
        Uri uri = photoUris.get(photoIndex);
        return uri == null ? null : uri.toString();
    }

    private void saveCurrentLogoChoice() {
        String key = currentPhotoKey();
        if (photoUris.size() > 1 && key != null && key.equals(String.valueOf(srcUri))) {
            logoChoices.put(key, LogoChoice.from(style));
        }
    }

    /** 普通点击：每批照片的第一次修改作用于全部，之后只修改当前照片。 */
    void selectLogo(int brand) {
        boolean global = photoUris.size() > 1 && !logoBatchGlobalApplied;
        applyLogoSelection(brand, global);
    }

    /** 长按某个 Logo：由用户明确选择全局或单张，不再依赖首次规则。 */
    void selectLogoWithScope(final int brand) {
        if (photoUris.size() <= 1) {
            applyLogoSelection(brand, false);
            schedulePreview();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Logo 应用范围")
                .setItems(new String[]{"全部照片", "仅当前照片"}, (d, which) -> {
                    applyLogoSelection(brand, which == 0);
                    schedulePreview();
                })
                .show();
    }

    private void applyLogoSelection(int brand, boolean global) {
        style.brand = brand;
        style.showBrand = brand > 0;
        style.logoSizePct = 100f;
        if (photoUris.size() > 1) {
            if (global) {
                LogoChoice choice = LogoChoice.from(style);
                for (Uri uri : photoUris) {
                    if (uri != null) logoChoices.put(uri.toString(), choice.copy());
                }
            }
            saveCurrentLogoChoice();
            logoBatchGlobalApplied = true;
            Log.i("VitreLens", "Logo 切换：brand=" + brand + "，范围="
                    + (global ? "全部" : "单张") + "，index=" + photoIndex);
            toast(global ? "Logo 已应用到全部 " + photoUris.size() + " 张照片"
                    : "Logo 仅应用于当前照片");
        }
        if (panel != null) panel.refreshAll();
    }

    private void switchTo(int idx) {
        if (batching || idx < 0 || idx >= photoUris.size() || (idx == photoIndex && srcUri != null)) return;
        saveCurrentLogoChoice();
        photoIndex = idx;
        loadImage(photoUris.get(idx), true);
        buildFilmstrip();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * 预览解码/工作位图的最长边上限。
     * 按预览 View 的实际像素取 1.25×（留出 zoom/特写余量），夹在 1200~2000 之间；
     * View 还没测量时退回 1400。1080p 手机上从固定 2000 降到约 1200-1400，
     * 预览合成、视频帧 YUV 转换和每帧拷贝的像素量直接省掉 40% 以上。
     */
    private int previewMax() {
        int w = preview != null ? preview.getWidth() : 0;
        int h = preview != null ? preview.getHeight() : 0;
        int base = Math.max(w, h);
        if (base <= 0) return 1400;
        return Math.max(PREVIEW_MIN, Math.min(PREVIEW_CAP, Math.round(base * 1.25f)));
    }

    /* ── 普通视频：选择精确帧预览，整段导出 ── */

    private int beginLoad() {
        stopVideo();
        previewSeq++;
        videoPreviewSeq++;
        ui.removeCallbacks(previewTask);
        ui.removeCallbacks(videoFrameTask);
        ui.removeCallbacks(jellyLongPress);
        ui.removeCallbacks(jellyTick);
        jellyRunning = jellyActive = false;
        jellyX = jellyY = jellyP = jellyVX = jellyVY = jellyPV = jellyTX = jellyTY = jellyPT = 0;
        if (videoClip != null) glQueue.execute(() -> {
            videoRawFrame = null;
            videoRawIndex = -1;
            VideoFrameDecoder.close();
        });
        videoClip = null;
        backdropIndex = -1;
        videoFrameBar.setVisibility(View.GONE);
        btnPlay.setVisibility(View.GONE);
        preview.setImageDrawable(null);
        previewBase = lastComposed = null;
        srcUri = null;
        meta = null;
        setReady(false);
        hint.setVisibility(View.GONE);
        return ++loadId;
    }

    private void loadVideo(Uri uri) {
        int id = beginLoad();
        photoUris.clear();
        resetPhotoLogoBatch();
        sizeInfo.setText("读取视频…");
        ProgressDialog pd = ProgressDialog.show(this, "", "读取视频…", true, false);
        // Serialize overwriting the clip cache with closing its previous decoder.
        glQueue.execute(() -> {
            try {
                final VideoClip clip = VideoClip.open(this, uri,
                        new File(getCacheDir(), "vl_input_video.mp4"));
                ui.post(() -> {
                    if (isDestroyed()) return;
                    pd.dismiss();
                    if (id != loadId) return;
                    videoClip = clip;
                    videoFrameIndex = 0;
                    videoFrameSeek.setMax(clip.frameCount - 1);
                    videoFrameSeek.setProgress(0);
                    videoFrameBar.setVisibility(View.VISIBLE);
                    sizeInfo.setText(clip.width + " × " + clip.height + " · "
                            + clip.frameCount + " 帧");
                    status.setText("拖动时间轴预览单帧，导出时会处理整段视频");
                    setReady(true);
                    updateVideoFrameLabel();
                    renderVideoPreview();
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    if (isDestroyed()) return;
                    pd.dismiss();
                    if (id != loadId) return;
                    setReady(false);
                    sizeInfo.setText("视频读取失败");
                    toast("读取视频失败：" + t.getMessage());
                });
            }
        });
    }

    private void scheduleVideoFrame() {
        videoPreviewSeq++;
        ui.removeCallbacks(videoFrameTask);
        ui.postDelayed(videoFrameTask, 90);
    }

    @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
        if (!fromUser || videoClip == null) return;
        videoFrameIndex = progress;
        updateVideoFrameLabel();
        scheduleVideoFrame();
    }

    @Override public void onStartTrackingTouch(SeekBar bar) {
        ui.removeCallbacks(videoFrameTask);
    }

    @Override public void onStopTrackingTouch(SeekBar bar) {
        ui.removeCallbacks(videoFrameTask);
        ui.post(videoFrameTask);
    }

    private void updateVideoFrameLabel() {
        if (videoClip == null || videoFrameLabel == null) return;
        videoFrameLabel.setText(String.format(Locale.US, "第 %d / %d 帧 · %s",
                videoFrameIndex + 1, videoClip.frameCount,
                formatVideoTime(videoClip.timeUsForFrame(videoFrameIndex))));
    }

    private static String formatVideoTime(long us) {
        long ms = Math.max(0, us / 1000);
        return String.format(Locale.US, "%02d:%02d.%03d",
                ms / 60000, (ms / 1000) % 60, ms % 1000);
    }

    private void renderVideoPreview() {
        final VideoClip clip = videoClip;
        if (clip == null) return;
        final int index = videoFrameIndex;
        final int seq = ++videoPreviewSeq;
        final int limit = previewMax();
        final boolean updateBackground = backdropIndex != index;
        final WatermarkPainter.Style st = style.copy();
        glQueue.execute(() -> {
            if (seq != videoPreviewSeq) return;
            try {
                if (videoRawFrame == null || videoRawIndex != index) {
                    // The decoder owns this buffer and may reuse it even on a failed seek.
                    videoRawFrame = null;
                    videoRawFrame = clip.frameAt(clip.timeUsForFrame(index), limit);
                    videoRawIndex = index;
                }
                if (seq != videoPreviewSeq) return;
                Bitmap work = videoRawFrame.copy(Bitmap.Config.ARGB_8888, true);
                if (work == null) throw new RuntimeException("无法创建预览帧");
                composer.composePreview(work, videoRawFrame, st, 0, 0, 0);
                if (seq != videoPreviewSeq) {
                    work.recycle();
                    return;
                }
                GlassLens.Scene bg = updateBackground ? makeBackdrop(videoRawFrame) : null;
                ui.post(() -> {
                    if (seq != videoPreviewSeq || videoClip != clip) {
                        recycleQuietly(work);
                        if (bg != null) bg.discard();
                        return;
                    }
                    previewBase = work;
                    displayPreview(work);
                    if (bg != null) {
                        backdropIndex = index;
                        setBackdrop(bg);
                    }
                });
            } catch (Throwable t) {
                Log.w("VitreLens", "视频帧预览失败", t);
                ui.post(() -> {
                    if (seq == videoPreviewSeq) toast("这一帧预览失败");
                });
            }
        });
    }

    private void displayPreview(Bitmap result) {
        Bitmap previous = lastComposed;
        lastComposed = result;
        if (detailMode) updateCloseUp();
        else preview.setImageBitmap(result);
        if (previous != result) recycleQuietly(previous);
    }

    private void loadImage(Uri uri) {
        loadImage(uri, false);
    }

    private void loadImage(Uri uri, boolean quiet) {
        int id = beginLoad();
        int index = photoIndex;
        boolean batch = batching;
        boolean showPreview = !batch || index == photoUris.size() - 1;
        int limit = previewMax();
        long maxOutput = maxPixels();
        LogoChoice restoredLogo = photoUris.size() > 1 ? logoChoices.get(uri.toString()) : null;
        ProgressDialog pd = quiet && !batch ? null : ProgressDialog.show(this, "",
                batch ? "正在读取第 " + (index + 1) + " 张…" : "读取照片…", true, false);
        glQueue.execute(() -> {
            if (id != loadId) return;
            try {
                Meta parsed;
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    parsed = Meta.parse(in, fileSize(uri));
                }
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    BitmapFactory.decodeStream(in, null, bounds);
                }
                if (id != loadId) return;
                int w = bounds.outWidth, h = bounds.outHeight;
                Bitmap base = showPreview ? decodeImage(uri, parsed.orientation, w, h, limit) : null;
                if (id != loadId) {
                    recycleQuietly(base);
                    return;
                }
                GlassLens.Scene bg = base == null ? null : makeBackdrop(base);
                ui.post(() -> {
                    if (isDestroyed()) return;
                    if (pd != null) pd.dismiss();
                    if (id != loadId) {
                        recycleQuietly(base);
                        if (bg != null) bg.discard();
                        return;
                    }
                    srcUri = uri;
                    meta = parsed;
                    srcW = w;
                    srcH = h;
                    boolean swap = parsed.orientation >= 5 && parsed.orientation <= 8;
                    int[] dims = ImageSize.fit(Math.max(1, swap ? h : w), Math.max(1, swap ? w : h),
                            Integer.MAX_VALUE, maxOutput);
                    photoW = dims[0];
                    photoH = dims[1];
                    previewBase = base;
                    if (bg != null) setBackdrop(bg);
                    fillFromMeta();
                    if (photoUris.size() > 1) {
                        if (restoredLogo != null) restoredLogo.apply(style);
                        else saveCurrentLogoChoice();
                        panel.refreshAll();
                    }
                    clearHqPreview();
                    buildFilmstrip();
                    setReady(true);
                    if (base != null) schedulePreview();
                    if (batch) exportOne(() -> nextBatch(index + 1));
                });
            } catch (Throwable e) {
                ui.post(() -> {
                    if (isDestroyed()) return;
                    if (pd != null) pd.dismiss();
                    if (id != loadId) return;
                    setReady(false);
                    sizeInfo.setText("照片读取失败");
                    toast("读取失败：" + e.getMessage());
                    if (batch) nextBatch(index + 1);
                });
            }
        });
    }

    /** Create bounded textures on the GL queue. The view and its lenses share centerCrop. */
    private GlassLens.Scene makeBackdrop(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        int[] dims = ImageSize.fit(w, h, 384, 100000);
        int vw = dims[0], vh = dims[1];
        Bitmap out = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        // Keep each channel opaque even when the input is a transparent PNG.
        if (src.hasAlpha()) canvas.drawColor(0xFF091222);
        canvas.drawBitmap(src, null, new Rect(0, 0, vw, vh), backdropPaint);
        if (backdropPx == null || backdropPx.length < vw * vh) backdropPx = new int[vw * vh];
        out.getPixels(backdropPx, 0, vw, 0, 0, vw, vh);
        backdropBlur.apply(backdropPx, vw, vh, Math.max(2, Math.min(vw, vh) / 32));
        // Preserve the pre-blur thumbnail for the curved rim. No second decode or resize.
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            Bitmap frost = Bitmap.createBitmap(backdropPx, vw, vh, Bitmap.Config.ARGB_8888);
            return new GlassLens.Scene(frost, out);
        }
        out.setPixels(backdropPx, 0, vw, 0, 0, vw, vh);
        return new GlassLens.Scene(out, out);
    }

    /** A zero edge requests the export resolution. Only export requires mutable pixels. */
    private Bitmap decodeImage(Uri uri, int orient, int rawW, int rawH, int edge) throws Exception {
        Bitmap bmp;
        boolean rotatedByDecoder = true;
        final long cap = maxPixels();
        final int limit = edge == 0 ? Integer.MAX_VALUE : edge;

        try {
            ImageDecoder.Source src = ImageDecoder.createSource(getContentResolver(), uri);
            bmp = ImageDecoder.decodeBitmap(src, (decoder, info, s) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setMutableRequired(edge == 0);
                android.util.Size size = info.getSize();
                int[] dims = ImageSize.fit(size.getWidth(), size.getHeight(), limit, cap);
                if (dims[0] != size.getWidth() || dims[1] != size.getHeight()) {
                    decoder.setTargetSize(dims[0], dims[1]);
                }
            });
            if (orient >= 5 && orient <= 8 && rawW > 0 && bmp.getWidth() == rawW && bmp.getHeight() == rawH) {
                rotatedByDecoder = false;
            }
        } catch (Throwable t) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            int[] target = ImageSize.fit(rawW, rawH, limit, cap);
            o.inSampleSize = ImageSize.sample(rawW, rawH, target);
            o.inMutable = edge == 0;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                bmp = BitmapFactory.decodeStream(in, null, o);
            }
            if (bmp != null && orient != 1) {
                Matrix mx = new Matrix();
                switch (orient) {
                    case 2: mx.setScale(-1, 1); break;
                    case 3: mx.setRotate(180); break;
                    case 4: mx.setScale(1, -1); break;
                    case 5: mx.setRotate(90); mx.postScale(-1, 1); break;
                    case 6: mx.setRotate(90); break;
                    case 7: mx.setRotate(-90); mx.postScale(-1, 1); break;
                    case 8: mx.setRotate(-90); break;
                    default: break;
                }
                Bitmap r = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), mx, true);
                if (r != bmp) bmp.recycle();
                bmp = r;
            }
            rotatedByDecoder = true;
        }
        if (bmp == null) throw new RuntimeException("无法解码这张图片");
        if (edge == 0) decodedUpright = rotatedByDecoder;
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] target = ImageSize.fit(w, h, limit, cap);
        if (target[0] != w || target[1] != h) {
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, target[0], target[1], true);
            if (scaled != bmp) bmp.recycle();
            bmp = scaled;
        }
        if (edge == 0 && !bmp.isMutable()) {
            Bitmap copy = bmp.copy(Bitmap.Config.ARGB_8888, true);
            if (copy == null) throw new RuntimeException("无法创建导出位图");
            bmp.recycle();
            bmp = copy;
        }
        return bmp;
    }

    private long fileSize(Uri uri) {
        long len = -1;
        if ("file".equals(uri.getScheme())) {
            try { return new java.io.File(uri.getPath()).length(); } catch (Exception ignored) { }
        }
        try {
            android.database.Cursor cur = getContentResolver().query(uri,
                    new String[]{android.provider.OpenableColumns.SIZE}, null, null, null);
            if (cur != null) {
                if (cur.moveToFirst() && !cur.isNull(0)) len = cur.getLong(0);
                cur.close();
            }
        } catch (Exception ignored) { }
        if (len <= 0) {
            try {
                android.content.res.AssetFileDescriptor fd = getContentResolver().openAssetFileDescriptor(uri, "r");
                if (fd != null) { len = fd.getLength(); fd.close(); }
            } catch (Exception ignored) { }
        }
        return len;
    }

    /* ── EXIF 回填 ── */

    private void fillFromMeta() {
        if (meta != null) {
            String name = meta.model.isEmpty() ? meta.make : meta.model;
            if (!name.isEmpty()) style.name = name;

            StringBuilder sb = new StringBuilder();
            double f = meta.focal35 > 0 && (meta.focal <= 0 || meta.focal35 / meta.focal >= 2.5)
                    ? meta.focal35 : meta.focal;
            if (f > 0) sb.append(Math.round(f)).append("mm ");
            if (meta.fNumber > 0) sb.append("ƒ/").append(trim(Math.round(meta.fNumber * 10) / 10.0)).append(" ");
            if (meta.exposure > 0) {
                if (meta.exposure >= 1) sb.append(trim(Math.round(meta.exposure * 10) / 10.0)).append("s ");
                else sb.append("1/").append(Math.round(1 / meta.exposure)).append("s ");
            }
            if (meta.iso > 0) sb.append("ISO").append(meta.iso);
            if (sb.length() > 0) style.params = sb.toString().trim();

            if (!meta.date.isEmpty()) {
                String d = meta.date;
                if (d.length() >= 19) {
                    d = d.substring(0, 10).replace(':', '.') + " " + d.substring(11, 19);
                } else {
                    d = d.replace(':', '.');
                }
                style.meta = d;
            }
            style.brand = brandFrom(name);
            style.showBrand = style.brand > 0;
        }

        boolean hasVideo = meta != null && meta.trailerVideoLength > 0;
        // 不要用 hasVideo 覆盖用户的开关：普通照片没有视频段，覆盖之后
        // 再打开实况照片时开关还停在「关」，看起来就像默认关闭了。

        // 有视频段才显示「播放」，否则点了也没意义
        if (btnPlay != null) btnPlay.setVisibility(hasVideo ? View.VISIBLE : View.GONE);

        StringBuilder st = new StringBuilder();
        st.append(photoW).append(" × ").append(photoH);
        if ((long) srcW * srcH > (long) photoW * photoH) st.append(" · 已按内存上限缩放");
        if (meta != null && meta.motion) {
            st.append(" · 动态照片");
            if (hasVideo) {
                st.append("（视频 ")
                        .append(String.format(Locale.US, "%.1f", meta.trailerVideoLength / 1048576.0))
                        .append(" MB）");
            } else {
                st.append("（没找到视频段）");
            }
        }
        if (meta != null) {
            if (meta.hdr) {
                st.append(" · 照片 ProXDR ✓");
                if ((long) srcW * srcH > (long) photoW * photoH) {
                    st.append("（已缩放，增益图可能对不上）");
                }
            } else if (meta.motion) {
                st.append(" · 照片无增益图");
            } else {
                st.append(" · 无增益图（HDR 无法保留）");
                // HEIC 没有增益图时，OPPO 相册的「转换为兼容格式」会重新生成一份，
                // 先用它转成 JPEG 再导入本 App，HDR 就能保留下来。
                st.append("\n提示：先在相册「转换为兼容格式」转成 JPEG 再导入，ProXDR 才能保住");
            }
            if (meta.motion) {
                // 视频轨的 HDR 是另一回事：转码时统一色调映射成 SDR，避免偏色发灰
                st.append(" · 视频轨转 SDR");
            }
        }
        status.setText(st.toString());
        sizeInfo.setText(photoW + "×" + photoH);
        if (refreshers != null) for (Runnable r : refreshers) r.run();
    }

    void refillFromExif() {
        if (meta == null) return;
        fillFromMeta();
        saveCurrentLogoChoice();
        schedulePreview();
    }

    private String trim(double v) {
        String s = String.valueOf(v);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s;
    }

    private int brandFrom(String name) {
        String s = name.toLowerCase();
        if (s.contains("leica") || s.contains("xiaomi") || s.contains("徕卡")) return 1;
        if (s.contains("hasselblad") || s.contains("oppo") || s.contains("oneplus") || s.contains("哈苏")) return 2;
        if (s.contains("zeiss") || s.contains("vivo") || s.contains("蔡司")) return 4;
        if (s.contains("ricoh") || s.contains("理光")) return 5;
        if (s.contains("apple") || s.contains("iphone")) return 6;
        return 0;
    }

    /* ── 预览 ── */

    /** 预览上显示的位图相对视图的缩放比（fitCenter），用来把手指位移换算成图像像素 */
    private float viewToImageScale() {
        Bitmap b = detailMode ? cropBuf : lastComposed;
        if (b == null || b.isRecycled()) return 0f;
        int vw = preview.getWidth(), vh = preview.getHeight();
        if (vw == 0 || vh == 0) return 0f;
        return Math.min(vw / (float) b.getWidth(), vh / (float) b.getHeight());
    }

    private final Runnable jellyLongPress = this::onJellyLongPress;

    private void onJellyLongPress() {
        if (!jellyActive) return;
        jellyPT = 1f;
        startJelly();
    }

    private void startJelly() {
        if (jellyRunning) return;
        jellyRunning = true;
        jellyLast = 0;
        ui.post(jellyTick);
    }

    /** 阻尼弹簧：k 决定回弹快慢，c 决定过冲多少（偏小一点才有「果冻」的余韵） */
    private final Runnable jellyTick = this::jellyFrame;

    private void jellyFrame() {
        long now = System.nanoTime();
        float dt = jellyLast == 0 ? 0.016f : Math.min(0.032f, (now - jellyLast) / 1e9f);
        jellyLast = now;
        final float k = 620f, c = 24f;
        jellyVX += ((jellyTX - jellyX) * k - jellyVX * c) * dt;
        jellyVY += ((jellyTY - jellyY) * k - jellyVY * c) * dt;
        jellyX += jellyVX * dt;
        jellyY += jellyVY * dt;
        // 按压回弹慢一点，像真的按下去再弹起来
        jellyPV += ((jellyPT - jellyP) * 420f - jellyPV * 30f) * dt;
        jellyP += jellyPV * dt;

        boolean settled = !jellyActive
                && Math.abs(jellyTX - jellyX) < 0.004f && Math.abs(jellyVX) < 0.02f
                && Math.abs(jellyTY - jellyY) < 0.004f && Math.abs(jellyVY) < 0.02f
                && Math.abs(jellyPT - jellyP) < 0.004f && Math.abs(jellyPV) < 0.02f;
        if (settled) {
            jellyX = jellyTX;
            jellyY = jellyTY;
            jellyP = jellyPT;
            jellyVX = jellyVY = jellyPV = 0f;
            jellyRunning = false;
            jellyLast = 0;
            runPreviewNow();
            return;
        }
        runPreviewNow();
        ui.postDelayed(jellyTick, 16);
    }

    /** 拖动时每帧都要重画，不能等 schedulePreview 的 70ms 防抖 */
    private void runPreviewNow() {
        if (previewBusy && jellyRunning) return;
        ui.removeCallbacks(previewTask);
        ui.post(previewTask);
    }

    private void schedulePreview() {
        if (videoClip != null) {
            // 样式变化只重跑水印合成，复用已解码的原始帧，不重复访问视频解码器
            videoPreviewSeq++;
            ui.removeCallbacks(videoFrameTask);
            ui.postDelayed(videoFrameTask, 55);
            return;
        }
        if (previewBase == null) return;
        ui.removeCallbacks(previewTask);
        previewSeq++;
        ui.postDelayed(previewTask, 55);
    }

    private final Runnable previewTask = this::runPreview;

    private void runPreview() {
        if (videoClip != null) {
            renderVideoPreview();
            return;
        }
        if (previewBase == null) return;
        final WatermarkPainter.Style st = style.copy();
        final int seq = ++previewSeq;
        final Bitmap base = previewBase;
        final float jx = jellyX, jy = jellyY, jp = jellyP;
        previewBusy = true;
        glQueue.execute(() -> {
            Bitmap out = null;
            try {
                if (seq == previewSeq) {
                    Bitmap work = base.copy(Bitmap.Config.ARGB_8888, true);
                    if (work != null) {
                        out = composer.composePreview(work, base, st, jx, jy, jp);
                    }
                }
            } catch (Throwable error) {
                Log.w("VitreLens", "照片预览合成失败", error);
            }
            final Bitmap result = out;
            ui.post(() -> {
                previewBusy = false;
                if (result == null) {
                    if (seq == previewSeq) {
                        preview.setImageBitmap(base);
                        toast("水印预览失败，正在显示原图");
                    }
                    return;
                }
                // 过期的帧没人会显示，必须回收，否则每次拖动滑块都漏一张整图
                if (seq != previewSeq) {
                    recycleQuietly(result);
                    return;
                }
                displayPreview(result);
            });
        });
    }

    /**
     * 特写：把水印那一块裁出来，可用 closeUpPan 左右平移。
     *
     * 裁剪结果画进一块复用缓冲里。原来每次 ACTION_MOVE 都 Bitmap.createBitmap
     * 一张新图（1400×300 约 1.7MB），拖几十秒就是上千张垃圾。
     */
    private void updateCloseUp() {
        if (!detailMode || lastComposed == null) return;
        int[] box = closeUpBox(lastComposed, style);
        if (box[2] < 8 || box[3] < 8) {
            preview.setImageBitmap(lastComposed);
            return;
        }
        if (cropBuf == null || cropBuf.isRecycled()
                || cropBuf.getWidth() != box[2] || cropBuf.getHeight() != box[3]) {
            recycleQuietly(cropBuf);
            cropBuf = null;
            cropCanvas = null;
            try {
                cropBuf = Bitmap.createBitmap(box[2], box[3], Bitmap.Config.ARGB_8888);
                cropCanvas = new Canvas(cropBuf);
            } catch (Throwable t) {
                return;
            }
        }
        if (cropCanvas == null) return;
        cropCanvas.drawBitmap(lastComposed, -box[0], -box[1], null);
        preview.setImageBitmap(cropBuf);
    }

    /** @return {x, y, w, h}：特写要裁的区域，已夹在图内 */
    private int[] closeUpBox(Bitmap full, WatermarkPainter.Style st) {
        int W = full.getWidth(), H = full.getHeight();
        WatermarkPainter.Layout L = WatermarkPainter.layout(W, H, st);
        float u = W / 1000f;
        int pad = Math.round(L.panel.h * 1.1f) + Math.round(30 * u);
        int top = Math.max(0, Math.round(L.panel.y) - pad);
        int bottom = Math.min(H, Math.round(L.panel.y + L.panel.h) + pad);
        int cw = Math.min(W, Math.round(L.panel.w * 0.62f));
        int ch = bottom - top;
        if (cw < 8 || ch < 8) return new int[]{0, 0, 0, 0};
        int minX = Math.max(0, Math.round(L.panel.x - 20 * u));
        int maxX = Math.max(minX, Math.min(W - cw, Math.round(L.panel.x + L.panel.w - cw + 20 * u)));
        int cx = Math.round(minX + (maxX - minX) * closeUpPan);
        cx = Math.max(0, Math.min(W - cw, cx));
        return new int[]{cx, Math.max(0, Math.min(H - ch, top)), cw, ch};
    }

    /* ── 导出 ── */

    private void export() {
        if (videoClip != null) {
            exportVideo();
            return;
        }
        if (photoUris.size() > 1) {
            startBatch();
            return;
        }
        if (srcUri == null) return;
        exportOne(null);
    }

    /**
     * 默认：硬件原尺寸 → 硬件 1920 → 硬件 1280 → 硬件 864，避免为注定不支持的大尺寸浪费时间尝试 CPU。
     * 开启 keepOriginalVideo：硬件原尺寸 → CPU 原尺寸，任何情况下都不改变输出尺寸。
     *
     * 中间必须有 1080p 这一档：4K/8K 素材一旦失败就直接掉到 1280，成片体积和清晰度会
     * 断崖式下降（用户看到的就是「文件小了很多」）。
     */
    private void transcodeWithPolicy(File input, File output, WatermarkPainter.Style st,
                                     ProgressDialog pd, boolean motionPhotoLayout) throws Exception {
        final boolean keep = panel.keepOriginalVideo;
        // {最长边上限, codecMode}；codecMode 1 表示 CPU 软件编解码
        final int[][] attempts = keep
                ? new int[][]{{0, 0}, {0, 1}}
                : new int[][]{{0, 0}, {1920, 0}, {1280, 0}, {864, 0}};
        Throwable last = null;
        for (int i = 0; i < attempts.length; i++) {
            final int limit = attempts[i][0];
            final int codecMode = attempts[i][1];
            try {
                if (i > 0) {
                    setPdMessage(pd, codecMode == 1
                            ? "硬件失败，正在用 CPU 保持原始分辨率重试…"
                            : "正在以最长边 " + limit + " 重试…");
                    if (output.exists()) output.delete();
                }
                VideoWatermark.transcode(this, input, output, composer, st,
                        (frame, total, stage) -> {
                            if (frame % 3 == 0 || frame >= total) {
                                String live = VideoWatermark.lastLiveNote;
                                setPdMessage(pd, stage + " " + frame + "/" + total
                                        + (live == null || live.isEmpty() ? "" : "\n" + live));
                            }
                        }, limit, codecMode, false, motionPhotoLayout);
                return;
            } catch (VideoWatermark.DecoderUnavailable unavailable) {
                if (!keep || codecMode == 1) throw unavailable;
                last = unavailable;
            } catch (Throwable t) {
                last = t;
                Log.w("VitreLens", "编码尝试失败：limit=" + limit + " codecMode=" + codecMode, t);
            }
        }
        throw new Exception(keep ? "硬件与 CPU 均无法按原始分辨率导出" : "视频编码失败", last);
    }

    /** 普通视频导出：复用实况照片的逐帧 GL 合成与编码器，音轨原样保留。 */
    private void exportVideo() {
        final VideoClip clip = videoClip;
        if (clip == null) return;
        final WatermarkPainter.Style st = style.copy();
        final ProgressDialog pd = ProgressDialog.show(this, "", "正在给视频加水印…", true, false);
        glQueue.execute(() -> {
            Uri outUri = null;
            File tmp = new File(getCacheDir(), "vl_video_export.mp4");
            try {
                transcodeWithPolicy(clip.file, tmp, st, pd, false);

                String name = "VL_VIDEO_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                        .format(new Date()) + ".mp4";
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VitreLens");
                cv.put(MediaStore.Video.Media.IS_PENDING, 1);
                outUri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                if (outUri == null) throw new RuntimeException("无法创建视频文件");

                InputStream in = new java.io.FileInputStream(tmp);
                OutputStream out = getContentResolver().openOutputStream(outUri);
                if (out == null) {
                    in.close();
                    throw new RuntimeException("无法写入视频");
                }
                try {
                    byte[] buf = new byte[1024 * 1024];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (n > 0) out.write(buf, 0, n);
                    }
                    out.flush();
                } finally {
                    in.close();
                    out.close();
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(outUri, done, null, null);
                setPdMessage(pd, "导出完成");
                ui.post(() -> {
                    if (isDestroyed()) return;
                    pd.dismiss();
                    toast("已导出视频 → Movies/VitreLens");
                    // 以前这些信息只打到 logcat，用户看不到；现在直接弹出来，还能一键复制
                    showDiagDialog("视频导出完成 · 诊断");
                });
            } catch (Throwable t) {
                if (outUri != null) {
                    try { getContentResolver().delete(outUri, null, null); } catch (Throwable ignored) { }
                }
                Log.e("VitreLens", "普通视频导出失败", t);
                final String msg = String.valueOf(t.getMessage());
                ui.post(() -> {
                    if (isDestroyed()) return;
                    pd.dismiss();
                    new AlertDialog.Builder(this)
                            .setTitle("视频导出失败")
                            .setMessage(msg)
                            .setPositiveButton("好", null)
                            .show();
                });
            }
        });
    }

    /** 汇总最近一次导出的诊断信息（不依赖 logcat，可直接复制发出来） */
    private String buildDiagText() {
        StringBuilder sb = new StringBuilder();
        sb.append("VitreLens v").append(versionName)
                .append(" · Android ").append(android.os.Build.VERSION.RELEASE)
                .append(" · ").append(android.os.Build.MODEL).append("\n\n");
        appendLine(sb, VideoWatermark.lastBackendNote);
        appendLine(sb, VideoWatermark.lastTimingNote);
        appendLine(sb, VideoWatermark.lastGpuNote);
        appendLine(sb, VideoWatermark.lastColorNote);
        if (glError != null && !glError.isEmpty()) sb.append("GL 初始化失败：").append(glError).append("\n");
        sb.append("\n说明：Android 没有公开的「GPU 硬件利用率」接口（高通的 busy 计数在 /sys 下，需要 root）；"
                + "上面 GPU 每帧耗时与「占每帧比例」是本次导出实测值，「等编码」说明编码器是瓶颈。");
        return sb.toString();
    }

    private static void appendLine(StringBuilder sb, String s) {
        if (s != null && !s.isEmpty()) sb.append(s).append("\n");
    }

    private void showDiagDialog(String title) {
        final String text = buildDiagText();
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(text)
                .setPositiveButton("好", null)
                .setNeutralButton("复制", (d, w) -> {
                    try {
                        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("VitreLens 诊断", text));
                        toast("诊断信息已复制");
                    } catch (Throwable ignored) { }
                })
                .show();
    }

    /* ── 批量导出：一张接一张，前一张写完再切下一张 ── */

    private int batchOk;

    private void startBatch() {
        saveCurrentLogoChoice();
        batching = true;
        batchOk = 0;
        photoIndex = -1;
        nextBatch(0);
    }

    private void nextBatch(final int i) {
        if (isDestroyed()) return;
        if (i >= photoUris.size()) {
            batching = false;
            setReady(previewBase != null);
            toast("已导出 " + batchOk + " / " + photoUris.size() + " 张到 Pictures/VitreLens");
            photoIndex = Math.max(0, Math.min(photoIndex, photoUris.size() - 1));
            buildFilmstrip();
            return;
        }
        photoIndex = i;
        buildFilmstrip();
        // 加载完这一张再导出，导出完再进下一张
        loadImage(photoUris.get(i), true);
    }

    private void exportOne(final Runnable onDone) {
        if (srcUri == null) {
            if (onDone != null) onDone.run();
            return;
        }
        final WatermarkPainter.Style st = style.copy();
        final boolean wantVideo = panel.videoOn;
        ProgressDialog pd = ProgressDialog.show(this, "", "生成中…", true, false);

        glQueue.execute(() -> {
            Uri outUri = null;
            java.io.File newVideo = null;
            try {
                long newVideoLen = 0;
                String videoWarn = null;
                if (wantVideo && meta != null && meta.trailerVideoLength > 0) {
                    try {
                        newVideo = buildWatermarkedVideo(st, pd);
                        newVideoLen = newVideo.length();
                        setPdMessage(pd, "视频好了，正在合成照片…");
                    } catch (Throwable t) {
                        Log.w("VitreLens", "视频加不上水印，改为原样保留", t);
                        newVideo = null;
                        videoWarn = videoFailReason(t);
                    }
                }

                // Decode after the motion clip so the large bitmap never overlaps video buffers.
                Bitmap photo = decodeImage(srcUri, meta.orientation, srcW, srcH, 0);
                byte[] jpeg;
                try {
                    composer.composeOn(photo, photo.getWidth(), photo.getHeight(), st);
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 22);
                    if (!photo.compress(Bitmap.CompressFormat.JPEG, 100, bos)) {
                        throw new RuntimeException("JPEG 编码失败");
                    }
                    jpeg = bos.toByteArray();
                } finally {
                    photo.recycle();
                }

                // 带毫秒：批量导出时相邻两张经常落在同一秒，会生成 "xxx (1).jpg" 这种重名
                String name = "VL_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                        .format(new Date()) + ".jpg";
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/VitreLens");
                cv.put(MediaStore.Images.Media.IS_PENDING, 1);
                outUri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (outUri == null) throw new RuntimeException("无法创建相册文件");

                OutputStream rawOs = getContentResolver().openOutputStream(outUri);
                if (rawOs == null) throw new RuntimeException("无法写入相册");
                final CountingStream os = new CountingStream(rawOs);

                if (meta != null && (meta.motion || !meta.segs.isEmpty())) {
                    InputStream trailer = getContentResolver().openInputStream(srcUri);
                    try {
                        meta.assemble(os, jpeg, trailer, decodedUpright, newVideo, newVideoLen);
                    } finally {
                        if (trailer != null) trailer.close();
                    }
                } else {
                    os.write(jpeg);
                }
                os.flush();
                os.close();
                // ── 导出后自检：把刚写出的文件重新解析一遍，确认增益图还在
                String hdrNote = null;
                try {
                    InputStream chk = getContentResolver().openInputStream(outUri);
                    if (chk != null) {
                        Meta om = Meta.parse(chk, os.count);
                        chk.close();
                        boolean srcHdr = meta != null && meta.hdr;
                        if (srcHdr) {
                            hdrNote = om.hdr ? "ProXDR ✓ 已保留" : "⚠ 增益图丢失";
                        } else {
                            hdrNote = "源图无增益图";
                        }
                    }
                } catch (Throwable t) {
                    Log.w("VitreLens", "导出自检失败", t);
                }

                final boolean hadVideo = newVideo != null;
                if (newVideo != null) { newVideo.delete(); newVideo = null; }

                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(outUri, done, null, null);

                String msg;
                if (videoWarn != null) msg = videoWarn;
                else if (hadVideo) msg = "已导出：照片 + 视频都带水印";
                else if (meta != null && meta.motion) msg = "已导出（视频未加水印）";
                else msg = "已导出 → 相册 Pictures/VitreLens";
                if (hdrNote != null) msg = msg + "\n" + hdrNote;
                if (hadVideo && VideoWatermark.lastColorNote != null) {
                    msg = msg + "\n" + VideoWatermark.lastColorNote;
                }
                Log.i("VitreLens", "导出自检: " + hdrNote + "（源图 hdr=" + (meta != null && meta.hdr) + "）");
                final String outMsg = msg;
                final boolean warn = videoWarn != null;
                batchOk++;
                ui.post(() -> {
                    if (isDestroyed()) return;
                    pd.dismiss();
                    if (warn) {
                        new AlertDialog.Builder(this)
                                .setTitle("视频没加上水印")
                                .setMessage("照片已导出到相册 Pictures/VitreLens。\n\n原因：" + outMsg
                                        + "\n\n视频部分保持原样，没有改动。")
                                .setPositiveButton("好", null)
                                .show();
                    } else if (!batching) {
                        toast(outMsg);
                        if (hadVideo) showDiagDialog("动态照片导出完成 · 诊断");
                    }
                    if (onDone != null) onDone.run();
                });
            } catch (Throwable e) {
                if (outUri != null) {
                    try { getContentResolver().delete(outUri, null, null); } catch (Exception ignored) { }
                }
                if (newVideo != null) newVideo.delete();
                Log.e("VitreLens", "导出失败", e);
                String m = e.getMessage();
                final String msg = (m == null || m.trim().isEmpty()) ? e.getClass().getSimpleName() : m;
                ui.post(() -> {
                    if (isDestroyed()) return;
                    pd.dismiss();
                    if (onDone != null) {
                        // 批量时弹框会挡住后面每一张，只记日志继续
                        Log.w("VitreLens", "第 " + (photoIndex + 1) + " 张导出失败：" + msg);
                    } else {
                        new AlertDialog.Builder(this)
                                .setTitle("导出失败")
                                .setMessage(msg)
                                .setPositiveButton("好", null)
                                .show();
                    }
                    if (onDone != null) onDone.run();
                });
            }
        });
    }

    /* ── 动态照片：视频打水印 ── */

    private java.io.File buildWatermarkedVideo(WatermarkPainter.Style st, ProgressDialog pd) throws Exception {
        java.io.File tmpOut = new java.io.File(getCacheDir(), "vl_out.mp4");
        if (tmpOut.exists() && !tmpOut.delete()) throw new RuntimeException("清不掉上次的临时文件");

        // 高质量预览与导出走的是同一个 transcodeWithPolicy。签名一致时，
        // 直接复制已编码结果可避免第二次编码（也避免再次损失质量）。
        if (hqFile != null && hqFile.isFile() && hqFile.length() > 1024
                && styleSig(st).equals(hqSig)) {
            setPdMessage(pd, "复用高质量预览视频…");
            InputStream hin = new java.io.FileInputStream(hqFile);
            OutputStream hout = new java.io.FileOutputStream(tmpOut);
            try {
                byte[] buf = new byte[1024 * 1024];
                int n;
                while ((n = hin.read(buf)) >= 0) {
                    if (n > 0) hout.write(buf, 0, n);
                }
                hout.flush();
            } finally {
                hin.close();
                hout.close();
            }
            Log.i("VitreLens", "复用高质量预览视频，跳过再次编码");
            return tmpOut;
        }

        java.io.File tmpIn = new java.io.File(getCacheDir(), "vl_src.mp4");
        setPdMessage(pd, "正在取出视频段…");
        InputStream in = getContentResolver().openInputStream(srcUri);
        if (in == null) throw new RuntimeException("打不开原图");
        try {
            VideoWatermark.extractRange(in, meta.eoiEnd + meta.trailerLeadLength,
                    meta.trailerVideoLength, tmpIn);
        } finally {
            in.close();
        }

        try {
            transcodeWithPolicy(tmpIn, tmpOut, st, pd, true);
        } catch (Throwable t) {
            Log.e("VitreLens", "视频转码失败: " + t, t);
            tmpOut.delete();
            String m = t.getMessage();
            throw new RuntimeException(m == null || m.trim().isEmpty()
                    ? t.getClass().getSimpleName() : m);
        } finally {
            tmpIn.delete();
        }
        return tmpOut;
    }

    private static String videoFailReason(Throwable t) {
        String m = t.getMessage();
        if (m == null) m = "";
        m = m.trim();
        if (m.isEmpty() || m.equals("IllegalStateException") || m.equals("null")) {
            return "这台设备的解码器解不了这段视频（多半是 10bit / HDR 视频）";
        }
        if (m.contains("没有可用的视频解码器")) return "系统里没有可用的视频解码器";
        return m;
    }

    private void setPdMessage(ProgressDialog pd, String msg) {
        ui.post(() -> {
            try {
                pd.setMessage(msg);
            } catch (Exception ignored) { }
        });
    }

    /** 统计写入字节数，供导出后自检用 */
    private static class CountingStream extends java.io.FilterOutputStream {
        long count;

        CountingStream(OutputStream out) {
            super(out);
        }

        @Override public void write(int b) throws java.io.IOException {
            out.write(b);
            count++;
        }

        @Override public void write(byte[] b, int off, int len) throws java.io.IOException {
            out.write(b, off, len);
            count += len;
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
