package cn.tongshi.lookup.metercheck;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main offline WebView shell for 台区核表.
 * Blocks ALL network loading even inside WebView, exposes narrow local JS bridge `window.MeterCheck`,
 * handles camera/gallery OCR screen imports, watermarked evidence photos, SAF table imports, and exports.
 */
public final class MeterCheckActivity extends Activity {
    public static final String EXTRA_PULL_AREA_NAME = "mc_pull_area_name";
    public static final String EXTRA_PULL_DATABASE_ID = "mc_pull_database_id";
    private static final int REQ_PICK_OCR_IMAGES = 101;
    private static final int REQ_CAPTURE_OCR_PHOTO = 102;
    private static final int REQ_PICK_TABLE_FILE = 103;
    private static final int REQ_CAPTURE_EVIDENCE = 104;
    private static final int REQ_CAMERA_PERM = 201;

    private WebView webView;
    private cn.tongshi.lookup.core.bridge.BridgeRouter coreBridge;
    private MeterCheckDb db;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private File pendingCameraFile;
    private long pendingEvidenceMeterId = -1L;
    private long pendingEvidenceScanId = -1L;
    private long pendingEvidenceDistrictId = -1L;
    private String pendingEvidenceAsset = "";
    private String pendingEvidenceAccount = "";
    private String pendingEvidenceTags = "";
    private Runnable pendingCameraAction;

    // In-memory OCR staging list for multi-photo computer-screen import + dedup merge
    private final List<TableOcrCluster.ParsedRow> stagedOcrRows = new ArrayList<>();
    private TableOcrCluster.ColumnBands stagedBands = null;
    private TableOcrCluster.TableColumnMap stagedTableColMap = null;
    private int stagedPageCounter = 0;

    // Pending Excel/CSV temp file for multi-sheet picker & manual column mapping
    private File pendingTableFile = null;
    private boolean pendingTableIsXlsx = false;
    private List<List<String>> pendingTableMatrix = null;

    @Override protected void attachBaseContext(Context newBase) {
        float raw = newBase.getResources().getConfiguration().fontScale;
        super.attachBaseContext(newBase);
        Configuration override = new Configuration();
        override.fontScale = cn.tongshi.lookup.AppSettings.clampNativeFontScale(raw > 0f ? raw : 1.0f, true);
        applyOverrideConfiguration(override);
    }

    private static int resolveWindowBg(boolean dark, String skin) {
        if ("green".equals(skin)) return dark ? 0xff0b1210 : 0xffeff5f3;
        if ("iron".equals(skin)) return dark ? 0xff090a0d : 0xffefefef;
        return dark ? 0xff0c1117 : 0xfff1f4f8;
    }

