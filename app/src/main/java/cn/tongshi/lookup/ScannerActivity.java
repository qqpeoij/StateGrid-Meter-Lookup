package cn.tongshi.lookup;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Camera;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.text.InputType;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Collections;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Offline barcode scanner. Frames stay on device and are never saved. */
@SuppressWarnings("deprecation")
public final class ScannerActivity extends Activity implements SurfaceHolder.Callback {
    private static final int CAMERA_PERMISSION = 301;
    private static final int PHOTO_PICKER = 302;
    private static final int VOICE_TAIL = 303;
    private static final int AUDIO_PERMISSION = 304;
    private static final long FRAME_RETRY_MS = 10L;
    private static final int TEAL = 0xff31d7bc;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread decodeThread;
    private Handler decoder;
    private FrameLayout root;
    private SurfaceView surface;
    private Viewfinder finder;
    private LinearLayout notice;
    private TextView noticeTitle;
    private TextView noticeBody;
    private Button noticeAction;
    private Button torchButton;
    private Button photoButton;
    private TextView zoomLabel;
    private SeekBar zoomSlider;
    private LinearLayout zoomShortcuts;
    private ScaleGestureDetector scaleDetector;
    private boolean pinchGesture;
    private double pinchRatio = 1;
    private ZoomSteps zoomSteps = new ZoomSteps(null, 0);
    private double requestedZoomRatio = 1;
    private int currentZoomIndex;
    private int pendingZoomIndex = -1;
    private final Runnable zoomApply = this::applyPendingZoom;
    public static final String EXTRA_QR_CONFIG_MODE = "qr_config_mode";
    private boolean qrConfigMode;
    private ScanRules scanRules = new ScanRules(new int[0], false);
    private LiveBarcodeDecoder liveDecoder;
    private int[] liveRegion;
    private Camera camera;
    private boolean resumed;
    private boolean surfaceReady;
    private boolean permissionRequested;
    private boolean torch;
    private boolean finished;
    private boolean pickerActive;
    private boolean photoDecoding;
    private boolean photoChoiceVisible;
    private Uri pendingPhoto;
    private volatile int photoSession;
    private int previewWidth;
    private int previewHeight;
    private int displayOrientation;
    private boolean batchMode;
    private boolean batchHasLiveCameraScan;
    private final LinkedHashSet<String> batchCodes = new LinkedHashSet<>();
    private String lastBatchCode = "";
    private long lastBatchAt;
    private TextView batchToggle;
    private TextView soundToggle;
    private boolean beepEnabled = true;
    private boolean soundLoud = true;
    private boolean vibrateEnabled = true;
    private boolean mutedWarnShown;
    private int batchCooldownMs = 1800;
    private boolean desiredTorch;
    private LinearLayout batchBar;
    private TextView batchStatus;
    private Button batchUndoButton;
    private Button batchDoneButton;
    private Button switchLensButton;
    private Button ocrButton;
    private volatile boolean ocrCapturePending;
    private boolean ocrDecoding;
    private final List<Integer> backCameraIds = new ArrayList<>();
    private int backCameraCursor;
    private final Runnable autoRefocusTask = this::periodicFocusFallback;
    // Changed only on the UI thread; volatile also cancels background work after pause.
    private volatile int session;

