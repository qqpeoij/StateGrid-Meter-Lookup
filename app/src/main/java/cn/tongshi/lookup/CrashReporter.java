package cn.tongshi.lookup;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.StatFs;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;

/** Local crash + diagnostic report builder (zero customer PII, rolling crash logs + runtime breadcrumbs). */
public final class CrashReporter {
    private static final int MAX_LOGS = 5;
    private static final int MAX_LOG_BYTES = 16 * 1024;
    private static volatile boolean installed;

    private CrashReporter() {}

    public static void install(Context context) {
        if (installed) return;
        installed = true;
        final Context app = context.getApplicationContext();
        AppLogger.init(app);
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                AppLogger.e(AppLogger.CAT_ERR, "Uncaught crash on thread=" + (thread == null ? "?" : thread.getName()), throwable);
                writeCrash(app, thread, throwable);
            } catch (Throwable ignored) {}
            if (previous != null) previous.uncaughtException(thread, throwable);
        });
    }

    public static File logDir(Context context) {
        File dir = new File(context.getApplicationContext().getFilesDir(), "crash-logs");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static void writeCrash(Context context, Thread thread, Throwable throwable) {
        try {
            File dir = logDir(context);
            long now = System.currentTimeMillis();
            String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date(now));
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            pw.println("时间: " + ts);
            pw.println("应用版本: " + versionLabel(context));
            pw.println("设备: " + Build.MANUFACTURER + " " + Build.MODEL);
            pw.println("Android: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
            pw.println("线程: " + (thread == null ? "unknown" : thread.getName()));
            pw.println("--- StackTrace ---");
            if (throwable != null) throwable.printStackTrace(pw);
            pw.flush();
            byte[] bytes = sw.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_LOG_BYTES) {
                bytes = Arrays.copyOf(bytes, MAX_LOG_BYTES);
            }
            File out = new File(dir, "crash-" + now + ".txt");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(bytes);
            }
            trimOldLogs(dir);
        } catch (Throwable ignored) {}
    }

    private static void trimOldLogs(File dir) {
        File[] files = listLogs(dir);
        for (int i = MAX_LOGS; i < files.length; i++) {
            files[i].delete();
        }
    }

    private static File[] listLogs(File dir) {
        File[] files = dir.listFiles((d, name) -> name.startsWith("crash-") && name.endsWith(".txt"));
        if (files == null) return new File[0];
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        return files;
    }

    public static JSONObject statusJson(Context context) throws JSONException {
        File[] files = listLogs(logDir(context));
        String latest = files.length > 0 ? readLimited(files[0], 2000) : "";
        long latestTime = files.length > 0 ? files[0].lastModified() : 0L;
        return new JSONObject()
                .put("count", files.length)
                .put("runtimeCount", AppLogger.recentCount(context))
                .put("runtimeBytes", AppLogger.totalBytes(context))
                .put("latestTime", latestTime)
                .put("latestPreview", latest)
                .put("deviceInfo", Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE)
                .put("appVersion", versionLabel(context));
    }

    /** Builds a strictly PII-free snapshot of permissions, location providers, switches, and service flags. */
    public static String buildEnvironmentSnapshot(Context context) {
        Context app = context.getApplicationContext();
        StringBuilder sb = new StringBuilder();
        sb.append("应用版本: ").append(versionLabel(app)).append('\n');
        sb.append("设备型号: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("系统版本: Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("生成时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date())).append('\n');
        try {
            StatFs sf = new StatFs(app.getFilesDir().getAbsolutePath());
            long freeMb = (sf.getAvailableBlocksLong() * sf.getBlockSizeLong()) / (1024L * 1024L);
            sb.append("可用空间: ").append(freeMb).append(" MB\n");
        } catch (Throwable ignored) {}

        boolean cam = app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        boolean fine = app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = app.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean audio = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        String locPerm = fine ? "确切位置" : (coarse ? "仅模糊位置(异常)" : "未授权");
        sb.append("权限状态: 相机=").append(cam ? "已开" : "未开")
                .append(" | 定位=").append(locPerm)
                .append(" | 麦克风=").append(audio ? "已开" : "未开").append('\n');

        try {
            LocationManager lm = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
            boolean gpsOn = lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            boolean netOn = lm != null && lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
            sb.append("定位开关: GPS=").append(gpsOn ? "开" : "关")
                    .append(" | 网络定位=").append(netOn ? "开" : "关").append('\n');
        } catch (Throwable ignored) {}

        boolean davOn = AppSettings.isWebDavConfigured(app);
        boolean amapOn = AmapService.isValidKeyFormat(AppSettings.amapWebKey(app));
        boolean bdHasKeys = !cn.tongshi.lookup.metercheck.MeterCheckSettings.getBaiduApiKey(app).isEmpty()
                && !cn.tongshi.lookup.metercheck.MeterCheckSettings.getBaiduSecretKey(app).isEmpty();
        boolean bdReady = cn.tongshi.lookup.metercheck.MeterCheckSettings.isCloudOcrEnabled(app) && bdHasKeys;
        sb.append("联网服务: WebDAV=").append(davOn ? "在线" : "未配置")
                .append(" | 高德SDK=").append(amapOn ? "在线" : "未配置")
                .append(" | 百度识图=").append(bdReady ? "在线" : (bdHasKeys ? "已停用" : "未配置")).append('\n');

        sb.append("核心开关: 扫码自动GPS=").append(AppSettings.isAutoScanGps(app) ? "开" : "关")
                .append(" | 提示音=").append(AppSettings.isBeepEnabled(app) ? "开" : "关")
                .append("(").append(AppSettings.audioStream(app)).append(")")
                .append(" | 语音播报=").append(AppSettings.isScanTtsEnabled(app) ? "开" : "关")
                .append(" | 2×防虚焦=").append(AppSettings.isCloseupZoom(app) ? "开" : "关")
                .append(" | 后台保活=").append(AppSettings.isPreserveOnBackground(app) ? "开" : "关").append('\n');
        return sb.toString();
    }

    /** Full diagnostic report combining environment snapshot, rolling runtime logs, and crash traces. */
    public static String buildDiagnosticReport(Context context, int maxRuntimeLines) {
        StringBuilder sb = new StringBuilder();
        sb.append("========================================\n");
        sb.append("【电能表速查 · 运行与崩溃诊断报告】\n");
        sb.append("隐私承诺：已源头脱敏，绝不含户名、完整户号/资产号、手机号、密码、Key 或精确经纬度。\n");
        sb.append("========================================\n\n");
        sb.append("[一、运行环境快照]\n");
        sb.append(buildEnvironmentSnapshot(context)).append('\n');

        sb.append("[二、近期运行日志（按时间先后，最多 ").append(maxRuntimeLines).append(" 条）]\n");
        sb.append(AppLogger.exportRecentLines(context, maxRuntimeLines)).append('\n');

        File[] files = listLogs(logDir(context));
        sb.append("[三、近期崩溃堆栈]\n");
        if (files.length == 0) {
            sb.append("近期崩溃记录: 无\n");
        } else {
            sb.append("近期崩溃记录 (共 ").append(files.length).append(" 条，附最新 ").append(Math.min(2, files.length)).append(" 条):\n");
            for (int i = 0; i < Math.min(2, files.length); i++) {
                sb.append("\n--- 崩溃 #").append(i + 1).append(" (").append(files[i].getName()).append(") ---\n");
                sb.append(readLimited(files[i], 4000)).append('\n');
            }
        }
        return sb.toString();
    }

    /** Compact clipboard/text summary (safe for pasting directly into chat). */
    public static String buildFeedbackText(Context context) {
        return buildDiagnosticReport(context, 60);
    }

    /** Writes full diagnostic .txt file into cacheDir/exports/ for LocalFileProvider sharing (no WeChat truncation). */
    public static File writeDiagnosticFile(Context context) throws Exception {
        Context app = context.getApplicationContext();
        File expDir = new File(app.getCacheDir(), "exports");
        if (!expDir.exists()) expDir.mkdirs();
        // Clean older diagnostic export files, keep at most 2 previous
        File[] old = expDir.listFiles((d, name) -> name.startsWith("tongshi-diag-") && name.endsWith(".txt"));
        if (old != null && old.length > 2) {
            Arrays.sort(old, Comparator.comparingLong(File::lastModified).reversed());
            for (int i = 2; i < old.length; i++) old[i].delete();
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File out = new File(expDir, "tongshi-diag-" + stamp + ".txt");
        String report = buildDiagnosticReport(app, 400);
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(report.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
        return out;
    }

    public static int clearLogs(Context context) {
        File[] files = listLogs(logDir(context));
        int removed = 0;
        for (File f : files) {
            if (f.delete()) removed++;
        }
        int rt = AppLogger.clearAll(context);
        return removed + (rt > 0 ? 1 : 0);
    }

    private static String versionLabel(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return "v" + info.versionName + " (" + info.versionCode + ")";
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static String readLimited(File file, int maxChars) {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0, n;
            while ((n = in.read(buf)) != -1 && total < maxChars * 3) {
                out.write(buf, 0, n);
                total += n;
            }
            String s = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return s.length() > maxChars ? s.substring(0, maxChars) + "\n...(已截断)" : s;
        } catch (Exception e) {
            return "";
        }
    }
}