    private void applyWindowAppearance(boolean dark, String skin) {
        int bg = resolveWindowBg(dark, skin);
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(dark ? 0
                : (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR));
        if (webView != null) webView.setBackgroundColor(bg);
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent launch = getIntent();
        String theme = launch != null ? launch.getStringExtra("mc_theme") : "light";
        String contrast = launch != null ? launch.getStringExtra("mc_contrast") : "normal";
        String font = launch != null ? launch.getStringExtra("mc_font") : "normal";
        String skin = launch != null ? launch.getStringExtra("mc_skin") : "cobalt";
        String openView = launch != null ? launch.getStringExtra("mc_open_view") : "";
        if (theme == null || theme.isEmpty()) theme = "light";
        if (contrast == null || contrast.isEmpty()) contrast = "normal";
        if (font == null || font.isEmpty()) font = "normal";
        if (skin == null || skin.isEmpty()) skin = "cobalt";
        if (openView == null) openView = "";
        boolean dark = "dark".equalsIgnoreCase(theme);
        applyWindowAppearance(dark, skin);

        db = MeterCheckDb.get(this);
        ScanFeedback.warmup(this);

        webView = new WebView(this);
        webView.setBackgroundColor(resolveWindowBg(dark, skin));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setTextZoom(100);
        // Allow local https://app.local/ interception for crops/photos/previews while blocking ALL external hosts in shouldInterceptRequest!
        ws.setBlockNetworkLoads(false);
        ws.setBlockNetworkImage(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setAllowFileAccessFromFileURLs(false);
        ws.setAllowUniversalAccessFromFileURLs(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (u != null && "file".equals(u.getScheme())) {
                    return null; // allow local android_asset
                }
                if (u != null && "https".equals(u.getScheme()) && "app.local".equals(u.getHost())) {
                    return serveLocalAsset(u.getPath());
                }
                // Hard-block every external network request initiated by WebView.
                return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", null,
                        new java.io.ByteArrayInputStream(new byte[0]));
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // Prevent navigating out to external websites or unverified links.
                return true;
            }
        });

        webView.addJavascriptInterface(new Bridge(), "MeterCheck");
        coreBridge = new cn.tongshi.lookup.core.bridge.BridgeRouter(this, webView)
                .register("system.info", params -> new org.json.JSONObject()
                        .put("version", "4.0.0")
                        .put("module", "metercheck")
                        .put("sdkInt", android.os.Build.VERSION.SDK_INT))
                .register("camera.lenses", params -> cn.tongshi.lookup.core.camera.Camera2LensProbe.probeSummaryJson(MeterCheckActivity.this))
                .register("media.stats", params -> cn.tongshi.lookup.core.media.MediaStoreManager.getStorageStats(MeterCheckActivity.this));
        webView.addJavascriptInterface(coreBridge, "TSCoreBridge");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/metercheck/index.html?theme=" + Uri.encode(theme)
                + "&contrast=" + Uri.encode(contrast) + "&font=" + Uri.encode(font)
                + "&skin=" + Uri.encode(skin)
                + (openView.isEmpty() ? "" : ("&view=" + Uri.encode(openView))));

        handleIncomingShareIntent(getIntent());
        handlePullAreaIntent(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && (intent.hasExtra("mc_theme") || intent.hasExtra("mc_contrast") || intent.hasExtra("mc_font") || intent.hasExtra("mc_skin") || intent.hasExtra("mc_open_view"))) {
            String theme = intent.getStringExtra("mc_theme");
            String contrast = intent.getStringExtra("mc_contrast");
            String font = intent.getStringExtra("mc_font");
            String skin = intent.getStringExtra("mc_skin");
            String openView = intent.getStringExtra("mc_open_view");
            boolean dark = "dark".equalsIgnoreCase(theme);
            String cleanSkin = (skin == null || skin.isEmpty()) ? "cobalt" : skin;
            applyWindowAppearance(dark, cleanSkin);
            final String js = "try{window.TSUI&&window.TSUI.applyTheme({theme:"
                    + JSONObject.quote(dark ? "dark" : "light")
                    + ",highContrast:" + ("high".equalsIgnoreCase(contrast) ? "true" : "false")
                    + ",fontScale:" + JSONObject.quote(font == null || font.isEmpty() ? "normal" : font)
                    + ",skin:" + JSONObject.quote(cleanSkin)
                    + "});"
                    + (openView != null && !openView.isEmpty()
                        ? ("window.onAutoOpenView&&window.onAutoOpenView(" + JSONObject.quote(openView) + ");")
                        : "")
                    + "}catch(e){}";
            ui.post(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
        }
        handleIncomingShareIntent(intent);
        handlePullAreaIntent(intent);
    }

    private void handlePullAreaIntent(Intent intent) {
        if (intent == null) return;
        String areaName = intent.getStringExtra(EXTRA_PULL_AREA_NAME);
        String dbId = intent.getStringExtra(EXTRA_PULL_DATABASE_ID);
        if (areaName == null || areaName.trim().isEmpty()) return;
        intent.removeExtra(EXTRA_PULL_AREA_NAME);
        final String targetArea = areaName.trim();
        final String targetDbId = dbId == null ? "" : dbId;
        ui.postDelayed(() -> pullAreaAndOpenWorkspace(targetDbId, targetArea), 450);
    }

    private void pullAreaAndOpenWorkspace(final String dbId, final String areaName) {
        bg.execute(() -> {
            try {
                cn.tongshi.lookup.DataStore ds = cn.tongshi.lookup.MainActivity.getActiveDataStore();
                if (ds == null) throw new Exception("请先返回电能表速查首页等待数据库就绪");
                JSONArray rows = ds.exportAreaRowsForMeterCheck(dbId, areaName);
                if (rows.length() == 0) throw new Exception("未在该台区找到有效电表资产号");
                // Find existing district with same name or create a new one cleanly
                long distId = -1L;
                JSONArray dists = db.listDistricts();
                for (int i = 0; i < dists.length(); i++) {
                    JSONObject d = dists.optJSONObject(i);
                    if (d != null && areaName.equals(d.optString("name", "").trim())) {
                        distId = d.optLong("id", -1L);
                        break;
                    }
                }
                if (distId < 0) distId = db.createDistrict(areaName, "从电能表速查一键同步");
                JSONObject res = db.importMeters(distId, rows);
                JSONObject payload = new JSONObject()
                        .put("districtId", distId)
                        .put("districtName", areaName)
                        .put("inserted", res.optInt("inserted", 0))
                        .put("updated", res.optInt("updated", 0))
                        .put("total", rows.length());
                notifyJs("onAutoOpenPulledDistrict", payload.toString());
            } catch (Throwable e) {
                notifyJs("onNativeError", jsonStr("拉取台区失败：" + e.getMessage()));
            }
        });
    }

    private WebResourceResponse serveLocalAsset(String path) {
        if (path == null) return null;
        try {
            File base;
            String fileName;
            if (path.startsWith("/crops/")) {
                base = new File(getFilesDir(), "mc-crops");
                fileName = path.substring("/crops/".length());
            } else if (path.startsWith("/photos/")) {
                base = new File(getFilesDir(), "mc-photos");
                fileName = path.substring("/photos/".length());
            } else if (path.startsWith("/tmp/")) {
                base = new File(getCacheDir(), "mc-tmp");
                fileName = path.substring("/tmp/".length());
            } else {
                return null;
            }
            if (fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) return null;
            File target = new File(base, fileName).getCanonicalFile();
            File baseCanon = base.getCanonicalFile();
            if (!target.getPath().startsWith(baseCanon.getPath() + File.separator) || !target.isFile()) {
                return null;
            }
            return new WebResourceResponse("image/jpeg", null, new FileInputStream(target));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void handleIncomingShareIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        final List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        if (!uris.isEmpty()) {
            ui.postDelayed(() -> processOcrUrisAsync(uris, true, null), 600);
        }
    }

    @Override public void onBackPressed() {
        webView.evaluateJavascript("window.onAndroidBack && window.onAndroidBack()", res -> {
            if (!"true".equals(res)) {
                MeterCheckActivity.super.onBackPressed();
            }
        });
    }

    @Override protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.evaluateJavascript("window.onAppResume && window.onAppResume()", null);
        }
    }

    @Override protected void onDestroy() {
        bg.shutdownNow();
        ScanFeedback.shutdown();
        if (coreBridge != null) { coreBridge.shutdown(); coreBridge = null; }
        if (webView != null) { webView.removeJavascriptInterface("TSCoreBridge"); webView.destroy(); }
        super.onDestroy();
    }

    private void ensureCameraThen(Runnable action) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            action.run();
        } else {
            pendingCameraAction = action;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERM);
        }
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        if (req == REQ_CAMERA_PERM && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            Runnable r = pendingCameraAction;
            pendingCameraAction = null;
            if (r != null) r.run();
        } else {
            pendingCameraAction = null;
            Toast.makeText(this, "需要相机权限才能拍照/扫码", Toast.LENGTH_SHORT).show();
        }
    }

    private File createTempCameraFile(String prefix) {
        File dir = new File(getCacheDir(), "mc-tmp");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, prefix + "_" + System.currentTimeMillis() + ".jpg");
    }

    private void launchCameraCapture(int reqCode, String prefix) {
        ensureCameraThen(() -> {
            try {
                pendingCameraFile = createTempCameraFile(prefix);
                Uri outUri = cn.tongshi.lookup.LocalFileProvider.uriFor("mc-tmp", pendingCameraFile.getName());
                Intent it = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                it.putExtra(MediaStore.EXTRA_OUTPUT, outUri);
                it.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(it, reqCode);
            } catch (Throwable e) {
                notifyJs("onNativeError", jsonStr("无法启动相机：" + e.getMessage()));
            }
        });
    }

    @Override protected void onActivityResult(int reqCode, int resultCode, Intent data) {
        super.onActivityResult(reqCode, resultCode, data);
        if (resultCode != RESULT_OK) return;

        if (reqCode == REQ_CAPTURE_OCR_PHOTO && pendingCameraFile != null && pendingCameraFile.isFile()) {
            final File f = pendingCameraFile;
            pendingCameraFile = null;
            processOcrFileAsync(f, null, null);
        } else if (reqCode == REQ_PICK_OCR_IMAGES && data != null) {
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (!uris.isEmpty()) processOcrUrisAsync(uris, false, null);
        } else if (reqCode == REQ_PICK_TABLE_FILE && data != null && data.getData() != null) {
            importTableUriAsync(data.getData());
        } else if (reqCode == REQ_CAPTURE_EVIDENCE && pendingCameraFile != null && pendingCameraFile.isFile()) {
            saveEvidencePhotoAsync(pendingCameraFile);
            pendingCameraFile = null;
        }
    }

    private void processOcrFileAsync(final File file, final float[] quad, final TableOcrCluster.ColumnBands overrideBands) {
        String mode = MeterCheckSettings.isCloudReady(this) ? MeterCheckSettings.getOcrEngineMode(this) : "local";
        String startMsg = "table".equals(mode) ? "百度表格V2分列识别中..."
                : ("cloud".equals(mode) ? "百度云全页高精度识别中..." : "正在离线识别屏幕表格（高分辨率模式）...");
        notifyJs("onOcrProgress", "{\"busy\":true,\"msg\":\"" + startMsg + "\"}");
        bg.execute(() -> {
            try {
                TableOcrCluster.ColumnBands useBands = overrideBands != null ? overrideBands : stagedBands;
                float lowThresh = MeterCheckSettings.getLowConfThreshold(this);
                int nextPage = stagedPageCounter + 1;
                boolean isTable = "table".equals(mode);
                boolean isCloud = "cloud".equals(mode);
                ScreenPhotoProcessor.ProcessOutcome out;
                if (isTable) {
                    out = ScreenPhotoProcessor.processImageWithBaiduTableV2(this, null, file,
                            MeterCheckSettings.getBaiduApiKey(this), MeterCheckSettings.getBaiduSecretKey(this),
                            stagedTableColMap, lowThresh, nextPage, nextPage > 1);
                } else if (isCloud) {
                    out = ScreenPhotoProcessor.processImageWithBaiduCloud(this, null, file,
                            MeterCheckSettings.getBaiduApiKey(this), MeterCheckSettings.getBaiduSecretKey(this),
                            useBands, lowThresh, nextPage);
                } else {
                    out = ScreenPhotoProcessor.processImage(this, null, file, quad, useBands, lowThresh, nextPage, true);
                }
                stagedPageCounter = nextPage;
                if (out.detectedTableCols != null && out.detectedTableCols.assetCol >= 0) {
                    stagedTableColMap = out.detectedTableCols;
                }
                if (stagedBands == null && out.detectedBands != null && out.detectedBands.autoDetected) {
                    stagedBands = out.detectedBands;
                }
                TableOcrCluster.MergeResult mr = TableOcrCluster.mergeRows(stagedOcrRows, out.rows);
                stagedOcrRows.clear();
                stagedOcrRows.addAll(mr.merged);
                AssetNoRules.BatchPrefixReport pr = TableOcrCluster.applyPrefixChecks(stagedOcrRows);
                JSONObject payload = buildOcrStateJson(out, mr, pr);
                if (isTable) {
                    String colTip = out.columnSummary.isEmpty() ? "" : "（" + out.columnSummary + "）";
                    payload.put("cloudSummary", "百度表格V2识别完成：提取 " + out.rows.size() + " 条" + colTip);
                } else if (isCloud) {
                    payload.put("cloudSummary", "百度云全页高精度直识完成，本页提取 " + out.rows.size() + " 条");
                }
                notifyJs("onOcrResult", payload.toString());
                if ("local".equals(mode)) runCloudAutoReviewIfEnabled(out, mr, pr, 25, false);
                else if (isTable) runCloudAutoReviewIfEnabled(out, mr, pr, 10, true);
            } catch (Throwable e) {
                notifyJs("onOcrError", jsonStr("识别失败：" + e.getMessage()));
            }
        });
    }

    private void processOcrUrisAsync(final List<Uri> uris, final boolean autoOpenImport, final TableOcrCluster.ColumnBands overrideBands) {
        String mode = MeterCheckSettings.isCloudReady(this) ? MeterCheckSettings.getOcrEngineMode(this) : "local";
        boolean isTable = "table".equals(mode);
        boolean isCloud = "cloud".equals(mode);
        String prep = isTable ? "准备百度表格V2识别 " : (isCloud ? "准备百度云全页识别 " : "准备离线识别 ");
        notifyJs("onOcrProgress", "{\"busy\":true,\"msg\":\"" + prep + uris.size() + " 张截图...\"}");
        bg.execute(() -> {
            try {
                if (stagedOcrRows.isEmpty() && overrideBands == null) {
                    ScreenPhotoProcessor.resetSessionRotation();
                    stagedTableColMap = null;
                }
                float lowThresh = MeterCheckSettings.getLowConfThreshold(this);
                int totalAdded = 0, totalDeduped = 0, totalConflicts = 0;
                String colSummary = "";
                ScreenPhotoProcessor.ProcessOutcome lastOut = null;
                for (int i = 0; i < uris.size(); i++) {
                    final int step = i + 1;
                    String label = isTable ? "百度表格V2识别第 " : (isCloud ? "百度云全页高精度识别第 " : "正在识别第 ");
                    notifyJs("onOcrProgress", "{\"busy\":true,\"msg\":\"" + label + step + "/" + uris.size() + " 张...\"}");
                    TableOcrCluster.ColumnBands useBands = overrideBands != null ? overrideBands : stagedBands;
                    int nextPage = stagedPageCounter + 1;
                    ScreenPhotoProcessor.ProcessOutcome out;
                    if (isTable) {
                        out = ScreenPhotoProcessor.processImageWithBaiduTableV2(this, uris.get(i), null,
                                MeterCheckSettings.getBaiduApiKey(this), MeterCheckSettings.getBaiduSecretKey(this),
                                stagedTableColMap, lowThresh, nextPage, i > 0 || stagedPageCounter > 0);
                    } else if (isCloud) {
                        out = ScreenPhotoProcessor.processImageWithBaiduCloud(this, uris.get(i), null,
                                MeterCheckSettings.getBaiduApiKey(this), MeterCheckSettings.getBaiduSecretKey(this),
                                useBands, lowThresh, nextPage);
                    } else {
                        out = ScreenPhotoProcessor.processImage(this, uris.get(i), null, null, useBands, lowThresh, nextPage, true);
                    }
                    stagedPageCounter = nextPage;
                    lastOut = out;
                    if (out.detectedTableCols != null && out.detectedTableCols.assetCol >= 0) {
                        stagedTableColMap = out.detectedTableCols;
                    }
                    if (colSummary.isEmpty() && out.columnSummary != null && !out.columnSummary.isEmpty()) {
                        colSummary = out.columnSummary;
                    }
                    if (stagedBands == null && out.detectedBands != null && out.detectedBands.autoDetected) {
                        stagedBands = out.detectedBands;
                    }
                    TableOcrCluster.MergeResult mr = TableOcrCluster.mergeRows(stagedOcrRows, out.rows);
                    stagedOcrRows.clear();
                    stagedOcrRows.addAll(mr.merged);
                    totalAdded += mr.addedCount;
                    totalDeduped += mr.dedupedCount;
                    totalConflicts += mr.conflictCount;
                }
                AssetNoRules.BatchPrefixReport pr = TableOcrCluster.applyPrefixChecks(stagedOcrRows);
                TableOcrCluster.MergeResult sumMr = new TableOcrCluster.MergeResult(
                        stagedOcrRows, totalAdded, totalDeduped, totalConflicts);
                JSONObject payload = buildOcrStateJson(lastOut, sumMr, pr);
                payload.put("autoOpenImport", autoOpenImport);
                if (isTable) {
                    String colTip = colSummary.isEmpty() ? "" : " · " + colSummary;
                    payload.put("cloudSummary", "百度表格V2分列完成：" + uris.size() + " 页共 " + stagedOcrRows.size() + " 条" + colTip);
                } else if (isCloud) {
                    payload.put("cloudSummary", "百度云全页高精度识别完成：" + uris.size() + " 页共 " + stagedOcrRows.size() + " 条");
                }
                notifyJs("onOcrResult", payload.toString());
                if ("local".equals(mode)) runCloudAutoReviewIfEnabled(lastOut, sumMr, pr, 25, false);
                else if (isTable) runCloudAutoReviewIfEnabled(lastOut, sumMr, pr, 10, true);
            } catch (Throwable e) {
                notifyJs("onOcrError", jsonStr("识别失败：" + e.getMessage()));
            }
        });
    }

    /** Automatically sends ONLY cropped pure-digit asset-number cells marked `needsReview` to Baidu accurate_basic. */
    private void runCloudAutoReviewIfEnabled(ScreenPhotoProcessor.ProcessOutcome lastOut,
                                             TableOcrCluster.MergeResult mr,
                                             AssetNoRules.BatchPrefixReport pr,
                                             int maxCap,
                                             boolean tableAutoRepair) {
        if (!MeterCheckSettings.isCloudReady(this)) return;
        if (!tableAutoRepair && !MeterCheckSettings.isCloudAutoReview(this)) return;
        List<TableOcrCluster.ParsedRow> targets = new ArrayList<>();
        for (TableOcrCluster.ParsedRow r : stagedOcrRows) {
            boolean eligibleStatus = r.cloudStatus.isEmpty() || (tableAutoRepair && "TABLE_V2".equals(r.cloudStatus));
            if (r.needsReview && r.assetNo.length() <= 28 && r.cropPath != null && !r.cropPath.isEmpty() && eligibleStatus) {
                targets.add(r);
                if (targets.size() >= maxCap) break; // safety cap per batch to protect monthly free quota
            }
        }
        if (targets.isEmpty()) return;
        String ak = MeterCheckSettings.getBaiduApiKey(this);
        String sk = MeterCheckSettings.getBaiduSecretKey(this);
        File cropsDir = new File(getFilesDir(), "mc-crops");
        int agreed = 0, fixed = 0, conflict = 0;
        try {
            for (int i = 0; i < targets.size(); i++) {
                TableOcrCluster.ParsedRow row = targets.get(i);
                File cf = new File(cropsDir, row.cropPath);
                if (!cf.isFile()) continue;
                notifyJs("onOcrProgress", "{\"busy\":true,\"msg\":\"百度云高精度复核异常切片 " + (i + 1) + "/" + targets.size() + "...\"}");
                List<BaiduOcrClient.LineResult> lines = BaiduOcrClient.recognizeAccurateBasic(
                        ak, sk, BaiduOcrClient.readFileBytes(cf));
                // Match against local reading (min edit distance) so even if a stray neighbor line peeks in, we pick the TRUE middle line!
                String bestCloud = pickBestAssetFromLines(lines, row.assetNo);
                if (bestCloud.isEmpty()) continue;

                if (bestCloud.equals(row.assetNo) && AssetNoRules.isValidAssetNo(bestCloud)) {
                    row.cloudStatus = "AGREED";
                    row.cloudNote = "百度云复核一致";
                    row.needsReview = false;
                    row.lowConfIndices = new int[0];
                    row.warning = "";
                    agreed++;
                } else if (!row.validLength && AssetNoRules.isValidAssetNo(bestCloud)) {
                    String oldNo = row.assetNo;
                    row.rawAssetText = oldNo;
                    row.assetNo = bestCloud;
                    row.validLength = true;
                    row.lowConfIndices = new int[0];
                    row.cloudStatus = "SUGGESTED";
                    row.cloudNote = "百度已补齐22位（原本地 " + oldNo.length() + " 位：" + oldNo + "）";
                    row.warning = row.cloudNote;
                    row.needsReview = true; // Keep visible so human glances once at the crop
                    fixed++;
                } else if (AssetNoRules.isValidAssetNo(bestCloud) && !bestCloud.equals(row.assetNo)) {
                    row.cloudStatus = "CONFLICT";
                    row.cloudSuggestedNo = bestCloud;
                    row.cloudNote = "百度识别为 " + bestCloud + "，与本地不同";
                    row.warning = (row.warning.isEmpty() ? "" : row.warning + "；") + row.cloudNote;
                    row.needsReview = true;
                    conflict++;
                }
            }
            AssetNoRules.BatchPrefixReport updatedPr = TableOcrCluster.applyPrefixChecks(stagedOcrRows);
            JSONObject updated = buildOcrStateJson(lastOut, mr, updatedPr);
            updated.put("cloudSummary", "百度复核完成：一致放行 " + agreed + "，补齐建议 " + fixed + "，待拍板冲突 " + conflict);
            notifyJs("onOcrResult", updated.toString());
        } catch (Throwable e) {
            // Silent graceful degradation back to offline local OCR!
            notifyJs("onOcrProgress", "{\"busy\":false,\"msg\":\"\"}");
            notifyJs("onNativeError", jsonStr("云端复核已跳过（保留本地结果）：" + e.getMessage()));
        }
    }

    private static String pickBestAssetFromLines(List<BaiduOcrClient.LineResult> lines, String localAssetNo) {
        if (lines == null || lines.isEmpty()) return "";
        String best = "";
        int bestDist = Integer.MAX_VALUE;
        String fallback = "";
        String local = localAssetNo == null ? "" : localAssetNo;
        for (BaiduOcrClient.LineResult l : lines) {
            AssetNoRules.NormalizedAsset na = AssetNoRules.normalizeOcrAsset(l.text, null, 0f);
            if (na.validLength) {
                if (!local.isEmpty()) {
                    int d = AssetNoRules.editDistance(na.value, local, 12);
                    if (d < bestDist) { bestDist = d; best = na.value; }
                } else if (best.isEmpty()) {
                    best = na.value;
                }
            } else if (na.value.length() >= 18 && na.value.length() > fallback.length()) {
                fallback = na.value;
            }
        }
        return !best.isEmpty() ? best : fallback;
    }

    private void importTableUriAsync(final Uri uri) {
        notifyJs("onOcrProgress", "{\"busy\":true,\"msg\":\"正在读取表格结构...\"}");
        bg.execute(() -> {
            try {
                if (pendingTableFile != null) pendingTableFile.delete();
                pendingTableFile = null;
                pendingTableMatrix = null;

                File tmp;
                try (InputStream is = getContentResolver().openInputStream(uri)) {
                    if (is == null) throw new Exception("无法打开所选文件");
                    tmp = SimpleXlsxIO.copyToTempFile(is, getCacheDir());
                }
                if (SimpleXlsxIO.isLegacyXlsFile(tmp)) {
                    tmp.delete();
                    throw new Exception("检测到老式 .xls（Excel 97-2003）格式！请在电脑 Excel/WPS 中「另存为 .xlsx（或 UTF-8 CSV）」后再导入，以免 22 位数字丢失精度。");
                }
                String name = uri.toString().toLowerCase();
                String mime = getContentResolver().getType(uri);
                boolean isXlsx = isZipMagic(tmp) || (mime != null && mime.contains("spreadsheet")) || name.endsWith(".xlsx");
                pendingTableFile = tmp;
                pendingTableIsXlsx = isXlsx;

                JSONObject payload = new JSONObject();
                payload.put("isXlsx", isXlsx);
                if (isXlsx) {
                    List<SimpleXlsxIO.SheetInfo> sheets = SimpleXlsxIO.listSheets(tmp);
                    JSONArray sArr = new JSONArray();
                    for (SimpleXlsxIO.SheetInfo si : sheets) {
                        JSONObject so = new JSONObject();
                        so.put("index", si.index);
                        so.put("name", si.name);
                        sArr.put(so);
                    }
                    payload.put("sheets", sArr);
                    List<List<String>> mat = SimpleXlsxIO.readSheetMatrix(tmp, 0, 20000);
                    pendingTableMatrix = mat;
                    appendMatrixPreviewJson(payload, mat, 0);
                } else {
                    String[] enc = new String[]{"UTF-8"};
                    byte[] data = BaiduOcrClient.readFileBytes(tmp);
                    List<List<String>> mat = SimpleCsvReader.readMatrixFromBytes(data, enc);
                    pendingTableMatrix = mat;
                    payload.put("sheets", new JSONArray());
                    payload.put("encoding", enc[0]);
                    appendMatrixPreviewJson(payload, mat, 0);
                }
                notifyJs("onOcrProgress", "{\"busy\":false,\"msg\":\"\"}");
                notifyJs("onTableInspectReady", payload.toString());
            } catch (Throwable e) {
                notifyJs("onOcrError", jsonStr("读取表格失败：" + e.getMessage()));
            }
        });
    }

    private static boolean isZipMagic(File file) {
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] b = new byte[4];
            return fis.read(b) == 4 && b[0] == 'P' && b[1] == 'K';
        } catch (Exception e) { return false; }
    }

    private static void appendMatrixPreviewJson(JSONObject out, List<List<String>> mat, int sheetIdx) throws Exception {
        out.put("sheetIndex", sheetIdx);
        out.put("rowCount", mat.size());
        int maxCols = 0;
        JSONArray prev = new JSONArray();
        int limit = Math.min(6, mat.size());
        for (int r = 0; r < limit; r++) {
            List<String> row = mat.get(r);
            if (row.size() > maxCols) maxCols = row.size();
            JSONArray rArr = new JSONArray();
            for (String cell : row) rArr.put(cell == null ? "" : cell);
            prev.put(rArr);
        }
        out.put("maxCols", maxCols);
        out.put("previewRows", prev);
        SimpleCsvReader.ColumnMapping m = SimpleCsvReader.detectMapping(mat);
        JSONObject mo = new JSONObject();
        mo.put("headerRow", m.headerRow);
        mo.put("assetCol", m.assetCol);
        mo.put("accountCol", m.accountCol);
        mo.put("nameCol", m.nameCol);
        mo.put("addressCol", m.addressCol);
        mo.put("districtCol", m.districtCol);
        mo.put("boxCol", m.boxCol);
        mo.put("phaseCol", m.phaseCol);
        mo.put("pvCol", m.pvCol);
        out.put("detectedMapping", mo);
    }

    private void saveEvidencePhotoAsync(final File rawFile) {
        final long distId = pendingEvidenceDistrictId;
        final long meterId = pendingEvidenceMeterId;
        final long scanId = pendingEvidenceScanId;
        final String asset = pendingEvidenceAsset;
        final String acc = pendingEvidenceAccount;
        final String tags = pendingEvidenceTags;
        bg.execute(() -> {
            try {
                String distName = db.getDistrictName(distId);
                File dir = new File(getFilesDir(), "mc-photos");
                if (!dir.exists()) dir.mkdirs();
                String outName = "ev_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14) + ".jpg";
                File dest = new File(dir, outName);
                McPhotoWatermark.stampAndSave(rawFile, dest, distName, asset, acc, tags);
                rawFile.delete();
                if (meterId > 0) db.appendMeterPhoto(meterId, outName);
                else if (scanId > 0) db.appendScanRecordPhoto(scanId, outName);
                JSONObject o = new JSONObject();
                o.put("fileName", outName);
                o.put("meterId", meterId);
                o.put("scanId", scanId);
                notifyJs("onEvidencePhotoSaved", o.toString());
            } catch (Throwable e) {
                notifyJs("onNativeError", jsonStr("水印照片保存失败：" + e.getMessage()));
            }
        });
    }

    private JSONObject buildOcrStateJson(ScreenPhotoProcessor.ProcessOutcome out,
                                         TableOcrCluster.MergeResult mr,
                                         AssetNoRules.BatchPrefixReport pr) throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("pagesScanned", stagedPageCounter);
        if (mr != null) {
            obj.put("added", mr.addedCount);
            obj.put("deduped", mr.dedupedCount);
            obj.put("conflicts", mr.conflictCount);
        }
        if (out != null) {
            obj.put("elapsedMs", out.elapsedMs);
            obj.put("previewPath", out.previewPath);
            obj.put("qualityHint", out.quality == null ? "" : out.quality.hint);
            obj.put("blurry", out.quality != null && out.quality.blurry);
            obj.put("glare", out.quality != null && out.quality.glare);
        }
        if (stagedBands != null) {
            JSONObject bo = new JSONObject();
            bo.put("assetMinX", stagedBands.assetMinX);
            bo.put("assetMaxX", stagedBands.assetMaxX);
            bo.put("accountMinX", stagedBands.accountMinX);
            bo.put("accountMaxX", stagedBands.accountMaxX);
            bo.put("addressMinX", stagedBands.addressMinX);
            bo.put("addressMaxX", stagedBands.addressMaxX);
            obj.put("bands", bo);
        }
        obj.put("dominantPrefix", pr == null ? "" : pr.dominantPrefix);
        JSONArray rows = new JSONArray();
        int reviewCnt = 0;
        for (int i = 0; i < stagedOcrRows.size(); i++) {
            TableOcrCluster.ParsedRow r = stagedOcrRows.get(i);
            if (r.needsReview) reviewCnt++;
            JSONObject ro = new JSONObject();
            ro.put("index", i);
            ro.put("assetNo", r.assetNo);
            ro.put("rawAssetText", r.rawAssetText);
            ro.put("accountNo", r.accountNo);
            ro.put("customerName", r.customerName == null ? "" : r.customerName);
            ro.put("address", r.address);
            ro.put("boxAssetNo", r.boxAssetNo == null ? "" : r.boxAssetNo);
            ro.put("districtName", r.districtName == null ? "" : r.districtName);
            ro.put("meterPhase", r.meterPhase == null ? "" : r.meterPhase);
            ro.put("isPv", r.isPv);
            ro.put("validLength", r.validLength);
            ro.put("needsReview", r.needsReview);
            ro.put("lowConfIndices", AssetNoRules.joinInts(r.lowConfIndices));
            ro.put("warning", r.warning);
            JSONObject ex = new JSONObject();
            if (r.extraFields != null) {
                for (java.util.Map.Entry<String, String> entry : r.extraFields.entrySet()) {
                    ex.put(entry.getKey(), entry.getValue());
                }
            }
            ro.put("extraJson", ex.toString());
            ro.put("cropPath", r.cropPath == null ? "" : r.cropPath);
            ro.put("sourcePage", r.sourcePage);
            ro.put("cloudStatus", r.cloudStatus == null ? "" : r.cloudStatus);
            ro.put("cloudNote", r.cloudNote == null ? "" : r.cloudNote);
            ro.put("cloudSuggestedNo", r.cloudSuggestedNo == null ? "" : r.cloudSuggestedNo);
            rows.put(ro);
        }
        obj.put("total", stagedOcrRows.size());
        obj.put("reviewCount", reviewCnt);
        obj.put("rows", rows);
        int valid22 = 0, issueLogged = 0;
        for (TableOcrCluster.ParsedRow r : stagedOcrRows) {
            if (r.validLength) valid22++;
            if ((!r.validLength || (r.warning != null && r.warning.contains("前缀"))) && issueLogged < 12) {
                android.util.Log.i("MeterCheck", "OCR_ISSUE p=" + r.sourcePage + " len=" + r.assetNo.length()
                        + " no=" + r.assetNo + " warn=" + r.warning);
                issueLogged++;
            }
        }
        android.util.Log.i("MeterCheck", "OCR_STAGE_SUMMARY pages=" + stagedPageCounter
                + " total=" + stagedOcrRows.size() + " valid22=" + valid22
                + " needsReview=" + reviewCnt + " prefix=" + (pr == null ? "" : pr.dominantPrefix)
                + " outliers=" + (pr == null ? 0 : pr.outlierReasons.size())
                + " added=" + (mr == null ? 0 : mr.addedCount) + " deduped=" + (mr == null ? 0 : mr.dedupedCount));
        return obj;
    }

    private void notifyJs(final String fn, final String jsonArg) {
        ui.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript("window." + fn + " && window." + fn + "(" + jsonArg + ")", null);
            }
        });
    }

    private static String jsonStr(String s) {
        return JSONObject.quote(s == null ? "" : s);
    }

    // ==================== JS BRIDGE ====================

    private final class Bridge {
        @JavascriptInterface public String listDistricts() {
            return db.listDistricts().toString();
        }

        @JavascriptInterface public long createDistrict(String name, String note) {
            return db.createDistrict(name, note);
        }

        @JavascriptInterface public void renameDistrict(long id, String name, String note) {
            db.renameDistrict(id, name, note);
        }

        @JavascriptInterface public void deleteDistrict(long id) {
            db.deleteDistrict(id);
        }

        @JavascriptInterface public String getDistrictStats(long id) {
            return db.getDistrictStats(id).toString();
        }

        @JavascriptInterface public String queryMeters(long districtId, String filter, String query) {
            return db.queryMeters(districtId, filter, "", query).toString();
        }

        @JavascriptInterface public String queryMetersFiltered(long districtId, String filter, String typeFilter, String query) {
            return db.queryMeters(districtId, filter, typeFilter, query).toString();
        }

        @JavascriptInterface public String queryUnmatchedScans(long districtId, String filter, String query) {
            return db.queryUnmatchedScans(districtId, filter, query).toString();
        }

        @JavascriptInterface public String globalSearch(String query) {
            return db.globalSearchMeters(query).toString();
        }

        @JavascriptInterface public String queryBoxGroups(long districtId) {
            return db.queryBoxGroups(districtId).toString();
        }

        @JavascriptInterface public int batchSkipMeters(long districtId, String meterIdsJson, String reason, String remark) {
            try {
                return db.batchSkipMeters(districtId, new JSONArray(meterIdsJson), reason, remark);
            } catch (Exception e) { return 0; }
        }

        @JavascriptInterface public int batchUnskipMeters(long districtId, String meterIdsJson) {
            try {
                return db.batchUnskipMeters(districtId, new JSONArray(meterIdsJson));
            } catch (Exception e) { return 0; }
        }

        @JavascriptInterface public String previewIncrementalImport(long districtId, String rowsJson) {
            try {
                return db.previewIncrementalImport(districtId, new JSONArray(rowsJson)).toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface public String commitSplitImport(String rowsJson, String fallbackDistrictName) {
            try {
                JSONObject res = db.importSplitByDistrict(new JSONArray(rowsJson), fallbackDistrictName);
                stagedOcrRows.clear();
                stagedBands = null;
                stagedTableColMap = null;
                stagedPageCounter = 0;
                return res.toString();
            } catch (Throwable e) {
                return "{\"error\":" + jsonStr(e.getMessage()) + "}";
            }
        }

        @JavascriptInterface public void loadTableSheetPreview(final int sheetIndex) {
            if (pendingTableFile == null || !pendingTableFile.isFile() || !pendingTableIsXlsx) return;
            notifyJs("onOcrProgress", "{\"busy\":true,\"msg\":\"正在切换工作表...\"}");
            bg.execute(() -> {
                try {
                    List<List<String>> mat = SimpleXlsxIO.readSheetMatrix(pendingTableFile, sheetIndex, 20000);
                    pendingTableMatrix = mat;
                    JSONObject payload = new JSONObject();
                    payload.put("isXlsx", true);
                    List<SimpleXlsxIO.SheetInfo> sheets = SimpleXlsxIO.listSheets(pendingTableFile);
                    JSONArray sArr = new JSONArray();
                    for (SimpleXlsxIO.SheetInfo si : sheets) {
                        JSONObject so = new JSONObject();
                        so.put("index", si.index);
                        so.put("name", si.name);
                        sArr.put(so);
                    }
                    payload.put("sheets", sArr);
                    appendMatrixPreviewJson(payload, mat, sheetIndex);
                    notifyJs("onOcrProgress", "{\"busy\":false,\"msg\":\"\"}");
                    notifyJs("onTableInspectReady", payload.toString());
                } catch (Throwable e) {
                    notifyJs("onOcrError", jsonStr("读取工作表失败：" + e.getMessage()));
                }
            });
        }

        @JavascriptInterface public void applyTableMapping(final int headerRow, final int assetCol, final int accountCol,
                                                           final int nameCol, final int addressCol,
                                                           final int districtCol, final int boxCol,
                                                           final int phaseCol, final int pvCol) {
            if (pendingTableMatrix == null) {
                notifyJs("onOcrError", jsonStr("请重新选择表格文件"));
                return;
            }
            bg.execute(() -> {
                try {
                    SimpleCsvReader.ColumnMapping map = new SimpleCsvReader.ColumnMapping(
                            headerRow, assetCol, accountCol, nameCol, addressCol, districtCol, boxCol, phaseCol, pvCol);
                    SimpleCsvReader.ParseResult pr = SimpleCsvReader.parseTableRows(pendingTableMatrix, map,
                            pendingTableIsXlsx ? "XLSX" : "CSV");
                    List<TableOcrCluster.ParsedRow> incoming = new ArrayList<>();
                    for (SimpleCsvReader.ImportRow r : pr.rows) {
                        TableOcrCluster.ParsedRow tr = new TableOcrCluster.ParsedRow(
                                r.assetNo, r.assetNo, r.accountNo, r.address,
                                r.validLength, !r.validLength || r.scientificError || !r.warning.isEmpty(),
                                new int[0], 1.0f, r.warning, null, 0);
                        tr.customerName = r.customerName;
                        tr.boxAssetNo = r.boxAssetNo;
                        tr.districtName = r.districtName;
                        tr.meterPhase = r.meterPhase;
                        tr.isPv = r.isPv;
                        incoming.add(tr);
                    }
                    TableOcrCluster.MergeResult mr = TableOcrCluster.mergeRows(stagedOcrRows, incoming);
                    stagedOcrRows.clear();
                    stagedOcrRows.addAll(mr.merged);
                    AssetNoRules.BatchPrefixReport bpr = TableOcrCluster.applyPrefixChecks(stagedOcrRows);
                    JSONObject state = buildOcrStateJson(null, mr, bpr);
                    state.put("scientificCount", pr.scientificCount);
                    state.put("scientificSamples", new JSONArray(pr.scientificSamples));
                    JSONObject distCounts = new JSONObject();
                    for (java.util.Map.Entry<String, Integer> e : pr.districtCounts.entrySet()) {
                        distCounts.put(e.getKey(), e.getValue());
                    }
                    state.put("districtCounts", distCounts);
                    if (pendingTableFile != null) pendingTableFile.delete();
                    pendingTableFile = null;
                    pendingTableMatrix = null;
                    notifyJs("onOcrResult", state.toString());
                } catch (Throwable e) {
                    notifyJs("onOcrError", jsonStr("导入解析失败：" + e.getMessage()));
                }
            });
        }

        @JavascriptInterface public void updateMeterDetails(long meterId, String assetNo, String accountNo,
                                                            String customerName, String address, String boxAssetNo,
                                                            String meterPhase, boolean isPv,
                                                            String status, String skipReason, String tagsJson, String remark) {
            JSONArray tags = null;
            try { if (tagsJson != null) tags = new JSONArray(tagsJson); } catch (Exception ignored) {}
            db.updateMeterDetails(meterId, assetNo, accountNo, customerName, address, boxAssetNo, meterPhase, isPv, status, skipReason, tags, remark);
        }

        @JavascriptInterface public void manualVerifyMeter(long districtId, long meterId, String tag) {
            db.manualVerifyMeter(districtId, meterId, tag);
        }

        @JavascriptInterface public String confirmFuzzyMatch(long districtId, String scannedAssetNo, long meterId) {
            return db.confirmFuzzyMatch(districtId, scannedAssetNo, meterId).toString();
        }

        @JavascriptInterface public String rejectFuzzyMatch(long districtId, String scannedAssetNo) {
            return db.rejectFuzzyMatch(districtId, scannedAssetNo).toString();
        }

        @JavascriptInterface public void updateScanRecordDetails(long scanId, String tagsJson, String remark) {
            JSONArray tags = null;
            try { if (tagsJson != null) tags = new JSONArray(tagsJson); } catch (Exception ignored) {}
            db.updateScanRecordDetails(scanId, tags, remark);
        }

        @JavascriptInterface public void deleteScanRecord(long scanId) {
            db.deleteScanRecord(scanId);
        }

        @JavascriptInterface public void startScanner(long districtId, String districtName) {
            ui.post(() -> {
                Intent it = new Intent(MeterCheckActivity.this, MeterCheckScannerActivity.class);
                it.putExtra(MeterCheckScannerActivity.EXTRA_DISTRICT_ID, districtId);
                it.putExtra(MeterCheckScannerActivity.EXTRA_DISTRICT_NAME, districtName);
                startActivity(it);
            });
        }

        // ---- OCR / Import ----

        @JavascriptInterface public void resetOcrStage() {
            stagedOcrRows.clear();
            stagedBands = null;
            stagedTableColMap = null;
            stagedPageCounter = 0;
            ScreenPhotoProcessor.resetSessionRotation();
            File last = ScreenPhotoProcessor.getLastFullFile(MeterCheckActivity.this);
            if (last.isFile()) last.delete();
        }

        @JavascriptInterface public void reprocessLastWithBaiduCloud() {
            if (!MeterCheckSettings.isCloudReady(MeterCheckActivity.this)) {
                notifyJs("onNativeError", jsonStr("请先在「设置」中开启百度云 OCR 并填写 API Key 与 Secret Key"));
                return;
            }
            notifyJs("onOcrProgress", "{\"busy\":true,\"msg\":\"正在调用百度云高精度含位置版识别本页...\"}");
            bg.execute(() -> {
                try {
                    String ak = MeterCheckSettings.getBaiduApiKey(MeterCheckActivity.this);
                    String sk = MeterCheckSettings.getBaiduSecretKey(MeterCheckActivity.this);
                    float lowThresh = MeterCheckSettings.getLowConfThreshold(MeterCheckActivity.this);
                    int pageIdx = Math.max(1, stagedPageCounter);
                    ScreenPhotoProcessor.ProcessOutcome out = ScreenPhotoProcessor.processLastWithBaiduCloud(
                            MeterCheckActivity.this, ak, sk, stagedBands, lowThresh, pageIdx);
                    if (stagedBands == null && out.detectedBands != null && out.detectedBands.autoDetected) {
                        stagedBands = out.detectedBands;
                    }
                    // Replace rows from the same last page so cloud result cleanly upgrades local result
                    stagedOcrRows.removeIf(r -> r.sourcePage == pageIdx);
                    TableOcrCluster.MergeResult mr = TableOcrCluster.mergeRows(stagedOcrRows, out.rows);
                    stagedOcrRows.clear();
                    stagedOcrRows.addAll(mr.merged);
                    AssetNoRules.BatchPrefixReport pr = TableOcrCluster.applyPrefixChecks(stagedOcrRows);
                    JSONObject payload = buildOcrStateJson(out, mr, pr);
                    payload.put("cloudSummary", "百度云高精度整页识别完成，共提取 " + out.rows.size() + " 条");
                    notifyJs("onOcrResult", payload.toString());
                } catch (Throwable e) {
                    notifyJs("onOcrError", jsonStr("百度云识别失败：" + e.getMessage()));
                }
            });
        }

        @JavascriptInterface public void testBaiduCloud(final String apiKey, final String secretKey) {
            bg.execute(() -> {
                try {
                    String msg = BaiduOcrClient.testConnection(apiKey, secretKey);
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("msg", msg);
                    notifyJs("onCloudTestResult", o.toString());
                } catch (Throwable e) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("ok", false);
                        o.put("msg", e.getMessage());
                        notifyJs("onCloudTestResult", o.toString());
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface public void setOcrBands(float assetMin, float assetMax,
                                                     float accMin, float accMax,
                                                     float addrMin, float addrMax) {
            stagedBands = new TableOcrCluster.ColumnBands(assetMin, assetMax, accMin, accMax, addrMin, addrMax, false);
        }

        @JavascriptInterface public void captureOcrPhoto() {
            ui.post(() -> launchCameraCapture(REQ_CAPTURE_OCR_PHOTO, "ocr"));
        }

        @JavascriptInterface public void pickOcrImages() {
            ui.post(() -> {
                Intent it = new Intent(Intent.ACTION_GET_CONTENT);
                it.setType("image/*");
                it.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                it.addCategory(Intent.CATEGORY_OPENABLE);
                startActivityForResult(Intent.createChooser(it, "选择电脑屏幕照片（可多选）"), REQ_PICK_OCR_IMAGES);
            });
        }

        @JavascriptInterface public void pickTableFile() {
            ui.post(() -> {
                Intent it = new Intent(Intent.ACTION_GET_CONTENT);
                it.setType("*/*");
                it.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "text/csv", "text/comma-separated-values", "text/plain",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "application/octet-stream"
                });
                it.addCategory(Intent.CATEGORY_OPENABLE);
                startActivityForResult(Intent.createChooser(it, "选择 Excel / CSV 台账"), REQ_PICK_TABLE_FILE);
            });
        }

        @JavascriptInterface public String parsePastedText(String text) {
            try {
                SimpleCsvReader.ParseResult pr = SimpleCsvReader.parseText(text);
                List<TableOcrCluster.ParsedRow> incoming = new ArrayList<>();
                for (SimpleCsvReader.ImportRow r : pr.rows) {
                    incoming.add(new TableOcrCluster.ParsedRow(
                            r.assetNo, r.assetNo, r.accountNo, r.address,
                            r.validLength, !r.validLength || !r.warning.isEmpty(),
                            new int[0], 1.0f, r.warning, null, 0));
                }
                TableOcrCluster.MergeResult mr = TableOcrCluster.mergeRows(stagedOcrRows, incoming);
                stagedOcrRows.clear();
                stagedOcrRows.addAll(mr.merged);
                AssetNoRules.BatchPrefixReport bpr = TableOcrCluster.applyPrefixChecks(stagedOcrRows);
                return buildOcrStateJson(null, mr, bpr).toString();
            } catch (Throwable e) {
                return "{\"error\":" + jsonStr(e.getMessage()) + "}";
            }
        }

        @JavascriptInterface public String commitImportRows(long districtId, String rowsJson) {
            try {
                JSONArray arr = new JSONArray(rowsJson);
                JSONObject res = db.importMeters(districtId, arr);
                stagedOcrRows.clear();
                stagedBands = null;
                stagedTableColMap = null;
                stagedPageCounter = 0;
                return res.toString();
            } catch (Throwable e) {
                return "{\"error\":" + jsonStr(e.getMessage()) + "}";
            }
        }

        @JavascriptInterface public void captureEvidencePhoto(long districtId, long meterId, long scanId,
                                                              String assetNo, String accountNo, String tagsText) {
            pendingEvidenceDistrictId = districtId;
            pendingEvidenceMeterId = meterId;
            pendingEvidenceScanId = scanId;
            pendingEvidenceAsset = assetNo == null ? "" : assetNo;
            pendingEvidenceAccount = accountNo == null ? "" : accountNo;
            pendingEvidenceTags = tagsText == null ? "" : tagsText;
            ui.post(() -> launchCameraCapture(REQ_CAPTURE_EVIDENCE, "ev"));
        }

        // ---- Export ----

        @JavascriptInterface public void exportAndShare(final long districtId, final String format, final boolean diffOnly) {
            bg.execute(() -> {
                try {
                    final File file = ReportExporter.export(MeterCheckActivity.this, districtId, format, diffOnly);
                    ui.post(() -> {
                        try {
                            Uri uri = cn.tongshi.lookup.LocalFileProvider.uriFor("mc-exports", file.getName());
                            String mime = "application/octet-stream";
                            if (file.getName().endsWith(".xlsx")) mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
                            else if (file.getName().endsWith(".csv")) mime = "text/csv";
                            else if (file.getName().endsWith(".pdf")) mime = "application/pdf";
                            Intent share = new Intent(Intent.ACTION_SEND);
                            share.setType(mime);
                            share.putExtra(Intent.EXTRA_STREAM, uri);
                            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            startActivity(Intent.createChooser(share, "导出报告：" + file.getName()));
                            JSONObject o = new JSONObject();
                            o.put("fileName", file.getName());
                            o.put("sizeBytes", file.length());
                            notifyJs("onExportDone", o.toString());
                        } catch (Throwable e) {
                            notifyJs("onNativeError", jsonStr("分享报告失败：" + e.getMessage()));
                        }
                    });
                } catch (Throwable e) {
                    notifyJs("onNativeError", jsonStr("生成报告失败：" + e.getMessage()));
                }
            });
        }

        // ---- Settings & Offline Privacy Audit ----

        @JavascriptInterface public String getSettings() {
            JSONObject o = new JSONObject();
            try {
                o.put("tts", MeterCheckSettings.isTtsEnabled(MeterCheckActivity.this));
                o.put("sound", MeterCheckSettings.isSoundEnabled(MeterCheckActivity.this));
                o.put("vibrate", MeterCheckSettings.isVibrateEnabled(MeterCheckActivity.this));
                o.put("cooldownMs", MeterCheckSettings.getCooldownMs(MeterCheckActivity.this));
                o.put("fuzzyDistance", MeterCheckSettings.getFuzzyDistance(MeterCheckActivity.this));
                o.put("lowConfThreshold", Math.round(MeterCheckSettings.getLowConfThreshold(MeterCheckActivity.this) * 100.0) / 100.0);
                o.put("tags", new JSONArray(MeterCheckSettings.getTags(MeterCheckActivity.this)));
                o.put("storageBytes", db.getStorageUsedBytes());
                o.put("cameraGranted", checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED);

                // Verify live manifest permissions so the UI can prove zero network permissions!
                JSONArray perms = new JSONArray();
                boolean hasNet = false;
                try {
                    PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_PERMISSIONS);
                    if (pi.requestedPermissions != null) {
                        for (String p : pi.requestedPermissions) {
                            perms.put(p);
                            if (p.contains("INTERNET") || p.contains("NETWORK_STATE")) hasNet = true;
                        }
                    }
                } catch (Throwable ignored) {}
                o.put("requestedPermissions", perms);
                o.put("hasNetworkPermission", hasNet);
                o.put("cloudEnabled", MeterCheckSettings.isCloudOcrEnabled(MeterCheckActivity.this));
                o.put("cloudAutoReview", MeterCheckSettings.isCloudAutoReview(MeterCheckActivity.this));
                o.put("cloudFullMode", MeterCheckSettings.isCloudFullMode(MeterCheckActivity.this));
                o.put("ocrEngineMode", MeterCheckSettings.getOcrEngineMode(MeterCheckActivity.this));
                o.put("baiduApiKey", MeterCheckSettings.getBaiduApiKey(MeterCheckActivity.this));
                o.put("baiduSecretKey", MeterCheckSettings.getBaiduSecretKey(MeterCheckActivity.this));
                o.put("cloudReady", MeterCheckSettings.isCloudReady(MeterCheckActivity.this));
                // v3.7.0 Field Scanning Settings
                o.put("autoPhoto", MeterCheckSettings.isAutoPhotoEnabled(MeterCheckActivity.this));
                o.put("autoGps", MeterCheckSettings.isAutoGpsEnabled(MeterCheckActivity.this));
                o.put("doubleFrame", MeterCheckSettings.isDoubleFrameEnabled(MeterCheckActivity.this));
                o.put("prefixEnabled", MeterCheckSettings.isPrefixEnabled(MeterCheckActivity.this));
                o.put("globalPrefixes", MeterCheckSettings.getGlobalPrefixes(MeterCheckActivity.this));
                o.put("ttsFields", MeterCheckSettings.getTtsFields(MeterCheckActivity.this));
                o.put("ttsCustomCol", MeterCheckSettings.getTtsCustomCol(MeterCheckActivity.this));
                o.put("showJumpPill", MeterCheckSettings.isShowJumpPill(MeterCheckActivity.this));
                JSONObject ps = db.getPhotoStats();
                o.put("photoCount", ps.optInt("count", 0));
                o.put("photoBytes", ps.optLong("bytes", 0L));
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface public void saveCloudSettings(boolean enabled, boolean autoReview,
                                                           String apiKey, String secretKey) {
            MeterCheckSettings.setCloudOcrEnabled(MeterCheckActivity.this, enabled);
            MeterCheckSettings.setCloudAutoReview(MeterCheckActivity.this, autoReview);
            MeterCheckSettings.setBaiduApiKey(MeterCheckActivity.this, apiKey);
            MeterCheckSettings.setBaiduSecretKey(MeterCheckActivity.this, secretKey);
        }

        @JavascriptInterface public void setCloudFullMode(boolean enabled) {
            MeterCheckSettings.setCloudFullMode(MeterCheckActivity.this, enabled);
        }

        @JavascriptInterface public void setOcrEngineMode(String mode) {
            MeterCheckSettings.setOcrEngineMode(MeterCheckActivity.this, mode);
        }

        @JavascriptInterface public void saveSettings(boolean tts, boolean sound, boolean vibrate,
                                                      int cooldownMs, int fuzzyDistance, float lowConfThreshold) {
            MeterCheckSettings.setTtsEnabled(MeterCheckActivity.this, tts);
            MeterCheckSettings.setSoundEnabled(MeterCheckActivity.this, sound);
            MeterCheckSettings.setVibrateEnabled(MeterCheckActivity.this, vibrate);
            MeterCheckSettings.setCooldownMs(MeterCheckActivity.this, cooldownMs);
            MeterCheckSettings.setFuzzyDistance(MeterCheckActivity.this, fuzzyDistance);
            MeterCheckSettings.setLowConfThreshold(MeterCheckActivity.this, lowConfThreshold);
        }

        @JavascriptInterface public void saveTags(String tagsJson) {
            try {
                JSONArray arr = new JSONArray(tagsJson);
                List<String> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) list.add(arr.optString(i));
                MeterCheckSettings.setTags(MeterCheckActivity.this, list);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface public void resetTags() {
            MeterCheckSettings.resetTags(MeterCheckActivity.this);
        }

        @JavascriptInterface public void wipeAllData() {
            db.wipeAllData();
            stagedOcrRows.clear();
            stagedBands = null;
            stagedTableColMap = null;
            stagedPageCounter = 0;
        }

        // ---- Host app (电能表速查) integration bridges ----

        @JavascriptInterface public void closeMeterCheck() {
            ui.post(MeterCheckActivity.this::finish);
        }

        @JavascriptInterface public String listSourceAreas() {
            try {
                cn.tongshi.lookup.DataStore ds = cn.tongshi.lookup.MainActivity.getActiveDataStore();
                if (ds == null) return "[]";
                JSONObject stats = ds.listAreaStats("", "");
                JSONArray items = stats.optJSONArray("items");
                return items == null ? "[]" : items.toString();
            } catch (Throwable e) {
                return "[]";
            }
        }

        @JavascriptInterface public void pullSourceArea(String areaName) {
            if (areaName == null || areaName.trim().isEmpty()) return;
            pullAreaAndOpenWorkspace("", areaName.trim());
        }

        @JavascriptInterface public void saveFieldScanPrefs(boolean autoPhoto, boolean autoGps,
                                                            boolean doubleFrame, boolean prefixEnabled,
                                                            String globalPrefixes, String ttsFields,
                                                            String ttsCustomCol, boolean showJumpPill) {
            MeterCheckSettings.setAutoPhotoEnabled(MeterCheckActivity.this, autoPhoto);
            MeterCheckSettings.setAutoGpsEnabled(MeterCheckActivity.this, autoGps);
            MeterCheckSettings.setDoubleFrameEnabled(MeterCheckActivity.this, doubleFrame);
            MeterCheckSettings.setPrefixEnabled(MeterCheckActivity.this, prefixEnabled);
            MeterCheckSettings.setGlobalPrefixes(MeterCheckActivity.this, globalPrefixes);
            MeterCheckSettings.setTtsFields(MeterCheckActivity.this, ttsFields);
            MeterCheckSettings.setTtsCustomCol(MeterCheckActivity.this, ttsCustomCol);
            MeterCheckSettings.setShowJumpPill(MeterCheckActivity.this, showJumpPill);
        }

        @JavascriptInterface public String getDistrictPrefixes(long districtId) {
            return db.getDistrictPrefixes(districtId);
        }

        @JavascriptInterface public void setDistrictPrefixes(long districtId, String prefixes) {
            db.setDistrictPrefixes(districtId, prefixes);
        }

        @JavascriptInterface public String autoDetectDistrictPrefix(long districtId) {
            return db.autoDetectDistrictPrefix(districtId);
        }

        @JavascriptInterface public String getDistrictExtraColumns(long districtId) {
            return db.getDistrictExtraColumns(districtId).toString();
        }

        @JavascriptInterface public void testTtsBroadcast() {
            JSONObject sample = new JSONObject();
            try {
                sample.put("customerName", "朱西红");
                sample.put("assetNo", "3730001000000957481954");
                sample.put("meterPhase", "SINGLE");
                sample.put("isPv", true);
                sample.put("address", "村委东二胡同");
                sample.put("boxAssetNo", "3730002000000000123456");
                String customCol = MeterCheckSettings.getTtsCustomCol(MeterCheckActivity.this);
                if (!customCol.isEmpty()) {
                    JSONObject ex = new JSONObject();
                    ex.put(customCol, "示例内容");
                    sample.put("extraJson", ex.toString());
                }
            } catch (Exception ignored) {}
            String text = MeterCheckSettings.buildTtsSpeech(MeterCheckActivity.this, sample);
            ScanFeedback.play(MeterCheckActivity.this, ScanFeedback.KIND_OK, text);
            notifyJs("onTtsTestPreview", jsonStr("试听播报：「" + text + "」"));
        }

        @JavascriptInterface public int cleanupAllPhotos() {
            return db.cleanupAllPhotos();
        }

        @JavascriptInterface public void openLookupDetail(String assetNo, String accountNo) {
            ui.post(() -> {
                Intent it = new Intent(MeterCheckActivity.this, cn.tongshi.lookup.MainActivity.class);
                it.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                it.putExtra(cn.tongshi.lookup.MainActivity.EXTRA_OPEN_ASSET_NO, assetNo == null ? "" : assetNo);
                it.putExtra(cn.tongshi.lookup.MainActivity.EXTRA_OPEN_ACCOUNT_NO, accountNo == null ? "" : accountNo);
                startActivity(it);
            });
        }
    }
}