    @Override protected void attachBaseContext(Context newBase) {
        float raw = newBase.getResources().getConfiguration().fontScale;
        super.attachBaseContext(newBase);
        Configuration override = new Configuration();
        override.fontScale = AppSettings.clampNativeFontScale(raw, false);
        applyOverrideConfiguration(override);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.rgb(9, 22, 27));
        getWindow().setNavigationBarColor(Color.rgb(9, 22, 27));
        getWindow().getDecorView().setSystemUiVisibility(0);
        qrConfigMode = getIntent().getBooleanExtra(EXTRA_QR_CONFIG_MODE, false);
        try {
            if (qrConfigMode) {
                scanRules = new ScanRules(new int[0], false);
            } else {
                int[] lengths = getIntent().getIntArrayExtra("scan_lengths");
                scanRules = new ScanRules(lengths == null ? new int[0] : lengths,
                        getIntent().getBooleanExtra("scan_numeric_only", false));
            }
        } catch (IllegalArgumentException error) {
            finished = true;
            Toast.makeText(this, "扫码规则读取失败，请返回后重试", Toast.LENGTH_LONG).show();
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        liveDecoder = new LiveBarcodeDecoder(scanRules);
        batchMode = !qrConfigMode && (state != null ? state.getBoolean("batchMode", false)
                : getIntent().getBooleanExtra("batch_mode", false));
        desiredTorch = state != null ? state.getBoolean("desiredTorch", false) : AppSettings.isDefaultTorch(this);
        beepEnabled = AppSettings.isBeepEnabled(this);
        soundLoud = AppSettings.isSoundLoud(this);
        vibrateEnabled = AppSettings.isVibrateEnabled(this);
        batchCooldownMs = AppSettings.batchCooldownMs(this);
        setVolumeControlStream(AppSettings.isAlarmAudio(this)
                ? AudioManager.STREAM_ALARM : AudioManager.STREAM_MUSIC);
        ScanSoundPlayer.warmup(this);
        if (state != null) {
            ArrayList<String> savedBatch = state.getStringArrayList("batchCodes");
            if (savedBatch != null) batchCodes.addAll(savedBatch);
        }
        permissionRequested = state != null && state.getBoolean("cameraPermissionRequested", false);
        pickerActive = state != null && state.getBoolean("pickerActive", false);
        if (state != null && state.getString("pendingPhoto") != null) {
            pendingPhoto = Uri.parse(state.getString("pendingPhoto"));
        } else if (state == null) {
            String extPhoto = getIntent().getStringExtra("photo_uri");
            if (extPhoto != null && !extPhoto.trim().isEmpty()) pendingPhoto = Uri.parse(extPhoto.trim());
        }
        if (state != null) requestedZoomRatio = state.getDouble("zoomRatio", 1);
        else if (AppSettings.isCloseupZoom(this)) requestedZoomRatio = 2.0;
        detectBackCameras();
        decodeThread = new HandlerThread("BarcodeDecode");
        decodeThread.start();
        decoder = new Handler(decodeThread.getLooper());
        buildUi();
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(9, 22, 27));
        surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        surface.getHolder().addCallback(this);
        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                if (camera == null || !zoomSteps.supported()) return false;
                pinchGesture = true;
                pinchRatio = requestedZoomRatio;
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector detector) {
                pinchRatio = Math.max(zoomSteps.minimum(), Math.min(zoomSteps.maximum(),
                        pinchRatio * detector.getScaleFactor()));
                requestZoom(zoomSteps.closestIndex(pinchRatio));
                return true;
            }
        });
        surface.setOnTouchListener((view, event) -> {
            scaleDetector.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                if (!pinchGesture) {
                    view.performClick();
                    if (finder != null) finder.showFocusRing(event.getX(), event.getY());
                    focusAt(event.getX(), event.getY());
                }
                pinchGesture = false;
            } else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) pinchGesture = false;
            return true;
        });
        finder = new Viewfinder();
        root.addView(finder, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(10), dp(16), dp(10));
        header.setBackgroundColor(Color.argb(225, 9, 22, 27));
        TextView back = text("‹ 返回", 16, Color.WHITE);
        back.setGravity(Gravity.CENTER);
        back.setContentDescription("返回查询页面");
        back.setOnClickListener(v -> cancel());
        header.addView(back, new LinearLayout.LayoutParams(dp(72), dp(48)));
        TextView title = text("扫码查询", 21, Color.WHITE);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        soundToggle = text(beepEnabled ? "音:开" : "音:关", 12, Color.WHITE);
        soundToggle.setPadding(dp(9), dp(7), dp(9), dp(7));
        soundToggle.setContentDescription("切换扫码提示音开关");
        soundToggle.setOnClickListener(v -> toggleSound());
        LinearLayout.LayoutParams soundParams = new LinearLayout.LayoutParams(-2, -2);
        soundParams.setMargins(0, 0, dp(6), 0);
        header.addView(soundToggle, soundParams);
        batchToggle = text("单次扫码", 12, Color.WHITE);
        batchToggle.setPadding(dp(11), dp(7), dp(11), dp(7));
        batchToggle.setContentDescription("切换单次扫码或连续扫码");
        batchToggle.setOnClickListener(v -> toggleBatchMode());
        header.addView(batchToggle);
        root.addView(header, new FrameLayout.LayoutParams(-1, dp(72), Gravity.TOP));

        LinearLayout zoomPanel = new LinearLayout(this);
        zoomPanel.setOrientation(LinearLayout.VERTICAL);
        zoomPanel.setPadding(dp(12), dp(5), dp(12), dp(6));
        zoomPanel.setBackground(rounded(Color.argb(225, 20, 40, 46), 16));
        LinearLayout zoomRow = new LinearLayout(this);
        zoomRow.setGravity(Gravity.CENTER_VERTICAL);
        zoomLabel = text("变焦 1×", 13, Color.WHITE);
        zoomRow.addView(zoomLabel, new LinearLayout.LayoutParams(dp(76), dp(36)));
        zoomLabel.setGravity(Gravity.CENTER_VERTICAL);
        zoomSlider = new SeekBar(this);
        zoomSlider.setMax(1000);
        zoomSlider.setEnabled(false);
        zoomSlider.setProgressTintList(android.content.res.ColorStateList.valueOf(TEAL));
        zoomSlider.setThumbTintList(android.content.res.ColorStateList.valueOf(TEAL));
        zoomSlider.setContentDescription("拖动调整相机变焦，也可在画面上双指缩放");
        zoomSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                if (user && zoomSteps.supported()) requestZoom(zoomSteps.indexForProgress(progress));
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                if (pendingZoomIndex >= 0) { main.removeCallbacks(zoomApply); applyPendingZoom(); }
            }
        });
        zoomRow.addView(zoomSlider, new LinearLayout.LayoutParams(0, dp(36), 1));
        switchLensButton = action("切镜头", false);
        switchLensButton.setTextSize(11);
        switchLensButton.setPadding(dp(8), 0, dp(8), 0);
        switchLensButton.setVisibility(backCameraIds.size() > 1 ? View.VISIBLE : View.GONE);
        switchLensButton.setOnClickListener(v -> cycleBackCamera());
        LinearLayout.LayoutParams lensParams = new LinearLayout.LayoutParams(-2, dp(30));
        lensParams.setMargins(dp(6), 0, 0, 0);
        zoomRow.addView(switchLensButton, lensParams);
        zoomPanel.addView(zoomRow);
        zoomShortcuts = new LinearLayout(this);
        zoomShortcuts.setGravity(Gravity.CENTER);
        zoomPanel.addView(zoomShortcuts, new LinearLayout.LayoutParams(-1, dp(30)));
        final FrameLayout.LayoutParams zoomParams = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        zoomParams.setMargins(dp(20), dp(80), dp(20), 0);
        root.addView(zoomPanel, zoomParams);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(dp(24), dp(16), dp(24), dp(20));
        footer.setBackground(rounded(Color.argb(240, 9, 22, 27), 24));
        batchBar = new LinearLayout(this);
        batchBar.setOrientation(LinearLayout.HORIZONTAL);
        batchBar.setGravity(Gravity.CENTER_VERTICAL);
        batchBar.setPadding(dp(12), dp(8), dp(8), dp(8));
        batchBar.setBackground(rounded(Color.rgb(20, 48, 52), 14));
        batchStatus = text("连续扫码：已扫 0 个", 12, Color.rgb(218, 240, 236));
        batchStatus.setOnClickListener(v -> showBatchManagerDialog());
        batchBar.addView(batchStatus, new LinearLayout.LayoutParams(0, -2, 1));
        Button batchManualButton = action("手输", false);
        batchManualButton.setTextSize(12);
        batchManualButton.setPadding(dp(8), 0, dp(8), 0);
        batchManualButton.setOnClickListener(v -> promptManualBatchEntry());
        LinearLayout.LayoutParams manualBtnParams = new LinearLayout.LayoutParams(-2, dp(36));
        manualBtnParams.setMargins(dp(4), 0, dp(4), 0);
        batchBar.addView(batchManualButton, manualBtnParams);
        batchUndoButton = action("撤销", false);
        batchUndoButton.setTextSize(12);
        batchUndoButton.setPadding(dp(9), 0, dp(9), 0);
        batchUndoButton.setOnClickListener(v -> undoLastBatchCode());
        LinearLayout.LayoutParams undoParams = new LinearLayout.LayoutParams(-2, dp(36));
        undoParams.setMargins(0, 0, dp(4), 0);
        batchBar.addView(batchUndoButton, undoParams);
        Button batchClear = action("清空", false);
        batchClear.setTextSize(12);
        batchClear.setPadding(dp(9), 0, dp(9), 0);
        batchClear.setOnClickListener(v -> {
            batchCodes.clear();
            lastBatchCode = "";
            updateBatchUi("已清空，请继续对准下一个条码");
        });
        LinearLayout.LayoutParams clearParams = new LinearLayout.LayoutParams(-2, dp(36));
        clearParams.setMargins(0, 0, dp(6), 0);
        batchBar.addView(batchClear, clearParams);
        batchDoneButton = action("完成(0)", true);
        batchDoneButton.setTextSize(12);
        batchDoneButton.setPadding(dp(12), 0, dp(12), 0);
        batchDoneButton.setOnClickListener(v -> finishBatch());
        batchBar.addView(batchDoneButton, new LinearLayout.LayoutParams(-2, dp(36)));
        LinearLayout.LayoutParams batchBarParams = new LinearLayout.LayoutParams(-1, -2);
        batchBarParams.setMargins(0, 0, 0, dp(12));
        footer.addView(batchBar, batchBarParams);
        TextView hint = text("对准电表或表箱条码，识别后自动查询", 14, Color.rgb(202, 218, 219));
        hint.setGravity(Gravity.CENTER);
        footer.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        TextView rulesHint = text(ruleDescription(), 12, TEAL);
        rulesHint.setGravity(Gravity.CENTER);
        rulesHint.setPadding(0, dp(7), 0, 0);
        footer.addView(rulesHint, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout actions = new LinearLayout(this);
        actions.setPadding(0, dp(16), 0, 0);
        torchButton = action("打开补光", false);
        torchButton.setEnabled(false);
        torchButton.setOnClickListener(v -> toggleTorch());
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, dp(52), 1);
        half.setMargins(0, 0, dp(6), 0);
        actions.addView(torchButton, half);
        photoButton = action("本地图片", true);
        photoButton.setContentDescription("选择本地图片识别条形码或二维码");
        photoButton.setOnClickListener(v -> pickPhoto());
        LinearLayout.LayoutParams otherHalf = new LinearLayout.LayoutParams(0, dp(52), 1);
        otherHalf.setMargins(dp(6), 0, 0, 0);
        actions.addView(photoButton, otherHalf);
        footer.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        if (!qrConfigMode) {
            LinearLayout fallbackRow = new LinearLayout(this);
            fallbackRow.setOrientation(LinearLayout.HORIZONTAL);
            fallbackRow.setPadding(0, dp(10), 0, 0);
            ocrButton = action("拍字OCR", false);
            ocrButton.setTextSize(13);
            ocrButton.setTextColor(Color.rgb(7, 37, 34));
            ocrButton.setBackground(rounded(Color.rgb(166, 238, 224), 15));
            ocrButton.setContentDescription("使用离线 OCR 识别条码下方电表编码");
            ocrButton.setOnClickListener(v -> captureLiveOcr());
            LinearLayout.LayoutParams fbOcr = new LinearLayout.LayoutParams(0, dp(46), 1);
            fbOcr.setMargins(0, 0, dp(5), 0);
            fallbackRow.addView(ocrButton, fbOcr);
            Button tailPadBtn = action("输后5位", false);
            tailPadBtn.setTextSize(13);
            tailPadBtn.setOnClickListener(v -> showQuickTailNumpad());
            LinearLayout.LayoutParams fbMid = new LinearLayout.LayoutParams(0, dp(46), 1);
            fbMid.setMargins(dp(3), 0, dp(3), 0);
            fallbackRow.addView(tailPadBtn, fbMid);
            Button voiceTailBtn = action("语音尾号", false);
            voiceTailBtn.setTextSize(13);
            voiceTailBtn.setOnClickListener(v -> launchVoiceTail());
            LinearLayout.LayoutParams fbRight = new LinearLayout.LayoutParams(0, dp(46), 1);
            fbRight.setMargins(dp(5), 0, 0, 0);
            fallbackRow.addView(voiceTailBtn, fbRight);
            footer.addView(fallbackRow, new LinearLayout.LayoutParams(-1, -2));
        } else {
            TextView manual = text("返回手动输入", 13, Color.rgb(190, 210, 212));
            manual.setGravity(Gravity.CENTER);
            manual.setPadding(0, dp(14), 0, dp(2));
            manual.setOnClickListener(v -> cancel());
            footer.addView(manual, new LinearLayout.LayoutParams(-1, dp(42)));
        }
        FrameLayout.LayoutParams footerParams = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        footerParams.setMargins(dp(12), 0, dp(12), dp(12));
        root.addView(footer, footerParams);

        notice = new LinearLayout(this);
        notice.setOrientation(LinearLayout.VERTICAL);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(dp(24), dp(24), dp(24), dp(24));
        notice.setBackground(rounded(Color.rgb(20, 40, 46), 22));
        noticeTitle = text("正在打开相机", 20, Color.WHITE);
        noticeTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        noticeTitle.setGravity(Gravity.CENTER);
        notice.addView(noticeTitle, new LinearLayout.LayoutParams(-1, -2));
        noticeBody = text("请稍候", 14, Color.rgb(193, 211, 213));
        noticeBody.setGravity(Gravity.CENTER);
        noticeBody.setPadding(0, dp(12), 0, dp(20));
        notice.addView(noticeBody, new LinearLayout.LayoutParams(-1, -2));
        noticeAction = action("重试", true);
        notice.addView(noticeAction, new LinearLayout.LayoutParams(-1, dp(50)));
        FrameLayout.LayoutParams noticeParams = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        noticeParams.setMargins(dp(32), dp(80), dp(32), dp(140));
        root.addView(notice, noticeParams);
        notice.setVisibility(View.GONE);
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int topInset = insets.getSystemWindowInsetTop();
            int bottomInset = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                topInset = Math.max(topInset, insets.getDisplayCutout().getSafeInsetTop());
            }
            header.setPadding(dp(12), dp(10) + topInset, dp(16), dp(10));
            header.setLayoutParams(new FrameLayout.LayoutParams(-1, dp(72) + topInset, Gravity.TOP));
            zoomParams.setMargins(dp(20), dp(80) + topInset, dp(20), 0);
            zoomPanel.setLayoutParams(zoomParams);
            footer.setPadding(dp(24), dp(16), dp(24), dp(20) + bottomInset);
            return insets;
        });
        root.requestApplyInsets();
        updateBatchUi(null);
    }

    private void detectBackCameras() {
        backCameraIds.clear();
        try {
            int count = Camera.getNumberOfCameras();
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < count; i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) backCameraIds.add(i);
            }
        } catch (RuntimeException ignored) { }
    }

    private void cycleBackCamera() {
        if (backCameraIds.size() < 2 || !resumed || finished) return;
        backCameraCursor = (backCameraCursor + 1) % backCameraIds.size();
        closeCamera();
        openCameraIfReady();
        Toast.makeText(this, "已切换后置镜头 #" + (backCameraCursor + 1), Toast.LENGTH_SHORT).show();
    }

    private void launchVoiceTail() {
        closeCamera();
        photoChoiceVisible = true;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO_PERMISSION);
            return;
        }
        openScannerVoiceDialog();
    }

    private void openScannerVoiceDialog() {
        VoiceInputHelper.showVoiceDialog(this, "语音报尾号", true, new VoiceInputHelper.Callback() {
            @Override public void onResult(SpokenDigitsParser.Result parsed) {
                photoChoiceVisible = false;
                if (parsed == null || !parsed.isDigits || parsed.text.length() < 4) {
                    Toast.makeText(ScannerActivity.this, "未听清至少4位数字，请重试或点「输后5位」", Toast.LENGTH_SHORT).show();
                    resumeCamera();
                    return;
                }
                String val = parsed.text;
                if (batchMode) {
                    if (batchCodes.add(val)) {
                        notifySuccessFeedback();
                        updateBatchUi("语音加入尾号：" + val);
                        lookupBatchFeedbackAsync(val, batchCodes.size());
                    } else {
                        notifyDuplicateFeedback();
                        ScanSpeech.speak(ScannerActivity.this, "已扫过");
                    }
                    resumeCamera();
                } else {
                    returnManualTail(val);
                }
            }
            @Override public void onDismiss() {
                continueAfterPhoto();
            }
        });
    }

    private void showQuickTailNumpad() {
        closeCamera();
        photoChoiceVisible = true;
        final StringBuilder buf = new StringBuilder();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(18), dp(14), dp(18), dp(10));
        panel.setBackgroundColor(Color.rgb(14, 30, 35));

        TextView display = text("输入电表后 4-8 位", 22, TEAL);
        display.setGravity(Gravity.CENTER);
        display.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        display.setPadding(dp(10), dp(12), dp(10), dp(12));
        display.setBackground(rounded(Color.rgb(24, 48, 54), 12));
        panel.addView(display, new LinearLayout.LayoutParams(-1, -2));

        TextView preview = text("磨损条码兜底 · 支持大按键盲按", 12, Color.rgb(176, 206, 204));
        preview.setGravity(Gravity.CENTER);
        preview.setPadding(0, dp(8), 0, dp(10));
        panel.addView(preview, new LinearLayout.LayoutParams(-1, -2));

        final int[] previewToken = {0};
        final Runnable refreshDisplay = () -> {
            if (buf.length() == 0) {
                display.setText("输入电表后 4-8 位");
                display.setTextSize(17);
                preview.setText("磨损条码兜底 · 支持大按键盲按");
                return;
            }
            display.setTextSize(24);
            display.setText(buf.toString());
            if (buf.length() < 4) {
                preview.setText("请至少输入 4 位数字");
                return;
            }
            final String q = buf.toString();
            final int tk = ++previewToken[0];
            preview.setText("正在检索尾号…");
            new Thread(() -> {
                String msg = "未命中当前库";
                try {
                    java.io.File dbFile = getDatabasePath(DataStore.DATABASE_NAME);
                    if (dbFile.isFile()) {
                        android.database.sqlite.SQLiteDatabase rdb = android.database.sqlite.SQLiteDatabase.openDatabase(
                                dbFile.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
                        try {
                            String activeId = "";
                            try (android.database.Cursor mc = rdb.rawQuery("SELECT value FROM meta WHERE key='activeDataset'", null)) {
                                if (mc.moveToFirst()) activeId = mc.getString(0);
                            }
                            if (!activeId.isEmpty()) {
                                String tail5 = q.length() >= 5 ? q.substring(q.length() - 5).toLowerCase() : "";
                                String sql = q.length() >= 5
                                        ? "SELECT COUNT(*), MIN(name) FROM records WHERE dataset_id=? AND assetTail5=? AND asset LIKE ?"
                                        : "SELECT COUNT(*), MIN(name) FROM records WHERE dataset_id=? AND asset LIKE ?";
                                String[] sArgs = q.length() >= 5
                                        ? new String[]{activeId, tail5, "%" + q}
                                        : new String[]{activeId, "%" + q};
                                try (android.database.Cursor c = rdb.rawQuery(sql, sArgs)) {
                                    if (c.moveToFirst()) {
                                        int cnt = c.getInt(0);
                                        String nm = c.getString(1);
                                        if (cnt == 1) msg = "命中 1 户：" + (nm == null ? "" : nm);
                                        else if (cnt > 1) msg = "命中 " + cnt + " 户（点下方查表查看全部）";
                                    }
                                }
                            }
                        } finally { rdb.close(); }
                    }
                } catch (Throwable ignored) {}
                final String finalMsg = msg;
                main.post(() -> { if (previewToken[0] == tk) preview.setText(finalMsg); });
            }, "tongshi-tail-preview").start();
        };

        String[][] rows = {
                {"1", "2", "3"},
                {"4", "5", "6"},
                {"7", "8", "9"},
                {"清空", "0", "⌫"}
        };
        for (String[] rowKeys : rows) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, dp(52));
            rp.setMargins(0, 0, 0, dp(8));
            for (int i = 0; i < rowKeys.length; i++) {
                final String k = rowKeys[i];
                Button key = action(k, false);
                key.setTextSize(k.length() > 1 ? 14 : 20);
                key.setBackground(rounded(Color.rgb(28, 52, 58), 12));
                key.setOnClickListener(v -> {
                    if ("清空".equals(k)) buf.setLength(0);
                    else if ("⌫".equals(k)) { if (buf.length() > 0) buf.deleteCharAt(buf.length() - 1); }
                    else if (buf.length() < 12) buf.append(k);
                    refreshDisplay.run();
                });
                LinearLayout.LayoutParams kp = new LinearLayout.LayoutParams(0, -1, 1);
                if (i < 2) kp.setMargins(0, 0, dp(8), 0);
                r.addView(key, kp);
            }
            panel.addView(r, rp);
        }

        new AlertDialog.Builder(this)
                .setTitle("表号数字快输")
                .setView(panel)
                .setPositiveButton(batchMode ? "加入连扫" : "立即查表", (d, w) -> {
                    String val = buf.toString();
                    if (val.length() < 4) {
                        Toast.makeText(this, "请至少输入 4 位数字", Toast.LENGTH_SHORT).show();
                        continueAfterPhoto();
                        return;
                    }
                    if (batchMode) {
                        if (batchCodes.add(val)) {
                            notifySuccessFeedback();
                            updateBatchUi("已快输加入尾号：" + val);
                            lookupBatchFeedbackAsync(val, batchCodes.size());
                        } else {
                            notifyDuplicateFeedback();
                        }
                        continueAfterPhoto();
                    } else {
                        returnManualTail(val);
                    }
                })
                .setNeutralButton("语音报尾号", (d, w) -> {
                    photoChoiceVisible = false;
                    launchVoiceTail();
                })
                .setNegativeButton("取消", (d, w) -> continueAfterPhoto())
                .setOnCancelListener(d -> continueAfterPhoto())
                .show();
    }

    private void promptManualBatchEntry() {
        if (!resumed || finished) return;
        closeCamera();
        photoChoiceVisible = true;
        final EditText input = new EditText(this);
        input.setHint("输入完整资产号或电表后4~8位尾号");
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        int pad = dp(18);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(pad, dp(8), pad, 0);
        box.addView(input);
        new AlertDialog.Builder(this).setTitle("手输补录电表号")
                .setView(box)
                .setPositiveButton("加入清单", (d, w) -> {
                    String val = input.getText() == null ? "" : input.getText().toString().trim();
                    photoChoiceVisible = false;
                    if (!val.isEmpty()) {
                        boolean added = batchCodes.add(val);
                        lastBatchCode = val;
                        lastBatchAt = android.os.SystemClock.uptimeMillis();
                        if (added) notifySuccessFeedback();
                        else notifyDuplicateFeedback();
                        String tail = val.length() > 8 ? "…" + val.substring(val.length() - 8) : val;
                        updateBatchUi(added ? ("已手输补录：" + tail) : ("清单中已有：" + tail));
                    }
                    resumeCamera();
                })
                .setNegativeButton("取消", (d, w) -> continueAfterPhoto())
                .setOnCancelListener(d -> continueAfterPhoto())
                .show();
    }

    private boolean gnssWarmupHeld;

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (finished) return;
        try {
            if (!gnssWarmupHeld && cn.tongshi.lookup.core.location.GnssPrecisionEngine.hasFinePermission(this)) {
                cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this).startWarmup();
                gnssWarmupHeld = true;
            }
        } catch (Throwable ignored) {}
        if (beepEnabled && !mutedWarnShown && ScanSoundPlayer.isActiveStreamMuted(this)) {
            mutedWarnShown = true;
            Toast.makeText(this, AppSettings.isAlarmAudio(this)
                    ? "当前闹钟通道音量为 0，请按音量+调大"
                    : "当前媒体音量为 0，可按音量+调大或在设置切“闹钟强提醒”", Toast.LENGTH_LONG).show();
        }
        if (pendingPhoto != null) {
            Uri selected = pendingPhoto;
            pendingPhoto = null;
            decodePhoto(selected);
            return;
        }
        if (pickerActive || photoDecoding || ocrDecoding || photoChoiceVisible) return;
        resumeCamera();
    }

    private void resumeCamera() {
        if (!resumed || pickerActive || photoDecoding || ocrDecoding || photoChoiceVisible || finished) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCameraIfReady();
        } else if (!permissionRequested) {
            askPermission();
        } else {
            showPermissionNotice();
        }
    }

    @Override protected void onPause() {
        resumed = false;
        if (gnssWarmupHeld) {
            gnssWarmupHeld = false;
            try { cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this).stopWarmupDelayed(6_000L); } catch (Throwable ignored) {}
        }
        closeCamera();
        // Never deliver a decoded image into another app or after the user leaves this screen.
        if (photoDecoding || ocrDecoding) {
            photoSession++;
            photoDecoding = false;
            ocrDecoding = false;
            ocrCapturePending = false;
            photoButton.setEnabled(true);
            if (ocrButton != null) ocrButton.setEnabled(true);
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        closeCamera();
        ocrCapturePending = false;
        ocrDecoding = false;
        photoSession++;
        main.removeCallbacksAndMessages(null);
        if (decoder != null) decoder.removeCallbacksAndMessages(null);
        if (decodeThread != null) decodeThread.quitSafely();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("cameraPermissionRequested", permissionRequested);
        out.putBoolean("pickerActive", pickerActive);
        out.putBoolean("batchMode", batchMode);
        out.putBoolean("desiredTorch", desiredTorch);
        out.putStringArrayList("batchCodes", new ArrayList<>(batchCodes));
        out.putDouble("zoomRatio", requestedZoomRatio);
        if (pendingPhoto != null) out.putString("pendingPhoto", pendingPhoto.toString());
        super.onSaveInstanceState(out);
    }

    private void askPermission() {
        permissionRequested = true;
        requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == AUDIO_PERMISSION) {
            openScannerVoiceDialog();
            return;
        }
        if (requestCode != CAMERA_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            openCameraIfReady();
        } else {
            showPermissionNotice();
        }
    }

    private void showPermissionNotice() {
        boolean canAskAgain = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA);
        showNotice("可选择本地图片", "相机用于本机扫码，不会保存或上传画面。无需相机权限，也可以点下方“本地图片”识别，或返回手动输入。",
                canAskAgain ? "重新授权" : "前往设置开启", () -> {
                    if (canAskAgain) askPermission();
                    else {
                        try {
                            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (RuntimeException e) {
                            Toast.makeText(this, "请在手机设置中允许本应用使用相机", Toast.LENGTH_LONG).show();
                        }
                    }
                });
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        openCameraIfReady();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (camera != null) fitPreview();
        else openCameraIfReady();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        closeCamera();
    }

    private void openCameraIfReady() {
        if (!resumed || !surfaceReady || finished || camera != null || isFinishing()
                || pickerActive || photoDecoding || ocrDecoding || photoChoiceVisible) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        Camera opened = null;
        try {
            int count = Camera.getNumberOfCameras();
            if (count == 0) throw new IllegalStateException("No camera");
            int selected = 0;
            if (!backCameraIds.isEmpty()) {
                if (backCameraCursor < 0 || backCameraCursor >= backCameraIds.size()) backCameraCursor = 0;
                selected = backCameraIds.get(backCameraCursor);
            } else {
                Camera.CameraInfo scanInfo = new Camera.CameraInfo();
                for (int i = 0; i < count; i++) {
                    Camera.getCameraInfo(i, scanInfo);
                    if (scanInfo.facing == Camera.CameraInfo.CAMERA_FACING_BACK) { selected = i; break; }
                }
            }
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(selected, info);
            opened = Camera.open(selected);
            configureCamera(opened);
            int rotation = getWindowManager().getDefaultDisplay().getRotation();
            int degrees = rotation == Surface.ROTATION_90 ? 90 : rotation == Surface.ROTATION_180 ? 180
                    : rotation == Surface.ROTATION_270 ? 270 : 0;
            displayOrientation = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
                    ? (360 - (info.orientation + degrees) % 360) % 360
                    : (info.orientation - degrees + 360) % 360;
            opened.setDisplayOrientation(displayOrientation);
            opened.setPreviewDisplay(surface.getHolder());
            final Camera active = opened;
            opened.setErrorCallback((error, c) -> main.post(() -> {
                if (camera == active && resumed) {
                    closeCamera();
                    showCameraError();
                }
            }));
            camera = opened;
            configureZoom(opened);
            session++;
            fitPreview();
            opened.startPreview();
            notice.setVisibility(View.GONE);
            finder.setScanning(true);
            restoreTorchIfDesired(opened);
            updateTorchButton();
            requestFrame(opened, session);
            main.removeCallbacks(autoRefocusTask);
            main.postDelayed(() -> { if (camera == active && resumed) focus(); }, 350);
            main.postDelayed(autoRefocusTask, 2800);
        } catch (Exception e) {
            if (opened != null && opened != camera) {
                try { opened.release(); } catch (RuntimeException ignored) { }
            }
            closeCamera();
            showCameraError();
        }
    }

    private void configureCamera(Camera c) {
        Camera.Parameters params = c.getParameters();
        Camera.Size chosen = choosePreview(params.getSupportedPreviewSizes());
        if (chosen != null) params.setPreviewSize(chosen.width, chosen.height);
        List<Integer> formats = params.getSupportedPreviewFormats();
        if (formats != null && formats.contains(ImageFormat.NV21)) params.setPreviewFormat(ImageFormat.NV21);
        List<String> focusModes = params.getSupportedFocusModes();
        if (focusModes != null) {
            if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO))
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_AUTO))
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
        }
        List<String> flashModes = params.getSupportedFlashModes();
        if (flashModes != null && flashModes.contains(Camera.Parameters.FLASH_MODE_OFF))
            params.setFlashMode(Camera.Parameters.FLASH_MODE_OFF);
        try {
            c.setParameters(params);
        } catch (RuntimeException e) {
            // Some vendor camera drivers reject combined settings. Keep their safe defaults.
            params = c.getParameters();
            if (formats != null && formats.contains(ImageFormat.NV21)) {
                params.setPreviewFormat(ImageFormat.NV21);
                c.setParameters(params);
            }
        }
        params = c.getParameters();
        // NV21 and YV12 both place the full, tightly packed luminance plane first for common widths.
        // Require NV21 here so unusual YV12 row alignment can never corrupt a decode.
        if (params.getPreviewFormat() != ImageFormat.NV21)
            throw new IllegalStateException("Unsupported camera preview format");
        previewWidth = params.getPreviewSize().width;
        previewHeight = params.getPreviewSize().height;
        torch = false;
    }

    private Camera.Size choosePreview(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = null;
        double score = Double.MAX_VALUE;
        for (Camera.Size size : sizes) {
            // Prefer 1280 x 720: enough detail for long meter labels without decoding 4K frames.
            double candidate = Math.abs(Math.log((double) size.width * size.height / (1280 * 720)))
                    + Math.abs((double) size.width / size.height - 16.0 / 9.0) * 1.5;
            if (size.width < 640) candidate += 3;
            if (size.width > 1920 || size.height > 1080) candidate += 4;
            if (candidate < score) { score = candidate; best = size; }
        }
        return best;
    }

    private void fitPreview() {
        if (previewWidth == 0 || root.getWidth() == 0 || root.getHeight() == 0) return;
        boolean rotated = displayOrientation == 90 || displayOrientation == 270;
        int width = rotated ? previewHeight : previewWidth;
        int height = rotated ? previewWidth : previewHeight;
        float scale = Math.max((float) root.getWidth() / width, (float) root.getHeight() / height);
        int targetWidth = Math.round(width * scale);
        int targetHeight = Math.round(height * scale);
        FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) surface.getLayoutParams();
        if (old.width != targetWidth || old.height != targetHeight)
            surface.setLayoutParams(new FrameLayout.LayoutParams(targetWidth, targetHeight, Gravity.CENTER));
        liveRegion = LiveBarcodeDecoder.roiForPreview(previewWidth, previewHeight,
                displayOrientation, root.getWidth(), root.getHeight(),
                getResources().getDisplayMetrics().density);
        liveDecoder.setRegion(liveRegion);
    }

    private void requestFrame(Camera active, int token) {
        if (!resumed || finished || camera != active || token != session) return;
        try {
            active.setOneShotPreviewCallback((data, suppliedBy) -> {
                if (!resumed || finished || camera != active || token != session) return;
                final int width = previewWidth;
                final int height = previewHeight;
                if (ocrCapturePending) {
                    ocrCapturePending = false;
                    if (data == null || data.length < width * height) {
                        ocrDecoding = false;
                        if (ocrButton != null) ocrButton.setEnabled(true);
                        photoButton.setEnabled(true);
                        Toast.makeText(ScannerActivity.this, "未采集到相机画面，请重试", Toast.LENGTH_SHORT).show();
                        main.postDelayed(() -> requestFrame(active, token), FRAME_RETRY_MS);
                        return;
                    }
                    final byte[] frameCopy = data.clone();
                    final int[] roiCopy = liveRegion == null ? null : liveRegion.clone();
                    final int orientationCopy = displayOrientation;
                    runLiveOcrOnFrame(frameCopy, width, height, roiCopy, orientationCopy);
                    return;
                }
                // Exactly one callback is armed at a time. This byte array stays owned by this
                // decode until the next one-shot callback is requested, so no camera buffer races.
                decoder.post(() -> {
                    String barcode = null;
                    if (token == session && data != null && data.length >= width * height) {
                        barcode = liveDecoder.decode(data, width, height, displayOrientation,
                                false, () -> token != session);
                    }
                    final String result = barcode;
                    main.post(() -> {
                        if (!resumed || finished || token != session || camera != active) return;
                        if (result != null) handleLiveDecoded(result, active, token);
                        else main.postDelayed(() -> requestFrame(active, token), FRAME_RETRY_MS);
                    });
                });
            });
        } catch (RuntimeException e) {
            closeCamera();
            if (resumed) showCameraError();
        }
    }

    static String decodeFrame(byte[] frame, int width, int height, BooleanSupplier cancelled) {
        return new LiveBarcodeDecoder(new ScanRules(new int[0], false))
                .decode(frame, width, height, 0, true, cancelled);
    }

    private void toggleSound() {
        beepEnabled = !beepEnabled;
        AppSettings.setBeepEnabled(this, beepEnabled);
        updateSoundUi();
        if (beepEnabled) {
            ScanSoundPlayer.playSuccess(this, soundLoud);
            if (ScanSoundPlayer.isActiveStreamMuted(this)) {
                Toast.makeText(this, AppSettings.isAlarmAudio(this)
                        ? "手机闹钟音量为 0，请按音量+调大"
                        : "手机媒体音量为 0，请按音量+调大", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void updateSoundUi() {
        if (soundToggle == null) return;
        soundToggle.setText(beepEnabled ? "音:开" : "音:关");
        soundToggle.setTextColor(beepEnabled ? Color.rgb(7, 37, 34) : Color.rgb(185, 210, 212));
        soundToggle.setBackground(rounded(beepEnabled ? TEAL : Color.argb(40, 255, 255, 255), 12));
    }

    private void notifySuccessFeedback() {
        if (beepEnabled) ScanSoundPlayer.playSuccess(this, soundLoud);
        if (vibrateEnabled) ScanSoundPlayer.vibrateSuccess(this);
        if (finder != null) finder.flashScanSuccess(false);
    }

    private void notifyDuplicateFeedback() {
        if (beepEnabled) ScanSoundPlayer.playDuplicate(this, soundLoud);
        if (vibrateEnabled) ScanSoundPlayer.vibrateDuplicate(this);
        ScanSpeech.speak(this, "已扫过");
        if (finder != null) finder.flashScanSuccess(true);
    }

    private void undoLastBatchCode() {
        if (batchCodes.isEmpty()) return;
        ArrayList<String> list = new ArrayList<>(batchCodes);
        String removed = list.remove(list.size() - 1);
        batchCodes.clear();
        batchCodes.addAll(list);
        lastBatchCode = list.isEmpty() ? "" : list.get(list.size() - 1);
        updateBatchUi("已撤销：" + (removed.length() > 8 ? "…" + removed.substring(removed.length() - 8) : removed));
    }

    private void showBatchManagerDialog() {
        if (batchCodes.isEmpty()) {
            Toast.makeText(this, "清单暂无条码", Toast.LENGTH_SHORT).show();
            return;
        }
        closeCamera();
        photoChoiceVisible = true;
        final ArrayList<String> list = new ArrayList<>(batchCodes);
        String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) labels[i] = (i + 1) + ". " + list.get(i) + "（点此移除）";
        new AlertDialog.Builder(this).setTitle("已扫描条码（" + list.size() + "）")
                .setItems(labels, (d, which) -> {
                    String victim = list.get(which);
                    batchCodes.remove(victim);
                    if (victim.equals(lastBatchCode)) {
                        ArrayList<String> remain = new ArrayList<>(batchCodes);
                        lastBatchCode = remain.isEmpty() ? "" : remain.get(remain.size() - 1);
                    }
                    photoChoiceVisible = false;
                    updateBatchUi("已移除 " + (victim.length() > 6 ? "…" + victim.substring(victim.length() - 6) : victim));
                    resumeCamera();
                })
                .setPositiveButton("继续扫码", (d, w) -> continueAfterPhoto())
                .setOnCancelListener(d -> continueAfterPhoto()).show();
    }

    private void toggleBatchMode() {
        batchMode = !batchMode;
        updateBatchUi(batchMode ? "连续扫码已开启，点左侧数量可管理清单" : null);
    }

    private void updateBatchUi(String customMessage) {
        updateSoundUi();
        if (batchToggle != null) {
            batchToggle.setText(batchMode ? "✓ 连续扫码" : "单次 · 切连续");
            batchToggle.setTextColor(batchMode ? Color.rgb(7, 37, 34) : TEAL);
            batchToggle.setBackground(rounded(batchMode ? TEAL : Color.argb(35, 49, 215, 188), 12));
        }
        if (batchBar != null) {
            batchBar.setVisibility(batchMode ? View.VISIBLE : View.GONE);
            if (batchMode) {
                if (customMessage != null) {
                    batchStatus.setText(customMessage);
                } else {
                    String last = lastBatchCode.isEmpty() ? "" : (" · 末位 " + (lastBatchCode.length() > 6 ? lastBatchCode.substring(lastBatchCode.length() - 6) : lastBatchCode));
                    batchStatus.setText("已扫 " + batchCodes.size() + " 个" + (batchCodes.isEmpty() ? "" : " · 点此管理") + last);
                }
                if (batchUndoButton != null) {
                    batchUndoButton.setEnabled(!batchCodes.isEmpty());
                    batchUndoButton.setAlpha(batchCodes.isEmpty() ? 0.45f : 1f);
                }
                batchDoneButton.setText("完成(" + batchCodes.size() + ")");
                batchDoneButton.setEnabled(!batchCodes.isEmpty());
                batchDoneButton.setAlpha(batchCodes.isEmpty() ? 0.5f : 1f);
            }
        }
    }

    private void handleLiveDecoded(String value, Camera active, int token) {
        if (!batchMode) {
            returnBarcode(value, false);
            return;
        }
        if (WebDavSync.isAnyTeamQr(value)) {
            returnBarcode(value, false);
            return;
        }
        if (!scanRules.accepts(value)) {
            main.postDelayed(() -> requestFrame(active, token), FRAME_RETRY_MS);
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (value.equals(lastBatchCode) && now - lastBatchAt < batchCooldownMs) {
            main.postDelayed(() -> requestFrame(active, token), 120);
            return;
        }
        lastBatchCode = value;
        lastBatchAt = now;
        boolean added = batchCodes.add(value);
        if (added) {
            batchHasLiveCameraScan = true;
            notifySuccessFeedback();
        } else {
            notifyDuplicateFeedback();
            ScanSpeech.speak(this, "已扫过");
        }
        String tail = value.length() > 8 ? "…" + value.substring(value.length() - 8) : value;
        updateBatchUi(added ? ("已录入第 " + batchCodes.size() + " 个：" + tail) : ("清单中已有：" + tail));
        if (added) lookupBatchFeedbackAsync(value, batchCodes.size());
        main.postDelayed(() -> requestFrame(active, token), 350);
    }

    private void lookupBatchFeedbackAsync(String code, int seq) {
        final String target = code == null ? "" : code.trim();
        if (target.isEmpty()) return;
        new Thread(() -> {
            try {
                java.io.File dbFile = getDatabasePath(DataStore.DATABASE_NAME);
                if (!dbFile.isFile()) return;
                android.database.sqlite.SQLiteDatabase rdb = android.database.sqlite.SQLiteDatabase.openDatabase(
                        dbFile.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
                try {
                    String activeId = "";
                    try (android.database.Cursor mc = rdb.rawQuery(
                            "SELECT value FROM meta WHERE key='activeDataset'", null)) {
                        if (mc.moveToFirst()) activeId = mc.getString(0);
                    }
                    if (activeId.isEmpty()) return;
                    int matchCount = 0;
                    try (android.database.Cursor cc = rdb.rawQuery(
                            "SELECT COUNT(*) FROM records WHERE dataset_id=? AND (asset=? COLLATE NOCASE OR asset LIKE ? COLLATE NOCASE)",
                            new String[]{activeId, target, "%" + target})) {
                        if (cc.moveToFirst()) matchCount = cc.getInt(0);
                    }
                    try (android.database.Cursor c = rdb.rawQuery(
                            "SELECT name,asset,boxRow,boxColumn,area FROM records "
                                    + "WHERE dataset_id=? AND (asset=? COLLATE NOCASE OR asset LIKE ? COLLATE NOCASE) LIMIT 1",
                            new String[]{activeId, target, "%" + target})) {
                        if (!c.moveToFirst()) return;
                        String name = c.getString(0);
                        String asset = c.getString(1);
                        String row = c.getString(2);
                        String col = c.getString(3);
                        String area = c.getString(4);
                        String pos = (!row.isEmpty() && !col.isEmpty()) ? (row + "行" + col + "列 ") : "";
                        String uiMsg = matchCount > 1
                                ? ("⚠ 重复表号(×" + matchCount + ")：" + pos + name)
                                : ("已录入第 " + seq + " 个：" + pos + name);
                        String ttsText = matchCount > 1
                                ? ("注意重复表号，共" + matchCount + "户，" + buildBatchTtsText(name, asset, row, col, area))
                                : buildBatchTtsText(name, asset, row, col, area);
                        main.post(() -> {
                            if (!finished && resumed) updateBatchUi(uiMsg);
                        });
                        if (!ttsText.isEmpty()) ScanSpeech.speak(ScannerActivity.this, ttsText);
                    }
                } finally {
                    rdb.close();
                }
            } catch (Throwable ignored) {}
        }, "tongshi-batch-lookup").start();
    }

    private String buildBatchTtsText(String name, String asset, String row, String col, String area) {
        if (!AppSettings.isScanTtsEnabled(this)) return "";
        String fields = AppSettings.scanTtsFields(this);
        int len = AppSettings.scanTtsTailLen(this);
        StringBuilder sb = new StringBuilder();
        for (String key : fields.split(",")) {
            String k = key.trim();
            String part = "";
            if ("pos".equals(k) && !row.isEmpty() && !col.isEmpty()) part = row + "行" + col + "列";
            else if ("name".equals(k) && !name.isEmpty()) part = name;
            else if ("tail".equals(k) && !asset.isEmpty()) {
                String t = asset.length() > len ? asset.substring(asset.length() - len) : asset;
                StringBuilder sp = new StringBuilder("尾号 ");
                for (int i = 0; i < t.length(); i++) {
                    if (i > 0) sp.append(' ');
                    sp.append(t.charAt(i));
                }
                part = sp.toString();
            } else if ("area".equals(k) && !area.isEmpty()) part = area;
            if (!part.isEmpty()) {
                if (sb.length() > 0) sb.append('，');
                sb.append(part);
            }
        }
        return sb.toString();
    }

    private void finishBatch() {
        if (finished || !resumed) return;
        if (batchCodes.isEmpty()) {
            Toast.makeText(this, "请先扫描至少一个条码", Toast.LENGTH_SHORT).show();
            return;
        }
        finished = true;
        photoSession++;
        closeCamera();
        setResult(RESULT_OK, new Intent()
                .putStringArrayListExtra("barcodes", new ArrayList<>(batchCodes))
                .putExtra("from_photo", !batchHasLiveCameraScan));
        finish();
    }

    private void returnBarcode(String value, boolean fromPhoto) {
        if (finished || !resumed) return;
        if (WebDavSync.isAnyTeamQr(value)) {
            finished = true;
            photoSession++;
            closeCamera();
            notifySuccessFeedback();
            setResult(RESULT_OK, new Intent().putExtra("barcode", value.trim()).putExtra("from_photo", fromPhoto));
            finish();
            return;
        }
        if (!scanRules.accepts(value)) {
            showPhotoProblem("资产号不符合规则", ruleDescription() + "，请重新选择图片或继续扫码。");
            return;
        }
        if (batchMode) {
            boolean added = batchCodes.add(value);
            lastBatchCode = value;
            lastBatchAt = SystemClock.uptimeMillis();
            if (added) notifySuccessFeedback();
            else notifyDuplicateFeedback();
            String tail = value.length() > 8 ? "…" + value.substring(value.length() - 8) : value;
            updateBatchUi(added ? ("已加入清单：" + tail) : ("清单中已有：" + tail));
            continueAfterPhoto();
            return;
        }
        notifySuccessFeedback();
        finished = true;
        photoSession++;
        closeCamera();
        setResult(RESULT_OK, new Intent().putExtra("barcode", value).putExtra("from_photo", fromPhoto));
        finish();
    }

    /** Returns a manually entered or spoken tail code (4-12 digits) without live-camera 22-digit length rejection. */
    private void returnManualTail(String value) {
        if (finished || value == null) return;
        String clean = value.trim();
        if (clean.length() < 4) return;
        notifySuccessFeedback();
        finished = true;
        photoSession++;
        closeCamera();
        setResult(RESULT_OK, new Intent().putExtra("barcode", clean).putExtra("from_photo", true));
        finish();
    }

    private void cancel() {
        if (batchMode && !batchCodes.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("已扫描 " + batchCodes.size() + " 个条码")
                    .setMessage("要直接查询这 " + batchCodes.size() + " 个扫码结果，还是放弃返回？")
                    .setPositiveButton("查询清单", (d, w) -> finishBatch())
                    .setNegativeButton("放弃返回", (d, w) -> {
                        finished = true;
                        photoSession++;
                        setResult(RESULT_CANCELED);
                        finish();
                    })
                    .show();
            return;
        }
        finished = true;
        photoSession++;
        setResult(RESULT_CANCELED);
        finish();
    }

    private String ruleDescription() {
        int[] lengths = scanRules.lengths();
        if (lengths.length == 0) return scanRules.numericOnly()
                ? "仅接受数字资产号 · 双指可缩放" : "识别条形码与二维码 · 双指可缩放";
        StringBuilder label = new StringBuilder("仅接受 ");
        for (int i = 0; i < lengths.length && i < 6; i++) {
            if (i > 0) label.append(" / ");
            label.append(lengths[i]);
        }
        if (lengths.length > 6) label.append(" 等");
        label.append(scanRules.numericOnly() ? " 位数字资产号" : " 位资产号");
        return label.toString();
    }

    private void configureZoom(Camera active) {
        try {
            Camera.Parameters parameters = active.getParameters();
            zoomSteps = parameters.isZoomSupported()
                    ? new ZoomSteps(parameters.getZoomRatios(), parameters.getMaxZoom())
                    : new ZoomSteps(null, 0);
            if (zoomSteps.supported()) {
                int target = zoomSteps.closestIndex(requestedZoomRatio);
                parameters.setZoom(target);
                active.setParameters(parameters);
                currentZoomIndex = active.getParameters().getZoom();
                requestedZoomRatio = zoomSteps.ratioAt(currentZoomIndex);
            }
        } catch (RuntimeException ignored) {
            // A vendor driver may advertise zoom but reject setParameters. Scanning remains usable.
            zoomSteps = new ZoomSteps(null, 0);
        }
        updateZoomControls();
    }

    private void requestZoom(int index) {
        Camera active = camera;
        if (active == null || !zoomSteps.supported() || !resumed || finished) return;
        if (index == currentZoomIndex && pendingZoomIndex < 0) return;
        if (index == pendingZoomIndex) return;
        // Cancel every outstanding frame before the lens state is changed. Its result must not
        // be delivered after a zoom gesture, even when ZXing was already decoding on the worker.
        session++;
        try { active.setOneShotPreviewCallback(null); } catch (RuntimeException ignored) { }
        pendingZoomIndex = index;
        main.removeCallbacks(zoomApply);
        main.postDelayed(zoomApply, 60);
    }

    private void applyPendingZoom() {
        Camera active = camera;
        int target = pendingZoomIndex;
        pendingZoomIndex = -1;
        if (active == null || target < 0 || !resumed || finished || !zoomSteps.supported()) return;
        try {
            Camera.Parameters parameters = active.getParameters();
            parameters.setZoom(target);
            active.setParameters(parameters);
            currentZoomIndex = active.getParameters().getZoom();
            requestedZoomRatio = zoomSteps.ratioAt(currentZoomIndex);
        } catch (RuntimeException error) {
            zoomSteps = new ZoomSteps(null, 0);
            Toast.makeText(this, "当前相机暂不支持调整变焦，可移动手机对准条码", Toast.LENGTH_SHORT).show();
        }
        updateZoomControls();
        if (camera == active && resumed) requestFrame(active, ++session);
    }

    private void updateZoomControls() {
        boolean supported = camera != null && zoomSteps.supported();
        zoomSlider.setEnabled(supported);
        zoomSlider.setAlpha(supported ? 1f : .4f);
        zoomLabel.setText(supported ? "变焦 " + ZoomSteps.label(zoomSteps.ratioAt(currentZoomIndex))
                : "变焦不可用");
        zoomSlider.setProgress(supported ? zoomSteps.progressForIndex(currentZoomIndex) : 0);
        zoomShortcuts.removeAllViews();
        if (!supported) {
            TextView disabled = text("可移动手机距离，或从本地图片识别", 11, Color.rgb(160, 184, 187));
            disabled.setGravity(Gravity.CENTER);
            zoomShortcuts.addView(disabled, new LinearLayout.LayoutParams(-1, -1));
            return;
        }
        for (int index : zoomSteps.shortcuts()) {
            TextView choice = text(ZoomSteps.label(zoomSteps.ratioAt(index)), 12,
                    index == currentZoomIndex ? Color.rgb(7, 37, 34) : Color.WHITE);
            choice.setGravity(Gravity.CENTER);
            choice.setBackground(rounded(index == currentZoomIndex ? TEAL : Color.rgb(35, 57, 63), 10));
            choice.setContentDescription("变焦到 " + ZoomSteps.label(zoomSteps.ratioAt(index)));
            choice.setOnClickListener(view -> requestZoom(index));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1);
            params.setMargins(dp(4), 0, dp(4), 0);
            zoomShortcuts.addView(choice, params);
        }
    }

    private void focus() {
        focusAt(-1, -1);
    }

    private void focusAt(float tapX, float tapY) {
        Camera active = camera;
        if (active == null) return;
        try {
            Camera.Parameters parameters = active.getParameters();
            try {
                int x = 0, y = 0;
                if (tapX >= 0 && tapY >= 0 && root != null && root.getWidth() > 0 && root.getHeight() > 0) {
                    x = Math.round(2000f * tapX / root.getWidth() - 1000);
                    y = Math.round(2000f * tapY / root.getHeight() - 1000);
                } else if (liveRegion != null && previewWidth > 0 && previewHeight > 0) {
                    x = Math.round(2000f * (liveRegion[0] + liveRegion[2] / 2f) / previewWidth - 1000);
                    y = Math.round(2000f * (liveRegion[1] + liveRegion[3] / 2f) / previewHeight - 1000);
                }
                x = Math.max(-750, Math.min(750, x)); y = Math.max(-750, Math.min(750, y));
                List<Camera.Area> area = Collections.singletonList(new Camera.Area(
                        new Rect(x - 220, y - 220, x + 220, y + 220), 900));
                if (parameters.getMaxNumFocusAreas() > 0) parameters.setFocusAreas(area);
                if (parameters.getMaxNumMeteringAreas() > 0) parameters.setMeteringAreas(area);
                active.setParameters(parameters);
            } catch (RuntimeException ignored) { }
            String mode = active.getParameters().getFocusMode();
            if (Camera.Parameters.FOCUS_MODE_AUTO.equals(mode)
                    || Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE.equals(mode)
                    || Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO.equals(mode)) {
                active.cancelAutoFocus();
                active.autoFocus((success, c) -> {
                    main.postDelayed(() -> {
                        if (camera == active && resumed) {
                            try { active.cancelAutoFocus(); } catch (RuntimeException ignored) { }
                        }
                    }, 500);
                    main.postDelayed(() -> {
                        if (camera == active && resumed) {
                            try {
                                Camera.Parameters p = active.getParameters();
                                List<String> fm = p.getSupportedFocusModes();
                                if (fm != null && fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)
                                        && !Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE.equals(p.getFocusMode())) {
                                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                                    active.setParameters(p);
                                }
                            } catch (RuntimeException ignored) { }
                        }
                    }, 2500);
                });
            }
        } catch (RuntimeException ignored) { }
    }

    private void periodicFocusFallback() {
        Camera active = camera;
        if (active == null || !resumed || finished) return;
        try {
            String mode = active.getParameters().getFocusMode();
            if (Camera.Parameters.FOCUS_MODE_AUTO.equals(mode)) {
                focus();
            }
        } catch (RuntimeException ignored) { }
        main.postDelayed(autoRefocusTask, 2800);
    }

    private void restoreTorchIfDesired(Camera active) {
        if (!desiredTorch || active == null) return;
        try {
            Camera.Parameters params = active.getParameters();
            List<String> supported = params.getSupportedFlashModes();
            if (supported != null && supported.contains(Camera.Parameters.FLASH_MODE_TORCH)) {
                params.setFlashMode(Camera.Parameters.FLASH_MODE_TORCH);
                active.setParameters(params);
                torch = true;
            }
        } catch (RuntimeException ignored) { }
    }

    private void toggleTorch() {
        if (camera == null) return;
        try {
            Camera.Parameters params = camera.getParameters();
            List<String> supported = params.getSupportedFlashModes();
            if (supported == null || !supported.contains(Camera.Parameters.FLASH_MODE_TORCH)) {
                updateTorchButton();
                return;
            }
            boolean next = !torch;
            params.setFlashMode(next ? Camera.Parameters.FLASH_MODE_TORCH : Camera.Parameters.FLASH_MODE_OFF);
            camera.setParameters(params);
            torch = next;
            desiredTorch = next;
            updateTorchButton();
        } catch (RuntimeException e) {
            Toast.makeText(this, "补光灯暂时不可用", Toast.LENGTH_SHORT).show();
        }
    }

    private void updateTorchButton() {
        boolean supported = false;
        if (camera != null) {
            try {
                List<String> modes = camera.getParameters().getSupportedFlashModes();
                supported = modes != null && modes.contains(Camera.Parameters.FLASH_MODE_TORCH)
                        && modes.contains(Camera.Parameters.FLASH_MODE_OFF);
            } catch (RuntimeException ignored) { }
        }
        torchButton.setEnabled(supported);
        torchButton.setAlpha(supported ? 1f : 0.45f);
        torchButton.setText(supported ? (torch ? "补光:开" : "打开补光") : "补光不可用");
        if (supported) {
            torchButton.setBackground(rounded(torch ? TEAL : Color.rgb(35, 57, 63), 15));
            torchButton.setTextColor(torch ? Color.rgb(7, 37, 34) : Color.WHITE);
        } else {
            torchButton.setBackground(rounded(Color.rgb(35, 57, 63), 15));
            torchButton.setTextColor(Color.WHITE);
        }
    }

    private void closeCamera() {
        session++;
        main.removeCallbacks(zoomApply);
        main.removeCallbacks(autoRefocusTask);
        pendingZoomIndex = -1;
        if (finder != null) finder.setScanning(false);
        Camera old = camera;
        camera = null;
        torch = false;
        if (old != null) {
            try { old.setOneShotPreviewCallback(null); } catch (RuntimeException ignored) { }
            try { old.setErrorCallback(null); } catch (RuntimeException ignored) { }
            try { old.stopPreview(); } catch (RuntimeException ignored) { }
            try { old.release(); } catch (RuntimeException ignored) { }
        }
        if (torchButton != null) updateTorchButton();
        zoomSteps = new ZoomSteps(null, 0);
        if (zoomSlider != null) updateZoomControls();
    }

    private void showCameraError() {
        showNotice("暂时无法打开相机", "请关闭正在使用相机的其他应用后重试。也可以点下方“本地图片”识别，或返回手动输入。",
                "重新打开相机", this::openCameraIfReady);
    }

    private void showNotice(String title, String body, String actionText, Runnable action) {
        finder.setScanning(false);
        noticeTitle.setText(title);
        noticeBody.setText(body);
        noticeAction.setText(actionText);
        noticeAction.setVisibility(View.VISIBLE);
        noticeAction.setOnClickListener(v -> action.run());
        notice.setVisibility(View.VISIBLE);
    }

    private void pickPhoto() {
        if (finished || pickerActive || photoDecoding || !resumed) return;
        closeCamera();
        pickerActive = true;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, PHOTO_PICKER);
        } catch (ActivityNotFoundException | SecurityException error) {
            pickerActive = false;
            Toast.makeText(this, "无法打开图片选择器，请在系统中启用“文件”应用", Toast.LENGTH_LONG).show();
            resumeCamera();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == VOICE_TAIL) {
            pickerActive = false;
            if (resultCode != RESULT_OK || data == null) return;
            ArrayList<String> list = data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS);
            SpokenDigitsParser.Result parsed = SpokenDigitsParser.parseCandidates(list);
            if (!parsed.isDigits || parsed.text.length() < 4) {
                Toast.makeText(this, "未听清至少4位数字，请重试或点「输后5位」", Toast.LENGTH_SHORT).show();
                return;
            }
            String val = parsed.text;
            if (batchMode) {
                if (batchCodes.add(val)) {
                    notifySuccessFeedback();
                    updateBatchUi("语音加入尾号：" + val);
                    lookupBatchFeedbackAsync(val, batchCodes.size());
                } else {
                    notifyDuplicateFeedback();
                    ScanSpeech.speak(this, "已扫过");
                }
            } else {
                returnManualTail(val);
            }
            return;
        }
        if (requestCode != PHOTO_PICKER) return;
        pickerActive = false;
        if (finished) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            resumeCamera();
            return;
        }
        Uri selected = data.getData();
        if (!"content".equalsIgnoreCase(selected.getScheme()) && !"file".equalsIgnoreCase(selected.getScheme())) {
            Toast.makeText(this, "请选择系统图片选择器中的图片", Toast.LENGTH_LONG).show();
            resumeCamera();
            return;
        }
        // Activity results can arrive before onResume; defer until this screen is visible.
        if (resumed) decodePhoto(selected);
        else pendingPhoto = selected;
    }

    private static final class OcrCandidateMatch {
        final String code;
        final int exactCount;
        final String exactName;
        final String tailCode;
        final int tailCount;
        final String tailName;

        OcrCandidateMatch(String code, int exactCount, String exactName,
                          String tailCode, int tailCount, String tailName) {
            this.code = code;
            this.exactCount = exactCount;
            this.exactName = exactName;
            this.tailCode = tailCode;
            this.tailCount = tailCount;
            this.tailName = tailName;
        }

        String displayLabel() {
            return code + "  ·  " + MeterOcrParser.describeMatchHint(
                    code, exactCount, exactName, tailCode, tailCount, tailName);
        }
    }

    private void captureLiveOcr() {
        if (finished || photoDecoding || photoChoiceVisible || ocrDecoding) return;
        if (camera == null) {
            Toast.makeText(this, "相机未就绪，可使用本地图片识别", Toast.LENGTH_SHORT).show();
            return;
        }
        ocrCapturePending = true;
        ocrDecoding = true;
        if (ocrButton != null) ocrButton.setEnabled(false);
        photoButton.setEnabled(false);
        showNotice("正在抓取清晰画面", "请保持手机稳定，对准条码下方电表数字…", "", () -> {});
        noticeAction.setVisibility(View.GONE);
        try {
            requestFrame(camera, ++session);
        } catch (RuntimeException err) {
            ocrCapturePending = false;
            ocrDecoding = false;
            if (ocrButton != null) ocrButton.setEnabled(true);
            photoButton.setEnabled(true);
            notice.setVisibility(View.GONE);
            Toast.makeText(this, "抓取画面失败，请重试", Toast.LENGTH_SHORT).show();
        }
    }

    private void runLiveOcrOnFrame(byte[] frameCopy, int width, int height, int[] roiCopy, int orientationCopy) {
        closeCamera();
        final int token = ++photoSession;
        showNotice("正在离线识别电表编码…", "离线 PaddleOCR 引擎识别中，不消耗流量，首次加载约 1~2 秒", "", () -> {});
        noticeAction.setVisibility(View.GONE);
        decoder.post(() -> {
            android.graphics.Bitmap bmp = null;
            RapidOcrHelper.ScanOutcome outcome;
            try {
                bmp = RapidOcrHelper.nv21RoiToBitmap(frameCopy, width, height, roiCopy, orientationCopy);
                if (token != photoSession) return;
                if (bmp == null) {
                    outcome = new RapidOcrHelper.ScanOutcome(Collections.emptyList(), "", 0L, "画面裁剪失败");
                } else {
                    outcome = RapidOcrHelper.recognizeBitmap(getApplicationContext(), bmp, scanRules);
                }
            } finally {
                if (bmp != null && !bmp.isRecycled()) bmp.recycle();
            }
            final RapidOcrHelper.ScanOutcome finalOutcome = outcome;
            main.post(() -> {
                if (finished || !resumed || token != photoSession || isFinishing()) return;
                ocrDecoding = false;
                if (ocrButton != null) ocrButton.setEnabled(true);
                photoButton.setEnabled(true);
                handleOcrOutcome(finalOutcome, false);
            });
        });
    }

    private void handleOcrOutcome(RapidOcrHelper.ScanOutcome outcome, boolean fromPhoto) {
        if (outcome == null) {
            showOcrEmptyDialog(fromPhoto, "未能完成识别，请对准清晰数字后重试。");
            return;
        }
        if (outcome.error != null && !outcome.error.isEmpty()) {
            showOcrEmptyDialog(fromPhoto, outcome.error);
            return;
        }
        if (outcome.candidates.isEmpty()) {
            String extra = outcome.rawText.isEmpty() ? "" : "\n\n识别到的文字预览：\n"
                    + (outcome.rawText.length() > 120 ? outcome.rawText.substring(0, 120) + "…" : outcome.rawText);
            showOcrEmptyDialog(fromPhoto,
                    "未识别到清晰的电表编码数字。请靠近一点、避免反光并重试。" + extra);
            return;
        }
        final int token = ++photoSession;
        final List<String> candidates = new ArrayList<>(outcome.candidates);
        showNotice("正在核对当前台账…", "已识别 " + candidates.size() + " 组候选数字，正在本地比对", "", () -> {});
        noticeAction.setVisibility(View.GONE);
        decoder.post(() -> {
            List<OcrCandidateMatch> matches = queryOcrMatches(candidates);
            main.post(() -> {
                if (finished || !resumed || token != photoSession || isFinishing()) return;
                notice.setVisibility(View.GONE);
                if (!batchMode && !matches.isEmpty()) {
                    OcrCandidateMatch top = matches.get(0);
                    if (scanRules.accepts(top.code) && top.exactCount == 1) {
                        returnBarcode(top.code, fromPhoto);
                        return;
                    }
                }
                showOcrResultDialog(matches, fromPhoto);
            });
        });
    }

    private List<OcrCandidateMatch> queryOcrMatches(List<String> candidates) {
        List<OcrCandidateMatch> results = new ArrayList<>();
        android.database.sqlite.SQLiteDatabase rdb = null;
        String activeId = "";
        try {
            java.io.File dbFile = getDatabasePath(DataStore.DATABASE_NAME);
            if (dbFile.isFile()) {
                rdb = android.database.sqlite.SQLiteDatabase.openDatabase(
                        dbFile.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
                try (android.database.Cursor mc = rdb.rawQuery("SELECT value FROM meta WHERE key='activeDataset'", null)) {
                    if (mc.moveToFirst()) activeId = mc.getString(0);
                }
            }
            for (String code : candidates) {
                int exactCount = 0;
                String exactName = "";
                String tailCode = "";
                int tailCount = 0;
                String tailName = "";
                if (rdb != null && !activeId.isEmpty()) {
                    try (android.database.Cursor c = rdb.rawQuery(
                            "SELECT COUNT(*), MIN(name) FROM records WHERE dataset_id=? AND asset=? COLLATE NOCASE",
                            new String[]{activeId, code})) {
                        if (c.moveToFirst()) {
                            exactCount = c.getInt(0);
                            exactName = c.getString(1) == null ? "" : c.getString(1);
                        }
                    }
                    if (exactCount == 0 && code.length() >= 5) {
                        String[] tails = code.length() >= 8
                                ? new String[]{code.substring(code.length() - 8), code.substring(code.length() - 5)}
                                : new String[]{code.substring(code.length() - 5)};
                        for (String t : tails) {
                            String t5 = t.substring(t.length() - 5).toLowerCase();
                            try (android.database.Cursor tc = rdb.rawQuery(
                                    "SELECT COUNT(*), MIN(name) FROM records WHERE dataset_id=? AND assetTail5=? AND asset LIKE ?",
                                    new String[]{activeId, t5, "%" + t})) {
                                if (tc.moveToFirst() && tc.getInt(0) > 0) {
                                    tailCode = t;
                                    tailCount = tc.getInt(0);
                                    tailName = tc.getString(1) == null ? "" : tc.getString(1);
                                    break;
                                }
                            }
                        }
                    }
                }
                results.add(new OcrCandidateMatch(code, exactCount, exactName, tailCode, tailCount, tailName));
            }
        } catch (Throwable ignored) {
            for (int i = results.size(); i < candidates.size(); i++) {
                results.add(new OcrCandidateMatch(candidates.get(i), 0, "", "", 0, ""));
            }
        } finally {
            if (rdb != null) try { rdb.close(); } catch (Throwable ignored) {}
        }
        return results;
    }

    private void showOcrEmptyDialog(boolean fromPhoto, String message) {
        closeCamera();
        photoChoiceVisible = true;
        notice.setVisibility(View.GONE);
        new AlertDialog.Builder(this)
                .setTitle(fromPhoto ? "未识别到条码或电表编码" : "未识别到电表编码")
                .setMessage(message)
                .setPositiveButton(fromPhoto ? "重新选图" : "重拍OCR", (d, w) -> {
                    photoChoiceVisible = false;
                    if (fromPhoto) pickPhoto();
                    else {
                        resumeCamera();
                        main.postDelayed(this::captureLiveOcr, 350);
                    }
                })
                .setNeutralButton("输后5位", (d, w) -> {
                    photoChoiceVisible = false;
                    showQuickTailNumpad();
                })
                .setNegativeButton("继续扫码", (d, w) -> continueAfterPhoto())
                .setOnCancelListener(d -> continueAfterPhoto())
                .show();
    }

    private void showOcrResultDialog(List<OcrCandidateMatch> matches, boolean fromPhoto) {
        closeCamera();
        photoChoiceVisible = true;
        notice.setVisibility(View.GONE);

        OcrCandidateMatch initial = matches.get(0);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(18), dp(12), dp(18), dp(6));

        TextView sub = text("点选识别候选或直接微调数字（改 1 位即可实时预览命中）", 12, Color.rgb(75, 98, 95));
        panel.addView(sub, new LinearLayout.LayoutParams(-1, -2));

        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setText(initial.code);
        input.setSelection(initial.code.length());
        input.setTextSize(17f);
        input.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(-1, -2);
        inputLp.setMargins(0, dp(8), 0, dp(6));
        panel.addView(input, inputLp);

        final TextView livePreview = text(
                MeterOcrParser.describeMatchHint(initial.code, initial.exactCount, initial.exactName,
                        initial.tailCode, initial.tailCount, initial.tailName),
                13, Color.rgb(22, 116, 99));
        livePreview.setPadding(dp(8), dp(6), dp(8), dp(6));
        livePreview.setBackground(rounded(Color.rgb(235, 245, 240), 8));
        panel.addView(livePreview, new LinearLayout.LayoutParams(-1, -2));

        if (initial.exactCount == 0 && initial.tailCode != null && !initial.tailCode.isEmpty() && initial.tailCount > 0) {
            Button useTailBtn = action("改用尾号 " + initial.tailCode + " 查（命中 " + initial.tailCount + " 户）", false);
            useTailBtn.setTextSize(12);
            useTailBtn.setBackground(rounded(Color.rgb(226, 243, 236), 10));
            useTailBtn.setTextColor(Color.rgb(18, 63, 55));
            useTailBtn.setOnClickListener(v -> {
                input.setText(initial.tailCode);
                input.setSelection(initial.tailCode.length());
            });
            LinearLayout.LayoutParams tlLp = new LinearLayout.LayoutParams(-1, dp(38));
            tlLp.setMargins(0, dp(8), 0, 0);
            panel.addView(useTailBtn, tlLp);
        }

        if (matches.size() > 1) {
            TextView candTitle = text("其他识别候选（点击填入）：", 12, Color.rgb(75, 98, 95));
            candTitle.setPadding(0, dp(10), 0, dp(4));
            panel.addView(candTitle, new LinearLayout.LayoutParams(-1, -2));
            int limit = Math.min(matches.size(), 5);
            for (int i = 0; i < limit; i++) {
                final OcrCandidateMatch m = matches.get(i);
                TextView row = text(m.displayLabel(), 12, Color.rgb(20, 62, 56));
                row.setPadding(dp(10), dp(8), dp(10), dp(8));
                row.setBackground(rounded(Color.rgb(242, 247, 245), 8));
                row.setOnClickListener(v -> {
                    input.setText(m.code);
                    input.setSelection(m.code.length());
                });
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
                rLp.setMargins(0, 0, 0, dp(5));
                panel.addView(row, rLp);
            }
        }

        final int[] previewToken = {0};
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                final String q = s == null ? "" : s.toString().trim();
                final int tk = ++previewToken[0];
                if (q.length() < 4) {
                    livePreview.setText("请至少保留 4 位数字");
                    return;
                }
                livePreview.setText("正在核对当前库…");
                new Thread(() -> {
                    List<OcrCandidateMatch> ms = queryOcrMatches(Collections.singletonList(q));
                    if (ms.isEmpty()) return;
                    OcrCandidateMatch m = ms.get(0);
                    final String hint = MeterOcrParser.describeMatchHint(
                            m.code, m.exactCount, m.exactName, m.tailCode, m.tailCount, m.tailName);
                    main.post(() -> { if (previewToken[0] == tk) livePreview.setText(hint); });
                }, "tongshi-ocr-preview").start();
            }
        });

        new AlertDialog.Builder(this)
                .setTitle("离线 OCR 识别结果")
                .setView(panel)
                .setPositiveButton(batchMode ? "加入连扫" : "立即查表", (d, w) -> {
                    String val = input.getText() == null ? "" : input.getText().toString().trim();
                    photoChoiceVisible = false;
                    if (val.length() < 4) {
                        Toast.makeText(this, "请至少输入 4 位数字", Toast.LENGTH_SHORT).show();
                        continueAfterPhoto();
                        return;
                    }
                    if (batchMode) {
                        if (batchCodes.add(val)) {
                            notifySuccessFeedback();
                            updateBatchUi("OCR加入：" + val);
                            lookupBatchFeedbackAsync(val, batchCodes.size());
                        } else {
                            notifyDuplicateFeedback();
                        }
                        continueAfterPhoto();
                    } else if (scanRules.accepts(val)) {
                        returnBarcode(val, fromPhoto);
                    } else {
                        returnManualTail(val);
                    }
                })
                .setNeutralButton(fromPhoto ? "重新选图" : "重拍OCR", (d, w) -> {
                    photoChoiceVisible = false;
                    if (fromPhoto) pickPhoto();
                    else {
                        resumeCamera();
                        main.postDelayed(this::captureLiveOcr, 350);
                    }
                })
                .setNegativeButton("继续扫码", (d, w) -> continueAfterPhoto())
                .setOnCancelListener(d -> continueAfterPhoto())
                .show();
    }

    private void decodePhoto(Uri uri) {
        closeCamera();
        photoDecoding = true;
        photoButton.setEnabled(false);
        if (ocrButton != null) ocrButton.setEnabled(false);
        int token = ++photoSession;
        showNotice("正在识别图片", "只在手机本机读取条码，不会上传图片。请稍候…", "", () -> { });
        noticeAction.setVisibility(View.GONE);
        decoder.post(() -> {
            List<String> values = null;
            boolean strictMatched = true;
            String problem = null;
            RapidOcrHelper.ScanOutcome ocrFallback = null;
            try {
                values = PhotoBarcodeDecoder.decode(getContentResolver(), uri, scanRules,
                        () -> token != photoSession);
                if ((values == null || values.isEmpty()) && scanRules.enabled()) {
                    List<String> loose = PhotoBarcodeDecoder.decode(getContentResolver(), uri,
                            new ScanRules(new int[0], false), () -> token != photoSession);
                    if (loose != null && !loose.isEmpty()) {
                        values = loose;
                        strictMatched = false;
                    }
                }
                if ((values == null || values.isEmpty()) && !qrConfigMode && token == photoSession) {
                    main.post(() -> {
                        if (finished || !resumed || token != photoSession || isFinishing()) return;
                        noticeTitle.setText("正在离线 OCR 识别电表编码");
                        noticeBody.setText("未检测到清晰条码，自动启用离线 OCR 识别数字，不消耗流量…");
                    });
                    android.graphics.Bitmap bmp = null;
                    try {
                        bmp = PhotoBarcodeDecoder.loadUprightBitmap(getContentResolver(), uri, RapidOcrHelper.DEFAULT_MAX_SIDE);
                        if (token == photoSession && bmp != null) {
                            ocrFallback = RapidOcrHelper.recognizeBitmap(getApplicationContext(), bmp, scanRules);
                        }
                    } finally {
                        if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                    }
                }
            } catch (CancellationException ignored) {
                return;
            } catch (OutOfMemoryError error) {
                problem = "图片过大，请先裁剪保留条码区域，再重新选择。";
            } catch (IOException | SecurityException | IllegalArgumentException error) {
                problem = "无法读取图片。请确认图片完整、可在相册打开，再重新选择。";
            } catch (RuntimeException error) {
                problem = "这张图片暂时无法识别，请更换清晰图片后重试。";
            }
            final List<String> decoded = values;
            final boolean usedStrict = strictMatched;
            final String error = problem;
            final RapidOcrHelper.ScanOutcome finalOcr = ocrFallback;
            main.post(() -> {
                if (finished || !resumed || token != photoSession || isFinishing()) return;
                photoDecoding = false;
                photoButton.setEnabled(true);
                if (ocrButton != null) ocrButton.setEnabled(true);
                if (error != null) showPhotoProblem("图片读取失败", error);
                else if (decoded == null || decoded.isEmpty()) {
                    if (finalOcr != null) {
                        handleOcrOutcome(finalOcr, true);
                    } else {
                        showPhotoProblem(
                                scanRules.enabled() ? "未识别到符合位数规则的资产号" : "未识别到条码",
                                (scanRules.enabled() ? ruleDescription() + "。" : "")
                                + "请选择清晰且完整的条形码或二维码图片，可先裁剪到条码附近后重试。");
                    }
                } else if (!usedStrict) showLooseBarcodePrompt(decoded);
                else if (decoded.size() == 1) returnBarcode(decoded.get(0), true);
                else choosePhotoBarcode(decoded);
            });
        });
    }

    private void showLooseBarcodePrompt(List<String> values) {
        closeCamera();
        photoChoiceVisible = true;
        notice.setVisibility(View.GONE);
        String first = values.get(0).replace('\n', ' ').replace('\r', ' ');
        String preview = first.length() > 32 ? first.substring(0, 32) + "…" : first;
        String msg = (scanRules.enabled() ? ruleDescription() + "。\n" : "")
                + "图片中检测到以下通用条码（共 " + first.length() + " 位）：\n" + preview
                + (batchMode ? "\n\n是否直接加入当前连扫清单？" : "\n\n是否仍直接用此条码搜索当前数据库？");
        new AlertDialog.Builder(this).setTitle("条码位数与当前库不符")
                .setMessage(msg)
                .setPositiveButton(batchMode ? "加入连扫清单" : "直接按此码搜索", (d, w) -> {
                    photoChoiceVisible = false;
                    if (batchMode) {
                        boolean added = batchCodes.add(first);
                        lastBatchCode = first;
                        lastBatchAt = android.os.SystemClock.uptimeMillis();
                        if (added) notifySuccessFeedback();
                        else notifyDuplicateFeedback();
                        String tail = first.length() > 8 ? "…" + first.substring(first.length() - 8) : first;
                        updateBatchUi(added ? ("已加入清单：" + tail) : ("清单中已有：" + tail));
                        continueAfterPhoto();
                        return;
                    }
                    notifySuccessFeedback();
                    finished = true;
                    photoSession++;
                    closeCamera();
                    setResult(RESULT_OK, new Intent().putExtra("barcode", first).putExtra("from_photo", true));
                    finish();
                })
                .setNeutralButton("重新选图", (d, w) -> {
                    photoChoiceVisible = false;
                    pickPhoto();
                })
                .setNegativeButton("继续扫码", (d, w) -> continueAfterPhoto())
                .setOnCancelListener(d -> continueAfterPhoto()).show();
    }

    private void showPhotoProblem(String title, String body) {
        closeCamera();
        photoChoiceVisible = true;
        notice.setVisibility(View.GONE);
        new AlertDialog.Builder(this).setTitle(title).setMessage(body)
                .setPositiveButton("重新选图", (dialog, which) -> {
                    photoChoiceVisible = false;
                    pickPhoto();
                })
                .setNegativeButton("继续扫码", (dialog, which) -> continueAfterPhoto())
                .setOnCancelListener(dialog -> continueAfterPhoto()).show();
    }

    private void choosePhotoBarcode(List<String> values) {
        photoChoiceVisible = true;
        notice.setVisibility(View.GONE);
        List<String> accepted = new ArrayList<>();
        for (String v : values) {
            if ((WebDavSync.isAnyTeamQr(v) || scanRules.accepts(v)) && !accepted.contains(v)) accepted.add(v);
        }
        final List<String> candidates = accepted.isEmpty() ? values : accepted;
        String[] labels = new String[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            String value = candidates.get(i).replace('\n', ' ').replace('\r', ' ');
            labels[i] = value.length() > 140 ? value.substring(0, 140) + "…" : value;
        }
        String allLabel = batchMode ? ("全部加入清单(" + candidates.size() + ")") : ("全部批量查询(" + candidates.size() + ")");
        new AlertDialog.Builder(this).setTitle("识别到 " + candidates.size() + " 个条码，点选单个或全部批量")
                .setItems(labels, (dialog, which) -> {
                    photoChoiceVisible = false;
                    returnBarcode(candidates.get(which), true);
                })
                .setPositiveButton(allLabel, (dialog, which) -> {
                    photoChoiceVisible = false;
                    int addedCount = 0;
                    for (String code : candidates) {
                        if (scanRules.accepts(code) && batchCodes.add(code)) {
                            lastBatchCode = code;
                            lastBatchAt = SystemClock.uptimeMillis();
                            addedCount++;
                        }
                    }
                    if (addedCount == 0 && batchCodes.isEmpty()) {
                        showPhotoProblem("资产号不符合规则", ruleDescription() + "，请重新选择清晰图片。");
                        return;
                    }
                    notifySuccessFeedback();
                    if (batchMode) {
                        updateBatchUi("已从图片批量加入 " + addedCount + " 个条码");
                        resumeCamera();
                    } else {
                        batchMode = true;
                        finishBatch();
                    }
                })
                .setNegativeButton("继续扫码", (dialog, which) -> continueAfterPhoto())
                .setNeutralButton("重新选图", (dialog, which) -> {
                    photoChoiceVisible = false;
                    pickPhoto();
                })
                .setOnCancelListener(dialog -> continueAfterPhoto()).show();
    }

    private void continueAfterPhoto() {
        photoChoiceVisible = false;
        notice.setVisibility(View.GONE);
        resumeCamera();
    }

    private TextView text(String label, int size, int color) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setFontFeatureSettings("kern");
        return view;
    }

    private Button action(String label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(15);
        button.setAllCaps(false);
        button.setTextColor(primary ? Color.rgb(7, 37, 34) : Color.WHITE);
        button.setTypeface(null, android.graphics.Typeface.BOLD);
        button.setBackground(rounded(primary ? TEAL : Color.rgb(35, 57, 63), 15));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        return button;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private final class Viewfinder extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean scanning;
        private float focusX = -1, focusY = -1;
        private long focusShownAt;
        private long flashShownAt;
        private boolean flashDuplicate;

        Viewfinder() {
            super(ScannerActivity.this);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setScanning(boolean value) { scanning = value; invalidate(); }

        void showFocusRing(float x, float y) {
            focusX = x; focusY = y;
            focusShownAt = SystemClock.uptimeMillis();
            invalidate();
        }

        void flashScanSuccess(boolean duplicate) {
            flashShownAt = SystemClock.uptimeMillis();
            flashDuplicate = duplicate;
            postInvalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float left = getWidth() * LiveBarcodeDecoder.GUIDE_SIDE_MARGIN;
            float right = getWidth() - left;
            float center = getHeight() * LiveBarcodeDecoder.GUIDE_CENTER_Y;
            float halfHeight = LiveBarcodeDecoder.guideHalfHeight(getHeight(),
                    getResources().getDisplayMetrics().density);
            float top = center - halfHeight;
            float bottom = center + halfHeight;
            paint.setColor(Color.argb(135, 4, 16, 21));
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRect(0, 0, getWidth(), top, paint);
            canvas.drawRect(0, bottom, getWidth(), getHeight(), paint);
            canvas.drawRect(0, top, left, bottom, paint);
            canvas.drawRect(right, top, getWidth(), bottom, paint);
            paint.setColor(Color.argb(90, 255, 255, 255));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            canvas.drawRoundRect(new RectF(left, top, right, bottom), dp(12), dp(12), paint);
            paint.setColor(TEAL);
            paint.setStrokeWidth(dp(4));
            paint.setStrokeCap(Paint.Cap.ROUND);
            float corner = dp(26);
            canvas.drawLine(left, top + corner, left, top, paint);
            canvas.drawLine(left, top, left + corner, top, paint);
            canvas.drawLine(right - corner, top, right, top, paint);
            canvas.drawLine(right, top, right, top + corner, paint);
            canvas.drawLine(left, bottom - corner, left, bottom, paint);
            canvas.drawLine(left, bottom, left + corner, bottom, paint);
            canvas.drawLine(right - corner, bottom, right, bottom, paint);
            canvas.drawLine(right, bottom, right, bottom - corner, paint);
            if (flashShownAt > 0) {
                long flashAge = SystemClock.uptimeMillis() - flashShownAt;
                if (flashAge < 260) {
                    float k = 1f - flashAge / 260f;
                    int r = flashDuplicate ? 245 : 70;
                    int g = flashDuplicate ? 190 : 255;
                    int b = flashDuplicate ? 70 : 210;
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Color.argb(Math.round(52 * k), r, g, b));
                    canvas.drawRoundRect(new RectF(left, top, right, bottom), dp(12), dp(12), paint);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(dp(4));
                    paint.setColor(Color.argb(Math.round(240 * k), r, g, b));
                    canvas.drawRoundRect(new RectF(left, top, right, bottom), dp(12), dp(12), paint);
                    postInvalidateDelayed(25);
                } else {
                    flashShownAt = 0;
                }
            }
            if (scanning) {
                float progress = (SystemClock.uptimeMillis() % 2600) / 2600f;
                float lineY = top + dp(12) + (bottom - top - dp(24)) * (float) ((1 - Math.cos(progress * Math.PI * 2)) / 2);
                paint.setStrokeWidth(dp(1.5f));
                paint.setColor(Color.argb(190, 49, 215, 188));
                canvas.drawLine(left + dp(12), lineY, right - dp(12), lineY, paint);
                postInvalidateDelayed(40);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            paint.setTextSize(dp(17));
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("条码或下方数字放入框内 · 轻点对焦", getWidth() / 2f, bottom + dp(30), paint);
            if (focusX >= 0 && focusY >= 0) {
                long elapsed = SystemClock.uptimeMillis() - focusShownAt;
                if (elapsed < 720) {
                    float t = elapsed / 720f;
                    int alpha = Math.round(230 * (1f - t * t));
                    float radius = dp(34) * (1f - 0.25f * Math.min(1f, t * 3f));
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(dp(2));
                    paint.setColor(Color.argb(alpha, 49, 215, 188));
                    canvas.drawCircle(focusX, focusY, radius, paint);
                    postInvalidateDelayed(30);
                } else {
                    focusX = -1;
                }
            }
        }
    }
}
