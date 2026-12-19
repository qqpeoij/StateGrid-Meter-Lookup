package cn.tongshi.lookup;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import org.json.JSONArray;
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

/** Local crash logger (no customer PII, max 5 files) with one-tap feedback bundle generation. */
public final class CrashReporter {
    private static final int MAX_LOGS = 5;
    private static final int MAX_LOG_BYTES = 16 * 1024;
    private static volatile boolean installed;

    private CrashReporter() {}

    public static void install(Context context) {
        if (installed) return;
        installed = true;
        final Context app = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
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
                .put("latestTime", latestTime)
                .put("latestPreview", latest)
                .put("deviceInfo", Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE)
                .put("appVersion", versionLabel(context));
    }

    public static String buildFeedbackText(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("【电能表速查 · 问题反馈】\n");
        sb.append("应用版本: ").append(versionLabel(context)).append("\n");
        sb.append("设备型号: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
        sb.append("系统版本: Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("说明: 不包含任何用户台账/户名/手机号信息。\n");
        File[] files = listLogs(logDir(context));
        if (files.length == 0) {
            sb.append("\n近期崩溃记录: 无\n");
        } else {
            sb.append("\n近期崩溃记录 (共 ").append(files.length).append(" 条，附最新):\n");
            sb.append(readLimited(files[0], 4000));
        }
        return sb.toString();
    }

    public static int clearLogs(Context context) {
        File[] files = listLogs(logDir(context));
        int removed = 0;
        for (File f : files) {
            if (f.delete()) removed++;
        }
        return removed;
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
