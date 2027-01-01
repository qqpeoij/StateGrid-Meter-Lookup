package cn.tongshi.lookup.metercheck;

import cn.tongshi.lookup.LiveBarcodeDecoder;
import cn.tongshi.lookup.ScanRules;
import cn.tongshi.lookup.ZoomSteps;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Camera;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * High-speed continuous 1D barcode scanner tuned for State Grid 22-digit meter labels.
 * Reuses proven LiveBarcodeDecoder + ZoomSteps with zero external camera bloat.
 */
@SuppressWarnings("deprecation")
public final class MeterCheckScannerActivity extends Activity implements TextureView.SurfaceTextureListener {
    public static final String EXTRA_DISTRICT_ID = "district_id";
    public static final String EXTRA_DISTRICT_NAME = "district_name";
    private static final int REQ_CAMERA = 301;

    private long districtId;
    private String districtName = "";
    private MeterCheckDb db;

    private TextureView previewView;
    private GuideOverlayView guideView;
    private TextView statsText;
    private LinearLayout resultBanner;
    private View resultBar;
    private TextView resultTitle;
    private TextView resultAsset;
    private TextView resultSub;
    private Button torchBtn;
    private Button muteBtn;
    private Button looseBtn;
    private Button prefixBtn;
    private Button lensBtn;
    private Button hdPhotoBtn;
    private LinearLayout zoomStrip;
    private LinearLayout jumpPill;
    private TextView jumpPillText;

    private Camera camera;
    private Camera.Size previewSize;
    private int displayOrientation = 90;
    private boolean useCamera2 = android.os.Build.VERSION.SDK_INT >= 30;
    private cn.tongshi.lookup.core.camera.Camera2ScannerEngine cam2;
    private float cam2MinZoom = 1.0f;
    private float cam2MaxZoom = 5.0f;
    private float cam2CurrentZoom = 1.0f;
    private int cam2FrameW = 1280;
    private int cam2FrameH = 720;
    private volatile byte[] lastCam2Nv21;
    private final List<Integer> backCameraIds = new ArrayList<>();
    private final List<String> backCameraLabels = new ArrayList<>();
    private int backCameraCursor = 0;
    private ZoomSteps zoomSteps = new ZoomSteps(null, 0);
    private int currentZoomIdx = 0;
    private boolean torchOn = false;
    private boolean looseMode = false;
    private boolean soundMuted = false;
    private boolean prefixCheckOn = false;
    private String effectivePrefixes = "";
    private volatile boolean pausedForDialog = false;
    private volatile boolean decodingFrame = false;
    private volatile boolean capturingHd = false;

    // 1A: Pocket / dark-frame exit auto-refocus state
    private int frameCounter = 0;
    private long darkStartAtMs = 0L;
    private boolean wasInDarkPocket = false;
    private final Runnable resumeContinuousFocusRunnable = this::unlockContinuousFocus;

    // 6A: Double-frame consensus + fuzzy-prefix alert cooldown
    private String pendingConsensusCode = "";
    private long pendingConsensusAtMs = 0L;
    private long lastPrefixAlertAtMs = 0L;

    // 4C: Zero-freeze background auto-photo + last matched meter for HD retake / detail jump
    private final ExecutorService photoExec = Executors.newSingleThreadExecutor();
    private long lastMatchedMeterId = -1L;
    private String lastMatchedAsset = "";
    private String lastMatchedAccount = "";
    private String lastMatchedName = "";
    private final Set<String> gpsAttemptedKeys = new HashSet<>();
    private final Runnable hideJumpPillRunnable = () -> {
        if (jumpPill != null) {
            jumpPill.animate().alpha(0f).translationX(dp(24)).setDuration(220)
                    .withEndAction(() -> jumpPill.setVisibility(View.GONE)).start();
        }
    };

