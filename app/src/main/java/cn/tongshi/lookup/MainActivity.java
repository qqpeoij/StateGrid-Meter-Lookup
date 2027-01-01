package cn.tongshi.lookup;

import android.Manifest;
import android.app.*;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.*;
import android.content.*;
import android.content.res.Configuration;
import android.database.Cursor;
import android.hardware.biometrics.BiometricPrompt;
import android.media.AudioManager;
import android.net.Uri;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.webkit.*;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import org.json.*;
import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Local-first field lookup app. User records stay strictly on device; HTTPS is used only for update/notice checks. */
public class MainActivity extends Activity {
    private static final String PAGE="https://tongshi.local/index.html";
    private static final int IMPORT=41, SCAN=42, SAVE_IMAGE=43, EXPORT=44, EXPORT_NOTES=45, IMPORT_NOTES=46, EXPORT_DIFF=47, CAPTURE_PHOTO=48, EXPORT_TASK_ZIP=49, IMPORT_MERGE=50, VOICE_SEARCH=51, SCAN_EDIT_FIELD=52, CAPTURE_BOX_PHOTO=53, PICK_BOX_PHOTO=54, EXPORT_KML=55, SCAN_SURVEY=56, PICK_KML=57, EXPORT_SURVEY_CSV=58, EXPORT_SURVEY_ZIP=59, IMPORT_SURVEY_ZIP=60;
    private byte[] pendingKmlBytes;
    private String pendingKmlFileName;
    private String stagedKmlFileName;
    private String pendingSurveyScanCtx;
    private byte[] pendingSurveyCsvBytes;
    private String pendingSurveyCsvName;
    private byte[] pendingSurveyZipBytes;
    private String pendingSurveyZipName;
    private String pendingSurveyMergeProjectId;
    private cn.tongshi.lookup.core.survey.BoxSurveyRepository surveyRepo;
    private cn.tongshi.lookup.core.survey.BoxSurveyRepository ensureSurveyRepo(){
        if(surveyRepo==null)surveyRepo=new cn.tongshi.lookup.core.survey.BoxSurveyRepository(store);
        return surveyRepo;
    }
    private static final int REQ_LOCATION=201, REQ_CAMERA_PHOTO=202, REQ_NEARBY_LOC=203, REQ_RECORD_AUDIO=204, REQ_ALL_PERMS=205, REQ_CAMERA_BOX_PHOTO=206;
    private static final String ACTION_QUICK_SCAN="cn.tongshi.lookup.ACTION_QUICK_SCAN";
    private static final String ACTION_QUICK_BATCH_SCAN="cn.tongshi.lookup.ACTION_QUICK_BATCH_SCAN";
    public static final String EXTRA_OPEN_ASSET_NO="cn.tongshi.lookup.EXTRA_OPEN_ASSET_NO";
    public static final String EXTRA_OPEN_ACCOUNT_NO="cn.tongshi.lookup.EXTRA_OPEN_ACCOUNT_NO";
    private static volatile MainActivity activeInstance;
    public static void triggerTeamSyncIfActive(){
        MainActivity inst=activeInstance;
        if(inst!=null&&!inst.destroyed)inst.runOnUiThread(()->inst.triggerBackgroundWebDavSync(true,true));
    }
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final ExecutorService searchExecutor=Executors.newSingleThreadExecutor();
    private final ExecutorService networkExecutor=Executors.newFixedThreadPool(2);
    private final AtomicInteger latestSearchSeq=new AtomicInteger();
    private final long activityCreatedAt=SystemClock.elapsedRealtime();
    private volatile long lastSearchActivityAt=0L;
    private final AtomicBoolean webDavResyncQueued=new AtomicBoolean(false);
    private String pendingMergeDatasetId;
    private final AtomicBoolean importing=new AtomicBoolean(false);
    private volatile boolean destroyed;
    private WebView web;
    private DataStore store;
    private static volatile DataStore activeDataStore;
    public static DataStore getActiveDataStore() { return activeDataStore; }
    private String seedError;
    private String pendingProvider;
    private final AtomicBoolean savingImage=new AtomicBoolean(false);
    private final AtomicBoolean exporting=new AtomicBoolean(false);
    private final AtomicBoolean launchingScan=new AtomicBoolean(false);
    private String exportDatabaseId,exportName,exportQuery,exportMode,exportFiltersJson,exportBatchBarcodesJson,exportDiffOldId,exportNotePassword;
    private boolean exportFiltered,exportAllFields,exportBatch,exportIncludeLocations=true,currentDarkTheme;
    private String pendingScan;
    private boolean pendingScanFromPhoto, pendingBatchFromPhoto;
    private ArrayList<String> pendingBatchBarcodes;
    private final AtomicBoolean webDavSyncing = new AtomicBoolean(false);
    private volatile long lastAutoSyncCheckAt;
    private AppOpenTracker openings=new AppOpenTracker(0);
    private cn.tongshi.lookup.core.bridge.BridgeRouter coreBridge;
    private String currentFontScale="normal";
    private boolean currentHighContrast=false;
    private String currentUiSkin="cobalt";
    private boolean pageFinished,homeRequested,dialReturnPending,updateCheckedThisRun,appLockedNow,lockDialogShowing;
    private long lastStoppedAt,openingSequence;
    private float rawSystemFontScale=1.0f;
    private String pendingLocBox,pendingLocLabel,pendingLocId,pendingLocAccount="",pendingLocAsset="",pendingLocMode="converge",pendingLocTargetMode="detail",pendingLocBoxId="",pendingNearbyDbId,pendingNearbyId;
    private JSONObject pendingRemoteNotice;
    private String pendingPhotoDbId,pendingPhotoAccount,pendingPhotoName,pendingPhotoTail,pendingPhotoBox,pendingPhotoTempName;
    private long pendingPhotoRecordId;
    private String pendingSharedBoxKey,pendingSharedBoxTempName,pendingPermCallbackId;
    private boolean permDismissedThisRun,permDialogShowing;

