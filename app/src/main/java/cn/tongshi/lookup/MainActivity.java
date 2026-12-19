package cn.tongshi.lookup;

import android.app.*;
import android.os.*;
import android.content.*;
import android.content.res.Configuration;
import android.database.Cursor;
import android.media.AudioManager;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.webkit.*;
import android.widget.Toast;
import org.json.*;
import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** The only web origin is an intercepted, bundled local page. No network permission. */
public class MainActivity extends Activity {
    private static final String PAGE="https://tongshi.local/index.html";
    private static final int IMPORT=41, SCAN=42, SAVE_IMAGE=43, EXPORT=44, EXPORT_NOTES=45, IMPORT_NOTES=46, EXPORT_DIFF=47;
    private static final String ACTION_QUICK_SCAN="cn.tongshi.lookup.ACTION_QUICK_SCAN";
    private static final String ACTION_QUICK_BATCH_SCAN="cn.tongshi.lookup.ACTION_QUICK_BATCH_SCAN";
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final AtomicBoolean importing=new AtomicBoolean(false);
    private volatile boolean destroyed;
    private WebView web;
    private DataStore store;
    private String seedError;
    private String pendingProvider;
    private final AtomicBoolean savingImage=new AtomicBoolean(false);
    private final AtomicBoolean exporting=new AtomicBoolean(false);
    private final AtomicBoolean launchingScan=new AtomicBoolean(false);
    private String exportDatabaseId,exportName,exportQuery,exportMode,exportFiltersJson,exportBatchBarcodesJson,exportDiffOldId;
    private boolean exportFiltered,exportAllFields,exportBatch,currentDarkTheme;
    private String pendingScan;
    private ArrayList<String> pendingBatchBarcodes;
    private AppOpenTracker openings=new AppOpenTracker(0);
    private boolean pageFinished,homeRequested,dialReturnPending,updateCheckedThisRun;
    private long openingSequence;
    private float rawSystemFontScale=1.0f;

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
            pendingBatchBarcodes=state.getStringArrayList("pendingBatchBarcodes");
            openings=new AppOpenTracker(state.getInt("appOpeningState",0));
            pendingProvider=state.getString("pendingProvider");
            savingImage.set(pendingProvider!=null);
        }
        applyWindowAppearance(false);
        applyAudioStreamControl();
        ScanSoundPlayer.warmup(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        web=new WebView(this); web.setBackgroundColor(0xfff5f7f3); setContentView(web);
        WebSettings settings=web.getSettings(); settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true); settings.setAllowFileAccess(false); settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true); settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setTextZoom(100); settings.setJavaScriptCanOpenWindowsAutomatically(false); settings.setSupportMultipleWindows(false);
        web.addJavascriptInterface(new Bridge(),"Android");
        web.setWebViewClient(new WebViewClient(){
            @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request){
                String url=request.getUrl().toString();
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
                if(PAGE.equals(url)){pageFinished=true;view.evaluateJavascript("window.onNativeReady && window.onNativeReady()",null);dispatchHomeOpening();}
            }
        });
        worker.execute(()->{try{store=new DataStore(getApplicationContext());store.ensureSeed();}catch(Exception|LinkageError e){seedError=message(e);}});
        web.loadUrl(PAGE);
        showNoticeDialog(false);
        if(getPreferences(MODE_PRIVATE).getBoolean("notice_21_accepted",false)){
            maybeAutoCheckUpdate();
        }
        if(state==null)handleIncomingIntent(getIntent());
    }
    private void applyWindowAppearance(boolean dark){
        currentDarkTheme=dark;
        int bg=dark?0xff0f1916:0xfff5f7f3;
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(dark?0:(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR));
        if(web!=null)web.setBackgroundColor(bg);
    }
    private AlertDialog.Builder dialogBuilder(){
        int theme=currentDarkTheme?android.R.style.Theme_DeviceDefault_Dialog_Alert:android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        return new AlertDialog.Builder(this,theme);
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
    }
    @Override protected void onStop(){openings.stopped();super.onStop();}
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
        if(!forceShow&&getPreferences(MODE_PRIVATE).getBoolean("notice_21_accepted",false))return;
        String upgradeNote=getDatabasePath("tongshi-secure.db").exists()?"\n\n如旧版 2.0 中已有导入资料，请重新导入原 CSV。本版本不再读取旧版加密库，原文件保留。":"";
        AlertDialog.Builder builder=dialogBuilder().setTitle("使用说明与模板提示")
            .setMessage("1. 内置模板说明：当前默认加载的《数据导入模板（示例）》仅供体验与参考表头格式。请前往底部【数据】页点击“导出模板 CSV”，用 Excel / WPS 按模板列头填入自己的台账后重新导入，即可直接使用。\n\n2. 隐私与联网说明：台账、查询和扫码全程本机离线处理，绝不上传任何用户数据；联网权限仅用于启动时检查软件新版本并跳转蒲公英下载（可在设置中关闭）。\n\n3. 个人使用声明：本应用仅供个人使用，数据仅保存在本机未加密，请妥善保管手机、源表与导出文件。赞赏完全自愿，不影响任何功能。"+upgradeNote);
        if(forceShow){
            builder.setCancelable(true).setPositiveButton("关闭",null).show();
        }else{
            builder.setCancelable(false).setNegativeButton("退出",(d,w)->finish())
                .setPositiveButton("我已了解",(d,w)->{
                    getPreferences(MODE_PRIVATE).edit().putBoolean("notice_21_accepted",true).apply();
                    maybeAutoCheckUpdate();
                }).show();
        }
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
        UpdateChecker.checkAsync(curCode,new UpdateChecker.Callback(){
            @Override public void onSuccess(UpdateChecker.UpdateInfo info){
                runOnUiThread(()->{
                    if(destroyed)return;
                    if(info.hasUpdate&&(manual||info.versionCode!=AppSettings.skippedUpdateCode(MainActivity.this))){
                        showUpdateDialog(info);
                    }
                    if(callbackId!=null){
                        try{
                            JSONObject data=new JSONObject()
                                .put("status",info.hasUpdate?"available":"latest")
                                .put("versionCode",info.versionCode)
                                .put("versionName",info.versionName)
                                .put("currentVersionName",curName)
                                .put("downloadUrl",info.downloadUrl);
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
        if(!info.changelog.isEmpty())msg.append("\n\n更新内容：\n").append(info.changelog);
        msg.append("\n\n点击“前往蒲公英下载”将在浏览器中打开国内高速下载页。");
        dialogBuilder().setTitle("发现新版本 v"+info.versionName)
            .setMessage(msg.toString())
            .setPositiveButton("前往蒲公英下载",(d,w)->openExternalUrl(info.downloadUrl))
            .setNeutralButton("忽略此版本",(d,w)->AppSettings.setSkippedUpdateCode(MainActivity.this,info.versionCode))
            .setNegativeButton("稍后再说",null)
            .show();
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
        @JavascriptInterface public void search(String q,String mode,int limit,int offset,String databaseId,String id){
            task("search",id,()->{requireDatabase(databaseId);return store.search(q,mode,Math.min(100,Math.max(1,limit)),Math.max(0,offset));});
        }
        @JavascriptInterface public void searchAdvanced(String q,String mode,int limit,int offset,
                                                        String filtersJson,boolean allFields,String databaseId,String id){
            task("search",id,()->{requireDatabase(databaseId);return store.searchAdvanced(q,mode,Math.min(100,Math.max(1,limit)),Math.max(0,offset),filtersJson,allFields);});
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
            task("noteSaved",id,()->{requireDatabase(databaseId);return store.saveRecordNote(recordId,phone,remark);});
        }
        @JavascriptInterface public void saveRecordNoteWithStatus(long recordId,String phone,String remark,String status,String databaseId,String id){
            task("noteSaved",id,()->{requireDatabase(databaseId);return store.saveRecordNote(recordId,phone,remark,status);});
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
        @JavascriptInterface public void switchDatabase(String databaseId,String id){task("switchDatabase",id,()->store.switchDatabase(databaseId));}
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
        @JavascriptInterface public void showNotice(){runOnUiThread(()->showNoticeDialog(true));}
        @JavascriptInterface public void consumeScan(){runOnUiThread(()->{
            if(destroyed||homeRequested)return;
            if(pendingBatchBarcodes!=null&&!pendingBatchBarcodes.isEmpty()){
                try{JSONObject result=new JSONObject().put("barcodes",new JSONArray(pendingBatchBarcodes));pendingBatchBarcodes=null;send("scanBatch","",result,null);}
                catch(JSONException ignored){}
                return;
            }
            if(pendingScan==null)return;
            try{JSONObject result=new JSONObject().put("barcode",pendingScan);pendingScan=null;send("scan","",result,null);}
            catch(JSONException ignored){}
        });}
        @JavascriptInterface public void showLicenses(){runOnUiThread(()->showLicenseList());}
        @JavascriptInterface public void saveSponsorImage(String provider){runOnUiThread(()->requestSaveImage(provider));}
        @JavascriptInterface public void scan(){scanWithMode(false);}
        @JavascriptInterface public void scanWithMode(boolean batch){launchScanner(batch,null);}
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
        if(request==SCAN||request==IMPORT||request==EXPORT||request==EXPORT_NOTES||request==IMPORT_NOTES||request==EXPORT_DIFF)openings.toolReturned();
        if(request==EXPORT_NOTES){
            final String databaseId=exportDatabaseId,name=exportName;
            exportDatabaseId=null;exportName=null;
            if(result!=RESULT_OK||data==null||data.getData()==null){exporting.set(false);send("export","",null,"已取消导出");return;}
            final Uri uri=data.getData();
            worker.execute(()->{
                try{
                    try(OutputStream output=getContentResolver().openOutputStream(uri,"wt")){
                        if(output==null)throw new IOException("无法写入所选文件");
                        store.exportNoteBackup(databaseId,output);
                    }
                    send("export","",new JSONObject().put("name",name).put("message","备注备份包已导出"),null);
                }catch(Exception e){send("export","",null,"导出未完成："+message(e));}
                finally{exporting.set(false);}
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
                if(web!=null)web.evaluateJavascript("window.onScanAvailable && window.onScanAvailable()",null);
                return;
            }
            String code=data.getStringExtra("barcode");
            if(code!=null&&!code.trim().isEmpty()){
                pendingScan=code.trim();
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
        worker.execute(()->{
            try{
                if(store==null)throw new IllegalStateException("数据库尚未打开，请重试");
                final String name=store.getDatabaseName(databaseId);
                runOnUiThread(()->{
                    if(destroyed){exporting.set(false);return;}
                    exportDatabaseId=databaseId;
                    exportName=name+"-备注备份";
                    Intent pick=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json");
                    pick.putExtra(Intent.EXTRA_TITLE,exportName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_")+".json");
                    openings.beginTool();
                    try{startActivityForResult(pick,EXPORT_NOTES);}catch(ActivityNotFoundException|SecurityException e){
                        openings.launchFailed();
                        exporting.set(false);exportDatabaseId=null;exportName=null;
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
            .setMessage(fileName+"\n\n将按户号或电表资产号匹配当前数据库记录并导入备用电话、本地备注与巡检状态。")
            .setNegativeButton("取消",null)
            .setNeutralButton("仅补充空备注",(d,w)->runImportNotes(uri,targetDbId,false))
            .setPositiveButton("覆盖已有备注",(d,w)->runImportNotes(uri,targetDbId,true))
            .show();
    }
    private void runImportNotes(Uri uri,String targetDbId,boolean overwrite){
        worker.execute(()->{
            try{
                if(store==null){store=new DataStore(getApplicationContext());store.ensureSeed();}
                try(InputStream in=getContentResolver().openInputStream(uri)){
                    if(in==null)throw new IOException("无法读取所选备份文件");
                    JSONObject res=store.importNoteBackup(targetDbId,in,overwrite);
                    send("notesBackupImported","",res,null);
                }
            }catch(Exception e){send("notesBackupImported","",null,"导入备注失败："+message(e));}
        });
    }
    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);
        state.putString("exportDatabaseId",exportDatabaseId);state.putString("exportName",exportName);
        state.putBoolean("exportFiltered",exportFiltered);state.putString("exportQuery",exportQuery);
        state.putString("exportMode",exportMode);state.putString("exportFiltersJson",exportFiltersJson);
        state.putBoolean("exportAllFields",exportAllFields);
        state.putBoolean("exportBatch",exportBatch);state.putString("exportBatchBarcodesJson",exportBatchBarcodesJson);
        state.putString("pendingScan",pendingScan);state.putStringArrayList("pendingBatchBarcodes",pendingBatchBarcodes);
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
        }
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
    @Override protected void onDestroy(){destroyed=true;if(web!=null){web.removeJavascriptInterface("Android");web.destroy();web=null;}
        worker.execute(()->{if(store!=null)store.close();});worker.shutdown();super.onDestroy();}
}