    private final AtomicBoolean destroyed = new AtomicBoolean(false);
    private final ExecutorService decoderExec = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile LiveBarcodeDecoder decoder;
    private final Map<String, Long> recentHits = new HashMap<>();
    private ScaleGestureDetector scaleDetector;
    private double pinchStartRatio = 1.0;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        districtId = getIntent().getLongExtra(EXTRA_DISTRICT_ID, -1L);
        districtName = getIntent().getStringExtra(EXTRA_DISTRICT_NAME);
        if (districtName == null) districtName = "";
        db = MeterCheckDb.get(this);
        if (districtId <= 0) {
            Toast.makeText(this, "未指定台区", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        String distPrefix = db.getDistrictPrefixes(districtId);
        String globalPrefix = MeterCheckSettings.getGlobalPrefixes(this);
        effectivePrefixes = !distPrefix.isEmpty() ? distPrefix : globalPrefix;
        prefixCheckOn = (!distPrefix.isEmpty()) || (MeterCheckSettings.isPrefixEnabled(this) && !globalPrefix.isEmpty());
        detectBackLenses();
        decoder = new LiveBarcodeDecoder(new ScanRules(new int[]{22}, true));
        ScanFeedback.warmup(this);
        buildUi();
        refreshStats();

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    private void buildUi() {
        float d = getResources().getDisplayMetrics().density;
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        previewView = new TextureView(this);
        previewView.setSurfaceTextureListener(this);
        root.addView(previewView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        guideView = new GuideOverlayView(this);
        root.addView(guideView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Pinch-to-zoom & tap-to-focus on preview
        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector det) {
                pinchStartRatio = zoomSteps.ratioAt(currentZoomIdx);
                return zoomSteps.supported();
            }
            @Override public boolean onScale(ScaleGestureDetector det) {
                if (!zoomSteps.supported()) return false;
                double next = pinchStartRatio * det.getScaleFactor();
                applyZoomIndex(zoomSteps.closestIndex(next));
                return true;
            }
        });
        guideView.setOnTouchListener((v, ev) -> {
            scaleDetector.onTouchEvent(ev);
            if (ev.getAction() == MotionEvent.ACTION_UP && !scaleDetector.isInProgress()) {
                guideView.showFocusRing(ev.getX(), ev.getY());
                focusAtPoint(ev.getX(), ev.getY());
            }
            return true;
        });

        // Top bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setPadding(dp(12), dp(14), dp(12), dp(8));
        GradientDrawable topBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.argb(215, 0, 0, 0), Color.argb(0, 0, 0, 0)});
        topBar.setBackground(topBg);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        Button closeBtn = pillButton("返回", Color.argb(170, 30, 41, 59));
        closeBtn.setOnClickListener(v -> finish());
        topRow.addView(closeBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));

        statsText = new TextView(this);
        statsText.setTextColor(Color.WHITE);
        statsText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        statsText.setTypeface(null, Typeface.BOLD);
        statsText.setGravity(Gravity.CENTER);
        statsText.setPadding(dp(8), 0, dp(8), 0);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topRow.addView(statsText, stLp);

        Button tailBtn = pillButton("后几位查", Color.rgb(15, 106, 91));
        tailBtn.setOnClickListener(v -> openTailSearchDialog());
        topRow.addView(tailBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));

        topBar.addView(topRow);
        root.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Zoom strip right below guide frame
        zoomStrip = new LinearLayout(this);
        zoomStrip.setOrientation(LinearLayout.HORIZONTAL);
        zoomStrip.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams zLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL);
        zLp.topMargin = Math.round(getResources().getDisplayMetrics().heightPixels * 0.61f);
        root.addView(zoomStrip, zLp);

        // Bottom container: result banner + controls
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(12), dp(8), dp(12), dp(16));
        bottom.setGravity(Gravity.CENTER_HORIZONTAL);

        resultBanner = new LinearLayout(this);
        resultBanner.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable rBg = new GradientDrawable();
        rBg.setColor(Color.argb(235, 18, 28, 26));
        rBg.setCornerRadius(dp(12));
        resultBanner.setBackground(rBg);
        resultBanner.setVisibility(View.INVISIBLE);

        resultBar = new View(this);
        resultBar.setBackgroundColor(Color.rgb(22, 163, 74));
        resultBanner.addView(resultBar, new LinearLayout.LayoutParams(dp(6), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout rTextCol = new LinearLayout(this);
        rTextCol.setOrientation(LinearLayout.VERTICAL);
        rTextCol.setPadding(dp(12), dp(10), dp(12), dp(10));
        resultTitle = new TextView(this);
        resultTitle.setTextColor(Color.WHITE);
        resultTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        resultTitle.setTypeface(null, Typeface.BOLD);
        resultAsset = new TextView(this);
        resultAsset.setTextColor(Color.rgb(226, 232, 240));
        resultAsset.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        resultAsset.setTypeface(Typeface.MONOSPACE);
        resultAsset.setPadding(0, dp(2), 0, dp(2));
        resultSub = new TextView(this);
        resultSub.setTextColor(Color.rgb(186, 230, 215));
        resultSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        rTextCol.addView(resultTitle);
        rTextCol.addView(resultAsset);
        rTextCol.addView(resultSub);
        resultBanner.addView(rTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        hdPhotoBtn = pillButton("高清补拍", Color.argb(190, 15, 106, 91));
        hdPhotoBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        hdPhotoBtn.setVisibility(View.GONE);
        hdPhotoBtn.setOnClickListener(v -> captureHdFollowupPhoto());
        LinearLayout.LayoutParams hdLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        hdLp.gravity = Gravity.CENTER_VERTICAL;
        hdLp.rightMargin = dp(8);
        resultBanner.addView(hdPhotoBtn, hdLp);

        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rbLp.bottomMargin = dp(10);
        bottom.addView(resultBanner, rbLp);

        LinearLayout ctrlRow = new LinearLayout(this);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setGravity(Gravity.CENTER);

        torchBtn = pillButton("补光", Color.argb(190, 30, 41, 59));
        torchBtn.setOnClickListener(v -> toggleTorch());
        ctrlRow.addView(torchBtn, controlLp(d));

        Button refocusBtn = pillButton("↻对焦", Color.argb(190, 30, 41, 59));
        refocusBtn.setOnClickListener(v -> {
            resetContinuousFocus();
            Toast.makeText(this, "已重置连续对焦", Toast.LENGTH_SHORT).show();
        });
        ctrlRow.addView(refocusBtn, controlLp(d));

        muteBtn = pillButton("语音", Color.argb(190, 30, 41, 59));
        muteBtn.setOnClickListener(v -> {
            soundMuted = !soundMuted;
            muteBtn.setText(soundMuted ? "静音" : "语音");
            setPillColor(muteBtn, soundMuted ? Color.rgb(127, 29, 29) : Color.argb(190, 30, 41, 59));
        });
        ctrlRow.addView(muteBtn, controlLp(d));

        prefixBtn = pillButton(prefixCheckOn ? "前缀开" : "前缀关",
                prefixCheckOn ? Color.rgb(15, 106, 91) : Color.argb(190, 30, 41, 59));
        prefixBtn.setOnClickListener(v -> {
            if (!prefixCheckOn && effectivePrefixes.isEmpty()) {
                Toast.makeText(this, "请先在「设置」或台区里填写前缀（如 3730001000000）", Toast.LENGTH_SHORT).show();
                return;
            }
            prefixCheckOn = !prefixCheckOn;
            prefixBtn.setText(prefixCheckOn ? "前缀开" : "前缀关");
            setPillColor(prefixBtn, prefixCheckOn ? Color.rgb(15, 106, 91) : Color.argb(190, 30, 41, 59));
            Toast.makeText(this, prefixCheckOn ? ("已开启前缀拦截：" + effectivePrefixes) : "已临时放行所有前缀", Toast.LENGTH_SHORT).show();
        });
        ctrlRow.addView(prefixBtn, controlLp(d));

        looseBtn = pillButton("22位", Color.argb(190, 30, 41, 59));
        looseBtn.setOnClickListener(v -> {
            looseMode = !looseMode;
            decoder = new LiveBarcodeDecoder(looseMode
                    ? new ScanRules(new int[0], false)
                    : new ScanRules(new int[]{22}, true));
            looseBtn.setText(looseMode ? "全码" : "22位");
            setPillColor(looseBtn, looseMode ? Color.rgb(180, 83, 9) : Color.argb(190, 30, 41, 59));
            Toast.makeText(this, looseMode ? "已兼容非22位条码与二维码" : "已切换为国网22位极速模式", Toast.LENGTH_SHORT).show();
        });
        ctrlRow.addView(looseBtn, controlLp(d));

        bottom.addView(ctrlRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(bottom, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // Sonner-style non-blocking bottom-right match pill -> jumps straight to 电能表速查 detail!
        jumpPill = new LinearLayout(this);
        jumpPill.setOrientation(LinearLayout.HORIZONTAL);
        jumpPill.setGravity(Gravity.CENTER_VERTICAL);
        jumpPill.setPadding(dp(12), dp(9), dp(12), dp(9));
        GradientDrawable jpBg = new GradientDrawable();
        jpBg.setColor(Color.argb(240, 15, 106, 91));
        jpBg.setCornerRadius(dp(22));
        jpBg.setStroke(dp(1), Color.argb(160, 167, 243, 208));
        jumpPill.setBackground(jpBg);
        jumpPill.setElevation(dp(6));
        jumpPill.setVisibility(View.GONE);
        jumpPillText = new TextView(this);
        jumpPillText.setTextColor(Color.WHITE);
        jumpPillText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        jumpPillText.setTypeface(null, Typeface.BOLD);
        jumpPill.addView(jumpPillText);
        jumpPill.setOnClickListener(v -> {
            if (!lastMatchedAsset.isEmpty() || !lastMatchedAccount.isEmpty()) {
                Intent it = new Intent(this, cn.tongshi.lookup.MainActivity.class);
                it.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                it.putExtra(cn.tongshi.lookup.MainActivity.EXTRA_OPEN_ASSET_NO, lastMatchedAsset);
                it.putExtra(cn.tongshi.lookup.MainActivity.EXTRA_OPEN_ACCOUNT_NO, lastMatchedAccount);
                startActivity(it);
            }
        });
        FrameLayout.LayoutParams jpLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
        jpLp.rightMargin = dp(12);
        jpLp.bottomMargin = dp(164);
        root.addView(jumpPill, jpLp);

        setContentView(root);
    }

    private LinearLayout.LayoutParams controlLp(float d) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        lp.leftMargin = Math.round(4 * d);
        lp.rightMargin = Math.round(4 * d);
        return lp;
    }

    private Button pillButton(String label, int color) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        b.setPadding(dp(12), 0, dp(12), 0);
        setPillColor(b, color);
        return b;
    }

    private void setPillColor(Button b, int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(20));
        b.setBackground(g);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void refreshStats() {
        JSONObject st = db.getDistrictStats(districtId);
        int total = st.optInt("total");
        int matched = st.optInt("matched");
        int unv = st.optInt("unverified");
        int unvS = st.optInt("unvSingle");
        int unvT = st.optInt("unvThree");
        int unvP = st.optInt("unvPv");
        int suspect = st.optInt("suspect");
        int extra = st.optInt("extraTotal");
        StringBuilder line2 = new StringBuilder();
        line2.append("已扫 ").append(matched).append('/').append(total);
        if (unv > 0 && (unvS > 0 || unvT > 0 || unvP > 0)) {
            line2.append(" · 剩");
            boolean first = true;
            if (unvS > 0) { line2.append("单").append(unvS); first = false; }
            if (unvT > 0) { if (!first) line2.append('/'); line2.append("三").append(unvT); first = false; }
            if (unvP > 0) { if (!first) line2.append('/'); line2.append("☀").append(unvP); }
        } else {
            if (suspect > 0) line2.append(" · 疑").append(suspect);
            if (extra > 0) line2.append(" · 多").append(extra);
        }
        statsText.setText(clip(districtName, 10) + "\n" + line2);
    }

    private void detectBackLenses() {
        backCameraIds.clear();
        backCameraLabels.clear();
        Map<String, Float> focalById = new HashMap<>();
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            if (cm != null) {
                for (String cid : cm.getCameraIdList()) {
                    CameraCharacteristics cc = cm.getCameraCharacteristics(cid);
                    Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                    if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                        float[] focals = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                        if (focals != null && focals.length > 0) focalById.put(cid, focals[0]);
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            int n = Camera.getNumberOfCameras();
            for (int i = 0; i < n; i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                    backCameraIds.add(i);
                    Float f = focalById.get(String.valueOf(i));
                    String lbl = (i == 0) ? "主摄" : (f != null && f >= 7.5f ? "长焦" : (f != null && f <= 2.6f ? "超广" : "镜" + (i + 1)));
                    backCameraLabels.add(lbl);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void cycleBackCamera() {
        if (backCameraIds.size() < 2 || !previewView.isAvailable()) return;
        backCameraCursor = (backCameraCursor + 1) % backCameraIds.size();
        releaseCamera();
        openCamera(previewView.getSurfaceTexture());
        String lbl = backCameraCursor < backCameraLabels.size() ? backCameraLabels.get(backCameraCursor) : ("#" + (backCameraCursor + 1));
        Toast.makeText(this, "已切至：" + lbl, Toast.LENGTH_SHORT).show();
    }

    private void rebuildZoomChips() {
        zoomStrip.removeAllViews();
        if (useCamera2 && cam2 != null) {
            TextView c2Tag = new TextView(this);
            c2Tag.setText("C2");
            c2Tag.setTextColor(Color.rgb(167, 243, 208));
            c2Tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            c2Tag.setTypeface(null, Typeface.BOLD);
            c2Tag.setPadding(dp(6), dp(3), dp(6), dp(3));
            GradientDrawable tagBg = new GradientDrawable();
            tagBg.setColor(Color.argb(175, 11, 79, 68));
            tagBg.setCornerRadius(dp(12));
            c2Tag.setBackground(tagBg);
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tLp.rightMargin = dp(4);
            zoomStrip.addView(c2Tag, tLp);

            float[] targets = cam2MinZoom <= 0.7f
                    ? new float[]{0.6f, 1.0f, 2.0f, 3.0f, 5.0f}
                    : new float[]{1.0f, 2.0f, 3.0f, 5.0f};
            for (float t : targets) {
                if (t > cam2MaxZoom + 0.1f && t > 1.0f) continue;
                final float zVal = Math.max(cam2MinZoom, Math.min(cam2MaxZoom, t));
                boolean active = Math.abs(cam2CurrentZoom - zVal) < 0.2f;
                Button b = new Button(this);
                b.setAllCaps(false);
                b.setMinWidth(0);
                b.setMinimumWidth(0);
                b.setMinHeight(0);
                b.setMinimumHeight(0);
                b.setText(ZoomSteps.label(zVal));
                b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                b.setTextColor(Color.WHITE);
                b.setPadding(dp(10), 0, dp(10), 0);
                setPillColor(b, active ? Color.rgb(15, 106, 91) : Color.argb(150, 20, 28, 28));
                b.setOnClickListener(v -> {
                    cam2CurrentZoom = zVal;
                    if (cam2 != null) cam2.setZoom(zVal);
                    rebuildZoomChips();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
                lp.leftMargin = dp(2);
                lp.rightMargin = dp(2);
                zoomStrip.addView(b, lp);
            }
            return;
        }
        if (backCameraIds.size() > 1) {
            String lbl = backCameraCursor < backCameraLabels.size() ? backCameraLabels.get(backCameraCursor) : "切镜头";
            lensBtn = new Button(this);
            lensBtn.setAllCaps(false);
            lensBtn.setText("⇄" + lbl);
            lensBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            lensBtn.setTextColor(Color.WHITE);
            lensBtn.setPadding(dp(9), 0, dp(9), 0);
            setPillColor(lensBtn, Color.rgb(30, 64, 175));
            lensBtn.setOnClickListener(v -> cycleBackCamera());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
            lp.rightMargin = dp(6);
            zoomStrip.addView(lensBtn, lp);
        }
        if (!zoomSteps.supported()) return;
        double maxR = zoomSteps.maximum();
        double[] targets = new double[]{1.0, 2.0, 3.0, 5.0};
        Set<Integer> seen = new HashSet<>();
        for (double t : targets) {
            if (t > maxR + 0.15 && t > 1.0) continue;
            final int idx = zoomSteps.closestIndex(t);
            if (!seen.add(idx)) continue;
            double ratio = zoomSteps.ratioAt(idx);
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setText(ZoomSteps.label(ratio));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            b.setTextColor(Color.WHITE);
            b.setPadding(dp(10), 0, dp(10), 0);
            setPillColor(b, idx == currentZoomIdx ? Color.rgb(15, 106, 91) : Color.argb(150, 20, 28, 28));
            b.setOnClickListener(v -> applyZoomIndex(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
            lp.leftMargin = dp(3);
            lp.rightMargin = dp(3);
            zoomStrip.addView(b, lp);
        }
    }

    private void applyZoomIndex(int idx) {
        Camera cam = camera;
        if (cam == null || !zoomSteps.supported()) return;
        try {
            double ratio = zoomSteps.ratioAt(idx);
            Camera.Parameters p = cam.getParameters();
            if (p.isZoomSupported()) {
                p.setZoom(idx);
                // 2A: Reset focus mode cleanly when moving to >=3x tele zoom (avoid stuck macro focus!)
                List<String> fm = p.getSupportedFocusModes();
                if (fm != null) {
                    if (ratio >= 2.8 && fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                        p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                    } else if (fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                        p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                    }
                }
                if (p.getMaxNumFocusAreas() > 0) p.setFocusAreas(null);
                cam.setParameters(p);
                currentZoomIdx = idx;
                rebuildZoomChips();
                cam.cancelAutoFocus();
            }
        } catch (Throwable ignored) {}
    }

    private void toggleTorch() {
        if (useCamera2 && cam2 != null) {
            torchOn = !torchOn;
            cam2.setTorch(torchOn);
            torchBtn.setText(torchOn ? "灯开" : "补光");
            setPillColor(torchBtn, torchOn ? Color.rgb(202, 138, 4) : Color.argb(190, 30, 41, 59));
            return;
        }
        Camera cam = camera;
        if (cam == null) return;
        try {
            Camera.Parameters p = cam.getParameters();
            List<String> modes = p.getSupportedFlashModes();
            if (modes == null || !modes.contains(Camera.Parameters.FLASH_MODE_TORCH)) {
                Toast.makeText(this, "当前设备不支持常亮补光灯", Toast.LENGTH_SHORT).show();
                return;
            }
            torchOn = !torchOn;
            p.setFlashMode(torchOn ? Camera.Parameters.FLASH_MODE_TORCH : Camera.Parameters.FLASH_MODE_OFF);
            cam.setParameters(p);
            torchBtn.setText(torchOn ? "灯开" : "补光");
            setPillColor(torchBtn, torchOn ? Color.rgb(202, 138, 4) : Color.argb(190, 30, 41, 59));
        } catch (Throwable ignored) {}
    }

    /** 1A: Tap-to-focus with metering area + auto-unlock back to continuous AF after 1.5s! */
    private void focusAtPoint(float viewX, float viewY) {
        if (useCamera2 && cam2 != null) {
            if (pausedForDialog || capturingHd) return;
            float vw = Math.max(1f, previewView.getWidth());
            float vh = Math.max(1f, previewView.getHeight());
            cam2.focusAt(viewX / vw, viewY / vh);
            return;
        }
        Camera cam = camera;
        if (cam == null || pausedForDialog || capturingHd) return;
        try {
            ui.removeCallbacks(resumeContinuousFocusRunnable);
            Camera.Parameters p = cam.getParameters();
            int vw = Math.max(1, previewView.getWidth());
            int vh = Math.max(1, previewView.getHeight());
            int cx = Math.max(-900, Math.min(900, Math.round(viewX / vw * 2000f - 1000f)));
            int cy = Math.max(-900, Math.min(900, Math.round(viewY / vh * 2000f - 1000f)));
            android.graphics.Rect areaRect = new android.graphics.Rect(
                    Math.max(-1000, cx - 120), Math.max(-1000, cy - 120),
                    Math.min(1000, cx + 120), Math.min(1000, cy + 120));
            List<Camera.Area> areas = java.util.Collections.singletonList(new Camera.Area(areaRect, 1000));
            if (p.getMaxNumFocusAreas() > 0) p.setFocusAreas(areas);
            if (p.getMaxNumMeteringAreas() > 0) p.setMeteringAreas(areas);
            cam.setParameters(p);
            cam.cancelAutoFocus();
            cam.autoFocus((ok, c) -> ui.postDelayed(resumeContinuousFocusRunnable, 1500));
        } catch (Throwable ignored) {}
    }

    private void unlockContinuousFocus() {
        Camera cam = camera;
        if (cam == null || pausedForDialog || capturingHd) return;
        try {
            cam.cancelAutoFocus();
            Camera.Parameters p = cam.getParameters();
            List<String> fm = p.getSupportedFocusModes();
            if (fm != null && fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            if (p.getMaxNumFocusAreas() > 0) p.setFocusAreas(null);
            cam.setParameters(p);
        } catch (Throwable ignored) {}
    }

    private void resetContinuousFocus() {
        ui.removeCallbacks(resumeContinuousFocusRunnable);
        if (useCamera2 && cam2 != null) {
            cam2.triggerAutoFocusReset();
            return;
        }
        unlockContinuousFocus();
    }

    // ==================== CAMERA LIFECYCLE ====================

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        if (req == REQ_CAMERA && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            if (previewView.isAvailable()) openCamera(previewView.getSurfaceTexture());
        } else {
            Toast.makeText(this, "需要相机权限才能扫码", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera(st);
        }
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
        configurePreviewTransform(w, h);
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        releaseCamera();
        return true;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}

    private boolean gnssWarmupHeld;

    @Override protected void onResume() {
        super.onResume();
        try {
            if (!gnssWarmupHeld && cn.tongshi.lookup.core.location.GnssPrecisionEngine.hasFinePermission(this)) {
                cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this).startWarmup();
                gnssWarmupHeld = true;
            }
        } catch (Throwable ignored) {}
        if (previewView != null && previewView.isAvailable()
                && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && camera == null && (cam2 == null || !cam2.isOpen())) {
            openCamera(previewView.getSurfaceTexture());
        }
    }

    @Override protected void onPause() {
        ui.removeCallbacks(resumeContinuousFocusRunnable);
        ui.removeCallbacks(hideJumpPillRunnable);
        if (gnssWarmupHeld) {
            gnssWarmupHeld = false;
            try { cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this).stopWarmupDelayed(6_000L); } catch (Throwable ignored) {}
        }
        releaseCamera();
        super.onPause();
    }

    @Override protected void onDestroy() {
        destroyed.set(true);
        ui.removeCallbacks(resumeContinuousFocusRunnable);
        ui.removeCallbacks(hideJumpPillRunnable);
        if (gnssWarmupHeld) {
            gnssWarmupHeld = false;
            try { cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this).stopWarmupDelayed(6_000L); } catch (Throwable ignored) {}
        }
        releaseCamera();
        decoderExec.shutdownNow();
        photoExec.shutdownNow();
        super.onDestroy();
    }

    private void openCamera(SurfaceTexture st) {
        if (camera != null || (cam2 != null && cam2.isOpen())) return;
        if (useCamera2) {
            try {
                cam2 = new cn.tongshi.lookup.core.camera.Camera2ScannerEngine(
                        this,
                        new cn.tongshi.lookup.core.camera.Camera2ScannerEngine.FrameCallback() {
                            @Override public void onFrameYuv(byte[] nv21, int width, int height, int sensorOri) {
                                cam2FrameW = width;
                                cam2FrameH = height;
                                displayOrientation = sensorOri;
                                lastCam2Nv21 = nv21;
                                handleYuvFrame(nv21, width, height, sensorOri);
                            }
                            @Override public void onCameraReady(String activeId, float minZ, float maxZ, boolean hasZr) {
                                ui.post(() -> {
                                    cam2MinZoom = minZ;
                                    cam2MaxZoom = Math.min(maxZ, 8.0f);
                                    cam2CurrentZoom = Math.max(minZ, Math.min(cam2MaxZoom, 1.0f));
                                    configurePreviewTransform(previewView.getWidth(), previewView.getHeight());
                                    rebuildZoomChips();
                                    darkStartAtMs = 0L;
                                    wasInDarkPocket = false;
                                });
                            }
                            @Override public void onCameraError(String reason) {
                                ui.post(() -> {
                                    if (destroyed.get()) return;
                                    useCamera2 = false;
                                    releaseCamera();
                                    if (previewView.isAvailable()) openCamera(previewView.getSurfaceTexture());
                                });
                            }
                        });
                cam2.open("", st, previewView.getWidth(), previewView.getHeight());
                return;
            } catch (Throwable ignored) {
                useCamera2 = false;
                releaseCamera();
            }
        }
        try {
            int camId = backCameraIds.isEmpty() ? 0 : backCameraIds.get(Math.min(backCameraCursor, backCameraIds.size() - 1));
            Camera.CameraInfo info = new Camera.CameraInfo();
            camera = Camera.open(camId);
            Camera.getCameraInfo(camId, info);
            int rot = getWindowManager().getDefaultDisplay().getRotation();
            int deg = rot == Surface.ROTATION_90 ? 90 : rot == Surface.ROTATION_180 ? 180 : rot == Surface.ROTATION_270 ? 270 : 0;
            displayOrientation = (info.orientation - deg + 360) % 360;
            camera.setDisplayOrientation(displayOrientation);

            Camera.Parameters params = camera.getParameters();
            // 4C: Prefer 1920x1080 preview for razor-sharp barcode decoding + crisp zero-freeze auto-photo!
            previewSize = chooseBestPreviewSize(params.getSupportedPreviewSizes(), 1920, 1080);
            if (previewSize != null) params.setPreviewSize(previewSize.width, previewSize.height);
            List<String> focus = params.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            } else if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            } else if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
            }
            if (params.isZoomSupported()) {
                zoomSteps = new ZoomSteps(params.getZoomRatios(), params.getMaxZoom());
                currentZoomIdx = zoomSteps.closestIndex(1.0);
                params.setZoom(currentZoomIdx);
            }
            camera.setParameters(params);
            camera.setPreviewTexture(st);
            configurePreviewTransform(previewView.getWidth(), previewView.getHeight());
            updateDecoderRoi();

            camera.setPreviewCallback(this::onPreviewFrame);
            camera.startPreview();
            rebuildZoomChips();
            darkStartAtMs = 0L;
            wasInDarkPocket = false;
        } catch (Throwable e) {
            Toast.makeText(this, "打开相机失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            releaseCamera();
        }
    }

    private void releaseCamera() {
        if (cam2 != null) {
            try { cam2.shutdown(); } catch (Throwable ignored) {}
            cam2 = null;
        }
        Camera cam = camera;
        camera = null;
        torchOn = false;
        if (cam != null) {
            try { cam.setPreviewCallback(null); } catch (Throwable ignored) {}
            try { cam.stopPreview(); } catch (Throwable ignored) {}
            try { cam.release(); } catch (Throwable ignored) {}
        }
    }

    private void configurePreviewTransform(int vw, int vh) {
        int rawW = (useCamera2 && cam2 != null) ? cam2FrameW : (previewSize != null ? previewSize.width : 0);
        int rawH = (useCamera2 && cam2 != null) ? cam2FrameH : (previewSize != null ? previewSize.height : 0);
        if (rawW <= 0 || rawH <= 0 || vw <= 0 || vh <= 0) return;
        boolean portrait = displayOrientation == 90 || displayOrientation == 270;
        float pw = portrait ? rawH : rawW;
        float ph = portrait ? rawW : rawH;
        float scale = Math.max(vw / pw, vh / ph);
        float scaledW = pw * scale;
        float scaledH = ph * scale;
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.setScale(scaledW / vw, scaledH / vh, vw / 2f, vh / 2f);
        previewView.setTransform(m);
        updateDecoderRoi();
    }

    private void updateDecoderRoi() {
        int rawW = (useCamera2 && cam2 != null) ? cam2FrameW : (previewSize != null ? previewSize.width : 0);
        int rawH = (useCamera2 && cam2 != null) ? cam2FrameH : (previewSize != null ? previewSize.height : 0);
        if (rawW <= 0 || rawH <= 0 || previewView.getWidth() <= 0 || previewView.getHeight() <= 0) return;
        int[] roi = LiveBarcodeDecoder.roiForPreview(
                rawW, rawH, displayOrientation,
                previewView.getWidth(), previewView.getHeight(), getResources().getDisplayMetrics().density);
        if (decoder != null) decoder.setRegion(roi);
    }

    private Camera.Size chooseBestPreviewSize(List<Camera.Size> sizes, int targetW, int targetH) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = sizes.get(0);
        int bestScore = Integer.MAX_VALUE;
        for (Camera.Size s : sizes) {
            if (s.width < 640 || s.width > 1920) continue;
            int score = Math.abs(s.width - targetW) + Math.abs(s.height - targetH);
            if (score < bestScore) { bestScore = score; best = s; }
        }
        return best;
    }

    private void onPreviewFrame(byte[] data, Camera cam) {
        if (previewSize == null) return;
        handleYuvFrame(data, previewSize.width, previewSize.height, displayOrientation);
    }

    private void handleYuvFrame(byte[] data, final int w, final int h, final int ori) {
        if (pausedForDialog || capturingHd || decodingFrame || destroyed.get() || data == null || w <= 0 || h <= 0) return;
        decodingFrame = true;
        final byte[] copy = data.clone();
        final LiveBarcodeDecoder activeDecoder = decoder;
        final boolean checkPocket = (++frameCounter % 5 == 0);
        decoderExec.execute(() -> {
            try {
                if (activeDecoder == null || pausedForDialog || destroyed.get()) return;
                // 1A: Pocket/dark-box exit auto-refocus detector (zero battery overhead, sampled Y-plane)
                if (checkPocket) {
                    int avgLuma = sampleAvgLuma(copy, w, h);
                    long nowMs = SystemClock.uptimeMillis();
                    if (avgLuma < 18) {
                        if (darkStartAtMs == 0L) darkStartAtMs = nowMs;
                        else if (nowMs - darkStartAtMs >= 1500L) wasInDarkPocket = true;
                    } else {
                        if (wasInDarkPocket && avgLuma > 45) {
                            wasInDarkPocket = false;
                            darkStartAtMs = 0L;
                            ui.post(this::resetContinuousFocus);
                        } else if (avgLuma > 35) {
                            darkStartAtMs = 0L;
                        }
                    }
                }
                String code = activeDecoder.decode(copy, w, h, ori, false, () -> destroyed.get() || pausedForDialog);
                if (code != null && !code.trim().isEmpty()) {
                    final String trimmed = code.trim();
                    ui.post(() -> onCandidateDecoded(trimmed, copy, w, h, ori));
                }
            } finally {
                decodingFrame = false;
            }
        });
    }

    private static int sampleAvgLuma(byte[] yuv, int w, int h) {
        int len = Math.min(w * h, yuv.length);
        if (len <= 0) return 128;
        int step = Math.max(1, len / 256);
        long sum = 0;
        int cnt = 0;
        for (int i = 0; i < len; i += step) {
            sum += (yuv[i] & 0xFF);
            cnt++;
        }
        return cnt == 0 ? 128 : (int) (sum / cnt);
    }

    private void onCandidateDecoded(String rawCode, byte[] frameNv21, int fw, int fh, int ori) {
        if (pausedForDialog || destroyed.get()) return;
        // 6A: Double-frame consensus kills partial/garbled 1D reads!
        if (MeterCheckSettings.isDoubleFrameEnabled(this) && !looseMode) {
            long now = SystemClock.uptimeMillis();
            if (!rawCode.equals(pendingConsensusCode) || (now - pendingConsensusAtMs) > 700L) {
                pendingConsensusCode = rawCode;
                pendingConsensusAtMs = now;
                return;
            }
            pendingConsensusCode = "";
        }
        handleBarcode(rawCode, frameNv21, fw, fh, ori);
    }

    // ==================== MATCH HANDLING ====================

    private void handleBarcode(String rawCode, byte[] frameNv21, int fw, int fh, int ori) {
        if (pausedForDialog || destroyed.get()) return;
        String asset = AssetNoRules.extractBarcodeAssetNo(rawCode);
        long now = System.currentTimeMillis();

        // 6A: Asset prefix whitelist check BEFORE saving to DB (rejects garbled codes -> speaks "条码模糊")!
        if (prefixCheckOn && !effectivePrefixes.isEmpty() && !looseMode) {
            if (!MeterCheckSettings.matchesPrefixList(effectivePrefixes, asset)) {
                if (now - lastPrefixAlertAtMs >= 1500L) {
                    lastPrefixAlertAtMs = now;
                    showBanner(Color.rgb(180, 83, 9), "⚠ 条码模糊 / 前缀不符（未录入）",
                            asset.isEmpty() ? rawCode : AssetNoRules.formatGrouped(asset),
                            "允许前缀：" + effectivePrefixes + "（可点下方「前缀开」临时放行）");
                    if (hdPhotoBtn != null) hdPhotoBtn.setVisibility(View.GONE);
                    if (!soundMuted) ScanFeedback.play(this, ScanFeedback.KIND_EXTRA, "条码模糊");
                }
                return;
            }
        }

        int cooldown = MeterCheckSettings.getCooldownMs(this);
        Long last = recentHits.get(asset);
        if (last != null && now - last < cooldown) return;
        recentHits.put(asset, now);

        int fuzzyDist = MeterCheckSettings.getFuzzyDistance(this);
        JSONObject res = db.verifyScan(districtId, rawCode, fuzzyDist, true);
        String type = res.optString("resultType", "EXTRA");
        refreshStats();

        if (MeterCheckDb.MATCH_EXACT.equals(type)) {
            long mid = res.optLong("meterId", -1L);
            String cust = res.optString("customerName");
            String acc = res.optString("accountNo");
            String boxNo = res.optString("boxAssetNo");
            String phaseZh = AssetNoRules.phaseLabelZh(res.optString("meterPhase"));
            boolean isPv = res.optBoolean("isPv", false);
            String typeTags = (phaseZh.isEmpty() ? "" : " [" + phaseZh + "]") + (isPv ? " [☀光伏]" : "");
            String msg = res.optString("message", "本台区 · 核对成功");
            showBanner(isPv ? Color.rgb(234, 88, 12) : Color.rgb(22, 163, 74),
                    "✓ " + msg + typeTags + (cust.isEmpty() ? "" : " · " + cust),
                    AssetNoRules.formatGrouped(asset),
                    formatSub(acc, res.optString("address")));
            lastMatchedMeterId = mid;
            lastMatchedAsset = asset;
            lastMatchedAccount = acc;
            lastMatchedName = cust;
            if (hdPhotoBtn != null) hdPhotoBtn.setVisibility(mid > 0 ? View.VISIBLE : View.GONE);

            // 5A: Custom TTS voice broadcast (e.g., "朱西红，单相表")
            String speak = MeterCheckSettings.buildTtsSpeech(this, res);
            if (!soundMuted) ScanFeedback.play(this, ScanFeedback.KIND_OK, speak);

            // 4C: Instant zero-freeze auto-photo directly from live NV21 frame!
            if (MeterCheckSettings.isAutoPhotoEnabled(this) && frameNv21 != null && mid > 0) {
                saveAutoFramePhotoAsync(frameNv21, fw, fh, ori, mid, asset, acc, cust, phaseZh + (isPv ? " 光伏" : ""));
            }
            // Auto-record GPS straight into 电能表速查 box_locations!
            if (MeterCheckSettings.isAutoGpsEnabled(this)) {
                recordAutoGpsToLookupAsync(asset, boxNo);
            }
            // Non-blocking bottom-right Sonner-style match pill -> jump to 电能表速查 detail!
            if (MeterCheckSettings.isShowJumpPill(this)) {
                showJumpPill("✓ 已匹配" + (cust.isEmpty() ? "" : " · " + clip(cust, 6)) + " · 速查详情 ›");
            }
        } else if (MeterCheckDb.MATCH_DUPLICATE.equals(type)) {
            long mid = res.optLong("meterId", -1L);
            String cust = res.optString("customerName");
            String acc = res.optString("accountNo");
            String phaseZh = AssetNoRules.phaseLabelZh(res.optString("meterPhase"));
            boolean isPv = res.optBoolean("isPv", false);
            String typeTags = (phaseZh.isEmpty() ? "" : " [" + phaseZh + "]") + (isPv ? " [☀光伏]" : "");
            String tStr = new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date(res.optLong("prevVerifiedAt")));
            showBanner(Color.rgb(37, 99, 235), "↺ 已核对过" + typeTags,
                    AssetNoRules.formatGrouped(asset),
                    "上次核对：" + tStr + " · " + formatSub(acc, res.optString("address")));
            lastMatchedMeterId = mid;
            lastMatchedAsset = asset;
            lastMatchedAccount = acc;
            lastMatchedName = cust;
            if (hdPhotoBtn != null) hdPhotoBtn.setVisibility(mid > 0 ? View.VISIBLE : View.GONE);
            if (!soundMuted) ScanFeedback.play(this, ScanFeedback.KIND_DUP, "已扫过");
            if (MeterCheckSettings.isShowJumpPill(this)) {
                showJumpPill("↺ 已扫过" + (cust.isEmpty() ? "" : " · " + clip(cust, 6)) + " · 速查详情 ›");
            }
        } else if (MeterCheckDb.MATCH_FUZZY_PENDING.equals(type)) {
            if (hdPhotoBtn != null) hdPhotoBtn.setVisibility(View.GONE);
            showBanner(Color.rgb(217, 119, 6), "? 疑似 OCR 误差，请核对屏幕",
                    AssetNoRules.formatGrouped(asset), "发现仅差 1~2 位的台账记录");
            if (!soundMuted) ScanFeedback.play(this, ScanFeedback.KIND_SUSPECT, "疑似匹配，请查看屏幕");
            pausedForDialog = true;
            showFuzzyDialog(asset, res.optJSONArray("candidates"));
        } else if (MeterCheckDb.MATCH_OTHER_DISTRICT.equals(type)) {
            if (hdPhotoBtn != null) hdPhotoBtn.setVisibility(View.GONE);
            String srcName = res.optString("sourceDistrictName");
            showBanner(Color.rgb(234, 88, 12), "⚠ 串台区 · 属【" + srcName + "】",
                    AssetNoRules.formatGrouped(asset),
                    formatSub(res.optString("sourceAccountNo"), res.optString("sourceAddress")));
            if (!soundMuted) ScanFeedback.play(this, ScanFeedback.KIND_CROSS, "串台区");
        } else {
            if (hdPhotoBtn != null) hdPhotoBtn.setVisibility(View.GONE);
            showBanner(Color.rgb(220, 38, 38), "✕ 不在本台区（多出/盘盈）",
                    AssetNoRules.formatGrouped(asset), "已记入【多出与串台区】列表");
            if (!soundMuted) ScanFeedback.play(this, ScanFeedback.KIND_EXTRA, "不在台区");
        }
    }

    private void showJumpPill(String text) {
        if (jumpPill == null) return;
        ui.removeCallbacks(hideJumpPillRunnable);
        jumpPillText.setText(text);
        jumpPill.setVisibility(View.VISIBLE);
        jumpPill.setAlpha(0f);
        jumpPill.setTranslationX(dp(24));
        jumpPill.animate().alpha(1f).translationX(0f).setDuration(180).start();
        ui.postDelayed(hideJumpPillRunnable, 4200);
    }

    private void saveAutoFramePhotoAsync(final byte[] nv21, final int fw, final int fh, final int ori,
                                         final long meterId, final String asset, final String acc,
                                         final String cust, final String extraTag) {
        photoExec.execute(() -> {
            try {
                File dir = new File(getFilesDir(), "mc-photos");
                if (!dir.exists()) dir.mkdirs();
                String outName = "auto_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14) + ".jpg";
                File dest = new File(dir, outName);
                String tag = (cust == null || cust.isEmpty() ? "" : cust + " ") + (extraTag == null ? "" : extraTag);
                McPhotoWatermark.stampNv21AndSave(nv21, fw, fh, ori, dest, districtName, asset, acc, tag.trim());
                db.appendMeterPhoto(meterId, outName);
            } catch (Throwable ignored) {}
        });
    }

    /** 4C: Manual high-res follow-up photo via camera.takePicture(). */
    private void captureHdFollowupPhoto() {
        if (useCamera2 && cam2 != null) {
            final byte[] snap = lastCam2Nv21;
            if (snap == null || lastMatchedMeterId <= 0) return;
            final byte[] copy = snap.clone();
            final long mid = lastMatchedMeterId;
            final int fw = cam2FrameW, fh = cam2FrameH, ori = displayOrientation;
            final String asset = lastMatchedAsset, acc = lastMatchedAccount, cust = lastMatchedName;
            photoExec.execute(() -> {
                try {
                    File dir = new File(getFilesDir(), "mc-photos");
                    if (!dir.exists()) dir.mkdirs();
                    String outName = "hd_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14) + ".jpg";
                    McPhotoWatermark.stampNv21AndSave(copy, fw, fh, ori, new File(dir, outName),
                            districtName, asset, acc, (cust == null || cust.isEmpty() ? "" : cust + " ") + "C2补拍");
                    db.appendMeterPhoto(mid, outName);
                    ui.post(() -> Toast.makeText(this, "已保存 C2 补拍照", Toast.LENGTH_SHORT).show());
                } catch (Throwable ignored) {}
            });
            return;
        }
        Camera cam = camera;
        if (cam == null || capturingHd || lastMatchedMeterId <= 0) return;
        capturingHd = true;
        final long mid = lastMatchedMeterId;
        final String asset = lastMatchedAsset, acc = lastMatchedAccount, cust = lastMatchedName;
        try {
            cam.takePicture(null, null, (data, c) -> {
                photoExec.execute(() -> {
                    try {
                        File tmp = new File(getCacheDir(), "mc-tmp/hd_" + System.currentTimeMillis() + ".jpg");
                        if (tmp.getParentFile() != null && !tmp.getParentFile().exists()) tmp.getParentFile().mkdirs();
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) { fos.write(data); }
                        File dir = new File(getFilesDir(), "mc-photos");
                        if (!dir.exists()) dir.mkdirs();
                        String outName = "hd_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14) + ".jpg";
                        McPhotoWatermark.stampAndSave(tmp, new File(dir, outName), districtName, asset, acc,
                                (cust == null || cust.isEmpty() ? "" : cust + " ") + "高清补拍");
                        tmp.delete();
                        db.appendMeterPhoto(mid, outName);
                        ui.post(() -> Toast.makeText(this, "已保存高清补拍照", Toast.LENGTH_SHORT).show());
                    } catch (Throwable ignored) {}
                });
                ui.post(() -> {
                    capturingHd = false;
                    try { if (camera != null) camera.startPreview(); } catch (Throwable ignored) {}
                });
            });
        } catch (Throwable e) {
            capturingHd = false;
            Toast.makeText(this, "补拍失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /** Saves GPS straight into 电能表速查's shared `box_locations` table + triggers background Nutstore sync! */
    private void recordAutoGpsToLookupAsync(final String asset, final String rawBoxAsset) {
        if (!cn.tongshi.lookup.core.location.GnssPrecisionEngine.hasFinePermission(this)) {
            cn.tongshi.lookup.AppLogger.w(cn.tongshi.lookup.AppLogger.CAT_GPS, "核表自动定位跳过：未授予确切位置权限");
            return;
        }
        final cn.tongshi.lookup.DataStore ds = cn.tongshi.lookup.MainActivity.getActiveDataStore();
        if (ds == null) return;
        String resolvedBox = rawBoxAsset == null ? "" : rawBoxAsset.trim();
        if (resolvedBox.isEmpty()) resolvedBox = ds.findBoxAssetByMeterAsset(asset);
        final String boxKey = resolvedBox;
        final String locKey = !resolvedBox.isEmpty() ? resolvedBox : ("meter:" + asset);
        if (!gpsAttemptedKeys.add(locKey)) return;

        cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this)
                .acquireAutoScanFix(8000L, 45f, 65f, new cn.tongshi.lookup.core.location.GnssPrecisionEngine.AutoScanCallback() {
                    @Override public void onFix(double lat, double lng, double accuracy, String source, long elapsedMs, boolean isUpgrade) {
                        persistAutoGps(ds, asset, boxKey, locKey, lat, lng, accuracy, source, elapsedMs, isUpgrade);
                    }
                    @Override public void onFail(String code, String reason, long elapsedMs) {
                        cn.tongshi.lookup.AppLogger.w(cn.tongshi.lookup.AppLogger.CAT_GPS,
                                "核表自动定位失败 key=" + cn.tongshi.lookup.AppLogger.mask(locKey)
                                        + " code=" + code + " ms=" + elapsedMs + " reason=" + reason);
                    }
                });
    }

    private void persistAutoGps(final cn.tongshi.lookup.DataStore ds, final String asset,
                                final String boxKey, final String locKey,
                                final double lat, final double lng, final double acc,
                                final String source, final long elapsedMs, final boolean isUpgrade) {
        final String amapKey = cn.tongshi.lookup.AppSettings.amapWebKey(this);
        final String author = cn.tongshi.lookup.AppSettings.webDavAuthor(this);
        final String srcTag = "network".equalsIgnoreCase(source) ? "auto_net" : "auto";
        photoExec.execute(() -> {
            String label = districtName;
            if (cn.tongshi.lookup.AmapService.isValidKeyFormat(amapKey)) {
                try {
                    double[] gcj = cn.tongshi.lookup.CoordTransform.wgs84ToGcj02(lat, lng);
                    String geo = cn.tongshi.lookup.AmapService.reverseGeocode(amapKey, gcj[0], gcj[1]);
                    if (!geo.isEmpty()) label = geo;
                } catch (Throwable ignored) {}
            }
            try {
                org.json.JSONObject res = ds.saveAutoScanLocation(locKey, "", asset, lat, lng, acc, label, author, srcTag);
                ds.recordScanFootprint(asset, boxKey, author);
                boolean saved = res != null && res.optBoolean("saved", false);
                cn.tongshi.lookup.AppLogger.i(cn.tongshi.lookup.AppLogger.CAT_GPS,
                        "核表自动定位" + (saved ? (isUpgrade ? "升精" : "已保存") : ("跳过(" + (res != null ? res.optString("reason", "unchanged") : "-") + ")"))
                                + " key=" + cn.tongshi.lookup.AppLogger.mask(locKey)
                                + " src=" + source + " acc=±" + Math.round(acc) + "m ms=" + elapsedMs);
                cn.tongshi.lookup.MainActivity.triggerTeamSyncIfActive();
            } catch (Throwable e) {
                cn.tongshi.lookup.AppLogger.e(cn.tongshi.lookup.AppLogger.CAT_GPS, "核表保存定位异常", e);
            }
        });
    }

    private void showBanner(int barColor, String title, String asset, String sub) {
        resultBanner.setVisibility(View.VISIBLE);
        resultBar.setBackgroundColor(barColor);
        resultTitle.setText(title);
        resultAsset.setText(asset);
        resultSub.setText(sub);
    }

    private String formatSub(String acc, String addr) {
        String a = acc == null || acc.isEmpty() ? "" : "户号 " + acc;
        String d = addr == null || addr.isEmpty() ? "" : addr;
        if (!a.isEmpty() && !d.isEmpty()) return a + " · " + d;
        return !a.isEmpty() ? a : (!d.isEmpty() ? d : "无附加户号地址");
    }

    private void showFuzzyDialog(final String scanned, JSONArray cands) {
        if (cands == null || cands.length() == 0) {
            pausedForDialog = false;
            return;
        }
        final JSONObject cand = cands.optJSONObject(0);
        final long meterId = cand.optLong("meterId");
        String ledgerNo = cand.optString("assetNo");
        String cropName = cand.optString("cropPath");
        int[] diffs = AssetNoRules.parseIntCsv(cand.optString("diffPositions"));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));

        TextView hint = new TextView(this);
        hint.setText("实扫条码与台账只差 " + cand.optInt("distance", 1) + " 位，很可能是拍照导入 OCR 误认。请对照原图确认：");
        hint.setTextColor(Color.rgb(51, 65, 85));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        box.addView(hint);

        if (cropName != null && !cropName.isEmpty()) {
            File cf = new File(new File(getFilesDir(), "mc-crops"), cropName);
            if (cf.isFile()) {
                Bitmap bmp = BitmapFactory.decodeFile(cf.getAbsolutePath());
                if (bmp != null) {
                    TextView cropLabel = new TextView(this);
                    cropLabel.setText("导入时原图切片：");
                    cropLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                    cropLabel.setTextColor(Color.rgb(100, 116, 139));
                    cropLabel.setPadding(0, dp(10), 0, dp(4));
                    box.addView(cropLabel);
                    ImageView iv = new ImageView(this);
                    iv.setImageBitmap(bmp);
                    iv.setAdjustViewBounds(true);
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    iv.setBackgroundColor(Color.rgb(241, 245, 249));
                    iv.setPadding(dp(4), dp(4), dp(4), dp(4));
                    box.addView(iv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)));
                }
            }
        }

        TextView l1 = new TextView(this);
        l1.setText("台账识别值（红底为差异位）：");
        l1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        l1.setTextColor(Color.rgb(100, 116, 139));
        l1.setPadding(0, dp(10), 0, dp(2));
        box.addView(l1);

        TextView ledgerTv = new TextView(this);
        ledgerTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        ledgerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        ledgerTv.setText(highlightDiffs(ledgerNo, diffs));
        box.addView(ledgerTv);

        TextView l2 = new TextView(this);
        l2.setText("现场实扫真值：");
        l2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        l2.setTextColor(Color.rgb(100, 116, 139));
        l2.setPadding(0, dp(8), 0, dp(2));
        box.addView(l2);

        TextView scanTv = new TextView(this);
        scanTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        scanTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        scanTv.setTextColor(Color.rgb(15, 106, 91));
        scanTv.setText(AssetNoRules.formatGrouped(scanned));
        box.addView(scanTv);

        TextView meta = new TextView(this);
        meta.setText(formatSub(cand.optString("accountNo"), cand.optString("address")));
        meta.setTextColor(Color.rgb(71, 85, 105));
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        meta.setPadding(0, dp(8), 0, dp(4));
        box.addView(meta);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("疑似匹配确认")
                .setView(sv)
                .setCancelable(false)
                .setPositiveButton("是同一块，修正并核对", (d, w) -> {
                    db.confirmFuzzyMatch(districtId, scanned, meterId);
                    refreshStats();
                    showBanner(Color.rgb(22, 163, 74), "✓ 已修正台账并核对成功",
                            AssetNoRules.formatGrouped(scanned), "已保留原 OCR 值留痕");
                    if (!soundMuted) ScanFeedback.play(this, ScanFeedback.KIND_OK, "已确认");
                    pausedForDialog = false;
                })
                .setNegativeButton("不是，记为盘外", (d, w) -> {
                    JSONObject r = db.rejectFuzzyMatch(districtId, scanned);
                    refreshStats();
                    boolean cross = MeterCheckDb.MATCH_OTHER_DISTRICT.equals(r.optString("resultType"));
                    showBanner(cross ? Color.rgb(234, 88, 12) : Color.rgb(220, 38, 38),
                            cross ? "⚠ 串台区 · 属【" + r.optString("sourceDistrictName") + "】" : "✕ 不在本台区（多出）",
                            AssetNoRules.formatGrouped(scanned), "已按你的确认分类记录");
                    pausedForDialog = false;
                })
                .setNeutralButton("稍后再判", (d, w) -> pausedForDialog = false)
                .create();
        dlg.show();
    }

    private CharSequence highlightDiffs(String asset, int[] diffPos) {
        StringBuilder grouped = new StringBuilder();
        boolean[] mark = new boolean[asset.length()];
        for (int idx : diffPos) if (idx >= 0 && idx < mark.length) mark[idx] = true;
        SpannableStringBuilder ssb = new SpannableStringBuilder();
        for (int i = 0; i < asset.length(); i++) {
            if (asset.length() == 22 && (i == 4 || i == 8 || i == 12 || i == 16 || i == 20)) {
                ssb.append(' ');
            }
            int start = ssb.length();
            ssb.append(asset.charAt(i));
            if (mark[i]) {
                ssb.setSpan(new BackgroundColorSpan(Color.rgb(254, 202, 202)), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ssb.setSpan(new ForegroundColorSpan(Color.rgb(185, 28, 28)), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return ssb;
    }

    private void openTailSearchDialog() {
        pausedForDialog = true;
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(16), dp(12), dp(16), dp(8));

        final EditText input = new EditText(this);
        input.setHint("输入后4~6位 / 户名俗称 / 户号 / 地址 / 表箱号");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        wrap.addView(input);

        final LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(this);
        sv.addView(listBox);
        wrap.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260)));

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("快速查找 · 手录 / 偏远免扫")
                .setView(wrap)
                .setNegativeButton("关闭", (d, w) -> pausedForDialog = false)
                .create();
        dlg.setOnDismissListener(d -> pausedForDialog = false);

        final Runnable render = () -> {
            listBox.removeAllViews();
            String q = input.getText().toString().trim();
            JSONArray arr = db.queryMeters(districtId, "all", q);
            int max = Math.min(20, arr.length());
            if (max == 0) {
                TextView empty = new TextView(this);
                empty.setText("未找到匹配电表");
                empty.setPadding(dp(8), dp(16), dp(8), dp(16));
                empty.setTextColor(Color.rgb(100, 116, 139));
                listBox.addView(empty);
                return;
            }
            for (int i = 0; i < max; i++) {
                final JSONObject m = arr.optJSONObject(i);
                final long mid = m.optLong("id");
                final String asset = m.optString("assetNo");
                final String cust = m.optString("customerName");
                final String st = m.optString("status");
                final boolean done = MeterCheckDb.STATUS_MATCHED.equals(st);
                final boolean skipped = MeterCheckDb.STATUS_SKIPPED.equals(st);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(8), dp(10), dp(8), dp(10));
                row.setBackgroundColor(done ? Color.rgb(240, 253, 244) : (skipped ? Color.rgb(238, 242, 255) : Color.WHITE));

                TextView t1 = new TextView(this);
                String prefix = done ? "✓ " : (skipped ? "↷[免扫] " : "○ ");
                String phZh = AssetNoRules.phaseLabelZh(m.optString("meterPhase"));
                String tagStr = (phZh.isEmpty() ? "" : " [" + phZh + "]") + (m.optBoolean("isPv", false) ? " [☀光伏]" : "");
                t1.setText(prefix + AssetNoRules.formatGrouped(asset) + tagStr);
                t1.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                t1.setTextColor(done ? Color.rgb(21, 128, 61) : (skipped ? Color.rgb(67, 56, 202) : Color.rgb(15, 23, 42)));
                TextView t2 = new TextView(this);
                t2.setText((cust.isEmpty() ? "" : cust + " · ") + formatSub(m.optString("accountNo"), m.optString("address")));
                t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                t2.setTextColor(Color.rgb(100, 116, 139));
                row.addView(t1);
                row.addView(t2);
                if (!done) {
                    LinearLayout actRow = new LinearLayout(this);
                    actRow.setOrientation(LinearLayout.HORIZONTAL);
                    actRow.setPadding(0, dp(6), 0, 0);
                    Button bMan = pillButton("手录核对", Color.rgb(15, 106, 91));
                    bMan.setOnClickListener(v -> {
                        db.manualVerifyMeter(districtId, mid, "条码破损手录");
                        refreshStats();
                        showBanner(Color.rgb(22, 163, 74), "✓ 已手录核对（条码破损）",
                                AssetNoRules.formatGrouped(asset),
                                (cust.isEmpty() ? "" : cust + " · ") + formatSub(m.optString("accountNo"), m.optString("address")));
                        if (!soundMuted) ScanFeedback.play(this, ScanFeedback.KIND_OK, "手录核对");
                        dlg.dismiss();
                    });
                    Button bSkip = pillButton(skipped ? "已是免扫" : "标偏远免扫", Color.rgb(79, 70, 229));
                    bSkip.setOnClickListener(v -> {
                        JSONArray ids = new JSONArray();
                        ids.put(mid);
                        db.batchSkipMeters(districtId, ids, "偏远未去", "");
                        refreshStats();
                        showBanner(Color.rgb(79, 70, 229), "↷ 已标记偏远免扫（未赴现场）",
                                AssetNoRules.formatGrouped(asset),
                                (cust.isEmpty() ? "" : cust + " · ") + formatSub(m.optString("accountNo"), m.optString("address")));
                        dlg.dismiss();
                    });
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, dp(32), 1f);
                    blp.rightMargin = dp(6);
                    actRow.addView(bMan, blp);
                    actRow.addView(bSkip, new LinearLayout.LayoutParams(0, dp(32), 1f));
                    row.addView(actRow);
                }
                listBox.addView(row);
                View sep = new View(this);
                sep.setBackgroundColor(Color.rgb(226, 232, 240));
                listBox.addView(sep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
            }
        };
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { render.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        dlg.show();
        render.run();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** Crisp wide horizontal guide overlay tailored for 22-digit Code 128 meter labels. */
    private static final class GuideOverlayView extends View {
        private final Paint dimPaint = new Paint();
        private final Paint clearPaint = new Paint();
        private final Paint cornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float ringX = -1f, ringY = -1f;
        private long ringUntilMs = 0L;

        GuideOverlayView(android.content.Context ctx) {
            super(ctx);
            setLayerType(LAYER_TYPE_HARDWARE, null);
            dimPaint.setColor(Color.argb(135, 0, 0, 0));
            clearPaint.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
            cornerPaint.setColor(Color.rgb(52, 211, 153));
            cornerPaint.setStyle(Paint.Style.STROKE);
            cornerPaint.setStrokeWidth(3.5f * ctx.getResources().getDisplayMetrics().density);
            linePaint.setColor(Color.argb(200, 52, 211, 153));
            linePaint.setStrokeWidth(1.8f * ctx.getResources().getDisplayMetrics().density);
            ringPaint.setColor(Color.rgb(94, 234, 212));
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(2.5f * ctx.getResources().getDisplayMetrics().density);
            tipPaint.setColor(Color.WHITE);
            tipPaint.setTextSize(13f * ctx.getResources().getDisplayMetrics().scaledDensity);
            tipPaint.setTextAlign(Paint.Align.CENTER);
        }

        void showFocusRing(float x, float y) {
            ringX = x;
            ringY = y;
            ringUntilMs = SystemClock.uptimeMillis() + 900L;
            invalidate();
            postDelayed(this::invalidate, 920L);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float d = getResources().getDisplayMetrics().density;
            int w = getWidth(), h = getHeight();
            float half = LiveBarcodeDecoder.guideHalfHeight(h, d);
            RectF rect = new RectF(
                    LiveBarcodeDecoder.GUIDE_SIDE_MARGIN * w,
                    LiveBarcodeDecoder.GUIDE_CENTER_Y * h - half,
                    (1f - LiveBarcodeDecoder.GUIDE_SIDE_MARGIN) * w,
                    LiveBarcodeDecoder.GUIDE_CENTER_Y * h + half);
            canvas.drawRect(0, 0, w, h, dimPaint);
            canvas.drawRoundRect(rect, 10 * d, 10 * d, clearPaint);

            float len = 24 * d;
            // 4 corners
            canvas.drawLine(rect.left, rect.top + len, rect.left, rect.top, cornerPaint);
            canvas.drawLine(rect.left, rect.top, rect.left + len, rect.top, cornerPaint);
            canvas.drawLine(rect.right - len, rect.top, rect.right, rect.top, cornerPaint);
            canvas.drawLine(rect.right, rect.top, rect.right, rect.top + len, cornerPaint);
            canvas.drawLine(rect.left, rect.bottom - len, rect.left, rect.bottom, cornerPaint);
            canvas.drawLine(rect.left, rect.bottom, rect.left + len, rect.bottom, cornerPaint);
            canvas.drawLine(rect.right - len, rect.bottom, rect.right, rect.bottom, cornerPaint);
            canvas.drawLine(rect.right, rect.bottom, rect.right, rect.bottom - len, cornerPaint);

            float midY = rect.centerY();
            canvas.drawLine(rect.left + 12 * d, midY, rect.right - 12 * d, midY, linePaint);
            canvas.drawText("将电表 22 位一维条码横放在框内（点击对焦 / 双指放大）", w / 2f, rect.top - 14 * d, tipPaint);
            if (ringX >= 0f && SystemClock.uptimeMillis() < ringUntilMs) {
                canvas.drawCircle(ringX, ringY, 28 * d, ringPaint);
            }
        }
    }
}