    @Override protected void attachBaseContext(Context newBase){
        float raw=newBase.getResources().getConfiguration().fontScale;
        rawSystemFontScale=raw>0f?raw:1.0f;
        super.attachBaseContext(newBase);
        Configuration override=new Configuration();
        override.fontScale=AppSettings.clampNativeFontScale(rawSystemFontScale,true);
        applyOverrideConfiguration(override);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        activeInstance=this;
        CrashReporter.install(this);
        CsvParser.applyRemoteAliases(AppSettings.remoteHeaderAliases(this));
        // Parallel cold-start prewarm: open DB fast-path + deserialize .tsidx v3 BEFORE WebView finishes booting
        store=new DataStore(getApplicationContext());
        activeDataStore=store;
        searchExecutor.execute(()->{
            long t0=SystemClock.elapsedRealtime();
            try{
                store.ensureSeed();
                store.warmSearchIndex();
                AppLogger.i(AppLogger.CAT_SYS,"冷启动预热完成 ms="+(SystemClock.elapsedRealtime()-t0));
            }catch(Exception|LinkageError e){
                seedError=message(e);
                AppLogger.e(AppLogger.CAT_ERR,"冷启动预热失败",e);
            }
        });
        if(state!=null){
            exportDatabaseId=state.getString("exportDatabaseId");
            exportName=state.getString("exportName");
            exportFiltered=state.getBoolean("exportFiltered",false);
            exportQuery=state.getString("exportQuery");
            exportMode=state.getString("exportMode");
            exportFiltersJson=state.getString("exportFiltersJson");
            exportAllFields=state.getBoolean("exportAllFields",false);
            exportBatch=state.getBoolean("exportBatch",false);
            exportBatchBarcodesJson=state.getString("exportBatchBarcodesJson");
            exporting.set(exportDatabaseId!=null);
            pendingScan=state.getString("pendingScan");
            pendingScanFromPhoto=state.getBoolean("pendingScanFromPhoto",false);
            pendingBatchBarcodes=state.getStringArrayList("pendingBatchBarcodes");
            openings=new AppOpenTracker(state.getInt("appOpeningState",0));
            pendingProvider=state.getString("pendingProvider");
            savingImage.set(pendingProvider!=null);
        }
        applyWindowAppearance(false);
        updateWindowSecurityFlag();
        applyAudioStreamControl();
        new Handler(Looper.getMainLooper()).postDelayed(()->{
            if(!destroyed&&!isFinishing()){
                new Thread(()->{
                    try{ScanSoundPlayer.warmup(getApplicationContext());}catch(Throwable ignored){}
                    try{ScanSpeech.warmup(getApplicationContext());}catch(Throwable ignored){}
                },"ts-audio-warm").start();
            }
        },1200);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        web=new WebView(this); web.setBackgroundColor(0xfff1f4f8); setContentView(web);
        WebSettings settings=web.getSettings(); settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true); settings.setAllowFileAccess(false); settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true); settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setTextZoom(100); settings.setJavaScriptCanOpenWindowsAutomatically(false); settings.setSupportMultipleWindows(false);
        web.setWebChromeClient(new WebChromeClient(){
            @Override public boolean onConsoleMessage(ConsoleMessage cm){
                if(cm!=null&&cm.messageLevel()==ConsoleMessage.MessageLevel.ERROR){
                    AppLogger.e(AppLogger.CAT_ERR,"WebViewConsole L"+cm.lineNumber()+": "+cm.message());
                }
                return super.onConsoleMessage(cm);
            }
        });
        web.addJavascriptInterface(new Bridge(),"Android");
        coreBridge=new cn.tongshi.lookup.core.bridge.BridgeRouter(this,web)
                .register("system.info",params->{
                    String ver="5.1.1";
                    try{ver=getPackageManager().getPackageInfo(getPackageName(),0).versionName;}catch(Throwable ignored){}
                    return new JSONObject()
                        .put("version",ver)
                        .put("schemaVersion",cn.tongshi.lookup.core.db.SchemaMigrations.TARGET_SCHEMA_VERSION)
                        .put("sdkInt",Build.VERSION.SDK_INT)
                        .put("meterCheckPrefix",cn.tongshi.lookup.metercheck.MeterCheckSettings.getGlobalPrefixes(MainActivity.this));
                })
                .register("card.setCols",params->store.setHomeCardColumns(params.optString("colsCsv","")))
                .register("card.getCols",params->store.getHomeCardColumns())
                .register("media.stats",params->cn.tongshi.lookup.core.media.MediaStoreManager.getStorageStats(MainActivity.this))
                .register("camera.lenses",params->cn.tongshi.lookup.core.camera.Camera2LensProbe.probeSummaryJson(MainActivity.this))
                .register("settings.schema",params->cn.tongshi.lookup.core.config.SettingsRegistry.describeSchema(MainActivity.this))
                .register("tags.setManual",params->store.setRecordManualTags(
                        params.optString("databaseId",""),
                        params.optLong("recordId",-1L),
                        params.optString("tagsCsv","")))
                .register("task.save",params->store.saveTaskItemMeta(
                        params.optString("databaseId",""),
                        params.optLong("recordId",-1L),
                        params.optString("tagsCsv",""),
                        params.optString("note","")))
                .register("task.remove",params->store.removeTaskItem(
                        params.optString("databaseId",""),
                        params.optLong("recordId",-1L)))
                .register("ovital.summary",params->{
                    JSONObject s=store.getOvitalSummary(params.optString("databaseId",""));
                    s.put("ovitalInstalled",isOvitalInstalled());
                    if(stagedKmlFileName!=null&&!stagedKmlFileName.isEmpty()){
                        s.put("stagedKmlName",stagedKmlFileName);
                    }
                    return s;
                })
                .register("ovital.push",params->handleOvitalExport(params,"push"))
                .register("ovital.share",params->handleOvitalExport(params,"share"))
                .register("ovital.save",params->handleOvitalExport(params,"save"))
                .register("ovital.openPoint",params->openSinglePointInOvital(params))
                .register("ovital.previewImport",params->handleKmlImport(params,false))
                .register("ovital.commitImport",params->handleKmlImport(params,true))
                .register("location.transform",params->{
                    double lat=params.optDouble("lat",Double.NaN);
                    double lng=params.optDouble("lng",Double.NaN);
                    String mode=params.optString("mode","wgs2gcj");
                    double[] res="gcj2wgs".equalsIgnoreCase(mode)?CoordTransform.gcj02ToWgs84(lat,lng):CoordTransform.wgs84ToGcj02(lat,lng);
                    return new JSONObject().put("lat",res[0]).put("lng",res[1]);
                })
                .register("location.saveManualPin",params->handleSaveManualPin(params))
                .register("location.startConverge",params->{
                    final String targetMode=params.optString("targetMode","detail");
                    final String box=params.optString("boxAsset","");
                    final String acc=params.optString("account","");
                    final String ast=params.optString("asset","");
                    final String lbl=params.optString("label","");
                    runOnUiThread(()->startInteractiveGnssConvergence(targetMode,box,acc,ast,lbl));
                    return new JSONObject().put("started",true);
                })
                .register("location.lockNow",params->{
                    cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(MainActivity.this).lockCurrentNow();
                    return new JSONObject().put("ok",true);
                })
                .register("location.cancelConverge",params->{
                    cn.tongshi.lookup.core.location.GnssPrecisionEngine eng=cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(MainActivity.this);
                    eng.cancelSession();
                    eng.cancelSilentUpgrade();
                    return new JSONObject().put("ok",true);
                })
                .register("location.fastLocate",params->{
                    final String targetMode=params.optString("targetMode","detail");
                    final String box=params.optString("boxAsset","");
                    final String acc=params.optString("account","");
                    final String ast=params.optString("asset","");
                    final String lbl=params.optString("label","");
                    final String boxId=params.optString("boxId","");
                    final boolean silent=params.optBoolean("silent",false);
                    runOnUiThread(()->startFastHybridLocate(targetMode,box,acc,ast,lbl,boxId,silent));
                    return new JSONObject().put("started",true);
                })
                .register("location.getMapCenterHint",params->resolveMapCenterHint())
                .register("survey.listProjects",params->ensureSurveyRepo().listProjects())
                .register("survey.listTrashedProjects",params->ensureSurveyRepo().listTrashedProjects())
                .register("survey.listTrashedBoxes",params->ensureSurveyRepo().listTrashedBoxes())
                .register("survey.saveProject",params->ensureSurveyRepo().saveProject(params))
                .register("survey.trashProject",params->ensureSurveyRepo().trashProject(params.optString("id","")))
                .register("survey.restoreProject",params->ensureSurveyRepo().restoreProject(params.optString("id","")))
                .register("survey.deleteProject",params->ensureSurveyRepo().deleteProject(params.optString("id","")))
                .register("survey.trashBox",params->ensureSurveyRepo().trashBox(params.optString("id","")))
                .register("survey.restoreBox",params->ensureSurveyRepo().restoreBox(params.optString("id","")))
                .register("survey.emptyTrash",params->ensureSurveyRepo().emptyTrash())
                .register("survey.getProject",params->ensureSurveyRepo().getProject(params.optString("id","")))
                .register("survey.saveBox",params->ensureSurveyRepo().saveBox(params))
                .register("survey.clearBoxSlots",params->ensureSurveyRepo().clearBoxSlots(params.optString("id","")))
                .register("survey.deleteBox",params->ensureSurveyRepo().deleteBox(params.optString("id","")))
                .register("survey.getBox",params->ensureSurveyRepo().getBox(params.optString("id","")))
                .register("survey.scanOrAddMeters",params->{
                    if(params.optBoolean("strictPrefix",false)&&params.optString("requiredPrefix","").trim().isEmpty()){
                        String pref=cn.tongshi.lookup.metercheck.MeterCheckSettings.getGlobalPrefixes(MainActivity.this);
                        if(pref!=null&&!pref.trim().isEmpty())params.put("requiredPrefix",pref.trim());
                    }
                    return ensureSurveyRepo().scanOrAddMeters(params);
                })
                .register("survey.getPrefixInfo",params->new JSONObject()
                        .put("prefix",cn.tongshi.lookup.metercheck.MeterCheckSettings.getGlobalPrefixes(MainActivity.this)))
                .register("survey.findMainRecord",params->{
                    String code=params.optString("asset","").trim();
                    String acc=params.optString("account","").trim();
                    JSONObject hit=!code.isEmpty()?store.findMeterForSurvey(code):null;
                    if(hit==null&&!acc.isEmpty()&&!acc.equals(code))hit=store.findMeterForSurvey(acc);
                    return hit!=null?hit:new JSONObject().put("recordId",0);
                })
                .register("survey.updateSlot",params->ensureSurveyRepo().updateSlot(params))
                .register("survey.swapSlots",params->ensureSurveyRepo().swapSlots(
                        params.optString("boxId",""),params.optInt("slotA",0),params.optInt("slotB",0)))
                .register("survey.rematchDb",params->ensureSurveyRepo().rematchDb(params.optString("projectId","")))
                .register("survey.exportCsv",params->handleSurveyCsvExport(params))
                .register("survey.exportKml",params->handleSurveyKmlExport(params))
                .register("survey.writeBackToMainDb",params->{
                    String author=AppSettings.webDavAuthor(MainActivity.this);
                    JSONObject res=ensureSurveyRepo().writeBackToMainDb(params.optString("projectId",""),author);
                    runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                    return res;
                })
                .register("survey.bindArea",params->ensureSurveyRepo().bindProjectArea(
                        params.optString("projectId",""),params.optString("boundArea","")))
                .register("survey.lookupBoxInMainDb",params->ensureSurveyRepo().lookupBoxInMainDb(
                        params.optString("boxNo","")))
                .register("survey.prefillBoxFromMainDb",params->ensureSurveyRepo().prefillBoxFromMainDb(
                        params.optString("projectId",""),params.optString("boxId",""),params.optString("boxNo","")))
                .register("survey.listMainDbAreas",params->ensureSurveyRepo().listMainDbAreas(
                        params.optString("query","")))
                .register("survey.getMissingMeters",params->ensureSurveyRepo().getMissingMeters(
                        params.optString("projectId","")))
                .register("survey.buildSummary",params->ensureSurveyRepo().buildProjectSummaryText(
                        params.optString("projectId","")))
                .register("survey.exportBundle",params->handleSurveyBundleExport(params))
                .register("survey.pickImportBundle",params->{
                    final String pid=params.optString("projectId","");
                    runOnUiThread(()->{
                        pendingSurveyMergeProjectId=pid;
                        Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                        pick.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/zip","application/octet-stream","*/*"});
                        try{openings.beginTool();startActivityForResult(pick,IMPORT_SURVEY_ZIP);}catch(Exception e){openings.launchFailed();toast("无法打开文件选择器");}
                    });
                    return new JSONObject().put("started",true);
                });
        web.addJavascriptInterface(coreBridge,"TSCoreBridge");
        web.setWebViewClient(new WebViewClient(){
            @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request){
                String url=request.getUrl().toString();
                if(url.startsWith("https://tongshi.local/bundle-qr.png")){
                    if(AppSettings.isWebDavConfigured(MainActivity.this)){
                        try{
                            String payload=WebDavSync.encodeBundleQr(
                                    AppSettings.webDavUrl(MainActivity.this),
                                    AppSettings.webDavUser(MainActivity.this),
                                    AppSettings.webDavPass(MainActivity.this),
                                    WebDavSync.DEFAULT_BUNDLE_FILE,
                                    AppSettings.webDavSyncKey(MainActivity.this));
                            com.google.zxing.common.BitMatrix m=new com.google.zxing.qrcode.QRCodeWriter()
                                    .encode(payload,com.google.zxing.BarcodeFormat.QR_CODE,512,512);
                            int w=m.getWidth(),h=m.getHeight();
                            android.graphics.Bitmap bmp=android.graphics.Bitmap.createBitmap(w,h,android.graphics.Bitmap.Config.ARGB_8888);
                            for(int y=0;y<h;y++){
                                for(int x=0;x<w;x++){
                                    bmp.setPixel(x,y,m.get(x,y)?0xff111816:0xffffffff);
                                }
                            }
                            ByteArrayOutputStream bos=new ByteArrayOutputStream();
                            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG,100,bos);
                            bmp.recycle();
                            return new WebResourceResponse("image/png",null,new ByteArrayInputStream(bos.toByteArray()));
                        }catch(Exception ignored){}
                    }
                    return new WebResourceResponse("text/plain","UTF-8",404,"No sync config",null,new ByteArrayInputStream(new byte[0]));
                }
                if(url.startsWith("https://tongshi.local/sync-qr.png")){
                    if(AppSettings.isWebDavConfigured(MainActivity.this)){
                        try{
                            String payload=WebDavSync.encodeConfigQr(
                                    AppSettings.webDavUrl(MainActivity.this),
                                    AppSettings.webDavUser(MainActivity.this),
                                    AppSettings.webDavPass(MainActivity.this),
                                    AppSettings.webDavSyncKey(MainActivity.this));
                            com.google.zxing.common.BitMatrix m=new com.google.zxing.qrcode.QRCodeWriter()
                                    .encode(payload,com.google.zxing.BarcodeFormat.QR_CODE,512,512);
                            int w=m.getWidth(),h=m.getHeight();
                            android.graphics.Bitmap bmp=android.graphics.Bitmap.createBitmap(w,h,android.graphics.Bitmap.Config.ARGB_8888);
                            for(int y=0;y<h;y++){
                                for(int x=0;x<w;x++){
                                    bmp.setPixel(x,y,m.get(x,y)?0xff111816:0xffffffff);
                                }
                            }
                            ByteArrayOutputStream bos=new ByteArrayOutputStream();
                            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG,100,bos);
                            bmp.recycle();
                            return new WebResourceResponse("image/png",null,new ByteArrayInputStream(bos.toByteArray()));
                        }catch(Exception ignored){}
                    }
                    return new WebResourceResponse("text/plain","UTF-8",404,"No sync config",null,new ByteArrayInputStream(new byte[0]));
                }
                if(url.startsWith("https://tongshi.local/map-tile?")){
                    return serveCachedMapTile(url);
                }
                if(url.startsWith("https://tongshi.local/amap-static?")){
                    String key=AppSettings.amapWebKey(MainActivity.this);
                    if(AmapService.isValidKeyFormat(key)){
                        try{
                            Uri u=Uri.parse(url);
                            double wLat=Double.parseDouble(u.getQueryParameter("lat"));
                            double wLng=Double.parseDouble(u.getQueryParameter("lng"));
                            double[] gcj=CoordTransform.wgs84ToGcj02(wLat,wLng);
                            byte[] png=AmapService.fetchStaticMapPng(key,gcj[0],gcj[1]);
                            return new WebResourceResponse("image/png",null,new ByteArrayInputStream(png));
                        }catch(Exception ignored){}
                    }
                    return new WebResourceResponse("text/plain","UTF-8",404,"No map",null,new ByteArrayInputStream(new byte[0]));
                }
                if(url.startsWith("https://tongshi.local/box-photo?")){
                    try{
                        Uri u=Uri.parse(url);
                        String boxKey=u.getQueryParameter("box");
                        if(store!=null&&boxKey!=null&&!boxKey.trim().isEmpty()){
                            byte[] jpeg=store.getBoxPhotoBytes(boxKey.trim());
                            if(jpeg!=null&&jpeg.length>0){
                                return new WebResourceResponse("image/jpeg",null,new ByteArrayInputStream(jpeg));
                            }
                        }
                    }catch(Exception ignored){}
                    return new WebResourceResponse("text/plain","UTF-8",404,"No box photo",null,new ByteArrayInputStream(new byte[0]));
                }
                if(url.startsWith("https://tongshi.local/photos/")){
                    String name=url.substring("https://tongshi.local/photos/".length());
                    if(!name.contains("..")&&!name.contains("/")&&!name.contains("\\")){
                        File photo=new File(new File(getFilesDir(),"photos"),name);
                        if(photo.isFile()){
                            try{return new WebResourceResponse("image/jpeg",null,new FileInputStream(photo));}
                            catch(IOException ignored){}
                        }
                    }
                    return new WebResourceResponse("text/plain","UTF-8",404,"Not found",null,new ByteArrayInputStream(new byte[0]));
                }
                if(url.startsWith("https://tongshi.local/shared/")){
                    String rel=url.substring("https://tongshi.local/shared/".length());
                    int qIdx=rel.indexOf('?');if(qIdx>=0)rel=rel.substring(0,qIdx);
                    if(!rel.contains("..")&&!rel.contains("\\")&&!rel.isEmpty()){
                        String mime=rel.endsWith(".css")?"text/css":rel.endsWith(".js")?"application/javascript":"text/plain";
                        try{return new WebResourceResponse(mime,"UTF-8",getAssets().open("shared/"+rel));}
                        catch(IOException ignored){}
                    }
                    return new WebResourceResponse("text/plain","UTF-8",404,"Shared asset missing",null,new ByteArrayInputStream(new byte[0]));
                }
                String asset=PAGE.equals(url)?"index.html":
                    ("https://tongshi.local/app.css".equals(url)?"app.css":
                    ("https://tongshi.local/app.js".equals(url)?"app.js":
                    ("https://tongshi.local/sponsor-wechat.jpg".equals(url)?"sponsor-wechat.jpg":
                    ("https://tongshi.local/sponsor-alipay.jpg".equals(url)?"sponsor-alipay.jpg":null))));
                if(asset!=null){
                    String mimeType=asset.endsWith(".jpg")?"image/jpeg":asset.endsWith(".css")?"text/css":asset.endsWith(".js")?"application/javascript":"text/html";
                    String enc=asset.endsWith(".jpg")?null:"UTF-8";
                    try {return new WebResourceResponse(mimeType,enc,getAssets().open(asset));}
                    catch(IOException e){return new WebResourceResponse("text/plain","UTF-8",new ByteArrayInputStream("Page missing".getBytes()));}
                }
                return new WebResourceResponse("text/plain","UTF-8",403,"Local only",null,new ByteArrayInputStream(new byte[0]));
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest req){return true;}
            @Override public void onPageFinished(WebView view,String url){
                if(PAGE.equals(url)){
                    pageFinished=true;
                    view.evaluateJavascript("window.onNativeReady && window.onNativeReady()",null);
                    dispatchHomeOpening();
                    if(pendingRemoteNotice!=null){
                        JSONObject n=pendingRemoteNotice;pendingRemoteNotice=null;
                        send("remoteNotice","",n,null);
                    }
                    new Handler(Looper.getMainLooper()).postDelayed(()->{if(!destroyed&&!isFinishing())triggerBackgroundWebDavSync(false,true);},8000);
                }
            }
        });
        new Handler(Looper.getMainLooper()).postDelayed(()->{
            if(!destroyed&&!isFinishing()&&store!=null){
                Thread maint=new Thread(()->store.runDeferredStartupMaintenance(),"ts-maint");
                maint.setDaemon(true);
                maint.setPriority(Thread.MIN_PRIORITY);
                maint.start();
            }
        },10000);
        web.loadUrl(PAGE);
        if(AppLock.isEnabled(this)){appLockedNow=true;web.setVisibility(View.INVISIBLE);}
        maybeAutoCheckUpdate();
        if(state==null)handleIncomingIntent(getIntent());
        new Handler(Looper.getMainLooper()).postDelayed(()->runStartupPermissionCheck(false),550);
    }
    private static int resolveWindowBg(boolean dark,String skin){
        if("green".equals(skin))return dark?0xff0b1210:0xffeff5f3;
        if("iron".equals(skin))return dark?0xff090a0d:0xffefefef;
        return dark?0xff0c1117:0xfff1f4f8;
    }
    private void applyWindowAppearance(boolean dark){
        currentDarkTheme=dark;
        int bg=resolveWindowBg(dark,currentUiSkin);
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(dark?0:(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR));
        if(web!=null)web.setBackgroundColor(bg);
    }
    private AlertDialog.Builder dialogBuilder(){
        int theme=currentDarkTheme?android.R.style.Theme_DeviceDefault_Dialog_Alert:android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        return new AlertDialog.Builder(this,theme);
    }
    private void updateWindowSecurityFlag(){
        if(AppLock.isEnabled(this))getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    private void applyAudioStreamControl(){
        setVolumeControlStream(AppSettings.isAlarmAudio(this)?AudioManager.STREAM_ALARM:AudioManager.STREAM_MUSIC);
    }
    private JSONObject buildNativeSettingsJson() throws JSONException{
        JSONObject obj=AppSettings.toJson(MainActivity.this);
        boolean alarm=AppSettings.isAlarmAudio(MainActivity.this);
        ScanSoundPlayer.VolumeStatus vs=ScanSoundPlayer.queryVolume(MainActivity.this,alarm);
        obj.put("mediaMuted",vs.mediaMuted);
        obj.put("streamMuted",vs.muted);
        obj.put("streamPercent",vs.percent);
        obj.put("systemFontScale",Math.round(rawSystemFontScale*100.0)/100.0);
        obj.put("recommendedFontScale",AppSettings.recommendedFontScale(rawSystemFontScale));
        obj.put("alarmStream",vs.alarmStream);
        String bdAk=cn.tongshi.lookup.metercheck.MeterCheckSettings.getBaiduApiKey(MainActivity.this);
        String bdSk=cn.tongshi.lookup.metercheck.MeterCheckSettings.getBaiduSecretKey(MainActivity.this);
        boolean bdEnabled=cn.tongshi.lookup.metercheck.MeterCheckSettings.isCloudOcrEnabled(MainActivity.this);
        boolean bdHasKeys=!bdAk.isEmpty()&&!bdSk.isEmpty();
        obj.put("baiduOcrEnabled",bdEnabled);
        obj.put("baiduOcrHasKeys",bdHasKeys);
        obj.put("baiduOcrConfigured",bdEnabled&&bdHasKeys);
        obj.put("baiduApiKeyMasked",bdAk.length()>=8?(bdAk.substring(0,4)+"****"+bdAk.substring(bdAk.length()-4)):(bdAk.isEmpty()?"":"****"));
        return obj;
    }
    @Override protected void onResume(){
        super.onResume();
        applyAudioStreamControl();
        if(dialReturnPending){
            dialReturnPending=false;
            openings.toolReturned();
            if(pageFinished&&web!=null)web.evaluateJavascript("window.onAfterDial && window.onAfterDial()",null);
        }
        if(openings.resumed(!AppSettings.isPreserveOnBackground(this))){openingSequence++;homeRequested=true;dispatchHomeOpening();}
        if(AppLock.isEnabled(this)){
            if(lastStoppedAt>0&&System.currentTimeMillis()-lastStoppedAt>=AppLock.timeoutMs(this))appLockedNow=true;
            if(appLockedNow)showAppLockPrompt();
        }
        if(pageFinished){
            if(SystemClock.elapsedRealtime()-activityCreatedAt>=8000L){
                triggerBackgroundWebDavSync(false,true);
            }
            try{send("permissionsStatus","",buildPermissionsStatusJson(),null);}catch(JSONException ignored){}
            try{send("nativeSettings","",buildNativeSettingsJson(),null);}catch(JSONException ignored){}
        }
    }
    @Override protected void onStop(){lastStoppedAt=System.currentTimeMillis();openings.stopped();super.onStop();}
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);setIntent(intent);
        if(Intent.ACTION_MAIN.equals(intent.getAction())&&intent.hasCategory(Intent.CATEGORY_LAUNCHER))openings.launcherOpened();
        handleIncomingIntent(intent);
    }
    private void dispatchHomeOpening(){
        if(!homeRequested||!pageFinished||destroyed||web==null)return;
        homeRequested=false;
        String token="open-"+openingSequence;
        web.evaluateJavascript("window.onAppOpened && window.onAppOpened("+JSONObject.quote(token)+")",null);
    }
    private void handleIncomingIntent(Intent intent){
        if(intent==null||destroyed)return;
        if((intent.getFlags()&Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)!=0)return;
        String action=intent.getAction();
        if(ACTION_QUICK_SCAN.equals(action)){launchScanner(false,null);return;}
        if(ACTION_QUICK_BATCH_SCAN.equals(action)){launchScanner(true,null);return;}
        String openAsset=intent.getStringExtra(EXTRA_OPEN_ASSET_NO);
        String openAcc=intent.getStringExtra(EXTRA_OPEN_ACCOUNT_NO);
        if((openAsset!=null&&!openAsset.trim().isEmpty())||(openAcc!=null&&!openAcc.trim().isEmpty())){
            intent.removeExtra(EXTRA_OPEN_ASSET_NO);
            intent.removeExtra(EXTRA_OPEN_ACCOUNT_NO);
            final String fa=openAsset==null?"":openAsset.trim();
            final String fac=openAcc==null?"":openAcc.trim();
            worker.execute(()->{
                try{
                    if(store==null)store=new DataStore(getApplicationContext());
                    store.ensureSeed();
                    activeDataStore=store;
                    JSONObject found=store.findRecordForJump(fa,fac);
                    JSONObject payload=new JSONObject().put("assetNo",fa).put("accountNo",fac);
                    if(found!=null)payload.put("record",found);
                    send("openDetailByAsset","",payload,null);
                }catch(Exception ignored){}
            });
            return;
        }
        Uri parsed=null;
        if(Intent.ACTION_VIEW.equals(action))parsed=intent.getData();
        else if(Intent.ACTION_SEND.equals(action))parsed=intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if(parsed==null)return;
        final Uri targetUri=parsed;
        String mime=intent.getType();
        if(mime==null||mime.trim().isEmpty()||"*/*".equals(mime)||"application/octet-stream".equals(mime)){
            try{String resolved=getContentResolver().getType(targetUri);if(resolved!=null)mime=resolved;}catch(Exception ignored){}
        }
        final String targetName=resolveDisplayName(targetUri);
        String lowerName=targetName.toLowerCase(Locale.ROOT);
        boolean looksLikeImage=(mime!=null&&mime.toLowerCase(Locale.ROOT).startsWith("image/"))
            ||lowerName.endsWith(".jpg")||lowerName.endsWith(".jpeg")||lowerName.endsWith(".png")
            ||lowerName.endsWith(".webp")||lowerName.endsWith(".bmp");
        if(looksLikeImage&&!lowerName.endsWith(".csv")&&!lowerName.endsWith(".xlsx")){
            launchScanner(false,targetUri);
            return;
        }
        boolean looksLikeKml=lowerName.endsWith(".kml")||lowerName.endsWith(".kmz")
            ||(mime!=null&&(mime.toLowerCase(Locale.ROOT).contains("kml")||mime.toLowerCase(Locale.ROOT).contains("kmz")));
        if(looksLikeKml){
            stageKmlImportUri(targetUri,targetName);
            return;
        }
        boolean looksLikeJson=(mime!=null&&mime.toLowerCase(Locale.ROOT).contains("json"))||lowerName.endsWith(".json");
        if(looksLikeJson){
            promptImportNotesUri(targetUri,targetName);
            return;
        }
        dialogBuilder().setTitle("导入收到的表格")
            .setMessage(targetName+"\n\n检测到从外部应用传入的表格文件，要立即导入为新的独立数据库吗？（已有资料和备注保留）")
            .setNegativeButton("暂不导入",null)
            .setPositiveButton("导入",(d,w)->prepareImport(targetUri,targetName)).show();
    }
    private String resolveDisplayName(Uri uri){
        String name="";
        try(Cursor c=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(c!=null&&c.moveToFirst())name=c.getString(0);
        }catch(Exception ignored){}
        if(name==null||name.trim().isEmpty()){
            String seg=uri.getLastPathSegment();
            name=seg==null||seg.trim().isEmpty()?"外部导入文件":seg;
        }
        return name.trim();
    }
    private void showNoticeDialog(boolean forceShow){
        if(!forceShow)return;
        if(pageFinished&&web!=null)web.evaluateJavascript("window.openPrivacyModal && window.openPrivacyModal()",null);
    }
    private String[] loadPgyerCheckConfig(){
        String apiKey="",appKey="";
        try(InputStream in=getAssets().open("pgyer-local.properties")){
            java.util.Properties props=new java.util.Properties();
            props.load(in);
            apiKey=props.getProperty("PGYER_API_KEY","").trim();
            appKey=props.getProperty("PGYER_APP_KEY","").trim();
        }catch(IOException ignored){}
        return new String[]{apiKey,appKey};
    }
    private int currentVersionCode(){
        try{return getPackageManager().getPackageInfo(getPackageName(),0).versionCode;}
        catch(Exception e){return 0;}
    }
    private String currentVersionName(){
        try{String v=getPackageManager().getPackageInfo(getPackageName(),0).versionName;return v==null?"":v;}
        catch(Exception e){return "";}
    }
    private void maybeAutoCheckUpdate(){
        if(updateCheckedThisRun||!AppSettings.isAutoCheckUpdate(this))return;
        updateCheckedThisRun=true;
        checkForUpdates(false,null);
    }
    private void checkForUpdates(boolean manual,String callbackId){
        final int curCode=currentVersionCode();
        final String curName=currentVersionName();
        final String[] pgyer=loadPgyerCheckConfig();
        UpdateChecker.checkAsync(pgyer[0],pgyer[1],curCode,new UpdateChecker.Callback(){
            @Override public void onSuccess(UpdateChecker.UpdateInfo info){
                runOnUiThread(()->{
                    if(destroyed)return;
                    if(!info.headerAliasesJson.isEmpty()){
                        AppSettings.setRemoteHeaderAliases(MainActivity.this,info.headerAliasesJson);
                        CsvParser.applyRemoteAliases(info.headerAliasesJson);
                    }
                    if(info.notice!=null){
                        try{
                            JSONObject nJson=info.notice.toJson();
                            AppSettings.setLatestRemoteNotice(MainActivity.this,nJson.toString());
                            if(manual||!info.notice.id.equals(AppSettings.dismissedNoticeId(MainActivity.this))){
                                if(pageFinished)send("remoteNotice","",nJson,null);
                                else pendingRemoteNotice=nJson;
                            }
                        }catch(JSONException ignored){}
                    }
                    if((info.hasUpdate||info.forceUpdate)&&(manual||info.forceUpdate||info.versionCode!=AppSettings.skippedUpdateCode(MainActivity.this))){
                        showUpdateDialog(info);
                    }
                    if(callbackId!=null){
                        try{
                            JSONObject data=new JSONObject()
                                .put("status",info.hasUpdate?"available":"latest")
                                .put("forceUpdate",info.forceUpdate)
                                .put("versionCode",info.versionCode)
                                .put("versionName",info.versionName)
                                .put("currentVersionName",curName)
                                .put("downloadUrl",info.downloadUrl)
                                .put("mirror",info.sourceMirror);
                            send("updateChecked",callbackId,data,null);
                        }catch(JSONException ignored){}
                    }
                });
            }
            @Override public void onError(String reason){
                if(callbackId!=null&&!destroyed){
                    runOnUiThread(()->{
                        try{
                            JSONObject data=new JSONObject().put("status","error").put("message",reason);
                            send("updateChecked",callbackId,data,null);
                        }catch(JSONException ignored){}
                    });
                }
            }
        });
    }
    private void showUpdateDialog(UpdateChecker.UpdateInfo info){
        if(destroyed||isFinishing())return;
        StringBuilder msg=new StringBuilder();
        msg.append("当前版本：v").append(currentVersionName()).append("\n最新版本：v").append(info.versionName);
        if(!info.releaseDate.isEmpty())msg.append("（").append(info.releaseDate).append("）");
        if(info.forceUpdate)msg.append("\n\n【重要】当前版本过低，请升级至最新版本后继续使用。");
        if(!info.changelog.isEmpty())msg.append("\n\n更新内容：\n").append(info.changelog);
        if(!info.apkUrl.isEmpty()){
            msg.append("\n\n支持应用内直连下载并自动校验 SHA-256，也可跳转蒲公英下载页。");
        }else{
            msg.append("\n\n点击“前往蒲公英下载”将在浏览器中打开国内高速下载页。");
        }
        AlertDialog.Builder b=dialogBuilder()
            .setTitle((info.forceUpdate?"必须更新至 v":"发现新版本 v")+info.versionName)
            .setMessage(msg.toString())
            .setCancelable(!info.forceUpdate);
        if(!info.apkUrl.isEmpty()){
            b.setPositiveButton("应用内更新",(d,w)->startInAppApkDownload(info));
            b.setNeutralButton("蒲公英下载",(d,w)->openExternalUrl(info.downloadUrl));
            if(info.forceUpdate)b.setNegativeButton("退出应用",(d,w)->finish());
            else b.setNegativeButton("忽略此版本",(d,w)->AppSettings.setSkippedUpdateCode(MainActivity.this,info.versionCode));
        }else{
            b.setPositiveButton("前往蒲公英下载",(d,w)->openExternalUrl(info.downloadUrl));
            if(info.forceUpdate){
                b.setNegativeButton("退出应用",(d,w)->finish());
            }else{
                b.setNeutralButton("忽略此版本",(d,w)->AppSettings.setSkippedUpdateCode(MainActivity.this,info.versionCode));
                b.setNegativeButton("稍后再说",null);
            }
        }
        b.show();
    }
    private void startInAppApkDownload(UpdateChecker.UpdateInfo info){
        LinearLayout wrap=new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        int pad=dp(20);wrap.setPadding(pad,pad/2,pad,pad/2);
        TextView label=new TextView(this);label.setText("正在连接下载源…");label.setPadding(0,0,0,dp(10));
        ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);bar.setIndeterminate(true);
        wrap.addView(label);wrap.addView(bar);
        final AlertDialog dlg=dialogBuilder().setTitle("正在下载 v"+info.versionName).setView(wrap).setCancelable(false)
            .setNegativeButton("改用蒲公英下载",(d,w)->openExternalUrl(info.downloadUrl)).create();
        dlg.show();
        File dest=new File(new File(getCacheDir(),"updates"),"tongshi-"+info.versionName+".apk");
        UpdateChecker.downloadApkAsync(info.apkUrl,info.sha256,dest,new UpdateChecker.DownloadCallback(){
            @Override public void onProgress(int percent,long downloaded,long total){
                runOnUiThread(()->{
                    if(destroyed)return;
                    if(percent>=0){bar.setIndeterminate(false);bar.setProgress(percent);label.setText("已下载 "+percent+"%（"+(downloaded/1024)+" KB"+(total>0?" / "+(total/1024)+" KB":"")+"）");}
                    else{label.setText("已下载 "+(downloaded/1024)+" KB…");}
                });
            }
            @Override public void onComplete(File apkFile){
                runOnUiThread(()->{
                    if(destroyed)return;
                    try{dlg.dismiss();}catch(Exception ignored){}
                    installApkFile(apkFile);
                });
            }
            @Override public void onError(String reason){
                runOnUiThread(()->{
                    if(destroyed)return;
                    try{dlg.dismiss();}catch(Exception ignored){}
                    dialogBuilder().setTitle("下载未完成")
                        .setMessage(reason+"\n\n您可以直接前往蒲公英浏览器下载安装。")
                        .setPositiveButton("前往蒲公英下载",(d,w)->openExternalUrl(info.downloadUrl))
                        .setNegativeButton("取消",null).show();
                });
            }
        });
    }
    private void installApkFile(File apkFile){
        try{
            if(Build.VERSION.SDK_INT>=26&&!getPackageManager().canRequestPackageInstalls()){
                dialogBuilder().setTitle("需要开启“安装未知应用”权限")
                    .setMessage("新版安装包已下载并完成 SHA-256 安全校验。请先在系统设置中允许“电能表速查”安装应用，返回后点击“立即安装”。")
                    .setPositiveButton("去开启权限",(d,w)->{
                        try{startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+getPackageName())));}
                        catch(Exception ex){openExternalUrl(UpdateChecker.DEFAULT_DOWNLOAD_URL);}
                    })
                    .setNeutralButton("已开启，立即安装",(d,w)->installApkFile(apkFile))
                    .setNegativeButton("改用蒲公英",(d,w)->openExternalUrl(UpdateChecker.DEFAULT_DOWNLOAD_URL))
                    .show();
                return;
            }
            Uri uri=LocalFileProvider.uriFor("updates",apkFile.getName());
            Intent install=new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri,"application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(install);
        }catch(Exception e){
            toast("无法拉起安装器，请在浏览器通过蒲公英安装："+message(e));
            openExternalUrl(UpdateChecker.DEFAULT_DOWNLOAD_URL);
        }
    }
    private int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}
    private void showAppLockPrompt(){
        if(destroyed||isFinishing()||lockDialogShowing||!AppLock.isEnabled(this))return;
        lockDialogShowing=true;
        if(web!=null)web.setVisibility(View.INVISIBLE);
        final EditText input=new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setHint("输入 4-6 位数字密码");
        LinearLayout wrap=new LinearLayout(this);wrap.setPadding(dp(20),dp(12),dp(20),dp(4));
        wrap.addView(input,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog.Builder b=dialogBuilder().setTitle("电能表速查已锁定").setMessage("请输入解锁密码以查看本地台账").setView(wrap).setCancelable(false)
            .setPositiveButton("解锁",null);
        final boolean canBio=Build.VERSION.SDK_INT>=28&&AppLock.isBiometricEnabled(this);
        if(canBio)b.setNeutralButton("指纹/面容",null);
        final AlertDialog dlg=b.create();
        dlg.setOnShowListener(x->{
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
                if(AppLock.verify(MainActivity.this,input.getText().toString())){
                    unlockApp(dlg);
                }else{
                    input.setText("");toast("密码不正确，请重试");
                }
            });
            if(canBio){
                dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->triggerBiometricUnlock(dlg));
            }
        });
        dlg.setOnDismissListener(x->lockDialogShowing=false);
        dlg.show();
        if(canBio)triggerBiometricUnlock(dlg);
    }
    private void unlockApp(AlertDialog dlg){
        appLockedNow=false;lockDialogShowing=false;
        if(web!=null)web.setVisibility(View.VISIBLE);
        if(dlg!=null)try{dlg.dismiss();}catch(Exception ignored){}
        new Handler(Looper.getMainLooper()).postDelayed(()->runStartupPermissionCheck(false),300);
    }
    private void triggerBiometricUnlock(AlertDialog pinDialog){
        if(Build.VERSION.SDK_INT<28)return;
        try{
            BiometricPrompt prompt=new BiometricPrompt.Builder(this)
                .setTitle("解锁电能表速查")
                .setSubtitle("验证身份以查看本地台账")
                .setNegativeButton("使用数字密码",getMainExecutor(),(d,w)->{})
                .build();
            prompt.authenticate(new CancellationSignal(),getMainExecutor(),new BiometricPrompt.AuthenticationCallback(){
                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result){
                    unlockApp(pinDialog);
                }
            });
        }catch(Throwable ignored){}
    }
    private void openExternalUrl(String url){
        String safeUrl=UpdateChecker.sanitizeDownloadUrl(url);
        try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(safeUrl)));}
        catch(ActivityNotFoundException e){toast("未找到可用浏览器，请手动访问："+safeUrl);}
    }
    private interface Job {Object run() throws Exception;}
    private void task(String type,String id,Job job){
        if(destroyed)return;
        worker.execute(()->{try{
            if(store==null)store=new DataStore(getApplicationContext());
            store.ensureSeed();seedError=null;
            send(type,id,job.run(),null);
        }catch(Exception|LinkageError e){send(type,id,null,message(e));}});
    }
    /** Dedicated search fast-lane: never blocked by saveState/diagnostics, automatically drops stale intermediate keystrokes. */
    private void searchTask(String id,boolean cancellable,Job job){
        if(destroyed)return;
        final int seq=cancellable?latestSearchSeq.incrementAndGet():0;
        searchExecutor.execute(()->{
            if(destroyed||(cancellable&&seq!=latestSearchSeq.get()))return;
            try{
                if(store==null)store=new DataStore(getApplicationContext());
                store.ensureSeed();seedError=null;
                if(cancellable&&seq!=latestSearchSeq.get())return;
                send("search",id,job.run(),null);
            }catch(Exception|LinkageError e){
                if(!cancellable||seq==latestSearchSeq.get())send("search",id,null,message(e));
            }
        });
    }
    private String message(Throwable e){String s=e.getMessage();return s==null?"操作未完成，请重试":s;}
    private void requireDatabase(String expected) throws JSONException {
        if(expected==null || expected.isEmpty() || !expected.equals(store.activeDatabaseId()))
            throw new IllegalStateException("数据库已切换，请在当前数据库重新查询。");
    }
    private void send(String type,String id,Object data,String error){
        try{
            JSONObject result=new JSONObject();result.put("type",type);result.put("id",id==null?"":id);
            result.put("data",data==null?JSONObject.NULL:data);if(error!=null)result.put("error",error);
            final String js="window.NativeResult && window.NativeResult("+result.toString().replace("\u2028","\\u2028").replace("\u2029","\\u2029")+")";
            runOnUiThread(()->{if(!destroyed && web!=null)web.evaluateJavascript(js,null);});
        }catch(JSONException ignored){}
    }
    public class Bridge {
        @JavascriptInterface public void bootstrapHome(String id){
            lastSearchActivityAt=SystemClock.elapsedRealtime();
            if(destroyed)return;
            searchExecutor.execute(()->{
                try{
                    if(store==null)store=new DataStore(getApplicationContext());
                    store.ensureSeed();activeDataStore=store;seedError=null;
                    send("bootstrapHome",id,store.bootstrapHome(),null);
                }catch(Exception|LinkageError e){
                    send("bootstrapHome",id,null,message(e));
                }
            });
        }
        @JavascriptInterface public void search(String q,String mode,int limit,int offset,String databaseId,String id){
            lastSearchActivityAt=SystemClock.elapsedRealtime();
            searchTask(id,offset==0,()->{requireDatabase(databaseId);return store.search(q,mode,Math.min(100,Math.max(1,limit)),Math.max(0,offset));});
        }
        @JavascriptInterface public void searchAdvanced(String q,String mode,int limit,int offset,
                                                        String filtersJson,boolean allFields,String databaseId,String id){
            lastSearchActivityAt=SystemClock.elapsedRealtime();
            searchTask(id,offset==0,()->{requireDatabase(databaseId);return store.searchAdvanced(q,mode,Math.min(100,Math.max(1,limit)),Math.max(0,offset),filtersJson,allFields);});
        }
        @JavascriptInterface public void countAdvanced(String q,String mode,String filtersJson,boolean allFields,String databaseId,String id){
            task("advCount",id,()->{requireDatabase(databaseId);return store.countAdvanced(q,mode,filtersJson,allFields);});
        }
        @JavascriptInterface public void suggestFieldValues(int fieldIndex,String query,int limit,String databaseId,String id){
            task("suggest",id,()->{requireDatabase(databaseId);return store.suggestFieldValues(fieldIndex,query,Math.min(50,Math.max(1,limit)));});
        }
        @JavascriptInterface public void searchBatchScan(String barcodesJson,String databaseId,String id){
            task("batchScan",id,()->{requireDatabase(databaseId);return store.batchScanSearch(barcodesJson);});
        }
        @JavascriptInterface public void getDetail(long recordId,String databaseId,String id){task("detail",id,()->{requireDatabase(databaseId);return store.detail(recordId);});}
        @JavascriptInterface public void saveRecordNote(long recordId,String phone,String remark,String databaseId,String id){
            task("noteSaved",id,()->{
                requireDatabase(databaseId);
                String author=AppSettings.webDavAuthor(MainActivity.this);
                JSONObject res=store.saveRecordNote(recordId,phone,remark,"",author);
                return res;
            });
        }
        @JavascriptInterface public void saveRecordNoteWithStatus(long recordId,String phone,String remark,String status,String databaseId,String id){
            task("noteSaved",id,()->{
                requireDatabase(databaseId);
                String author=AppSettings.webDavAuthor(MainActivity.this);
                JSONObject res=store.saveRecordNote(recordId,phone,remark,status,author);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return res;
            });
        }
        @JavascriptInterface public void searchOtherDatabases(String query,String mode,String databaseId,String id){
            task("otherDbMatches",id,()->{requireDatabase(databaseId);return store.searchOtherDatabases(query,mode);});
        }
        @JavascriptInterface public void compareDatabases(String oldDbId,String newDbId,String id){
            task("diffResult",id,()->store.compareDatabases(oldDbId,newDbId));
        }
        @JavascriptInterface public void exportDiffCsv(String oldDbId,String newDbId){
            requestExportDiff(oldDbId,newDbId);
        }
        @JavascriptInterface public void exportNoteBackup(String databaseId){
            requestExportNotes(databaseId);
        }
        @JavascriptInterface public void importNoteBackup(String databaseId){
            runOnUiThread(()->{
                if(destroyed)return;
                exportDatabaseId=databaseId;
                Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                pick.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/json","text/plain","application/octet-stream"});
                openings.beginTool();
                try{startActivityForResult(pick,IMPORT_NOTES);}catch(ActivityNotFoundException|SecurityException e){openings.launchFailed();toast("请先启用系统文件管理器");}
            });
        }
        @JavascriptInterface public void migrateNotes(String sourceDbId,String targetDbId,String id){
            task("notesMigrated",id,()->store.migrateNotesFromDatabase(sourceDbId,targetDbId));
        }
        @JavascriptInterface public void getDiagnostics(String databaseId,String id){
            task("diagnostics",id,()->store.datasetDiagnostics(databaseId));
        }
        @JavascriptInterface public void getStats(String id){task("stats",id,()->store.stats());}
        @JavascriptInterface public void getDatabases(String id){task("databases",id,()->store.listDatabases());}
        @JavascriptInterface public void switchDatabase(String databaseId,String id){task("switchDatabase",id,()->{JSONObject st=store.switchDatabase(databaseId);searchExecutor.execute(()->{try{if(!destroyed&&store!=null)store.warmSearchIndex();}catch(Throwable ignored){}});return st;});}
        @JavascriptInterface public void renameDatabase(String databaseId,String newName,String id){task("renameDatabase",id,()->store.renameDatabase(databaseId,newName));}
        @JavascriptInterface public void deleteDatabase(String databaseId,String id){confirmDelete(databaseId,id);}
        @JavascriptInterface public void exportCsv(String databaseId){requestExport(databaseId,false,false,null,null,null,false,null);}
        @JavascriptInterface public void exportFilteredCsv(String q,String mode,String filtersJson,boolean allFields,String databaseId){
            requestExport(databaseId,true,false,q,mode,filtersJson,allFields,null);
        }
        @JavascriptInterface public void exportBatchScanCsv(String barcodesJson,String databaseId){
            requestExport(databaseId,false,true,null,null,null,false,barcodesJson);
        }
        @JavascriptInterface public void loadFilterPresets(String databaseId,String id){task("presets",id,()->store.loadFilterPresets(databaseId));}
        @JavascriptInterface public void saveFilterPresets(String databaseId,String presetsJson,String id){task("presets",id,()->store.saveFilterPresets(databaseId,presetsJson));}
        @JavascriptInterface public void getHistory(String databaseId,String id){task("history",id,()->{requireDatabase(databaseId);return store.history();});}
        @JavascriptInterface public void recordHistory(String q,String mode,long recordId,String databaseId){task("recordHistory","",()->{requireDatabase(databaseId);store.recordHistory(q,mode,recordId);return true;});}
        @JavascriptInterface public void clearHistory(String databaseId,String id){task("clearHistory",id,()->{requireDatabase(databaseId);store.clearHistory();return true;});}
        @JavascriptInterface public void loadState(String id){task("state",id,()->store.loadUiState());}
        @JavascriptInterface public void saveState(String json){task("saveState","",()->{store.saveUiState(json);return true;});}
        @JavascriptInterface public void setAppearance(boolean dark){runOnUiThread(()->{if(!destroyed)applyWindowAppearance(dark);});}
        @JavascriptInterface public void getNativeSettings(String id){
            runOnUiThread(()->{
                if(destroyed)return;
                try{
                    send("nativeSettings",id,buildNativeSettingsJson(),null);
                }catch(Exception e){send("nativeSettings",id,null,message(e));}
            });
        }
        @JavascriptInterface public void saveNativeSettings(String json,String id){
            runOnUiThread(()->{
                if(destroyed)return;
                try{
                    AppSettings.updateFromJson(MainActivity.this,json);
                    AppLogger.i(AppLogger.CAT_SYS,"更新原生设置："+json);
                    applyAudioStreamControl();
                    ScanSoundPlayer.warmup(MainActivity.this);
                    send("nativeSettings",id,buildNativeSettingsJson(),null);
                }catch(Exception e){send("nativeSettings",id,null,message(e));}
            });
        }
        @JavascriptInterface public void resetNativeSettings(String id){
            runOnUiThread(()->{
                if(destroyed)return;
                try{
                    AppSettings.resetScanDefaults(MainActivity.this);
                    applyAudioStreamControl();
                    ScanSoundPlayer.warmup(MainActivity.this);
                    send("nativeSettings",id,buildNativeSettingsJson(),null);
                }catch(Exception e){send("nativeSettings",id,null,message(e));}
            });
        }
        @JavascriptInterface public void testScanSound(boolean loud,boolean duplicate,boolean withVibrate,String id){
            runOnUiThread(()->{
                if(destroyed)return;
                applyAudioStreamControl();
                if(withVibrate){
                    if(duplicate)ScanSoundPlayer.vibrateDuplicate(MainActivity.this);
                    else ScanSoundPlayer.vibrateSuccess(MainActivity.this);
                }
                ScanSoundPlayer.playAndDiagnose(MainActivity.this,loud,duplicate,report->{
                    if(!destroyed)send("soundTested",id,report,null);
                });
            });
        }
        @JavascriptInterface public void clearImportCache(String id){task("cacheCleared",id,()->store.clearImportCache());}
        @JavascriptInterface public void checkUpdate(String id){checkForUpdates(true,id);}
        @JavascriptInterface public void openPgyerPage(){runOnUiThread(()->openExternalUrl(UpdateChecker.DEFAULT_DOWNLOAD_URL));}
        @JavascriptInterface public void openSafeUrl(String url){runOnUiThread(()->openExternalUrl(url));}
        @JavascriptInterface public void saveAmapKey(String key,String id){
            runOnUiThread(()->{
                String clean=key==null?"":key.trim();
                if(!clean.isEmpty()&&!AmapService.isValidKeyFormat(clean)){
                    send("amapKeySaved",id,null,"高德 Key 格式不正确（应为 16-64 位字母数字）");return;
                }
                AppSettings.setAmapWebKey(MainActivity.this,clean);
                try{send("nativeSettings","",buildNativeSettingsJson(),null);send("amapKeySaved",id,new JSONObject().put("set",!clean.isEmpty()),null);}
                catch(JSONException ignored){}
            });
        }
        @JavascriptInterface public void testAmapKey(String key,String id){
            final String target=(key==null||key.trim().isEmpty())?AppSettings.amapWebKey(MainActivity.this):key.trim();
            new Thread(()->{
                try{
                    JSONObject res=AmapService.testKey(target);
                    AppLogger.i(AppLogger.CAT_SYNC,"高德 Key 连通测试："+res.optString("message","ok"));
                    send("amapKeyTested",id,res,null);
                }catch(Exception e){
                    AppLogger.w(AppLogger.CAT_SYNC,"高德 Key 连通测试失败："+message(e));
                    send("amapKeyTested",id,null,message(e));
                }
            },"tongshi-amap-test").start();
        }
        @JavascriptInterface public void speakScanResult(String text){ScanSpeech.speak(MainActivity.this,text);}
        @JavascriptInterface public void listNearbyBoxes(String databaseId,String id){runOnUiThread(()->requestNearbyBoxes(databaseId,id));}
        @JavascriptInterface public void exportTaskReportZip(String databaseId){requestExportTaskZip(databaseId);}
        @JavascriptInterface public void dismissRemoteNotice(String noticeId){AppSettings.setDismissedNoticeId(MainActivity.this,noticeId);}
        @JavascriptInterface public void getLatestRemoteNotice(String id){
            runOnUiThread(()->{
                try{
                    String raw=AppSettings.latestRemoteNotice(MainActivity.this);
                    send("remoteNotice",id,raw.isEmpty()?null:new JSONObject(raw),null);
                }catch(Exception e){send("remoteNotice",id,null,null);}
            });
        }
        @JavascriptInterface public void getCrashStatus(String id){
            runOnUiThread(()->{
                try{send("crashStatus",id,CrashReporter.statusJson(MainActivity.this),null);}
                catch(Exception e){send("crashStatus",id,null,message(e));}
            });
        }
        @JavascriptInterface public void getRuntimeLogs(String category,int limit,String id){
            worker.execute(()->{
                try{send("runtimeLogs",id,AppLogger.queryJson(MainActivity.this,category,limit),null);}
                catch(Exception e){send("runtimeLogs",id,null,message(e));}
            });
        }
        @JavascriptInterface public void logJsError(String msg){
            if(msg!=null&&!msg.trim().isEmpty())AppLogger.e(AppLogger.CAT_ERR,"JS: "+msg);
        }
        @JavascriptInterface public void copyDiagnosticSummary(String id){
            worker.execute(()->{
                try{
                    String txt=CrashReporter.buildFeedbackText(MainActivity.this);
                    send("diagnosticSummary",id,new JSONObject().put("text",txt),null);
                }catch(Exception e){send("diagnosticSummary",id,null,message(e));}
            });
        }
        @JavascriptInterface public void shareFeedback(){
            worker.execute(()->{
                try{
                    File diagFile=CrashReporter.writeDiagnosticFile(MainActivity.this);
                    Uri uri=LocalFileProvider.uriFor("exports",diagFile.getName());
                    runOnUiThread(()->{
                        Intent share=new Intent(Intent.ACTION_SEND);
                        share.setType("text/plain");
                        share.putExtra(Intent.EXTRA_SUBJECT,"电能表速查诊断报告");
                        share.putExtra(Intent.EXTRA_TEXT,"【电能表速查】运行与崩溃诊断报告（已脱敏，不含用户台账），请查看附件 "+diagFile.getName());
                        share.putExtra(Intent.EXTRA_STREAM,uri);
                        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        try{startActivity(Intent.createChooser(share,"分享诊断报告文件（不含台账隐私）"));}
                        catch(ActivityNotFoundException e){toast("未找到可分享的应用");}
                    });
                }catch(Exception ex){
                    AppLogger.e(AppLogger.CAT_ERR,"生成诊断报告文件失败，回退文本分享",ex);
                    String text=CrashReporter.buildFeedbackText(MainActivity.this);
                    runOnUiThread(()->{
                        Intent share=new Intent(Intent.ACTION_SEND);share.setType("text/plain");
                        share.putExtra(Intent.EXTRA_SUBJECT,"电能表速查问题反馈");
                        share.putExtra(Intent.EXTRA_TEXT,text);
                        try{startActivity(Intent.createChooser(share,"发送问题反馈（不含用户台账）"));}
                        catch(ActivityNotFoundException e){toast("未找到可分享的应用");}
                    });
                }
            });
        }
        @JavascriptInterface public void clearCrashLogs(String id){
            runOnUiThread(()->{
                int n=CrashReporter.clearLogs(MainActivity.this);
                try{send("crashCleared",id,new JSONObject().put("cleared",n),null);}
                catch(JSONException ignored){}
            });
        }
        @JavascriptInterface public void getAppLockStatus(String id){
            runOnUiThread(()->{
                try{
                    send("appLockStatus",id,new JSONObject()
                        .put("enabled",AppLock.isEnabled(MainActivity.this))
                        .put("biometric",AppLock.isBiometricEnabled(MainActivity.this))
                        .put("biometricSupported",Build.VERSION.SDK_INT>=28),null);
                }catch(JSONException ignored){}
            });
        }
        @JavascriptInterface public void enableAppLock(String pin,boolean biometric,String id){
            runOnUiThread(()->{
                try{
                    AppLock.enableWithPin(MainActivity.this,pin,biometric);
                    updateWindowSecurityFlag();
                    send("appLockStatus",id,new JSONObject().put("enabled",true).put("biometric",biometric).put("biometricSupported",Build.VERSION.SDK_INT>=28),null);
                }catch(Exception e){send("appLockStatus",id,null,message(e));}
            });
        }
        @JavascriptInterface public void disableAppLock(String pin,String id){
            runOnUiThread(()->{
                try{
                    if(!AppLock.verify(MainActivity.this,pin)){send("appLockStatus",id,null,"原密码不正确");return;}
                    AppLock.disable(MainActivity.this);appLockedNow=false;
                    updateWindowSecurityFlag();
                    if(web!=null)web.setVisibility(View.VISIBLE);
                    send("appLockStatus",id,new JSONObject().put("enabled",false).put("biometric",false).put("biometricSupported",Build.VERSION.SDK_INT>=28),null);
                }catch(Exception e){send("appLockStatus",id,null,message(e));}
            });
        }
        @JavascriptInterface public void setAppLockBiometric(boolean enabled,String id){
            runOnUiThread(()->{
                AppLock.setBiometricEnabled(MainActivity.this,enabled);
                try{send("appLockStatus",id,new JSONObject().put("enabled",AppLock.isEnabled(MainActivity.this)).put("biometric",enabled).put("biometricSupported",Build.VERSION.SDK_INT>=28),null);}
                catch(JSONException ignored){}
            });
        }
        @JavascriptInterface public void saveCurrentBoxLocation(String boxAsset,String label,String id){
            runOnUiThread(()->requestSaveBoxLocation(boxAsset,"","",label,id));
        }
        @JavascriptInterface public void saveCurrentRecordLocation(String boxAsset,String account,String asset,String label,String id){
            runOnUiThread(()->requestSaveBoxLocation(boxAsset,account,asset,label,id));
        }
        @JavascriptInterface public void autoRecordScanLocation(String locKey,String label,String id){
            runOnUiThread(()->requestAutoScanLocation(locKey,"","",label,id));
        }
        @JavascriptInterface public void autoRecordScanLocationFull(String locKey,String account,String asset,String label,String id){
            runOnUiThread(()->requestAutoScanLocation(locKey,account,asset,label,id));
        }
        @JavascriptInterface public void pickKmlFile(){
            runOnUiThread(()->{
                Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                pick.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{
                    "application/vnd.google-earth.kml+xml","application/vnd.google-earth.kmz",
                    "application/xml","text/xml","application/octet-stream"});
                openings.beginTool();
                try{startActivityForResult(pick,PICK_KML);}
                catch(Exception e){openings.launchFailed();toast("请先启用系统文件管理器");}
            });
        }
        @JavascriptInterface public void scanForSurvey(boolean batch,String ctxJson){
            runOnUiThread(()->{
                if(destroyed||launchingScan.get())return;
                pendingSurveyScanCtx=ctxJson==null?"{}":ctxJson;
                openings.beginTool();
                Intent scan=new Intent(MainActivity.this,ScannerActivity.class);
                scan.putExtra("scan_lengths",new int[0]);
                scan.putExtra("scan_numeric_only",false);
                scan.putExtra("batch_mode",batch);
                try{startActivityForResult(scan,SCAN_SURVEY);}
                catch(Exception e){openings.launchFailed();toast("扫码页面暂时无法打开");}
            });
        }
        @JavascriptInterface public void saveWebDavConfig(String url,String user,String pass,String syncKey,boolean autoSync,String id){
            networkExecutor.execute(()->{
                try{
                    AppSettings.saveWebDavConfig(MainActivity.this,url,user,pass,syncKey,autoSync);
                    JSONObject test=WebDavSync.testConnection(
                            AppSettings.webDavUrl(MainActivity.this),
                            AppSettings.webDavUser(MainActivity.this),
                            AppSettings.webDavPass(MainActivity.this));
                    AppLogger.i(AppLogger.CAT_SYNC,"WebDAV 保存并测试连通成功 files="+test.optInt("fileCount",0));
                    send("webDavSaved",id,new JSONObject().put("settings",buildNativeSettingsJson()).put("test",test),null);
                }catch(Exception e){
                    AppLogger.e(AppLogger.CAT_SYNC,"WebDAV 保存/测试失败",e);
                    send("webDavSaved",id,null,message(e));
                }
            });
        }
        @JavascriptInterface public void clearWebDavConfig(String id){
            runOnUiThread(()->{
                AppSettings.clearWebDavConfig(MainActivity.this);
                AppLogger.i(AppLogger.CAT_SYNC,"已清空 WebDAV 配置");
                try{send("nativeSettings",id,buildNativeSettingsJson(),null);}catch(JSONException ignored){}
            });
        }
        @JavascriptInterface public void testWebDavConnection(String url,String user,String pass,String id){
            networkExecutor.execute(()->{
                try{
                    String usePass=(pass==null||pass.trim().isEmpty())?AppSettings.webDavPass(MainActivity.this):pass.trim();
                    send("webDavTested",id,WebDavSync.testConnection(url,user,usePass),null);
                }catch(Exception e){send("webDavTested",id,null,message(e));}
            });
        }
        @JavascriptInterface public void syncWebDavNow(String databaseId,String id){
            networkExecutor.execute(()->{
                long t0=SystemClock.elapsedRealtime();
                try{
                    if(!AppSettings.isWebDavConfigured(MainActivity.this)){
                        throw new IOException("尚未配置坚果云 / WebDAV 同步信息");
                    }
                    JSONObject res=WebDavSync.syncWithCredentials(store,databaseId,
                            AppSettings.webDavUrl(MainActivity.this),
                            AppSettings.webDavUser(MainActivity.this),
                            AppSettings.webDavPass(MainActivity.this),
                            AppSettings.webDavSyncKey(MainActivity.this),
                            AppSettings.webDavDeviceId(MainActivity.this));
                    AppSettings.setWebDavLastSyncAt(MainActivity.this,res.optLong("syncedAt",System.currentTimeMillis()));
                    AppSettings.setWebDavPendingUpload(MainActivity.this,false);
                    AppLogger.i(AppLogger.CAT_SYNC,"手动 WebDAV 同步完成 peers="+res.optInt("peerFiles",0)+" loc+="+res.optInt("locationsMerged",0)+" note+="+res.optInt("notesMerged",0)+" ms="+(SystemClock.elapsedRealtime()-t0));
                    res.put("settings",buildNativeSettingsJson());
                    send("webDavSynced",id,res,null);
                }catch(Exception e){
                    AppLogger.e(AppLogger.CAT_SYNC,"手动 WebDAV 同步失败 ms="+(SystemClock.elapsedRealtime()-t0),e);
                    send("webDavSynced",id,null,message(e));
                }
            });
        }
        @JavascriptInterface public void scanWebDavConfigQr(){
            runOnUiThread(()->{
                if(launchingScan.get())return;
                openings.beginTool();
                Intent scan=new Intent(MainActivity.this,ScannerActivity.class);
                scan.putExtra(ScannerActivity.EXTRA_QR_CONFIG_MODE,true);
                try{startActivityForResult(scan,SCAN);}catch(ActivityNotFoundException|SecurityException e){openings.launchFailed();toast("扫码页面暂时无法打开");}
            });
        }
        @JavascriptInterface public void packAndUploadTeamBundle(String databaseId,String id){
            runOnUiThread(()->promptPackTeamBundle(databaseId,"",id));
        }
        @JavascriptInterface public void packAndUploadTeamBundleWithUi(String databaseId,String uiSettingsJson,String id){
            runOnUiThread(()->promptPackTeamBundle(databaseId,uiSettingsJson,id));
        }
        @JavascriptInterface public void deleteBoxLocation(String boxAsset,String id){
            task("boxLocationDeleted",id,()->{
                store.deleteBoxLocation(boxAsset);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return new JSONObject().put("boxAsset",boxAsset);
            });
        }
        @JavascriptInterface public void deleteRecordLocations(String boxAsset,String account,String asset,String id){
            task("boxLocationDeleted",id,()->{
                store.deleteRecordLocations(boxAsset,account,asset);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return new JSONObject().put("boxAsset",boxAsset).put("account",account).put("asset",asset);
            });
        }
        @JavascriptInterface public void promoteAltBoxLocation(String baseKey,String altKey,String id){
            task("boxLocationPromoted",id,()->{
                JSONObject res=store.promoteAltBoxLocation(baseKey,altKey);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return res;
            });
        }
        @JavascriptInterface public void backfillBoxLandmarks(String id){
            networkExecutor.execute(()->{
                try{
                    String key=AppSettings.amapWebKey(MainActivity.this);
                    if(!AmapService.isValidKeyFormat(key)){
                        throw new IOException("请先在【设置 → 高德地图增强】配置有效的高德 Web 服务 Key");
                    }
                    JSONArray todo=store.listLocationsNeedingGeocode(30);
                    int updated=0;
                    for(int i=0;i<todo.length();i++){
                        JSONObject item=todo.getJSONObject(i);
                        double[] gcj=CoordTransform.wgs84ToGcj02(item.getDouble("lat"),item.getDouble("lng"));
                        try{
                            String lbl=AmapService.reverseGeocode(key,gcj[0],gcj[1]);
                            if(!lbl.isEmpty()){
                                store.updateBoxLocationLabel(item.getString("boxAsset"),lbl);
                                updated++;
                            }
                        }catch(Exception ignored){}
                    }
                    if(updated>0)runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                    send("landmarksBackfilled",id,new JSONObject().put("checked",todo.length()).put("updated",updated),null);
                }catch(Exception e){send("landmarksBackfilled",id,null,message(e));}
            });
        }
        @JavascriptInterface public void toggleFavorite(long recordId,String databaseId,String id){
            task("favoriteToggled",id,()->store.toggleFavorite(databaseId,recordId));
        }
        @JavascriptInterface public void listFavorites(String databaseId,String id){
            task("favoritesList",id,()->store.listFavorites(databaseId));
        }
        @JavascriptInterface public void listAreaStats(String databaseId,String query,String id){
            task("areaStats",id,()->store.listAreaStats(databaseId,query));
        }
        @JavascriptInterface public void syncUiAppearance(boolean dark,boolean highContrast,String fontScale){
            runOnUiThread(()->{
                currentDarkTheme=dark;
                currentHighContrast=highContrast;
                currentFontScale=(fontScale==null||fontScale.trim().isEmpty())?"normal":fontScale.trim();
            });
        }
        @JavascriptInterface public void syncUiSkin(String skin){
            runOnUiThread(()->{
                String clean=(skin==null?"":skin.trim().toLowerCase(Locale.ROOT));
                if(!"green".equals(clean)&&!"iron".equals(clean))clean="cobalt";
                currentUiSkin=clean;
                if(!destroyed)applyWindowAppearance(currentDarkTheme);
            });
        }
        @JavascriptInterface public void openMeterCheck(String areaName,String databaseId){
            runOnUiThread(()->{
                if(store!=null)activeDataStore=store;
                Intent it=new Intent(MainActivity.this,cn.tongshi.lookup.metercheck.MeterCheckActivity.class);
                it.putExtra("mc_theme",currentDarkTheme?"dark":"light");
                it.putExtra("mc_contrast",currentHighContrast?"high":"normal");
                it.putExtra("mc_font",currentFontScale);
                it.putExtra("mc_skin",currentUiSkin);
                if("__settings__".equals(areaName)){
                    it.putExtra("mc_open_view","settings");
                }else if(areaName!=null&&!areaName.trim().isEmpty()){
                    it.putExtra(cn.tongshi.lookup.metercheck.MeterCheckActivity.EXTRA_PULL_AREA_NAME,areaName.trim());
                    it.putExtra(cn.tongshi.lookup.metercheck.MeterCheckActivity.EXTRA_PULL_DATABASE_ID,databaseId==null?"":databaseId);
                }
                startActivity(it);
            });
        }
        @JavascriptInterface public void updateEvidencePhotoCaption(long photoId,String caption,String databaseId,String id){
            task("photoCaptionUpdated",id,()->store.updateRecordPhotoCaption(databaseId,photoId,caption));
        }
        @JavascriptInterface public void getPermissionsStatus(String id){
            runOnUiThread(()->{
                try{send("permissionsStatus",id,buildPermissionsStatusJson(),null);}
                catch(JSONException e){send("permissionsStatus",id,null,message(e));}
            });
        }
        @JavascriptInterface public void requestAllMissingPermissions(String id){
            runOnUiThread(()->requestOrOpenMissingPermissions(id));
        }
        @JavascriptInterface public void openAppPermissionSettings(){
            runOnUiThread(()->openSystemPermissionSettings());
        }
        @JavascriptInterface public void updateRecordField(long recordId,String colKey,String newValue,String databaseId,String id){
            task("recordFieldUpdated",id,()->{
                requireDatabase(databaseId);
                String author=AppSettings.webDavAuthor(MainActivity.this);
                JSONObject res=store.updateRecordField(recordId,colKey,newValue,author);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return res;
            });
        }
        @JavascriptInterface public void updateRecordBoxPosition(long recordId,String rowVal,String colVal,String databaseId,String id){
            task("recordFieldUpdated",id,()->{
                requireDatabase(databaseId);
                String author=AppSettings.webDavAuthor(MainActivity.this);
                JSONObject res=store.updateRecordBoxPosition(recordId,rowVal,colVal,author);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return res;
            });
        }
        @JavascriptInterface public void revertRecordField(long recordId,String colKey,String databaseId,String id){
            task("recordFieldUpdated",id,()->{
                requireDatabase(databaseId);
                String author=AppSettings.webDavAuthor(MainActivity.this);
                JSONObject res=store.revertRecordField(recordId,colKey,author);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return res;
            });
        }
        @JavascriptInterface public void scanForFieldEdit(){
            runOnUiThread(()->{
                if(destroyed||launchingScan.get())return;
                openings.beginTool();
                Intent scan=new Intent(MainActivity.this,ScannerActivity.class);
                scan.putExtra("scan_lengths",new int[0]);
                scan.putExtra("scan_numeric_only",false);
                scan.putExtra("batch_mode",false);
                try{startActivityForResult(scan,SCAN_EDIT_FIELD);}
                catch(ActivityNotFoundException|SecurityException e){openings.launchFailed();toast("扫码页面暂时无法打开");}
            });
        }
        @JavascriptInterface public void saveBoxProfile(String boxKey,String tagsJson,String note,String id){
            task("boxProfileSaved",id,()->{
                String author=AppSettings.webDavAuthor(MainActivity.this);
                JSONObject res=store.saveBoxProfile(boxKey,tagsJson,note,author);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return res;
            });
        }
        @JavascriptInterface public void getBoxSharedSummary(String boxAsset,String id){
            task("boxSharedSummary",id,()->store.getBoxSharedSummary(boxAsset));
        }
        @JavascriptInterface public void captureBoxPhoto(String boxKey,boolean fromCamera){
            runOnUiThread(()->requestSharedBoxPhoto(boxKey,fromCamera));
        }
        @JavascriptInterface public void deleteBoxPhoto(String boxKey,String id){
            task("boxPhotoDeleted",id,()->{
                String author=AppSettings.webDavAuthor(MainActivity.this);
                JSONObject res=store.deleteBoxPhoto(boxKey,author);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return res;
            });
        }
        @JavascriptInterface public void recordLiveScanFootprint(String asset,String boxAsset,String id){
            task("scanFootprintRecorded",id,()->{
                String author=AppSettings.webDavAuthor(MainActivity.this);
                JSONObject res=store.recordScanFootprint(asset,boxAsset,author);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return res;
            });
        }
        @JavascriptInterface public void saveCustomTagsSync(String tagsJson,String id){
            task("customTagsSaved",id,()->{
                store.saveCustomTagsSync(tagsJson);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return new JSONObject().put("ok",true);
            });
        }
        @JavascriptInterface public void loadCustomTagsSync(String id){
            task("customTagsLoaded",id,()->store.loadCustomTagsSync());
        }
        @JavascriptInterface public void importMergeCsv(String targetDatabaseId){
            runOnUiThread(()->{
                if(importing.get()||targetDatabaseId==null||targetDatabaseId.trim().isEmpty())return;
                pendingMergeDatasetId=targetDatabaseId.trim();
                Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT);pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");pick.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{
                    "text/*","application/csv","application/vnd.ms-excel",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","application/octet-stream"});
                openings.beginTool();
                try{startActivityForResult(pick,IMPORT_MERGE);}catch(ActivityNotFoundException|SecurityException e){
                    openings.launchFailed();pendingMergeDatasetId=null;toast("请先启用系统文件管理器");
                }
            });
        }
        @JavascriptInterface public void listSnapshots(String id){
            task("snapshotsList",id,()->store.listSnapshots());
        }
        @JavascriptInterface public void createManualSnapshot(String databaseId,String id){
            task("snapshotCreated",id,()->new JSONObject()
                    .put("snapshot",store.createDatasetSnapshot(databaseId,"手动安全快照"))
                    .put("snapshots",store.listSnapshots()));
        }
        @JavascriptInterface public void restoreSnapshot(String snapshotId,String id){
            task("snapshotRestored",id,()->new JSONObject()
                    .put("stats",store.restoreSnapshot(snapshotId))
                    .put("databases",store.listDatabases())
                    .put("snapshots",store.listSnapshots()));
        }
        @JavascriptInterface public void setWebDavAuthor(String author,String id){
            runOnUiThread(()->{
                AppSettings.setWebDavAuthor(MainActivity.this,author);
                try{send("nativeSettings",id,buildNativeSettingsJson(),null);}catch(JSONException ignored){}
            });
        }
        @JavascriptInterface public void trashDatabase(String databaseId,String id){
            task("databaseTrashed",id,()->new JSONObject()
                    .put("stats",store.trashDatabase(databaseId))
                    .put("databases",store.listDatabases())
                    .put("trashed",store.listTrashedDatabases()));
        }
        @JavascriptInterface public void restoreDatabase(String databaseId,String id){
            task("databaseRestored",id,()->new JSONObject()
                    .put("stats",store.restoreDatabase(databaseId))
                    .put("databases",store.listDatabases())
                    .put("trashed",store.listTrashedDatabases()));
        }
        @JavascriptInterface public void listTrashedDatabases(String id){
            task("trashedDatabases",id,()->store.listTrashedDatabases());
        }
        @JavascriptInterface public void openSms(String phone,String body){
            runOnUiThread(()->{
                String clean=phone==null?"":phone.replaceAll("[^0-9+]","");
                if(clean.isEmpty()){toast("该户暂无有效手机号");return;}
                try{
                    Intent sms=new Intent(Intent.ACTION_SENDTO,Uri.parse("smsto:"+clean));
                    if(body!=null&&!body.isEmpty())sms.putExtra("sms_body",body);
                    startActivity(sms);
                }catch(Exception e){toast("无法打开系统短信应用");}
            });
        }
        @JavascriptInterface public void navigateTo(double lat,double lng,String label,String address){
            runOnUiThread(()->launchMapNavigation(lat,lng,label,address));
        }
        @JavascriptInterface public void captureEvidencePhoto(long recordId,String account,String name,String assetTail,String boxAsset,String databaseId){
            runOnUiThread(()->requestCapturePhoto(recordId,account,name,assetTail,boxAsset,databaseId));
        }
        @JavascriptInterface public void deleteEvidencePhoto(long photoId,String databaseId,String id){
            task("photoDeleted",id,()->{
                String fn=store.deleteRecordPhoto(databaseId,photoId);
                if(!fn.isEmpty()){File f=new File(new File(getFilesDir(),"photos"),fn);if(f.exists())f.delete();}
                return new JSONObject().put("id",photoId);
            });
        }
        @JavascriptInterface public void shareEvidencePhoto(String fileName){
            runOnUiThread(()->{
                if(fileName==null||fileName.contains("..")||fileName.contains("/"))return;
                Uri uri=LocalFileProvider.uriFor("photos",fileName);
                Intent share=new Intent(Intent.ACTION_SEND).setType("image/jpeg");
                share.putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try{startActivity(Intent.createChooser(share,"分享现场取证照片"));}
                catch(ActivityNotFoundException e){toast("未找到可分享的应用");}
            });
        }
        @JavascriptInterface public void toggleTaskItem(long recordId,String databaseId,String id){
            task("taskToggled",id,()->store.toggleTaskItem(databaseId,recordId));
        }
        @JavascriptInterface public void importTaskList(String rawText,String databaseId,String id){
            task("tasksImported",id,()->store.importTaskList(databaseId,rawText));
        }
        @JavascriptInterface public void listTasks(String filter,String databaseId,String id){
            task("tasksList",id,()->store.listTasks(databaseId,filter));
        }
        @JavascriptInterface public void clearTasks(boolean onlyDone,String databaseId,String id){
            task("tasksCleared",id,()->{store.clearTasks(databaseId,onlyDone);return store.listTasks(databaseId,"all");});
        }
        @JavascriptInterface public void getOcrStatus(String id){
            runOnUiThread(()->{
                try{send("ocrStatus",id,new JSONObject().put("nativeModel",OcrEngine.isNativeModelAvailable()),null);}
                catch(JSONException ignored){}
            });
        }
        @JavascriptInterface public void showNotice(){runOnUiThread(()->showNoticeDialog(true));}
        @JavascriptInterface public void consumeScan(){runOnUiThread(()->{
            if(destroyed||homeRequested)return;
            if(pendingBatchBarcodes!=null&&!pendingBatchBarcodes.isEmpty()){
                try{
                    JSONObject result=new JSONObject()
                            .put("barcodes",new JSONArray(pendingBatchBarcodes))
                            .put("fromPhoto",pendingBatchFromPhoto);
                    pendingBatchBarcodes=null;
                    pendingBatchFromPhoto=false;
                    send("scanBatch","",result,null);
                }
                catch(JSONException ignored){}
                return;
            }
            if(pendingScan==null)return;
            try{JSONObject result=new JSONObject().put("barcode",pendingScan).put("fromPhoto",pendingScanFromPhoto);pendingScan=null;pendingScanFromPhoto=false;send("scan","",result,null);}
            catch(JSONException ignored){}
        });}
        @JavascriptInterface public void showLicenses(){runOnUiThread(()->showLicenseList());}
        @JavascriptInterface public void saveSponsorImage(String provider){runOnUiThread(()->requestSaveImage(provider));}
        @JavascriptInterface public void scan(){scanWithMode(false);}
        @JavascriptInterface public void scanWithMode(boolean batch){launchScanner(batch,null);}
        @JavascriptInterface public void startVoiceSearch(String mode){runOnUiThread(()->{
            if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},REQ_RECORD_AUDIO);
                return;
            }
            openInAppVoiceSearch();
        });}
        @JavascriptInterface public void importCsv(){runOnUiThread(()->{
            if(importing.get())return;
            Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT);pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");pick.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{
                "text/*","application/csv","application/vnd.ms-excel",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","application/octet-stream"});
            openings.beginTool();
            try{startActivityForResult(pick,IMPORT);}catch(ActivityNotFoundException|SecurityException e){openings.launchFailed();toast("请先启用系统文件管理器");}
        });}
        @JavascriptInterface public void copy(String value){runOnUiThread(()->{
            ClipboardManager manager=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
            manager.setPrimaryClip(ClipData.newPlainText("电能表速查",value));
            if(Build.VERSION.SDK_INT<33)toast("已复制");
        });}
        @JavascriptInterface public void dial(String value){runOnUiThread(()->{
            String number=PhoneNumbers.normalize(value);
            if(number.isEmpty()){
                List<String> list=PhoneNumbers.extractAll(value);
                if(!list.isEmpty())number=list.get(0);
            }
            if(number.isEmpty()){toast("没有可拨打的电话号码，请检查号码格式");return;}
            Intent dialIntent=new Intent(Intent.ACTION_DIAL,Uri.fromParts("tel",number,null));
            dialReturnPending=true;
            openings.beginTool();
            try{startActivity(dialIntent);}catch(ActivityNotFoundException|SecurityException e){dialReturnPending=false;openings.launchFailed();toast("未找到手机拨号应用");}
        });}
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==SCAN||request==IMPORT||request==IMPORT_MERGE||request==EXPORT||request==EXPORT_NOTES||request==IMPORT_NOTES||request==EXPORT_DIFF||request==EXPORT_TASK_ZIP||request==VOICE_SEARCH)openings.toolReturned();
        if(request==VOICE_SEARCH){
            if(result!=RESULT_OK||data==null)return;
            ArrayList<String> list=data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS);
            SpokenDigitsParser.Result parsed=SpokenDigitsParser.parseCandidates(list);
            if(parsed.text.isEmpty()){send("voiceResult","",null,"未听清内容，请重试或点「尾号」大键盘输入");return;}
            try{
                send("voiceResult","",new JSONObject()
                    .put("text",parsed.text)
                    .put("rawText",parsed.rawText)
                    .put("isDigits",parsed.isDigits),null);
            }catch(JSONException ignored){}
            return;
        }
        if(request==EXPORT_TASK_ZIP){
            final String databaseId=exportDatabaseId,name=exportName;
            exportDatabaseId=null;exportName=null;
            if(result!=RESULT_OK||data==null||data.getData()==null){exporting.set(false);send("export","",null,"已取消导出");return;}
            final Uri uri=data.getData();
            worker.execute(()->{
                try{
                    JSONObject summary;
                    try(OutputStream output=getContentResolver().openOutputStream(uri,"wt")){
                        if(output==null)throw new IOException("无法写入所选文件");
                        summary=store.exportTaskReportZip(databaseId,output);
                    }
                    int rows=summary.optInt("rows",0),phs=summary.optInt("photos",0);
                    send("export","",new JSONObject().put("name",name).put("message","巡检图文交差包已导出（"+rows+" 户，"+phs+" 张水印照片）"),null);
                }catch(Exception e){send("export","",null,"导出未完成："+message(e));}
                finally{exporting.set(false);}
            });return;
        }
        if(request==EXPORT_KML){
            byte[] kmlData=pendingKmlBytes;String kmlName=pendingKmlFileName;
            pendingKmlBytes=null;pendingKmlFileName=null;
            if(result==RESULT_OK&&data!=null&&data.getData()!=null&&kmlData!=null){
                Uri uri=data.getData();
                worker.execute(()->{
                    try(OutputStream out=getContentResolver().openOutputStream(uri)){
                        if(out==null)throw new IOException("无法写入目标文件");
                        out.write(kmlData);out.flush();
                        runOnUiThread(()->toast("已保存："+(kmlName==null?"定位文件.kml":kmlName)));
                    }catch(Exception e){
                        runOnUiThread(()->toast("保存失败："+message(e)));
                    }
                });
            }
            return;
        }
        if(request==EXPORT_SURVEY_CSV){
            byte[] csvData=pendingSurveyCsvBytes;String csvName=pendingSurveyCsvName;
            pendingSurveyCsvBytes=null;pendingSurveyCsvName=null;
            if(result==RESULT_OK&&data!=null&&data.getData()!=null&&csvData!=null){
                Uri uri=data.getData();
                worker.execute(()->{
                    try(OutputStream out=getContentResolver().openOutputStream(uri,"wt")){
                        if(out==null)throw new IOException("无法写入目标文件");
                        out.write(csvData);out.flush();
                        runOnUiThread(()->toast("台账已保存："+(csvName==null?"表箱空位台账.csv":csvName)));
                    }catch(Exception e){
                        runOnUiThread(()->toast("保存失败："+message(e)));
                    }
                });
            }
            return;
        }
        if(request==EXPORT_SURVEY_ZIP){
            byte[] zipData=pendingSurveyZipBytes;String zipName=pendingSurveyZipName;
            pendingSurveyZipBytes=null;pendingSurveyZipName=null;
            if(result==RESULT_OK&&data!=null&&data.getData()!=null&&zipData!=null){
                Uri uri=data.getData();
                worker.execute(()->{
                    try(OutputStream out=getContentResolver().openOutputStream(uri,"wt")){
                        if(out==null)throw new IOException("无法写入目标文件");
                        out.write(zipData);out.flush();
                        runOnUiThread(()->toast("建档协作包已保存："+(zipName==null?"建档协作包.tssurvey.zip":zipName)));
                    }catch(Exception e){
                        runOnUiThread(()->toast("保存失败："+message(e)));
                    }
                });
            }
            return;
        }
        if(request==IMPORT_SURVEY_ZIP){
            openings.toolReturned();
            final String targetPid=pendingSurveyMergeProjectId==null?"":pendingSurveyMergeProjectId;
            pendingSurveyMergeProjectId=null;
            if(result==RESULT_OK&&data!=null&&data.getData()!=null){
                final Uri uri=data.getData();
                final String author=AppSettings.webDavAuthor(this);
                worker.execute(()->{
                    try{
                        ByteArrayOutputStream bos=new ByteArrayOutputStream();
                        try(InputStream in=getContentResolver().openInputStream(uri)){
                            if(in==null)throw new IOException("无法读取所选建档包");
                            byte[] buf=new byte[8192];int n;long total=0;
                            while((n=in.read(buf))>0){
                                total+=n;
                                if(total>64L*1024L*1024L)throw new IOException("建档包超过 64 MB 限制");
                                bos.write(buf,0,n);
                            }
                        }
                        JSONObject res=ensureSurveyRepo().mergeBundleZip(targetPid,bos.toByteArray(),author);
                        send("surveyBundleMerged","",res,null);
                    }catch(Exception e){
                        send("surveyBundleMerged","",null,"合并建档包失败："+message(e));
                    }
                });
            }
            return;
        }
        if(request==PICK_KML){
            openings.toolReturned();
            if(result==RESULT_OK&&data!=null&&data.getData()!=null){
                stageKmlImportUri(data.getData(),resolveDisplayName(data.getData()));
            }
            return;
        }
        if(request==SCAN_SURVEY){
            openings.toolReturned();
            String ctx=pendingSurveyScanCtx==null?"{}":pendingSurveyScanCtx;
            pendingSurveyScanCtx=null;
            if(result==RESULT_OK&&data!=null){
                ArrayList<String> list=data.getStringArrayListExtra("barcodes");
                JSONArray arr=new JSONArray();
                if(list!=null&&!list.isEmpty()){
                    for(String s:list)if(s!=null&&!s.trim().isEmpty())arr.put(s.trim());
                }else{
                    String single=data.getStringExtra("barcode");
                    if(single!=null&&!single.trim().isEmpty())arr.put(single.trim());
                }
                if(arr.length()>0){
                    AppLogger.i(AppLogger.CAT_SCAN,"建档扫码返回 count="+arr.length());
                    try{
                        send("surveyScanResult","",new JSONObject().put("barcodes",arr).put("ctx",ctx),null);
                    }catch(JSONException ignored){}
                }
            }
            return;
        }
        if(request==EXPORT_NOTES){
            final String databaseId=exportDatabaseId,name=exportName;
            exportDatabaseId=null;exportName=null;
            if(result!=RESULT_OK||data==null||data.getData()==null){exporting.set(false);send("export","",null,"已取消导出");return;}
            final Uri uri=data.getData();
            worker.execute(()->{
                try{
                    try(OutputStream output=getContentResolver().openOutputStream(uri,"wt")){
                        if(output==null)throw new IOException("无法写入所选文件");
                        store.exportNoteBackup(databaseId,output,exportNotePassword,exportIncludeLocations);
                    }
                    boolean enc=exportNotePassword!=null&&!exportNotePassword.trim().isEmpty();
                    exportNotePassword=null;
                    send("export","",new JSONObject().put("name",name).put("message",enc?"已加密导出备注与表箱坐标备份包":"已导出备注与表箱坐标备份包"),null);
                }catch(Exception e){exportNotePassword=null;send("export","",null,"导出未完成："+message(e));}
                finally{exporting.set(false);}
            });return;
        }
        if(request==SCAN_EDIT_FIELD){
            openings.toolReturned();
            if(result==RESULT_OK&&data!=null){
                String code=data.getStringExtra("barcode");
                if(code!=null&&!code.trim().isEmpty()){
                    try{send("fieldEditScanned","",new JSONObject().put("value",code.trim()),null);}
                    catch(JSONException ignored){}
                }
            }
            return;
        }
        if(request==CAPTURE_BOX_PHOTO){
            openings.toolReturned();
            final String tmpName=pendingSharedBoxTempName,boxKey=pendingSharedBoxKey;
            pendingSharedBoxTempName=null;
            if(result!=RESULT_OK||tmpName==null||boxKey==null){
                if(tmpName!=null){File tf=new File(new File(getFilesDir(),"photos"),tmpName);if(tf.exists())tf.delete();}
                return;
            }
            File tmp=new File(new File(getFilesDir(),"photos"),tmpName);
            processAndSaveSharedBoxPhoto(boxKey,Uri.fromFile(tmp),tmp);
            return;
        }
        if(request==PICK_BOX_PHOTO){
            openings.toolReturned();
            final String boxKey=pendingSharedBoxKey;
            if(result==RESULT_OK&&data!=null&&data.getData()!=null&&boxKey!=null){
                processAndSaveSharedBoxPhoto(boxKey,data.getData(),null);
            }
            return;
        }
        if(request==CAPTURE_PHOTO){
            openings.toolReturned();
            final String tmpName=pendingPhotoTempName,dbId=pendingPhotoDbId,acc=pendingPhotoAccount,nm=pendingPhotoName,tail=pendingPhotoTail,box=pendingPhotoBox;
            final long recId=pendingPhotoRecordId;
            pendingPhotoTempName=null;
            if(result!=RESULT_OK||tmpName==null){
                if(tmpName!=null){File tf=new File(new File(getFilesDir(),"photos"),tmpName);if(tf.exists())tf.delete();}
                return;
            }
            worker.execute(()->{
                File dir=new File(getFilesDir(),"photos");
                File tmp=new File(dir,tmpName);
                String finalName="photo-"+System.currentTimeMillis()+".jpg";
                File dest=new File(dir,finalName);
                try{
                    if(store==null){store=new DataStore(getApplicationContext());store.ensureSeed();}
                    String coords="";
                    if(box!=null&&!box.isEmpty()){
                        JSONObject loc=store.getBoxLocation(box);
                        if(loc!=null){
                            String lbl=loc.optString("label","").trim();
                            coords=String.format(Locale.ROOT,"%.6f, %.6f",loc.optDouble("lat"),loc.optDouble("lng"))+(lbl.isEmpty()?"":" "+lbl);
                        }
                    }
                    PhotoWatermark.stampAndSave(tmp,dest,acc,nm,tail,coords);
                    if(tmp.exists())tmp.delete();
                    JSONObject added=store.addRecordPhoto(dbId,recId,finalName,coords.isEmpty()?"现场取证":"含位置水印");
                    send("photoAdded","",new JSONObject().put("recordId",recId).put("photo",added),null);
                }catch(Exception e){
                    if(tmp.exists())tmp.delete();
                    if(dest.exists())dest.delete();
                    send("photoAdded","",null,"照片处理失败："+message(e));
                }
            });return;
        }
        if(request==EXPORT_DIFF){
            final String oldId=exportDiffOldId,newId=exportDatabaseId,name=exportName;
            exportDiffOldId=null;exportDatabaseId=null;exportName=null;
            if(result!=RESULT_OK||data==null||data.getData()==null){exporting.set(false);send("export","",null,"已取消导出");return;}
            final Uri uri=data.getData();
            worker.execute(()->{
                try{
                    try(OutputStream output=getContentResolver().openOutputStream(uri,"wt")){
                        if(output==null)throw new IOException("无法写入所选文件");
                        store.exportDiffCsv(oldId,newId,output);
                    }
                    send("export","",new JSONObject().put("name",name).put("message","差异对比 CSV 已导出"),null);
                }catch(Exception e){send("export","",null,"导出未完成："+message(e));}
                finally{exporting.set(false);}
            });return;
        }
        if(request==IMPORT_NOTES){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null){
                promptImportNotesUri(data.getData(),resolveDisplayName(data.getData()));
            }
            return;
        }
        if(request==EXPORT){
            final String databaseId=exportDatabaseId,name=exportName,q=exportQuery,mode=exportMode,filters=exportFiltersJson,batchJson=exportBatchBarcodesJson;
            final boolean filtered=exportFiltered,allFields=exportAllFields,batch=exportBatch;
            exportDatabaseId=null;exportName=null;exportFiltered=false;exportQuery=null;exportMode=null;exportFiltersJson=null;exportAllFields=false;exportBatch=false;exportBatchBarcodesJson=null;
            if(result!=RESULT_OK||data==null||data.getData()==null){exporting.set(false);send("export","",null,"已取消导出");return;}
            final Uri uri=data.getData();
            worker.execute(()->{
                try{
                    if(databaseId==null)throw new IOException("导出任务已中断，请重新选择数据库导出。");
                    store.getDatabaseName(databaseId);
                    try(OutputStream output=getContentResolver().openOutputStream(uri,"wt")){
                        if(output==null)throw new IOException("无法写入所选文件");
                        if(batch)store.exportBatchScanCsv(databaseId,batchJson,output);
                        else if(filtered)store.exportFilteredCsv(databaseId,q,mode,filters,allFields,output);
                        else store.exportCsv(databaseId,output);
                    }
                    send("export","",new JSONObject().put("name",name).put("message",batch?"连续扫码结果已导出为 CSV":filtered?"筛选结果已导出为 CSV":"CSV 已导出到您选择的位置"),null);
                }catch(Exception e){send("export","",null,"导出未完成："+message(e));}
                finally{exporting.set(false);}
            });return;
        }
        if(request==SCAN){
            try{
                applyAudioStreamControl();
                send("nativeSettings","",buildNativeSettingsJson(),null);
            }catch(JSONException ignored){}
        }
        if(result!=RESULT_OK||data==null)return;
        if(request==SCAN){
            ArrayList<String> batch=data.getStringArrayListExtra("barcodes");
            if(batch!=null&&!batch.isEmpty()){
                pendingBatchBarcodes=batch;
                pendingBatchFromPhoto=data.getBooleanExtra("from_photo",false);
                AppLogger.i(AppLogger.CAT_SCAN,"连扫返回 count="+batch.size()+" fromPhoto="+pendingBatchFromPhoto);
                if(web!=null)web.evaluateJavascript("window.onScanAvailable && window.onScanAvailable()",null);
                return;
            }
            String code=data.getStringExtra("barcode");
            if(code!=null&&!code.trim().isEmpty()){
                String trimmed=code.trim();
                if(WebDavSync.isBundleQr(trimmed)){
                    AppLogger.i(AppLogger.CAT_SYNC,"扫到班组全量分享二维码");
                    promptBundlePasswordAndImport(trimmed);
                    return;
                }
                AppLogger.i(AppLogger.CAT_SCAN,"单扫返回 code="+AppLogger.mask(trimmed)+" fromPhoto="+data.getBooleanExtra("from_photo",false));
                if(WebDavSync.isConfigQr(trimmed)){
                    handleScannedWebDavConfig(trimmed);
                    return;
                }
                pendingScan=trimmed;
                pendingScanFromPhoto=data.getBooleanExtra("from_photo",false);
                if(web!=null)web.evaluateJavascript("window.onScanAvailable && window.onScanAvailable()",null);
            }
        }
        if(request==IMPORT && data.getData()!=null){
            final Uri uri=data.getData();
            final String fileName=resolveDisplayName(uri);
            dialogBuilder().setTitle("新增独立数据库")
                .setMessage(fileName+"\n\n导入成功后切换到新数据库（支持 CSV / .xlsx Excel）。之前导入的数据库、备注和查询记录会保留。")
                .setNegativeButton("取消",null).setPositiveButton("导入",(d,w)->prepareImport(uri,fileName)).show();
        }
        if(request==IMPORT_MERGE && data.getData()!=null){
            final Uri uri=data.getData();
            final String fileName=resolveDisplayName(uri);
            final String targetId=pendingMergeDatasetId;
            pendingMergeDatasetId=null;
            if(targetId==null||targetId.isEmpty())return;
            dialogBuilder().setTitle("增量更新当前数据库")
                .setMessage(fileName+"\n\n合并前会自动创建本地安全快照（可一键回滚）。\n· 新增户：直接插入\n· 信息变更户：更新字段并保留原有备注/照片/任务/收藏\n· 换表户：更新表号并自动追加【换表历史】备注")
                .setNegativeButton("取消",null).setPositiveButton("开始合并",(d,w)->performMergeImport(targetId,uri,fileName)).show();
        }
    }
    private void performMergeImport(String targetId,Uri uri,String fileName){
        if(!importing.compareAndSet(false,true))return;
        send("importStart","",null,null);
        worker.execute(()->{
            try{
                if(store==null){store=new DataStore(getApplicationContext());store.ensureSeed();}
                JSONObject res;
                try(InputStream in=getContentResolver().openInputStream(uri)){
                    if(in==null)throw new IOException("无法读取所选文件");
                    res=store.mergeImportFile(targetId,in,fileName,null,count->{
                        try{send("importProgress","",new JSONObject().put("message","正在增量合并：已处理 "+count+" 条…"),null);}
                        catch(JSONException ignored){}
                    });
                }
                send("mergeImported","",res,null);
            }catch(Exception e){
                send("mergeImported","",null,message(e));
            }finally{
                importing.set(false);
            }
        });
    }
    private void launchScanner(final boolean batch,final Uri externalPhoto){
        if(destroyed || !launchingScan.compareAndSet(false,true))return;
        worker.execute(()->{
            try{
                if(store==null){store=new DataStore(getApplicationContext());store.ensureSeed();}
                JSONObject profile=store.scanProfile();
                JSONArray values=profile.optJSONArray("lengths");
                final int[] lengths=new int[values==null?0:values.length()];
                for(int i=0;i<lengths.length;i++)lengths[i]=values.getInt(i);
                final boolean numericOnly=profile.optBoolean("numericOnly",false);
                runOnUiThread(()->{
                    try{
                        if(destroyed)return;
                        if(importing.get()){toast("请等待导入完成");return;}
                        hideKeyboard();
                        Intent scan=new Intent(MainActivity.this,ScannerActivity.class);
                        scan.putExtra("scan_lengths",lengths).putExtra("scan_numeric_only",numericOnly).putExtra("batch_mode",batch);
                        if(externalPhoto!=null){
                            scan.setData(externalPhoto);
                            scan.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            scan.putExtra("photo_uri",externalPhoto.toString());
                        }
                        openings.beginTool();
                        try{startActivityForResult(scan,SCAN);}catch(ActivityNotFoundException|SecurityException error){openings.launchFailed();toast("扫码页面暂时无法打开，请重试");}
                    }finally{launchingScan.set(false);}
                });
            }catch(Exception e){launchingScan.set(false);runOnUiThread(()->{if(!destroyed)toast("无法准备扫描规则："+message(e));});}
        });
    }
    private void confirmDelete(String databaseId,String id){
        if(destroyed)return;
        worker.execute(()->{
            try{
                if(store==null)throw new IllegalStateException("数据库尚未打开，请重试");
                final String name=store.getDatabaseName(databaseId);
                runOnUiThread(()->{
                    if(destroyed)return;
                    dialogBuilder().setTitle("删除数据库？")
                        .setMessage("将删除“"+name+"”及其备注、最近查询记录。其他数据库和手机中的原文件不受影响。删除后需重新导入才能恢复。")
                        .setNegativeButton("取消",(dialog,which)->send("deleteDatabase",id,null,"已取消删除"))
                        .setPositiveButton("删除",(dialog,which)->task("deleteDatabase",id,()->store.deleteDatabase(databaseId)))
                        .setOnCancelListener(dialog->send("deleteDatabase",id,null,"已取消删除")).show();
                });
            }catch(Exception e){send("deleteDatabase",id,null,message(e));}
        });
    }
    private void requestExport(String databaseId,boolean filtered,boolean batch,String q,String mode,String filtersJson,boolean allFields,String barcodesJson){
        if(destroyed || !exporting.compareAndSet(false,true))return;
        worker.execute(()->{
            try{
                if(store==null)throw new IllegalStateException("数据库尚未打开，请重试");
                final String name=store.getDatabaseName(databaseId);
                runOnUiThread(()->{
                    if(destroyed){exporting.set(false);return;}
                    exportDatabaseId=databaseId;
                    exportName=batch?(name+"-连续扫码核对"):filtered?(name+"-筛选结果"):name;
                    exportFiltered=filtered;
                    exportBatch=batch;
                    exportQuery=q;
                    exportMode=mode;
                    exportFiltersJson=filtersJson;
                    exportAllFields=allFields;
                    exportBatchBarcodesJson=barcodesJson;
                    Intent pick=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/csv");
                    pick.putExtra(Intent.EXTRA_TITLE,exportName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_")+".csv");
                    openings.beginTool();
                    try{startActivityForResult(pick,EXPORT);}catch(ActivityNotFoundException|SecurityException e){
                        openings.launchFailed();
                        exporting.set(false);exportDatabaseId=null;exportName=null;exportFiltered=false;exportBatch=false;
                        send("export","",null,"请先启用系统文件管理器");
                    }
                });
            }catch(Exception e){exporting.set(false);send("export","",null,message(e));}
        });
    }
    private void requestExportNotes(String databaseId){
        if(destroyed||!exporting.compareAndSet(false,true))return;
        runOnUiThread(()->{
            final EditText pwd=new EditText(this);
            pwd.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
            pwd.setHint("留空则明文导出；输入密码将 AES-256 加密");
            LinearLayout wrap=new LinearLayout(this);wrap.setPadding(dp(20),dp(12),dp(20),dp(4));
            wrap.addView(pwd,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT));
            dialogBuilder().setTitle("导出备注与表箱坐标备份包")
                .setMessage("建议设置密码加密后再发微信，防止备注中的手机号泄露。")
                .setView(wrap)
                .setNegativeButton("取消",(d,w)->exporting.set(false))
                .setOnCancelListener(d->exporting.set(false))
                .setPositiveButton("选择保存位置",(d,w)->{
                    exportNotePassword=pwd.getText().toString().trim();
                    exportIncludeLocations=true;
                    startExportNotesPicker(databaseId);
                }).show();
        });
    }
    private void startExportNotesPicker(String databaseId){
        worker.execute(()->{
            try{
                if(store==null)throw new IllegalStateException("数据库尚未打开，请重试");
                final String name=store.getDatabaseName(databaseId);
                runOnUiThread(()->{
                    if(destroyed){exporting.set(false);return;}
                    exportDatabaseId=databaseId;
                    exportName=name+(exportNotePassword!=null&&!exportNotePassword.isEmpty()?"-加密备注备份":"-备注备份");
                    Intent pick=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json");
                    pick.putExtra(Intent.EXTRA_TITLE,exportName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_")+".json");
                    openings.beginTool();
                    try{startActivityForResult(pick,EXPORT_NOTES);}catch(ActivityNotFoundException|SecurityException e){
                        openings.launchFailed();
                        exporting.set(false);exportDatabaseId=null;exportName=null;exportNotePassword=null;
                        send("export","",null,"请先启用系统文件管理器");
                    }
                });
            }catch(Exception e){exporting.set(false);send("export","",null,message(e));}
        });
    }
    private void requestExportDiff(String oldDbId,String newDbId){
        if(destroyed||!exporting.compareAndSet(false,true))return;
        worker.execute(()->{
            try{
                if(store==null)throw new IllegalStateException("数据库尚未打开，请重试");
                final String oldName=store.getDatabaseName(oldDbId);
                final String newName=store.getDatabaseName(newDbId);
                runOnUiThread(()->{
                    if(destroyed){exporting.set(false);return;}
                    exportDiffOldId=oldDbId;
                    exportDatabaseId=newDbId;
                    exportName=oldName+"-对比-"+newName;
                    Intent pick=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/csv");
                    pick.putExtra(Intent.EXTRA_TITLE,exportName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_")+".csv");
                    openings.beginTool();
                    try{startActivityForResult(pick,EXPORT_DIFF);}catch(ActivityNotFoundException|SecurityException e){
                        openings.launchFailed();
                        exporting.set(false);exportDiffOldId=null;exportDatabaseId=null;exportName=null;
                        send("export","",null,"请先启用系统文件管理器");
                    }
                });
            }catch(Exception e){exporting.set(false);send("export","",null,message(e));}
        });
    }
    private void promptImportNotesUri(Uri uri,String fileName){
        if(destroyed||uri==null)return;
        final String targetDbId=(exportDatabaseId!=null&&!exportDatabaseId.isEmpty())?exportDatabaseId:"";
        exportDatabaseId=null;
        dialogBuilder().setTitle("导入备注备份包")
            .setMessage(fileName+"\n\n支持明文或 AES-256 加密备注备份包（含表箱 GPS 坐标）。将按户号或电表资产号匹配当前数据库。")
            .setNegativeButton("取消",null)
            .setNeutralButton("仅补充空备注",(d,w)->runImportNotes(uri,targetDbId,false))
            .setPositiveButton("覆盖已有备注",(d,w)->runImportNotes(uri,targetDbId,true))
            .show();
    }
    private void runImportNotes(Uri uri,String targetDbId,boolean overwrite){runImportNotes(uri,targetDbId,overwrite,null);}
    private void runImportNotes(Uri uri,String targetDbId,boolean overwrite,String password){
        worker.execute(()->{
            try{
                if(store==null){store=new DataStore(getApplicationContext());store.ensureSeed();}
                try(InputStream in=getContentResolver().openInputStream(uri)){
                    if(in==null)throw new IOException("无法读取所选备份文件");
                    JSONObject res=store.importNoteBackup(targetDbId,in,overwrite,password);
                    send("notesBackupImported","",res,null);
                }
            }catch(NoteBackup.PasswordRequiredException pre){
                runOnUiThread(()->promptBackupPassword(uri,targetDbId,overwrite,pre.wrongPassword));
            }catch(Exception e){send("notesBackupImported","",null,"导入备注失败："+message(e));}
        });
    }
    private void promptBackupPassword(Uri uri,String targetDbId,boolean overwrite,boolean wrongPwd){
        if(destroyed||isFinishing())return;
        final EditText input=new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("输入导出时设置的解密密码");
        LinearLayout wrap=new LinearLayout(this);wrap.setPadding(dp(20),dp(12),dp(20),dp(4));
        wrap.addView(input,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT));
        dialogBuilder().setTitle(wrongPwd?"密码不正确，请重试":"请输入备份解密密码")
            .setMessage("检测到这是 AES-256 加密备注备份包。")
            .setView(wrap)
            .setNegativeButton("取消",null)
            .setPositiveButton("解密并导入",(d,w)->runImportNotes(uri,targetDbId,overwrite,input.getText().toString().trim()))
            .show();
    }
    private AlertDialog createProgressDialog(String title,String initialMsg,TextView[] outText){
        LinearLayout wrap=new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER_VERTICAL);
        int p=dp(20);wrap.setPadding(p,p,p,p);
        ProgressBar pb=new ProgressBar(this);
        LinearLayout.LayoutParams pbLp=new LinearLayout.LayoutParams(dp(28),dp(28));
        pbLp.setMargins(0,0,dp(14),0);
        wrap.addView(pb,pbLp);
        TextView tv=new TextView(this);
        tv.setText(initialMsg);
        tv.setTextSize(14);
        wrap.addView(tv,new LinearLayout.LayoutParams(0,-2,1f));
        outText[0]=tv;
        AlertDialog dlg=dialogBuilder().setTitle(title).setView(wrap).setCancelable(false).create();
        dlg.show();
        return dlg;
    }
    private void triggerBackgroundWebDavSync(boolean forceImmediate,boolean silent){
        if(destroyed||isFinishing()||networkExecutor.isShutdown())return;
        if(!AppSettings.isWebDavConfigured(this)||!AppSettings.isWebDavAutoSync(this))return;
        long now=System.currentTimeMillis();
        if(!forceImmediate&&!AppSettings.isWebDavPendingUpload(this)&&now-lastAutoSyncCheckAt<5L*60L*1000L)return;
        if(!forceImmediate&&SystemClock.elapsedRealtime()-lastSearchActivityAt<5000L){
            new Handler(Looper.getMainLooper()).postDelayed(()->{
                if(!destroyed&&!isFinishing())triggerBackgroundWebDavSync(false,true);
            },6000);
            return;
        }
        if(!webDavSyncing.compareAndSet(false,true)){
            if(forceImmediate){
                webDavResyncQueued.set(true);
                AppSettings.setWebDavPendingUpload(this,true);
            }
            return;
        }
        lastAutoSyncCheckAt=now;
        networkExecutor.execute(()->{
            try{
                if(store==null)return;
                String dbId=store.stats().optString("databaseId","");
                JSONObject res=WebDavSync.syncWithCredentials(store,dbId,
                        AppSettings.webDavUrl(MainActivity.this),
                        AppSettings.webDavUser(MainActivity.this),
                        AppSettings.webDavPass(MainActivity.this),
                        AppSettings.webDavSyncKey(MainActivity.this),
                        AppSettings.webDavDeviceId(MainActivity.this));
                AppSettings.setWebDavLastSyncAt(MainActivity.this,res.optLong("syncedAt",System.currentTimeMillis()));
                AppSettings.setWebDavPendingUpload(MainActivity.this,false);
                res.put("settings",buildNativeSettingsJson());
                res.put("silent",silent);
                runOnUiThread(()->send("webDavAutoSynced","",res,null));
            }catch(Exception e){
                if(forceImmediate)AppSettings.setWebDavPendingUpload(MainActivity.this,true);
                try{
                    JSONObject s=buildNativeSettingsJson();
                    runOnUiThread(()->send("nativeSettings","",s,null));
                }catch(JSONException ignored){}
            }finally{
                webDavSyncing.set(false);
                if(webDavResyncQueued.compareAndSet(true,false)){
                    runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                }
            }
        });
    }
    private void promptPackTeamBundle(String databaseId,String uiSettingsJson,String id){
        if(!AppSettings.isWebDavConfigured(this)){
            send("teamBundlePacked",id,null,"请先在【设置 → 班组云同步】配置或扫码导入坚果云");return;
        }
        final EditText input=new EditText(this);
        input.setHint("请设置分享密码（至少 4 位，仅当面告知同事）");
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final CheckBox cbTool=new CheckBox(this);
        cbTool.setText("一并打包小工具/核表设置（前缀、语音、拍照/GPS）");
        cbTool.setChecked(true);
        final boolean hasBaiduKeys=!cn.tongshi.lookup.metercheck.MeterCheckSettings.getBaiduApiKey(this).isEmpty()
                &&!cn.tongshi.lookup.metercheck.MeterCheckSettings.getBaiduSecretKey(this).isEmpty();
        final CheckBox cbCloudKeys=new CheckBox(this);
        cbCloudKeys.setText(hasBaiduKeys
                ?"一并分享百度云 OCR 密钥（多人共用个人免费额度）"
                :"一并分享百度云 OCR 密钥（本机尚未填写）");
        cbCloudKeys.setChecked(false);
        cbCloudKeys.setEnabled(hasBaiduKeys);
        cbTool.setOnCheckedChangeListener((b,checked)->{
            if(!checked)cbCloudKeys.setChecked(false);
            cbCloudKeys.setEnabled(checked&&hasBaiduKeys);
        });
        int p=dp(16);
        LinearLayout wrap=new LinearLayout(this);wrap.setOrientation(LinearLayout.VERTICAL);wrap.setPadding(p,dp(8),p,0);
        wrap.addView(input);
        wrap.addView(cbTool);
        wrap.addView(cbCloudKeys);
        if(hasBaiduKeys){
            TextView tip=new TextView(this);
            tip.setText("提示：个人表格V2/高精度含位置版免费额度为 500 次/月，班组多人共用易提前耗尽。");
            tip.setTextSize(12);
            tip.setTextColor(0xFF7A6A46);
            tip.setPadding(dp(8),dp(2),0,0);
            wrap.addView(tip);
        }
        dialogBuilder()
                .setTitle("打包加密班组分享包")
                .setMessage("将把【当前数据库 + 高德 Key + 软件设置】使用您设置的密码进行 AES-256 加密并上传到坚果云，二维码不包含密码。")
                .setView(wrap)
                .setPositiveButton("加密并上传",(d,w)->{
                    String pwd=input.getText()==null?"":input.getText().toString().trim();
                    if(pwd.length()<4){toast("分享密码至少需要 4 位字符");return;}
                    final boolean packTool=cbTool.isChecked();
                    final boolean packCloudKeys=packTool&&cbCloudKeys.isChecked();
                    final TextView[] tvHolder=new TextView[1];
                    final AlertDialog prog=createProgressDialog("正在打包上传","1/2 正在导出并 AES-256 加密当前库与设置…",tvHolder);
                    networkExecutor.execute(()->{
                        try{
                            String dsName=store.safeDatasetName(databaseId);
                            byte[] csv=store.exportDatasetCsvBytes(databaseId);
                            String amapKey=AppSettings.amapWebKey(MainActivity.this);
                            JSONObject nativePrefs=AppSettings.toJson(MainActivity.this);
                            JSONObject uiPrefs=null;
                            if(uiSettingsJson!=null&&!uiSettingsJson.trim().isEmpty()){
                                try{uiPrefs=new JSONObject(uiSettingsJson);}catch(JSONException ignored){}
                            }
                            JSONObject mcPrefs=packTool
                                    ?cn.tongshi.lookup.metercheck.MeterCheckSettings.toBundleJson(MainActivity.this,packCloudKeys)
                                    :null;
                            byte[] packed=WebDavSync.packEncryptedBundle(dsName,csv,amapKey,nativePrefs,uiPrefs,mcPrefs,pwd);
                            runOnUiThread(()->{if(tvHolder[0]!=null)tvHolder[0].setText("2/2 正在上传加密分享包到坚果云…");});
                            JSONObject up=WebDavSync.uploadTeamBundle(
                                    AppSettings.webDavUrl(MainActivity.this),
                                    AppSettings.webDavUser(MainActivity.this),
                                    AppSettings.webDavPass(MainActivity.this),
                                    WebDavSync.DEFAULT_BUNDLE_FILE,packed);
                            up.put("datasetName",dsName)
                                    .put("hasAmapKey",!amapKey.isEmpty())
                                    .put("hasSettings",true)
                                    .put("hasMeterCheck",mcPrefs!=null)
                                    .put("hasCloudOcrKeys",mcPrefs!=null&&mcPrefs.optBoolean("cloudKeysIncluded",false));
                            runOnUiThread(()->{try{prog.dismiss();}catch(Exception ignored){}send("teamBundlePacked",id,up,null);});
                        }catch(Exception e){
                            runOnUiThread(()->{try{prog.dismiss();}catch(Exception ignored){}send("teamBundlePacked",id,null,message(e));});
                        }
                    });
                })
                .setNegativeButton("取消",null)
                .show();
    }
    private void promptBundlePasswordAndImport(String qrRaw){
        final JSONObject cfg;
        try{
            cfg=WebDavSync.decodeBundleQr(qrRaw);
        }catch(Exception e){
            toast("二维码无效："+message(e));return;
        }
        final EditText input=new EditText(this);
        input.setHint("请输入同事告知的分享密码");
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        int p=dp(16);
        LinearLayout wrap=new LinearLayout(this);wrap.setOrientation(LinearLayout.VERTICAL);wrap.setPadding(p,dp(8),p,0);
        wrap.addView(input);
        dialogBuilder()
                .setTitle("输入班组分享密码")
                .setMessage("扫码导入后将直接切换到坚果云数据库并全面应用云端配置与设置（覆盖本地当前设置）。")
                .setView(wrap)
                .setPositiveButton("验证并切换",(d,w)->{
                    String pwd=input.getText()==null?"":input.getText().toString().trim();
                    if(pwd.isEmpty()){toast("请输入分享密码");return;}
                    final TextView[] tvHolder=new TextView[1];
                    final AlertDialog prog=createProgressDialog("正在导入班组配置","1/4 正在从坚果云下载加密分享包…",tvHolder);
                    networkExecutor.execute(()->{
                        try{
                            String url=cfg.getString("url");
                            String user=cfg.getString("user");
                            String pass=cfg.getString("pass");
                            String bundleFile=cfg.getString("bundleFile");
                            String syncKey=cfg.optString("syncKey","");
                            byte[] enc=WebDavSync.downloadTeamBundle(url,user,pass,bundleFile);
                            runOnUiThread(()->{if(tvHolder[0]!=null)tvHolder[0].setText("2/4 正在验证密码并解密数据库…");});
                            JSONObject bundle=WebDavSync.unpackEncryptedBundle(enc,pwd);
                            byte[] csv=WebDavSync.gunzipBase64(bundle.getString("csvGzipB64"));
                            String dsName=bundle.optString("datasetName","班组共享数据库");
                            String amapKey=bundle.optString("amapKey","").trim();
                            runOnUiThread(()->{if(tvHolder[0]!=null)tvHolder[0].setText("3/4 正在写入并切换到坚果云数据库…");});
                            JSONObject imp=store.importCsv(new ByteArrayInputStream(csv),dsName);
                            String newDbId=imp.optString("databaseId","");
                            int migratedNotes=0;
                            String prevDbId=store.findPreviousDatasetByName(dsName,newDbId);
                            if(!prevDbId.isEmpty()){
                                try{
                                    JSONObject mig=store.migrateNotesFromDatabase(prevDbId,newDbId);
                                    migratedNotes=mig.optInt("migrated",0);
                                }catch(Exception ignored){}
                            }
                            runOnUiThread(()->{if(tvHolder[0]!=null)tvHolder[0].setText("4/4 正在全量应用云端配置与设置…");});
                            // Full cloud override: reset local scan defaults first, then apply cloud config exclusively
                            AppSettings.resetScanDefaults(MainActivity.this);
                            AppSettings.saveWebDavConfig(MainActivity.this,url,user,pass,syncKey,true);
                            AppSettings.setAmapWebKey(MainActivity.this,AmapService.isValidKeyFormat(amapKey)?amapKey:"");
                            boolean amapImported=AmapService.isValidKeyFormat(amapKey);
                            boolean settingsImported=false;
                            if(bundle.has("nativeSettings")&&!bundle.isNull("nativeSettings")){
                                AppSettings.updateFromJson(MainActivity.this,bundle.getJSONObject("nativeSettings").toString());
                                settingsImported=true;
                            }
                            boolean meterCheckImported=false;
                            boolean cloudOcrKeysImported=false;
                            if(bundle.has("meterCheckSettings")&&!bundle.isNull("meterCheckSettings")){
                                cloudOcrKeysImported=cn.tongshi.lookup.metercheck.MeterCheckSettings.applyBundleJson(
                                        MainActivity.this,bundle.getJSONObject("meterCheckSettings"));
                                meterCheckImported=true;
                                settingsImported=true;
                            }
                            JSONObject out=new JSONObject()
                                    .put("databaseId",newDbId)
                                    .put("datasetName",imp.optString("databaseName",dsName))
                                    .put("importedRows",imp.optInt("count",0))
                                    .put("migratedNotes",migratedNotes)
                                    .put("amapKeyImported",amapImported)
                                    .put("meterCheckImported",meterCheckImported)
                                    .put("cloudOcrKeysImported",cloudOcrKeysImported)
                                    .put("forceCloudSettings",true)
                                    .put("settingsImported",settingsImported)
                                    .put("settings",buildNativeSettingsJson());
                            if(bundle.has("uiSettings")&&!bundle.isNull("uiSettings")){
                                out.put("uiSettings",bundle.getJSONObject("uiSettings"));
                                out.put("settingsImported",true);
                            }
                            runOnUiThread(()->{
                                try{prog.dismiss();}catch(Exception ignored){}
                                send("teamBundleImported","",out,null);
                                triggerBackgroundWebDavSync(true,true);
                            });
                        }catch(Exception e){
                            runOnUiThread(()->{
                                try{prog.dismiss();}catch(Exception ignored){}
                                send("teamBundleImported","",null,message(e));
                            });
                        }
                    });
                })
                .setNegativeButton("取消",null)
                .show();
    }
    private void handleScannedWebDavConfig(String raw){
        new Thread(()->{
            try{
                JSONObject cfg=WebDavSync.decodeConfigQr(raw);
                AppSettings.saveWebDavConfig(MainActivity.this,
                        cfg.optString("url"),cfg.optString("user"),cfg.optString("pass"),
                        cfg.optString("syncKey",""),true);
                JSONObject test=WebDavSync.testConnection(
                        AppSettings.webDavUrl(MainActivity.this),
                        AppSettings.webDavUser(MainActivity.this),
                        AppSettings.webDavPass(MainActivity.this));
                JSONObject out=new JSONObject().put("settings",buildNativeSettingsJson()).put("test",test);
                runOnUiThread(()->send("webDavConfigImported","",out,null));
            }catch(Exception e){
                runOnUiThread(()->send("webDavConfigImported","",null,message(e)));
            }
        },"tongshi-dav-qr").start();
    }
    private void requestAutoScanLocation(String locKey,String account,String asset,String label,String callbackId){
        final String effKey=(locKey!=null&&!locKey.trim().isEmpty())?locKey.trim():
                (!DataStore.acctLocKey(account).isEmpty()?DataStore.acctLocKey(account):DataStore.meterLocKey(asset));
        final String masked=AppLogger.mask(effKey);
        if(!AppSettings.isAutoScanGps(this)){
            AppLogger.i(AppLogger.CAT_GPS,"扫码自动定位跳过(开关关闭) key="+masked);
            try{send("autoGpsRecorded",callbackId,new JSONObject().put("skipped",true).put("reasonCode","switch_off"),null);}catch(JSONException ignored){}
            return;
        }
        if(effKey.isEmpty()){
            AppLogger.w(AppLogger.CAT_GPS,"扫码自动定位跳过(无有效表箱/资产键)");
            try{send("autoGpsRecorded",callbackId,new JSONObject().put("skipped",true).put("reasonCode","empty_key"),null);}catch(JSONException ignored){}
            return;
        }
        if(!cn.tongshi.lookup.core.location.GnssPrecisionEngine.hasFinePermission(this)){
            boolean coarse=cn.tongshi.lookup.core.location.GnssPrecisionEngine.isCoarseOnly(this);
            String code=coarse?"coarse_only":"no_permission";
            String reason=coarse?"当前仅授予模糊位置权限，请在系统权限开启确切位置":"未授予位置权限";
            AppLogger.w(AppLogger.CAT_GPS,"扫码自动定位跳过 key="+masked+" code="+code);
            try{send("autoGpsRecorded",callbackId,new JSONObject().put("skipped",true).put("reasonCode",code).put("reason",reason),null);}catch(JSONException ignored){}
            return;
        }
        AppLogger.i(AppLogger.CAT_GPS,"扫码触发自动定位 key="+masked+" webDav="+AppSettings.isWebDavConfigured(this));
        cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this)
                .acquireAutoScanFix(8000L,45f,65f,new cn.tongshi.lookup.core.location.GnssPrecisionEngine.AutoScanCallback(){
                    @Override public void onFix(double lat,double lng,double accuracy,String source,long elapsedMs,boolean isUpgrade){
                        saveAutoLocationAsync(effKey,account,asset,lat,lng,accuracy,label,source,elapsedMs,isUpgrade,callbackId);
                    }
                    @Override public void onFail(String code,String reason,long elapsedMs){
                        AppLogger.w(AppLogger.CAT_GPS,"扫码自动定位未落点 key="+masked+" code="+code+" ms="+elapsedMs+" reason="+reason);
                        try{send("autoGpsRecorded",callbackId,new JSONObject().put("skipped",true).put("reasonCode",code).put("reason",reason),null);}catch(JSONException ignored){}
                    }
                });
    }
    private void saveAutoLocationAsync(String locKey,String account,String asset,double wLat,double wLng,double acc,String label,String source,long elapsedMs,boolean isUpgrade,String id){
        final String key=AppSettings.amapWebKey(this);
        final String srcTag="network".equalsIgnoreCase(source)?"auto_net":"auto";
        final String masked=AppLogger.mask(locKey);
        new Thread(()->{
            String finalLabel=label==null?"":label.trim();
            boolean hasGeo=false;
            if(AmapService.isValidKeyFormat(key)){
                try{
                    double[] gcj=CoordTransform.wgs84ToGcj02(wLat,wLng);
                    String geo=AmapService.reverseGeocode(key,gcj[0],gcj[1]);
                    if(!geo.isEmpty()){finalLabel=geo;hasGeo=true;}
                }catch(Exception e){
                    AppLogger.w(AppLogger.CAT_SYNC,"高德逆地理失败："+message(e));
                }
            }
            final String resolvedLabel=finalLabel;
            final boolean geoOk=hasGeo;
            final String author=AppSettings.webDavAuthor(MainActivity.this);
            task("autoGpsRecorded",id,()->{
                JSONObject res=store.saveAutoScanLocation(locKey,account,asset,wLat,wLng,acc,resolvedLabel,author,srcTag);
                res.put("locKey",locKey).put("source",source).put("isUpgrade",isUpgrade);
                boolean saved=res.optBoolean("saved",false);
                if(saved){
                    AppLogger.i(AppLogger.CAT_GPS,"扫码自动定位"+(isUpgrade?"静默升精":"已保存")
                            +" key="+masked+" src="+source+" acc=±"+Math.round(acc)+"m ms="+elapsedMs
                            +(res.optBoolean("addedAlt",false)?" alt=true":"")+(geoOk?" geo=amap":""));
                    runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                }else{
                    AppLogger.i(AppLogger.CAT_GPS,"扫码自动定位未覆盖 key="+masked+" src="+source
                            +" acc=±"+Math.round(acc)+"m reason="+res.optString("reason","unchanged"));
                }
                return res;
            });
        },"tongshi-auto-gps").start();
    }
    private void requestSaveBoxLocation(String boxAsset,String account,String asset,String label,String callbackId){
        pendingLocMode="converge";pendingLocTargetMode="detail";pendingLocBoxId="";
        pendingLocBox=boxAsset;pendingLocAccount=account==null?"":account;pendingLocAsset=asset==null?"":asset;pendingLocLabel=label;pendingLocId=callbackId;
        if(cn.tongshi.lookup.core.location.GnssPrecisionEngine.isCoarseOnly(this)){
            showCoarseLocationWarningDialog();
            send("boxLocationSaved",callbackId,null,"当前为模糊定位，请开启「确切位置」后重试");
            return;
        }
        if(!cn.tongshi.lookup.core.location.GnssPrecisionEngine.hasFinePermission(this)){
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},REQ_LOCATION);
            return;
        }
        fetchAndSaveLocation();
    }
    private void showCoarseLocationWarningDialog(){
        if(destroyed||isFinishing())return;
        dialogBuilder().setTitle("检测到「模糊/大致位置」")
                .setMessage("当前系统只授予了大致位置权限，手机会刻意把经纬度截断，造成几十到几百米的偏移！\n\n请点击「去开启精准位置」，在权限页打开「确切位置 / 精准定位」。")
                .setPositiveButton("去开启精准位置",(d,w)->openSystemPermissionSettings())
                .setNegativeButton("取消",null).show();
    }
    private void startInteractiveGnssConvergence(final String targetMode,final String boxAsset,final String account,final String asset,final String label){
        if(cn.tongshi.lookup.core.location.GnssPrecisionEngine.isCoarseOnly(this)){
            showCoarseLocationWarningDialog();
            send("gnssProgress","",null,"当前为模糊定位，请在系统设置中开启「确切位置」");
            return;
        }
        if(!cn.tongshi.lookup.core.location.GnssPrecisionEngine.hasFinePermission(this)){
            pendingLocMode="converge";pendingLocTargetMode=targetMode==null?"detail":targetMode;pendingLocBoxId="";
            pendingLocBox=boxAsset;pendingLocAccount=account;pendingLocAsset=asset;pendingLocLabel=label;pendingLocId="";
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},REQ_LOCATION);
            return;
        }
        cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this)
                .startConvergenceSession(new cn.tongshi.lookup.core.location.GnssPrecisionEngine.ConvergenceCallback(){
                    @Override public void onProgress(int count,int target,double lat,double lng,double estAcc,int usedSats,int bds,int totalSats){
                        try{
                            send("gnssProgress","",new JSONObject()
                                    .put("targetMode",targetMode)
                                    .put("count",count)
                                    .put("target",target)
                                    .put("lat",lat)
                                    .put("lng",lng)
                                    .put("accuracy",estAcc)
                                    .put("usedSats",usedSats)
                                    .put("beidouSats",bds)
                                    .put("totalSats",totalSats),null);
                        }catch(JSONException ignored){}
                    }
                    @Override public void onComplete(cn.tongshi.lookup.core.location.GnssPrecisionEngine.ConvergedFix fix){
                        if("survey".equals(targetMode)||"pin".equals(targetMode)){
                            try{
                                send("gnssConverged","",new JSONObject()
                                        .put("targetMode",targetMode)
                                        .put("lat",fix.lat)
                                        .put("lng",fix.lng)
                                        .put("accuracy",fix.accuracy)
                                        .put("samples",fix.sampleCount)
                                        .put("usedSats",fix.usedSats)
                                        .put("beidouSats",fix.beidouSats),null);
                            }catch(JSONException ignored){}
                            return;
                        }
                        saveLocationAsync(boxAsset,account,asset,fix.lat,fix.lng,fix.accuracy,label,"","gnss");
                    }
                    @Override public void onFail(String reason){
                        send("gnssProgress","",null,reason);
                    }
                });
    }
    private void fetchAndSaveLocation(){
        final String box=pendingLocBox,acc=pendingLocAccount,ast=pendingLocAsset,label=pendingLocLabel,id=pendingLocId;
        startInteractiveGnssConvergence("detail",box,acc,ast,label);
    }
    private void saveLocationAsync(String box,String account,String asset,double wLat,double wLng,double acc,String label,String id,String source){
        final String key=AppSettings.amapWebKey(this);
        new Thread(()->{
            String finalLabel=label==null?"":label.trim();
            if(AmapService.isValidKeyFormat(key)){
                try{
                    double[] gcj=CoordTransform.wgs84ToGcj02(wLat,wLng);
                    String addr=AmapService.reverseGeocode(key,gcj[0],gcj[1]);
                    if(!addr.isEmpty())finalLabel=addr;
                }catch(Exception ignored){}
            }
            final String resolvedLabel=finalLabel;
            final String author=AppSettings.webDavAuthor(MainActivity.this);
            task("boxLocationSaved",id,()->{
                JSONObject res=store.saveRecordOrBoxLocation(box,account,asset,wLat,wLng,acc,resolvedLabel,author,source,true);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                return res;
            });
        },"tongshi-regeo").start();
    }
    private void startFastHybridLocate(final String targetMode,final String boxAsset,final String account,final String asset,final String label,final String boxId){
        startFastHybridLocate(targetMode,boxAsset,account,asset,label,boxId,false);
    }
    private void startFastHybridLocate(final String targetMode,final String boxAsset,final String account,final String asset,final String label,final String boxId,final boolean silent){
        if(cn.tongshi.lookup.core.location.GnssPrecisionEngine.isCoarseOnly(this)){
            if(!silent){
                showCoarseLocationWarningDialog();
                send("fastLocSaved","",null,"当前为模糊定位，请在系统设置中开启「确切位置」");
            }
            return;
        }
        if(!cn.tongshi.lookup.core.location.GnssPrecisionEngine.hasFinePermission(this)){
            if(silent)return;
            pendingLocMode="fast";pendingLocTargetMode=targetMode==null?"detail":targetMode;pendingLocBoxId=boxId==null?"":boxId;
            pendingLocBox=boxAsset;pendingLocAccount=account;pendingLocAsset=asset;pendingLocLabel=label;pendingLocId="";
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},REQ_LOCATION);
            return;
        }
        cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this)
                .startFastHybridThenSilentUpgrade(new cn.tongshi.lookup.core.location.GnssPrecisionEngine.FastHybridCallback(){
                    @Override public void onFastFix(double lat,double lng,double acc,String src,boolean alreadyPrecise){
                        if("survey".equals(targetMode)){
                            try{
                                send("fastLocSaved","",new JSONObject()
                                        .put("targetMode","survey")
                                        .put("boxId",boxId)
                                        .put("lat",lat).put("lng",lng)
                                        .put("accuracy",acc).put("locSource",src)
                                        .put("upgrading",!alreadyPrecise)
                                        .put("silent",silent),null);
                            }catch(JSONException ignored){}
                            return;
                        }
                        if("pin".equals(targetMode)){
                            try{
                                send("gnssConverged","",new JSONObject()
                                        .put("targetMode","pin")
                                        .put("lat",lat).put("lng",lng)
                                        .put("accuracy",acc).put("locSource",src)
                                        .put("upgrading",!alreadyPrecise),null);
                            }catch(JSONException ignored){}
                            return;
                        }
                        // detail mode: save immediately respecting manual 1m lock!
                        final String key=AppSettings.amapWebKey(MainActivity.this);
                        new Thread(()->{
                            String finalLabel=label==null?"":label.trim();
                            if(AmapService.isValidKeyFormat(key)){
                                try{
                                    double[] gcj=CoordTransform.wgs84ToGcj02(lat,lng);
                                    String addr=AmapService.reverseGeocode(key,gcj[0],gcj[1]);
                                    if(!addr.isEmpty())finalLabel=addr;
                                }catch(Exception ignored){}
                            }
                            final String rl=finalLabel;
                            final String author=AppSettings.webDavAuthor(MainActivity.this);
                            task("fastLocSaved","",()->{
                                JSONObject sv=store.saveFastLocationRespectingLock(boxAsset,account,asset,lat,lng,acc,rl,author,src);
                                if(sv.optBoolean("saved",false))runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                                sv.put("targetMode","detail").put("upgrading",!alreadyPrecise&&sv.optBoolean("saved",false));
                                return sv;
                            });
                        },"tongshi-fast-loc").start();
                    }
                    @Override public void onSilentUpgrade(double lat,double lng,double acc,int samples,int usedSats,int bds){
                        if("survey".equals(targetMode)||"pin".equals(targetMode)){
                            try{
                                send("silentGpsUpgraded","",new JSONObject()
                                        .put("targetMode",targetMode)
                                        .put("boxId",boxId)
                                        .put("lat",lat).put("lng",lng)
                                        .put("accuracy",acc)
                                        .put("usedSats",usedSats).put("beidouSats",bds),null);
                            }catch(JSONException ignored){}
                            return;
                        }
                        final String key=AppSettings.amapWebKey(MainActivity.this);
                        new Thread(()->{
                            String finalLabel="";
                            if(AmapService.isValidKeyFormat(key)){
                                try{
                                    double[] gcj=CoordTransform.wgs84ToGcj02(lat,lng);
                                    String addr=AmapService.reverseGeocode(key,gcj[0],gcj[1]);
                                    if(!addr.isEmpty())finalLabel=addr;
                                }catch(Exception ignored){}
                            }
                            final String rl=finalLabel;
                            final String author=AppSettings.webDavAuthor(MainActivity.this);
                            task("silentGpsUpgraded","",()->{
                                JSONObject res=store.upgradeLocationIfBetter(boxAsset,account,asset,lat,lng,acc,rl,author);
                                if(res.optBoolean("upgraded",false))runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                                res.put("targetMode","detail");
                                return res;
                            });
                        },"tongshi-silent-gps").start();
                    }
                    @Override public void onUpgradeEnded(boolean upgraded){
                        try{
                            send("silentGpsEnded","",new JSONObject()
                                    .put("targetMode",targetMode)
                                    .put("boxId",boxId)
                                    .put("upgraded",upgraded),null);
                        }catch(JSONException ignored){}
                    }
                    @Override public void onFail(String reason){
                        if(!silent){
                            send("fastLocSaved","",null,reason);
                        }else{
                            try{send("silentGpsEnded","",new JSONObject().put("targetMode",targetMode).put("boxId",boxId).put("upgraded",false),null);}catch(JSONException ignored){}
                        }
                    }
                });
    }
    private JSONObject handleSaveManualPin(JSONObject params) throws Exception{
        // Manual 1m pin ALWAYS wins — immediately cancel any running silent background GPS upgrade!
        cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this).cancelSilentUpgrade();
        double wLat=params.optDouble("wgsLat",Double.NaN);
        double wLng=params.optDouble("wgsLng",Double.NaN);
        if(Double.isNaN(wLat)||Double.isNaN(wLng))throw new IllegalArgumentException("无效坐标");
        String box=params.optString("boxAsset","");
        String acc=params.optString("account","");
        String ast=params.optString("asset","");
        String label=params.optString("label","").trim();
        boolean linkBox=params.optBoolean("linkSameBox",true);
        String key=AppSettings.amapWebKey(this);
        if(AmapService.isValidKeyFormat(key)){
            try{
                double[] gcj=CoordTransform.wgs84ToGcj02(wLat,wLng);
                String geo=AmapService.reverseGeocode(key,gcj[0],gcj[1]);
                if(!geo.isEmpty())label=geo;
            }catch(Exception ignored){}
        }
        String author=AppSettings.webDavAuthor(this);
        JSONObject saved=store.saveRecordOrBoxLocation(box,acc,ast,wLat,wLng,1.0,label,author,"manual",linkBox);
        runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
        return saved;
    }
    private void stageKmlImportUri(Uri uri,String fileName){
        worker.execute(()->{
            try{
                File dest=new File(getCacheDir(),"kml_import_staging.bin");
                long total=0;
                try(InputStream in=getContentResolver().openInputStream(uri);
                    FileOutputStream out=new FileOutputStream(dest)){
                    if(in==null)throw new IOException("无法读取所选 KML 文件");
                    byte[] buf=new byte[8192];int n;
                    while((n=in.read(buf))!=-1){
                        total+=n;
                        if(total>40L*1024L*1024L)throw new IOException("文件超过 40 MB 限制");
                        out.write(buf,0,n);
                    }
                    out.flush();
                }
                stagedKmlFileName=(fileName==null||fileName.trim().isEmpty())?"定位文件.kml":fileName.trim();
                send("kmlFileStaged","",new JSONObject().put("fileName",stagedKmlFileName).put("sizeBytes",total),null);
            }catch(Exception e){
                send("kmlFileStaged","",null,"读取 KML 文件失败："+message(e));
            }
        });
    }
    private JSONObject handleKmlImport(JSONObject params,boolean commit) throws Exception{
        File src=new File(getCacheDir(),"kml_import_staging.bin");
        if(!src.isFile()||src.length()==0)throw new IllegalStateException("请先选择要导入的 KML / KMZ 文件");
        String dbId=params.optString("databaseId","");
        String matchMode=params.optString("matchMode","account_then_asset");
        String coordSys=params.optString("sourceCoordSys","auto");
        boolean linkSameBox=params.optBoolean("linkSameBox",true);
        boolean protectManual=params.optBoolean("protectManual",true);
        String fname=stagedKmlFileName==null?"定位文件.kml":stagedKmlFileName;
        String author=AppSettings.webDavAuthor(this);
        try(FileInputStream fis=new FileInputStream(src)){
            JSONObject res=commit
                    ?store.commitKmlImport(dbId,fis,fname,matchMode,coordSys,linkSameBox,protectManual,author)
                    :store.previewKmlImport(dbId,fis,fname,matchMode,coordSys,linkSameBox,protectManual);
            if(commit){
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
            }
            return res;
        }
    }
    private JSONObject handleSurveyCsvExport(JSONObject params) throws Exception{
        JSONObject exp=ensureSurveyRepo().exportCsvData(params.optString("projectId",""));
        String fileName=exp.getString("fileName");
        byte[] bytes=java.util.Base64.getDecoder().decode(exp.getString("bytesB64"));
        String action=params.optString("action","save");
        File dir=new File(getCacheDir(),"exports");if(!dir.exists())dir.mkdirs();
        File outFile=new File(dir,fileName);
        try(FileOutputStream fos=new FileOutputStream(outFile)){fos.write(bytes);fos.flush();}
        Uri uri=LocalFileProvider.uriFor("exports",fileName);
        runOnUiThread(()->{
            if("share".equals(action)){
                Intent send=new Intent(Intent.ACTION_SEND);
                send.setType("text/csv");
                send.putExtra(Intent.EXTRA_STREAM,uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try{startActivity(Intent.createChooser(send,"分享新台区表箱空位台账"));}catch(Exception e){toast("无法调起分享");}
            }else{
                pendingSurveyCsvBytes=bytes;pendingSurveyCsvName=fileName;
                Intent create=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/csv");
                create.putExtra(Intent.EXTRA_TITLE,fileName);
                try{startActivityForResult(create,EXPORT_SURVEY_CSV);}catch(Exception e){toast("无法打开系统保存器");}
            }
        });
        return new JSONObject().put("ok",true).put("fileName",fileName);
    }
    private JSONObject handleSurveyBundleExport(JSONObject params) throws Exception{
        JSONObject exp=ensureSurveyRepo().exportBundleZip(params.optString("projectId",""));
        String fileName=exp.getString("fileName");
        byte[] bytes=java.util.Base64.getDecoder().decode(exp.getString("bytesB64"));
        String action=params.optString("action","share");
        File dir=new File(getCacheDir(),"exports");if(!dir.exists())dir.mkdirs();
        File outFile=new File(dir,fileName);
        try(FileOutputStream fos=new FileOutputStream(outFile)){fos.write(bytes);fos.flush();}
        Uri uri=LocalFileProvider.uriFor("exports",fileName);
        runOnUiThread(()->{
            if("save".equals(action)){
                pendingSurveyZipBytes=bytes;pendingSurveyZipName=fileName;
                Intent create=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip");
                create.putExtra(Intent.EXTRA_TITLE,fileName);
                try{startActivityForResult(create,EXPORT_SURVEY_ZIP);}catch(Exception e){toast("无法打开系统保存器");}
            }else{
                Intent send=new Intent(Intent.ACTION_SEND);
                send.setType("application/zip");
                send.putExtra(Intent.EXTRA_STREAM,uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try{startActivity(Intent.createChooser(send,"分享台区建档协作包（含双图与空位）"));}catch(Exception e){toast("无法调起分享");}
            }
        });
        return new JSONObject().put("ok",true).put("fileName",fileName)
                .put("boxCount",exp.optInt("boxCount",0))
                .put("photoCount",exp.optInt("photoCount",0));
    }
    private JSONObject handleSurveyKmlExport(JSONObject params) throws Exception{
        JSONObject exp=ensureSurveyRepo().exportKmlData(params.optString("projectId",""),params.optBoolean("useGcj02",false));
        String fileName=exp.getString("fileName");
        boolean isKmz=exp.optBoolean("isKmz",false);
        byte[] bytes=java.util.Base64.getDecoder().decode(exp.getString("bytesB64"));
        File dir=new File(getCacheDir(),"exports");if(!dir.exists())dir.mkdirs();
        File outFile=new File(dir,fileName);
        try(FileOutputStream fos=new FileOutputStream(outFile)){fos.write(bytes);fos.flush();}
        Uri uri=LocalFileProvider.uriFor("exports",fileName);
        String mime=isKmz?"application/vnd.google-earth.kmz":"application/vnd.google-earth.kml+xml";
        String action=params.optString("action","push");
        runOnUiThread(()->{
            if("share".equals(action)){
                Intent send=new Intent(Intent.ACTION_SEND).setType(mime);
                send.putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try{startActivity(Intent.createChooser(send,"分享表箱空位 KML 地图"));}catch(Exception e){toast("无法调起分享");}
            }else if("save".equals(action)){
                pendingKmlBytes=bytes;pendingKmlFileName=fileName;
                Intent create=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime);
                create.putExtra(Intent.EXTRA_TITLE,fileName);
                try{startActivityForResult(create,EXPORT_KML);}catch(Exception e){toast("无法打开系统保存器");}
            }else{
                Intent view=new Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                if(isOvitalInstalled()){
                    view.setPackage("com.ovital.ovitalMap");
                    try{startActivity(view);return;}catch(Exception ignored){view.setPackage(null);}
                }
                try{startActivity(Intent.createChooser(view,"选择地图应用打开"));}catch(Exception e){toast("未找到可打开 KML 的地图应用");}
            }
        });
        return new JSONObject().put("ok",true).put("fileName",fileName).put("pointCount",exp.optInt("pointCount",0)).put("photoCount",exp.optInt("photoCount",0));
    }
    private WebResourceResponse serveCachedMapTile(String url){
        try{
            Uri u=Uri.parse(url);
            String layer=u.getQueryParameter("layer");
            int z=Integer.parseInt(u.getQueryParameter("z"));
            int x=Integer.parseInt(u.getQueryParameter("x"));
            int y=Integer.parseInt(u.getQueryParameter("y"));
            if(layer==null||z<1||z>20||x<0||y<0)return new WebResourceResponse("text/plain","UTF-8",400,"Bad tile",null,new ByteArrayInputStream(new byte[0]));
            int sub=(Math.abs(x+y)%4)+1;
            String remote;String mime;
            if("amap_sat".equals(layer)){
                remote="https://webst0"+sub+".is.autonavi.com/appmaptile?style=6&x="+x+"&y="+y+"&z="+z;
                mime="image/jpeg";
            }else if("qq_sat".equals(layer)){
                int qSub=Math.abs(x+y)%4;
                int yTms=((1<<z)-1)-y;
                remote="https://p"+qSub+".map.gtimg.com/sateTiles/"+z+"/"+(x/16)+"/"+(yTms/16)+"/"+x+"_"+yTms+".jpg";
                mime="image/jpeg";
            }else if("amap_ov".equals(layer)){
                remote="https://webst0"+sub+".is.autonavi.com/appmaptile?style=8&x="+x+"&y="+y+"&z="+z;
                mime="image/png";
            }else if("amap_vec".equals(layer)){
                remote="https://webrd0"+sub+".is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x="+x+"&y="+y+"&z="+z;
                mime="image/png";
            }else if("esri_sat".equals(layer)){
                remote="https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/"+z+"/"+y+"/"+x;
                mime="image/jpeg";
            }else{
                return new WebResourceResponse("text/plain","UTF-8",404,"Unknown layer",null,new ByteArrayInputStream(new byte[0]));
            }
            File cacheDir=new File(getCacheDir(),"map_tiles");
            if(!cacheDir.exists())cacheDir.mkdirs();
            File cached=new File(cacheDir,layer+"_"+z+"_"+x+"_"+y+".bin");
            if(cached.isFile()&&cached.length()>64){
                return new WebResourceResponse(mime,null,new FileInputStream(cached));
            }
            java.net.HttpURLConnection conn=(java.net.HttpURLConnection)new java.net.URL(remote).openConnection();
            conn.setConnectTimeout(4500);conn.setReadTimeout(4500);
            conn.setRequestProperty("User-Agent","Mozilla/5.0");
            try{
                if(conn.getResponseCode()==200){
                    ByteArrayOutputStream bos=new ByteArrayOutputStream(16384);
                    try(InputStream in=conn.getInputStream()){
                        byte[] buf=new byte[4096];int n;
                        while((n=in.read(buf))!=-1){bos.write(buf,0,n);if(bos.size()>512*1024)break;}
                    }
                    byte[] bytes=bos.toByteArray();
                    if(bytes.length>64){
                        File tmp=new File(cacheDir,cached.getName()+"."+Thread.currentThread().getId()+".tmp");
                        try(FileOutputStream fos=new FileOutputStream(tmp)){fos.write(bytes);fos.flush();}
                        if(!tmp.renameTo(cached)){
                            //noinspection ResultOfMethodCallIgnored
                            tmp.delete();
                        }
                        trimMapTileCacheIfNeeded(cacheDir);
                        return new WebResourceResponse(mime,null,new ByteArrayInputStream(bytes));
                    }
                }
            }finally{conn.disconnect();}
        }catch(Exception ignored){}
        return new WebResourceResponse("text/plain","UTF-8",404,"Tile unavailable",null,new ByteArrayInputStream(new byte[0]));
    }
    private final AtomicInteger tileWriteCounter=new AtomicInteger(0);
    private void trimMapTileCacheIfNeeded(File cacheDir){
        if(tileWriteCounter.incrementAndGet()%40!=0)return;
        try{
            File[] files=cacheDir.listFiles();
            if(files==null||files.length<=450)return;
            java.util.Arrays.sort(files,(a,b)->Long.compare(a.lastModified(),b.lastModified()));
            int drop=files.length-300;
            for(int i=0;i<drop;i++){
                //noinspection ResultOfMethodCallIgnored
                files[i].delete();
            }
        }catch(Throwable ignored){}
    }
    @SuppressWarnings("MissingPermission")
    private JSONObject resolveMapCenterHint() throws JSONException {
        JSONObject out=new JSONObject().put("found",false).put("source","none");
        // 1. Warm converged pure-satellite fix from GnssPrecisionEngine
        try{
            cn.tongshi.lookup.core.location.GnssPrecisionEngine.ConvergedFix warm=
                    cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this).getBestWarmFix(180_000L);
            if(warm!=null&&(Math.abs(warm.lat)>0.0001||Math.abs(warm.lng)>0.0001)){
                return out.put("found",true).put("lat",warm.lat).put("lng",warm.lng)
                        .put("accuracy",warm.accuracy).put("source","warm_gps");
            }
        }catch(Exception ignored){}
        // 2. Compare freshness of last_gps vs network/passive — NEVER let a 3.5h-old GPS fix override a fresh indoor network fix!
        LocationManager lm=(LocationManager)getSystemService(LOCATION_SERVICE);
        if(lm!=null&&(hasLocationPerm()||checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)==PackageManager.PERMISSION_GRANTED)){
            Location gps=null,net=null;
            try{
                Location g=lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if(g!=null&&(Math.abs(g.getLatitude())>0.0001||Math.abs(g.getLongitude())>0.0001))gps=g;
            }catch(Exception ignored){}
            for(String p:new String[]{LocationManager.NETWORK_PROVIDER,LocationManager.PASSIVE_PROVIDER}){
                try{
                    Location n=lm.getLastKnownLocation(p);
                    if(n!=null&&(Math.abs(n.getLatitude())>0.0001||Math.abs(n.getLongitude())>0.0001)){
                        if(net==null||cn.tongshi.lookup.core.location.GnssPrecisionEngine.fixAgeMs(n)<cn.tongshi.lookup.core.location.GnssPrecisionEngine.fixAgeMs(net))net=n;
                    }
                }catch(Exception ignored){}
            }
            if(gps!=null||net!=null){
                long gpsAge=gps!=null?cn.tongshi.lookup.core.location.GnssPrecisionEngine.fixAgeMs(gps):Long.MAX_VALUE;
                long netAge=net!=null?cn.tongshi.lookup.core.location.GnssPrecisionEngine.fixAgeMs(net):Long.MAX_VALUE;
                // Prefer fresh GPS (<= 5 min); if GPS is stale (> 5 min) and network is fresher, prefer network!
                boolean pickNet=(gps==null)||(gpsAge>300_000L&&net!=null&&netAge<gpsAge);
                if(pickNet&&net!=null){
                    return out.put("found",true).put("lat",net.getLatitude()).put("lng",net.getLongitude())
                            .put("accuracy",net.getAccuracy()).put("source","network_hint");
                }
                if(gps!=null){
                    return out.put("found",true).put("lat",gps.getLatitude()).put("lng",gps.getLongitude())
                            .put("accuracy",gps.getAccuracy()).put("source","last_gps");
                }
            }
        }
        // 3. Fallback to most recently saved coordinate in user's own local DB (stays in user's county/town)
        try{
            if(store!=null){
                android.database.sqlite.SQLiteDatabase sdb=store.rawDbForSyncLocked();
                try(Cursor c=sdb.rawQuery("SELECT lat,lng FROM box_locations ORDER BY updatedAt DESC LIMIT 1",null)){
                    if(c.moveToFirst()){
                        double lat=Double.parseDouble(c.getString(0));
                        double lng=Double.parseDouble(c.getString(1));
                        if(Math.abs(lat)>0.0001||Math.abs(lng)>0.0001){
                            return out.put("found",true).put("lat",lat).put("lng",lng).put("accuracy",0).put("source","db_hint");
                        }
                    }
                }
            }
        }catch(Exception ignored){}
        return out;
    }
    private void launchMapNavigation(double lat,double lng,String label,String address){
        final String safeLabel=(label==null||label.trim().isEmpty()?"表箱位置":label.trim());
        final boolean hasCoords=!Double.isNaN(lat)&&!Double.isNaN(lng)&&(Math.abs(lat)>0.0001||Math.abs(lng)>0.0001);
        if(hasCoords){
            double[] gcj=CoordTransform.wgs84ToGcj02(lat,lng);
            openNavigationChooser(gcj[0],gcj[1],safeLabel);
            return;
        }
        final String cleanAddr=address==null?"":address.trim();
        final String key=AppSettings.amapWebKey(this);
        if(!cleanAddr.isEmpty()&&AmapService.isValidKeyFormat(key)){
            toast("正在通过高德解析精准坐标…");
            new Thread(()->{
                AmapService.GeoPoint pt=null;
                try{pt=AmapService.geocodeAddress(key,cleanAddr);}catch(Exception ignored){}
                final AmapService.GeoPoint resolved=pt;
                runOnUiThread(()->{
                    if(destroyed)return;
                    if(resolved!=null)openNavigationChooser(resolved.gcjLat,resolved.gcjLng,safeLabel);
                    else openAddressSearchMap(cleanAddr);
                });
            },"tongshi-geo").start();
        }else{
            openAddressSearchMap(cleanAddr.isEmpty()?safeLabel:cleanAddr);
        }
    }
    private boolean isOvitalInstalled(){
        try{getPackageManager().getPackageInfo("com.ovital.ovitalMap",0);return true;}
        catch(Exception e){return false;}
    }
    private JSONObject handleOvitalExport(JSONObject params,String action) throws Exception{
        JSONObject exp=store.buildOvitalKmlExport(
                params.optString("databaseId",""),
                params.optString("areaFilter",""),
                params.optString("categoriesCsv",""),
                params.optBoolean("byBox",true),
                params.optBoolean("useGcj02",false),
                params.optBoolean("groupByDistrict",false),
                params.optBoolean("maskPhone",true),
                params.optBoolean("includePhotos",true));
        int ptCount=exp.optInt("pointCount",0);
        if(ptCount<=0)throw new IllegalStateException("当前筛选条件下没有已记录 GPS 的点位");
        String fileName=exp.getString("fileName");
        boolean isKmz=exp.optBoolean("isKmz",false);
        byte[] bytes=java.util.Base64.getDecoder().decode(exp.getString("bytesB64"));
        File dir=new File(getCacheDir(),"exports");
        if(!dir.exists())dir.mkdirs();
        File outFile=new File(dir,fileName);
        try(FileOutputStream fos=new FileOutputStream(outFile)){fos.write(bytes);fos.flush();}
        Uri uri=LocalFileProvider.uriFor("exports",fileName);
        String mime=isKmz?"application/vnd.google-earth.kmz":"application/vnd.google-earth.kml+xml";
        runOnUiThread(()->{
            if("save".equals(action)){
                pendingKmlBytes=bytes;pendingKmlFileName=fileName;
                Intent create=new Intent(Intent.ACTION_CREATE_DOCUMENT);
                create.addCategory(Intent.CATEGORY_OPENABLE);
                create.setType(mime);
                create.putExtra(Intent.EXTRA_TITLE,fileName);
                try{startActivityForResult(create,EXPORT_KML);}catch(Exception e){toast("无法打开系统保存器："+message(e));}
            }else if("share".equals(action)){
                Intent send=new Intent(Intent.ACTION_SEND);
                send.setType(mime);
                send.putExtra(Intent.EXTRA_STREAM,uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try{startActivity(Intent.createChooser(send,"分享 KML 地图文件"));}catch(Exception e){toast("无法调起分享："+message(e));}
            }else{
                Intent view=new Intent(Intent.ACTION_VIEW);
                view.setDataAndType(uri,mime);
                view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                if(isOvitalInstalled()){
                    view.setPackage("com.ovital.ovitalMap");
                    try{startActivity(view);}
                    catch(Exception e){
                        view.setPackage(null);
                        try{startActivity(Intent.createChooser(view,"选择奥维互动地图打开"));}
                        catch(Exception e2){toast("唤起奥维失败，请改用「分享」发给奥维");}
                    }
                }else{
                    toast("未检测到奥维互动地图，请选择其他地图或先安装奥维");
                    try{startActivity(Intent.createChooser(view,"选择地图应用打开"));}
                    catch(Exception e){toast("未找到可打开 KML 的地图应用");}
                }
            }
        });
        exp.remove("bytesB64");
        exp.put("ovitalInstalled",isOvitalInstalled());
        return exp;
    }
    private JSONObject openSinglePointInOvital(JSONObject params) throws Exception{
        double lat=params.optDouble("lat",Double.NaN);
        double lng=params.optDouble("lng",Double.NaN);
        String label=params.optString("label","电表位置").trim();
        String desc=params.optString("description","").trim();
        String cat=params.optString("category","normal");
        String boxKey=params.optString("boxKey","").trim();
        boolean useGcj02=params.optBoolean("useGcj02",false);
        if(Double.isNaN(lat)||Double.isNaN(lng))throw new IllegalArgumentException("无效坐标");
        byte[] boxPhoto=boxKey.isEmpty()?null:store.getBoxPhotoBytes(boxKey);
        byte[] streetPhoto=boxKey.isEmpty()?null:store.getBoxPhotoBytes(boxKey+":street");
        boolean hasPhotos=(boxPhoto!=null&&boxPhoto.length>64)||(streetPhoto!=null&&streetPhoto.length>64);
        File dir=new File(getCacheDir(),"exports");
        if(!dir.exists())dir.mkdirs();
        String fname="point_"+System.currentTimeMillis()+(hasPhotos?".kmz":".kml");
        String mime=hasPhotos?"application/vnd.google-earth.kmz":"application/vnd.google-earth.kml+xml";
        File outFile=new File(dir,fname);
        try(FileOutputStream fos=new FileOutputStream(outFile)){
            if(hasPhotos){
                fos.write(cn.tongshi.lookup.core.export.KmlExporter.buildSinglePointKmz(
                        label,lat,lng,cat,desc,useGcj02,boxKey,boxPhoto,streetPhoto));
            }else{
                String kml=cn.tongshi.lookup.core.export.KmlExporter.buildSinglePointKml(label,lat,lng,cat,desc,useGcj02);
                fos.write(kml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            fos.flush();
        }
        Uri uri=LocalFileProvider.uriFor("exports",fname);
        boolean installed=isOvitalInstalled();
        runOnUiThread(()->{
            if(installed){
                try{
                    Intent view=new Intent(Intent.ACTION_VIEW);
                    view.setDataAndType(uri,mime);
                    view.setPackage("com.ovital.ovitalMap");
                    view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(view);
                    return;
                }catch(Exception ignored){}
                try{
                    Intent geo=new Intent(Intent.ACTION_VIEW,Uri.parse("geo:"+lat+","+lng+"?q="+lat+","+lng+"("+Uri.encode(label)+")"));
                    geo.setPackage("com.ovital.ovitalMap");
                    startActivity(geo);
                    return;
                }catch(Exception ignored){}
            }
            toast("未检测到奥维互动地图，可在应用商店免费安装「奥维互动地图」");
        });
        return new JSONObject().put("ok",true).put("ovitalInstalled",installed).put("hasPhotos",hasPhotos);
    }
    private void openNavigationChooser(double gcjLat,double gcjLng,String label){
        try{
            // Prefer AMap if installed (exact GCJ-02 dev=0), otherwise Baidu (BD-09) or system geo: (GCJ-02)
            Intent amap=new Intent(Intent.ACTION_VIEW,Uri.parse("androidamap://navi?sourceApplication="+Uri.encode("电能表速查")+"&poiname="+Uri.encode(label)+"&lat="+gcjLat+"&lon="+gcjLng+"&dev=0"));
            amap.setPackage("com.autonavi.minimap");
            double[] bd=CoordTransform.gcj02ToBd09(gcjLat,gcjLng);
            Intent baidu=new Intent(Intent.ACTION_VIEW,Uri.parse("baidumap://map/direction?destination=latlng:"+bd[0]+","+bd[1]+"|name:"+Uri.encode(label)+"&coord_type=bd09ll&mode=driving"));
            baidu.setPackage("com.baidu.BaiduMap");
            Intent geo=new Intent(Intent.ACTION_VIEW,Uri.parse("geo:"+gcjLat+","+gcjLng+"?q="+gcjLat+","+gcjLng+"("+Uri.encode(label)+")"));
            List<Intent> extras=new ArrayList<>();
            if(amap.resolveActivity(getPackageManager())!=null)extras.add(amap);
            if(baidu.resolveActivity(getPackageManager())!=null)extras.add(baidu);
            if(extras.size()==1&&geo.resolveActivity(getPackageManager())==null){startActivity(extras.get(0));return;}
            Intent chooser=Intent.createChooser(geo,"选择导航地图（已自动 GCJ-02 纠偏）");
            if(!extras.isEmpty())chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS,extras.toArray(new Intent[0]));
            startActivity(chooser);
        }catch(ActivityNotFoundException e){
            toast("未检测到地图应用（如高德/百度地图）");
        }
    }
    private void openAddressSearchMap(String query){
        try{
            startActivity(Intent.createChooser(new Intent(Intent.ACTION_VIEW,Uri.parse("geo:0,0?q="+Uri.encode(query))),"选择导航地图"));
        }catch(ActivityNotFoundException e){toast("未检测到地图应用（如高德/百度地图）");}
    }
    private void requestNearbyBoxes(String databaseId,String id){
        pendingNearbyDbId=databaseId;pendingNearbyId=id;
        if(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED
                &&checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},REQ_NEARBY_LOC);
            return;
        }
        resolveNearbyBoxes(true);
    }
    @SuppressWarnings("MissingPermission")
    private void resolveNearbyBoxes(boolean hasPerm){
        final String dbId=pendingNearbyDbId,id=pendingNearbyId;
        double lat=0,lng=0;
        if(hasPerm){
            try{
                LocationManager lm=(LocationManager)getSystemService(LOCATION_SERVICE);
                if(lm!=null){
                    Location best=null;
                    for(String p:new String[]{LocationManager.GPS_PROVIDER,LocationManager.NETWORK_PROVIDER}){
                        try{Location l=lm.getLastKnownLocation(p);if(l!=null&&(best==null||l.getTime()>best.getTime()))best=l;}catch(Exception ignored){}
                    }
                    if(best!=null){lat=best.getLatitude();lng=best.getLongitude();}
                }
            }catch(Exception ignored){}
        }
        final double fLat=lat,fLng=lng;
        task("nearbyBoxes",id,()->new JSONObject()
                .put("hasOrigin",Math.abs(fLat)>0.0001||Math.abs(fLng)>0.0001)
                .put("items",store.listNearbyBoxes(dbId,fLat,fLng)));
    }
    private void requestExportTaskZip(String databaseId){
        if(destroyed||!exporting.compareAndSet(false,true))return;
        worker.execute(()->{
            try{
                if(store==null)throw new IllegalStateException("数据库尚未打开，请重试");
                final String name=store.getDatabaseName(databaseId);
                runOnUiThread(()->{
                    if(destroyed){exporting.set(false);return;}
                    exportDatabaseId=databaseId;
                    exportName=name+"-巡检图文交差包";
                    Intent pick=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip");
                    pick.putExtra(Intent.EXTRA_TITLE,exportName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_")+".zip");
                    openings.beginTool();
                    try{startActivityForResult(pick,EXPORT_TASK_ZIP);}catch(ActivityNotFoundException|SecurityException e){
                        openings.launchFailed();exporting.set(false);exportDatabaseId=null;exportName=null;
                        send("export","",null,"请先启用系统文件管理器");
                    }
                });
            }catch(Exception e){exporting.set(false);send("export","",null,message(e));}
        });
    }
    private void requestCapturePhoto(long recordId,String account,String name,String assetTail,String boxAsset,String databaseId){
        pendingPhotoRecordId=recordId;pendingPhotoAccount=account;pendingPhotoName=name;
        pendingPhotoTail=assetTail;pendingPhotoBox=boxAsset;pendingPhotoDbId=databaseId;
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{Manifest.permission.CAMERA},REQ_CAMERA_PHOTO);
            return;
        }
        launchCameraForPhoto();
    }
    private void launchCameraForPhoto(){
        try{
            String tmp="tmp-"+System.currentTimeMillis()+".jpg";
            pendingPhotoTempName=tmp;
            Uri outUri=LocalFileProvider.uriFor("photos",tmp);
            Intent intent=new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            intent.putExtra(MediaStore.EXTRA_OUTPUT,outUri);
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_READ_URI_PERMISSION);
            openings.beginTool();
            startActivityForResult(intent,CAPTURE_PHOTO);
        }catch(Exception e){
            openings.launchFailed();pendingPhotoTempName=null;
            toast("无法打开相机："+message(e));
        }
    }
    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);
        state.putString("exportDatabaseId",exportDatabaseId);state.putString("exportName",exportName);
        state.putBoolean("exportFiltered",exportFiltered);state.putString("exportQuery",exportQuery);
        state.putString("exportMode",exportMode);state.putString("exportFiltersJson",exportFiltersJson);
        state.putBoolean("exportAllFields",exportAllFields);
        state.putBoolean("exportBatch",exportBatch);state.putString("exportBatchBarcodesJson",exportBatchBarcodesJson);
        state.putString("pendingScan",pendingScan);state.putBoolean("pendingScanFromPhoto",pendingScanFromPhoto);state.putStringArrayList("pendingBatchBarcodes",pendingBatchBarcodes);
        state.putInt("appOpeningState",openings.state());state.putString("pendingProvider",pendingProvider);
    }
    private void prepareImport(Uri uri,String fileName){
        if(!importing.compareAndSet(false,true))return;
        send("importStart","",null,null);
        worker.execute(()->{
            File tempXlsx=null;
            boolean handedToSheetChooser=false;
            try(InputStream raw=getContentResolver().openInputStream(uri)){
                if(raw==null)throw new IOException("无法读取文件，请重新选择文件");
                BufferedInputStream bis=new BufferedInputStream(raw,32768);
                bis.mark(16);
                byte[] magic=new byte[4];
                int read=bis.read(magic);
                bis.reset();
                String lowName=fileName==null?"":fileName.trim().toLowerCase(Locale.ROOT);
                boolean isZip=read>=4&&magic[0]=='P'&&magic[1]=='K'&&magic[2]==3&&magic[3]==4;
                boolean isOle=read>=4&&(magic[0]&255)==0xD0&&(magic[1]&255)==0xCF&&(magic[2]&255)==0x11&&(magic[3]&255)==0xE0;
                if(isOle||lowName.endsWith(".xls"))throw new IOException("暂不支持旧版 .xls 格式，请用 Excel 另存为 .xlsx 或 CSV 后导入。原数据未变更。");
                if(store==null)store=new DataStore(getApplicationContext());
                store.ensureSeed();
                if(isZip||lowName.endsWith(".xlsx")){
                    tempXlsx=XlsxParser.copyToTempFile(bis,store.importCacheDir());
                    List<XlsxParser.SheetInfo> allSheets=XlsxParser.inspectSheets(tempXlsx);
                    List<XlsxParser.SheetInfo> visible=new ArrayList<>();
                    for(XlsxParser.SheetInfo s:allSheets)if(!s.hidden)visible.add(s);
                    final List<XlsxParser.SheetInfo> choices=visible.isEmpty()?allSheets:visible;
                    if(choices.size()>1){
                        final File sheetFile=tempXlsx;
                        handedToSheetChooser=true;
                        runOnUiThread(()->{
                            if(destroyed){deleteQuietly(sheetFile);importing.set(false);return;}
                            String[] labels=new String[choices.size()];
                            for(int i=0;i<choices.size();i++)labels[i]=(i+1)+". "+choices.get(i).name;
                            dialogBuilder().setTitle("选择要导入的 Excel 工作表")
                                .setItems(labels,(d,which)->finishXlsxSheetImport(sheetFile,fileName,choices.get(which).path))
                                .setNegativeButton("取消",(d,w)->{deleteQuietly(sheetFile);importing.set(false);send("import","",new JSONObject(){{try{put("cancelled",true);}catch(JSONException ignored){}}},null);})
                                .setOnCancelListener(d->{deleteQuietly(sheetFile);importing.set(false);send("import","",new JSONObject(){{try{put("cancelled",true);}catch(JSONException ignored){}}},null);})
                                .show();
                        });
                        return;
                    }
                    String targetPath=choices.isEmpty()?null:choices.get(0).path;
                    JSONObject result=store.importXlsxFile(tempXlsx,fileName,targetPath,count->{
                        try{send("importProgress","",new JSONObject().put("message","正在导入第 "+count+" 条数据…"),null);}
                        catch(JSONException ignored){}
                    });
                    seedError=null;
                    send("import","",result,null);
                    return;
                }
                JSONObject result=store.importFile(bis,fileName,count->{
                    try{send("importProgress","",new JSONObject().put("message","正在导入第 "+count+" 条数据…"),null);}
                    catch(JSONException ignored){}
                });
                seedError=null;
                send("import","",result,null);
            }catch(Exception|LinkageError e){send("import","",null,message(e));}
            finally{
                if(!handedToSheetChooser){
                    deleteQuietly(tempXlsx);
                    importing.set(false);
                }
            }
        });
    }
    private void finishXlsxSheetImport(File tempXlsx,String fileName,String sheetPath){
        worker.execute(()->{
            try{
                JSONObject result=store.importXlsxFile(tempXlsx,fileName,sheetPath,count->{
                    try{send("importProgress","",new JSONObject().put("message","正在导入第 "+count+" 条数据…"),null);}
                    catch(JSONException ignored){}
                });
                seedError=null;
                send("import","",result,null);
            }catch(Exception|LinkageError e){send("import","",null,message(e));}
            finally{
                deleteQuietly(tempXlsx);
                importing.set(false);
            }
        });
    }
    private static void deleteQuietly(File f){if(f!=null&&f.exists())f.delete();}
    private void requestSaveImage(String provider){
        if(!"wechat".equals(provider)&&!"alipay".equals(provider))return;
        if(!savingImage.compareAndSet(false,true))return;
        if(Build.VERSION.SDK_INT<=28 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)!=android.content.pm.PackageManager.PERMISSION_GRANTED){
            pendingProvider=provider;
            openings.beginTool();
            try{requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},SAVE_IMAGE);}
            catch(RuntimeException error){openings.launchFailed();pendingProvider=null;savingImage.set(false);send("saveImage","",null,"暂时无法申请保存图片权限，请截图保存。");}
        }else saveImage(provider);
    }
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] results){
        super.onRequestPermissionsResult(request,permissions,results);
        if(request==SAVE_IMAGE){
            openings.toolReturned();
            String provider=pendingProvider;pendingProvider=null;
            if(provider!=null && results.length>0 && results[0]==android.content.pm.PackageManager.PERMISSION_GRANTED)saveImage(provider);
            else{savingImage.set(false);send("saveImage","",null,"未获得保存图片权限，可截图保存收款码。");}
        }else if(request==REQ_LOCATION){
            if(cn.tongshi.lookup.core.location.GnssPrecisionEngine.hasFinePermission(this)){
                if("fast".equals(pendingLocMode)){
                    startFastHybridLocate(pendingLocTargetMode,pendingLocBox,pendingLocAccount,pendingLocAsset,pendingLocLabel,pendingLocBoxId);
                }else{
                    startInteractiveGnssConvergence(pendingLocTargetMode,pendingLocBox,pendingLocAccount,pendingLocAsset,pendingLocLabel);
                }
            }else if(cn.tongshi.lookup.core.location.GnssPrecisionEngine.isCoarseOnly(this)){
                showCoarseLocationWarningDialog();
                String ev="fast".equals(pendingLocMode)?"fastLocSaved":"boxLocationSaved";
                send(ev,pendingLocId,null,"当前仅授予了模糊位置，请在系统设置中开启「确切位置」");
            }else{
                String ev="fast".equals(pendingLocMode)?"fastLocSaved":"boxLocationSaved";
                send(ev,pendingLocId,null,"未授予位置权限，无法记录坐标");
            }
        }else if(request==REQ_CAMERA_PHOTO){
            if(results.length>0&&results[0]==PackageManager.PERMISSION_GRANTED)launchCameraForPhoto();
            else toast("未授予相机权限，无法拍照留证");
        }else if(request==REQ_NEARBY_LOC){
            boolean ok=false;
            for(int r:results)if(r==PackageManager.PERMISSION_GRANTED)ok=true;
            resolveNearbyBoxes(ok);
        }else if(request==REQ_RECORD_AUDIO){
            openInAppVoiceSearch();
        }else if(request==REQ_CAMERA_BOX_PHOTO){
            if(results.length>0&&results[0]==PackageManager.PERMISSION_GRANTED)launchCameraForSharedBoxPhoto();
            else toast("未授予相机权限，可点“从相册选择”或去设置开启相机权限");
        }else if(request==REQ_ALL_PERMS){
            String cb=pendingPermCallbackId;pendingPermCallbackId=null;
            try{send("permissionsStatus",cb==null?"":cb,buildPermissionsStatusJson(),null);}catch(JSONException ignored){}
            if(!areAllCorePermissionsGranted()&&!permDismissedThisRun){
                showMissingPermissionsCard();
            }else if(areAllCorePermissionsGranted()){
                toast("全部核心权限已开启，可放心使用所有功能");
            }
        }
    }

    private boolean hasCameraPerm(){
        return checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED;
    }
    private boolean hasLocationPerm(){
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED;
    }
    private boolean hasAudioPerm(){
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED;
    }
    private boolean hasLegacyStoragePerm(){
        return Build.VERSION.SDK_INT>28
                ||checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED;
    }
    private boolean areAllCorePermissionsGranted(){
        return hasCameraPerm()&&hasLocationPerm()&&hasAudioPerm()&&hasLegacyStoragePerm();
    }
    private String[] collectMissingPermissions(){
        List<String> miss=new ArrayList<>();
        if(!hasCameraPerm())miss.add(Manifest.permission.CAMERA);
        if(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED){
            miss.add(Manifest.permission.ACCESS_FINE_LOCATION);
            miss.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if(!hasAudioPerm())miss.add(Manifest.permission.RECORD_AUDIO);
        if(!hasLegacyStoragePerm())miss.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        return miss.toArray(new String[0]);
    }
    private JSONObject buildPermissionsStatusJson() throws JSONException {
        boolean cam=hasCameraPerm(),loc=hasLocationPerm(),coarseOnly=cn.tongshi.lookup.core.location.GnssPrecisionEngine.isCoarseOnly(this),aud=hasAudioPerm(),sto=hasLegacyStoragePerm();
        return new JSONObject()
                .put("camera",cam)
                .put("location",loc)
                .put("fineLocation",loc)
                .put("coarseOnlyLocation",coarseOnly)
                .put("audio",aud)
                .put("storage",sto)
                .put("allGranted",cam&&loc&&aud&&sto);
    }
    private void runStartupPermissionCheck(boolean forcePrompt){
        if(destroyed||isFinishing()||appLockedNow)return;
        if(areAllCorePermissionsGranted())return;
        String[] miss=collectMissingPermissions();
        if(miss.length==0)return;
        if(!AppSettings.isInitialPermPromptDone(this)){
            AppSettings.setInitialPermPromptDone(this,true);
            try{requestPermissions(miss,REQ_ALL_PERMS);}catch(RuntimeException ignored){}
            return;
        }
        if(forcePrompt||!permDismissedThisRun){
            showMissingPermissionsCard();
        }
    }
    private void showMissingPermissionsCard(){
        if(destroyed||isFinishing()||permDialogShowing||areAllCorePermissionsGranted())return;
        permDialogShowing=true;
        boolean cam=hasCameraPerm(),loc=hasLocationPerm(),aud=hasAudioPerm(),sto=hasLegacyStoragePerm();
        StringBuilder sb=new StringBuilder();
        sb.append("为方便户外直接扫码、自动记表箱位置与语音查表，建议一次性开启以下权限：\n\n");
        sb.append(cam?"✓ 相机权限：已开启\n":"✗ 相机权限：未开启（扫码、拍字OCR、现场拍照需要）\n");
        sb.append(loc?"✓ 定位权限：已开启\n":"✗ 定位权限：未开启（扫码自动记坐标、附近表箱导航需要）\n");
        sb.append(aud?"✓ 麦克风权限：已开启":"✗ 麦克风权限：未开启（语音报尾号查表需要）");
        if(Build.VERSION.SDK_INT<=28&&!sto){
            sb.append("\n✗ 存储权限：未开启（保存分享二维码需要）");
        }
        AlertDialog dlg=dialogBuilder()
                .setTitle("权限未全部开启")
                .setMessage(sb.toString())
                .setCancelable(true)
                .setPositiveButton("一键开启缺失权限",(d,w)->requestOrOpenMissingPermissions(""))
                .setNeutralButton("系统权限页",(d,w)->openSystemPermissionSettings())
                .setNegativeButton("本次暂不开启",(d,w)->permDismissedThisRun=true)
                .create();
        dlg.setOnDismissListener(d->permDialogShowing=false);
        dlg.show();
    }
    private void requestOrOpenMissingPermissions(String callbackId){
        String[] miss=collectMissingPermissions();
        if(miss.length==0){
            try{send("permissionsStatus",callbackId,buildPermissionsStatusJson(),null);}catch(JSONException ignored){}
            toast("全部核心权限均已开启 ✓");
            return;
        }
        boolean anyCanPrompt=!AppSettings.isInitialPermPromptDone(this);
        for(String p:miss){
            if(shouldShowRequestPermissionRationale(p))anyCanPrompt=true;
        }
        AppSettings.setInitialPermPromptDone(this,true);
        if(anyCanPrompt){
            pendingPermCallbackId=callbackId;
            try{requestPermissions(miss,REQ_ALL_PERMS);return;}catch(RuntimeException ignored){}
        }
        // Try requesting once if never blocked, else jump to system permission settings if user locked "Don't ask again"
        boolean triedBefore=AppSettings.prefs(this).getBoolean("perm_settings_fallback_v1",false);
        if(!triedBefore){
            AppSettings.prefs(this).edit().putBoolean("perm_settings_fallback_v1",true).apply();
            pendingPermCallbackId=callbackId;
            try{requestPermissions(miss,REQ_ALL_PERMS);return;}catch(RuntimeException ignored){}
        }
        openSystemPermissionSettings();
    }
    private void openSystemPermissionSettings(){
        try{
            openings.beginTool();
            Intent i=new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName()));
            startActivity(i);
            toast("请在「权限管理」中将相机、定位、麦克风设为允许");
        }catch(Exception e){
            openings.launchFailed();
            toast("请在手机系统设置 → 应用管理中开启本应用权限");
        }
    }

    private void requestSharedBoxPhoto(String boxKey,boolean fromCamera){
        if(boxKey==null||boxKey.trim().isEmpty()){toast("缺少表箱或电表标识");return;}
        pendingSharedBoxKey=boxKey.trim();
        if(fromCamera){
            if(!hasCameraPerm()){
                requestPermissions(new String[]{Manifest.permission.CAMERA},REQ_CAMERA_BOX_PHOTO);
                return;
            }
            launchCameraForSharedBoxPhoto();
        }else{
            Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
            pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            openings.beginTool();
            try{startActivityForResult(pick,PICK_BOX_PHOTO);}
            catch(Exception e){openings.launchFailed();toast("无法打开相册："+message(e));}
        }
    }
    private void launchCameraForSharedBoxPhoto(){
        try{
            File dir=new File(getFilesDir(),"photos");
            if(!dir.isDirectory())dir.mkdirs();
            String tmp="boxtmp-"+System.currentTimeMillis()+".jpg";
            pendingSharedBoxTempName=tmp;
            Uri outUri=LocalFileProvider.uriFor("photos",tmp);
            Intent intent=new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            intent.putExtra(MediaStore.EXTRA_OUTPUT,outUri);
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_READ_URI_PERMISSION);
            openings.beginTool();
            startActivityForResult(intent,CAPTURE_BOX_PHOTO);
        }catch(Exception e){
            openings.launchFailed();pendingSharedBoxTempName=null;
            toast("无法打开相机："+message(e));
        }
    }
    private void processAndSaveSharedBoxPhoto(String boxKey,Uri uri,File cleanupTmp){
        worker.execute(()->{
            android.graphics.Bitmap bmp=null;
            try{
                if(store==null){store=new DataStore(getApplicationContext());store.ensureSeed();}
                bmp=PhotoBarcodeDecoder.loadUprightBitmap(getContentResolver(),uri,960);
                int[] qualities={72,58,46,35};
                byte[] jpeg=null;
                for(int q:qualities){
                    ByteArrayOutputStream bos=new ByteArrayOutputStream();
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG,q,bos);
                    jpeg=bos.toByteArray();
                    if(jpeg.length<=68_000)break;
                }
                String author=AppSettings.webDavAuthor(MainActivity.this);
                JSONObject meta=store.saveBoxPhoto(boxKey,jpeg,author);
                runOnUiThread(()->triggerBackgroundWebDavSync(true,true));
                send("boxPhotoSaved","",meta,null);
            }catch(Exception e){
                send("boxPhotoSaved","",null,"保存表箱环境照失败："+message(e));
            }finally{
                if(bmp!=null&&!bmp.isRecycled())bmp.recycle();
                if(cleanupTmp!=null&&cleanupTmp.exists())cleanupTmp.delete();
            }
        });
    }
    private void openInAppVoiceSearch(){
        VoiceInputHelper.showVoiceDialog(this,"语音搜尾号 / 户名",false,new VoiceInputHelper.Callback(){
            @Override public void onResult(SpokenDigitsParser.Result parsed){
                if(parsed==null||parsed.text.isEmpty()){
                    send("voiceResult","",null,"未听清内容，请重试或点「尾号」大键盘输入");
                    return;
                }
                try{
                    send("voiceResult","",new JSONObject()
                        .put("text",parsed.text)
                        .put("rawText",parsed.rawText)
                        .put("isDigits",parsed.isDigits),null);
                }catch(JSONException ignored){}
            }
            @Override public void onDismiss(){}
        });
    }
    private void saveImage(String provider){
        worker.execute(()->{try{
            SponsorImages.save(this,provider);
            send("saveImage","",new JSONObject().put("provider",provider).put("message","已保存到相册，打开微信或支付宝扫一扫，从相册选择即可。"),null);
        }catch(Exception e){send("saveImage","",null,"保存未完成："+message(e));}
        finally{savingImage.set(false);}});
    }
    private void showLicenseList(){
        final String[] labels={"组件与来源","Apache 2.0","ZXing"};
        final String[] files={"THIRD-PARTY-NOTICES.txt","Apache-2.0.txt","ZXING-LICENSE.txt"};
        dialogBuilder().setTitle("开源许可").setItems(labels,(d,which)->{
            try(InputStream input=getAssets().open("licenses/"+files[which])){
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] buffer=new byte[8192];int n;
                while((n=input.read(buffer))!=-1)bytes.write(buffer,0,n);
                android.widget.TextView text=new android.widget.TextView(this);text.setText(new String(bytes.toByteArray(),java.nio.charset.StandardCharsets.UTF_8));
                int pad=(int)(20*getResources().getDisplayMetrics().density);text.setPadding(pad,pad,pad,pad);text.setTextSize(13);text.setTextIsSelectable(true);
                android.widget.ScrollView scroll=new android.widget.ScrollView(this);scroll.addView(text);
                dialogBuilder().setTitle(labels[which]).setView(scroll).setPositiveButton("关闭",null).show();
            }catch(IOException error){toast("许可文件暂时无法打开");}
        }).setNegativeButton("关闭",null).show();
    }
    private void hideKeyboard(){((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(web.getWindowToken(),0);}
    private void toast(String text){Toast.makeText(this,text,Toast.LENGTH_SHORT).show();}
    @Override public void onBackPressed(){
        if(importing.get()){toast("正在导入，请稍候");return;}
        if(web==null){moveTaskToBack(true);return;}
        web.evaluateJavascript("window.handleBack ? window.handleBack() : false",handled->{if(!"true".equals(handled))moveTaskToBack(true);});
    }
    @Override protected void onPause(){super.onPause();if(web!=null)web.evaluateJavascript("window.persistState && window.persistState()",null);}
    @Override protected void onDestroy(){destroyed=true;try{cn.tongshi.lookup.core.location.GnssPrecisionEngine eng=cn.tongshi.lookup.core.location.GnssPrecisionEngine.getInstance(this);eng.cancelSession();eng.cancelSilentUpgrade();}catch(Throwable ignored){}if(activeInstance==this)activeInstance=null;if(activeDataStore==store)activeDataStore=null;if(coreBridge!=null){coreBridge.shutdown();coreBridge=null;}if(web!=null){web.removeJavascriptInterface("TSCoreBridge");web.removeJavascriptInterface("Android");web.destroy();web=null;}
        searchExecutor.shutdownNow();worker.execute(()->{if(store!=null)store.close();});worker.shutdown();networkExecutor.shutdownNow();super.onDestroy();}
}
