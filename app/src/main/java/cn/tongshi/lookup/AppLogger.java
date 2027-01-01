package cn.tongshi.lookup;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Privacy-safe, zero-UI-overhead rolling runtime logger (7 days / 2 MB cap).
 * Never stores customer names, full account/asset numbers, phones, passwords, keys, or exact GPS coordinates.
 */
public final class AppLogger {
    public static final String CAT_GPS = "GPS";
    public static final String CAT_SCAN = "SCAN";
    public static final String CAT_SYNC = "SYNC";
    public static final String CAT_SYS = "SYS";
    public static final String CAT_ERR = "ERR";

    private static final int MAX_DAYS = 7;
    private static final long MAX_TOTAL_BYTES = 2L * 1024L * 1024L;
    private static final int MAX_MEM_ENTRIES = 260;

    // Redact accidental long digit strings (accounts/assets/phones) and auth secrets
    private static final Pattern PAT_LONG_DIGITS = Pattern.compile("(?<!\\d)(\\d{9,24})(?!\\d)");
    private static final Pattern PAT_SECRET_KV = Pattern.compile(
            "(?i)(password|passwd|pass|secret|token|apikey|api_key|key|authorization)\\s*[:=]\\s*[^\\s,;&\"']+");

    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ts-app-logger");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private static volatile Context appCtx;
    private static final ArrayDeque<Entry> MEM_RING = new ArrayDeque<>(MAX_MEM_ENTRIES);
    private static int writesSincePrune;

    private static final class Entry {
        final String date;
        final String time;
        final String lvl;
        final String cat;
        final String msg;

        Entry(String date, String time, String lvl, String cat, String msg) {
            this.date = date;
            this.time = time;
            this.lvl = lvl;
            this.cat = cat;
            this.msg = msg;
        }
    }

    private AppLogger() {}

    public static void init(Context context) {
        if (context == null) return;
        appCtx = context.getApplicationContext();
        IO_EXEC.execute(() -> {
            try {
                pruneFiles(logDir(appCtx));
                warmMemoryFromDisk(appCtx);
            } catch (Throwable ignored) {}
        });
    }

    public static File logDir(Context context) {
        Context c = context != null ? context.getApplicationContext() : appCtx;
        File dir = new File(c.getFilesDir(), "runtime-logs");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /** Masks identifiers at the source, keeping only the last 4 chars. */
    public static String mask(String raw) {
        if (raw == null) return "-";
        String s = raw.trim();
        if (s.isEmpty()) return "-";
        if (s.length() <= 4) return "****";
        return "****" + s.substring(s.length() - 4);
    }

    /** Scrubs long digit sequences and key/password patterns before writing. */
    public static String sanitize(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (s.length() > 360) s = s.substring(0, 360) + "...";
        s = PAT_SECRET_KV.matcher(s).replaceAll("$1=***");
        java.util.regex.Matcher m = PAT_LONG_DIGITS.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String digits = m.group(1);
            String rep = "****" + digits.substring(digits.length() - 4);
            m.appendReplacement(sb, rep);
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public static void i(String cat, String msg) { log("I", cat, msg, null); }
    public static void w(String cat, String msg) { log("W", cat, msg, null); }
    public static void e(String cat, String msg) { log("E", cat, msg, null); }
    public static void e(String cat, String msg, Throwable t) { log("E", cat, msg, t); }

    private static void log(String lvl, String cat, String msg, Throwable t) {
        String cleanCat = normalizeCat(cat);
        StringBuilder body = new StringBuilder(sanitize(msg));
        if (t != null) {
            String tm = sanitize(t.getClass().getSimpleName() + (t.getMessage() != null ? (": " + t.getMessage()) : ""));
            if (body.length() > 0) body.append(" | ");
            body.append(tm);
        }
        if (body.length() == 0) return;

        long now = System.currentTimeMillis();
        Date d = new Date(now);
        final String dateStr = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(d);
        final String fileDate = new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(d);
        final String timeStr = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(d);
        final Entry entry = new Entry(dateStr, timeStr, lvl, cleanCat, body.toString());

        synchronized (MEM_RING) {
            MEM_RING.addLast(entry);
            while (MEM_RING.size() > MAX_MEM_ENTRIES) MEM_RING.removeFirst();
        }

        final Context ctx = appCtx;
        if (ctx == null) return;
        final String line = dateStr + " " + timeStr + " [" + lvl + "/" + cleanCat + "] " + entry.msg + "\n";
        IO_EXEC.execute(() -> {
            try {
                File dir = logDir(ctx);
                File f = new File(dir, "app-" + fileDate + ".log");
                try (FileOutputStream fos = new FileOutputStream(f, true)) {
                    fos.write(line.getBytes(StandardCharsets.UTF_8));
                }
                if (++writesSincePrune >= 40) {
                    writesSincePrune = 0;
                    pruneFiles(dir);
                }
            } catch (Throwable ignored) {}
        });
    }

    private static String normalizeCat(String cat) {
        if (cat == null) return CAT_SYS;
        String u = cat.trim().toUpperCase(Locale.ROOT);
        if (CAT_GPS.equals(u) || CAT_SCAN.equals(u) || CAT_SYNC.equals(u) || CAT_SYS.equals(u) || CAT_ERR.equals(u)) {
            return u;
        }
        return CAT_SYS;
    }

    private static File[] listLogFiles(File dir) {
        if (dir == null || !dir.exists()) return new File[0];
        File[] files = dir.listFiles((d, name) -> name.startsWith("app-") && name.endsWith(".log"));
        if (files == null) return new File[0];
        Arrays.sort(files, Comparator.comparing(File::getName)); // oldest first
        return files;
    }

    private static void pruneFiles(File dir) {
        File[] files = listLogFiles(dir);
        if (files.length == 0) return;
        long cutoff = System.currentTimeMillis() - (MAX_DAYS * 24L * 3600L * 1000L);
        List<File> kept = new ArrayList<>();
        long total = 0L;
        for (int i = 0; i < files.length; i++) {
            File f = files[i];
            if (i < files.length - 1 && f.lastModified() < cutoff) {
                f.delete();
                continue;
            }
            kept.add(f);
            total += f.length();
        }
        while (kept.size() > 1 && total > MAX_TOTAL_BYTES) {
            File oldest = kept.remove(0);
            total -= oldest.length();
            oldest.delete();
        }
        if (kept.size() == 1 && total > MAX_TOTAL_BYTES) {
            truncateFileTail(kept.get(0), MAX_TOTAL_BYTES / 2);
        }
    }

    private static void truncateFileTail(File f, long keepBytes) {
        try {
            long len = f.length();
            if (len <= keepBytes) return;
            byte[] buf = new byte[(int) keepBytes];
            try (FileInputStream fis = new FileInputStream(f)) {
                long skip = len - keepBytes;
                while (skip > 0) {
                    long s = fis.skip(skip);
                    if (s <= 0) break;
                    skip -= s;
                }
                int off = 0, n;
                while (off < buf.length && (n = fis.read(buf, off, buf.length - off)) > 0) off += n;
                int start = 0;
                for (int i = 0; i < off; i++) {
                    if (buf[i] == '\n') { start = i + 1; break; }
                }
                try (FileOutputStream fos = new FileOutputStream(f, false)) {
                    fos.write(buf, start, Math.max(0, off - start));
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void warmMemoryFromDisk(Context ctx) {
        List<Entry> loaded = readTailEntriesFromDisk(ctx, MAX_MEM_ENTRIES);
        if (loaded.isEmpty()) return;
        synchronized (MEM_RING) {
            if (MEM_RING.isEmpty()) {
                for (Entry e : loaded) MEM_RING.addLast(e);
            } else {
                List<Entry> current = new ArrayList<>(MEM_RING);
                MEM_RING.clear();
                for (Entry e : loaded) MEM_RING.addLast(e);
                for (Entry e : current) MEM_RING.addLast(e);
                while (MEM_RING.size() > MAX_MEM_ENTRIES) MEM_RING.removeFirst();
            }
        }
    }

    private static Entry parseLine(String line) {
        if (line == null || line.length() < 28) return null;
        int lb = line.indexOf('[');
        int rb = line.indexOf(']', lb + 1);
        if (lb < 19 || rb <= lb + 2) return null;
        String date = line.substring(0, 10);
        String time = line.substring(11, Math.min(23, lb)).trim();
        String tag = line.substring(lb + 1, rb);
        int slash = tag.indexOf('/');
        String lvl = slash > 0 ? tag.substring(0, slash) : "I";
        String cat = slash > 0 ? tag.substring(slash + 1) : CAT_SYS;
        String msg = rb + 2 <= line.length() ? line.substring(rb + 2) : "";
        return new Entry(date, time, lvl, cat, msg);
    }

    private static List<Entry> readTailEntriesFromDisk(Context ctx, int limit) {
        List<Entry> out = new ArrayList<>();
        if (ctx == null) return out;
        File[] files = listLogFiles(logDir(ctx));
        ArrayDeque<Entry> ring = new ArrayDeque<>(limit);
        for (File f : files) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    Entry e = parseLine(line);
                    if (e == null) continue;
                    ring.addLast(e);
                    while (ring.size() > limit) ring.removeFirst();
                }
            } catch (Throwable ignored) {}
        }
        out.addAll(ring);
        return out;
    }

    public static long totalBytes(Context ctx) {
        if (ctx == null) return 0L;
        long total = 0L;
        for (File f : listLogFiles(logDir(ctx))) total += f.length();
        return total;
    }

    public static int recentCount(Context ctx) {
        synchronized (MEM_RING) {
            if (!MEM_RING.isEmpty()) return MEM_RING.size();
        }
        return readTailEntriesFromDisk(ctx, MAX_MEM_ENTRIES).size();
    }

    /** Returns newest-first JSON list for the in-app log viewer modal. */
    public static JSONObject queryJson(Context ctx, String categoryFilter, int limit) throws JSONException {
        int cap = Math.max(20, Math.min(limit <= 0 ? 150 : limit, 400));
        String flt = categoryFilter == null ? "" : categoryFilter.trim().toUpperCase(Locale.ROOT);
        if ("ALL".equals(flt)) flt = "";

        List<Entry> src;
        synchronized (MEM_RING) {
            src = new ArrayList<>(MEM_RING);
        }
        if (src.isEmpty() && ctx != null) {
            src = readTailEntriesFromDisk(ctx, MAX_MEM_ENTRIES);
        }

        JSONArray arr = new JSONArray();
        for (int i = src.size() - 1; i >= 0 && arr.length() < cap; i--) {
            Entry e = src.get(i);
            if (!flt.isEmpty()) {
                if ("ERR".equals(flt)) {
                    if (!"E".equals(e.lvl) && !"W".equals(e.lvl) && !CAT_ERR.equals(e.cat)) continue;
                } else if (!flt.equals(e.cat)) {
                    continue;
                }
            }
            arr.put(new JSONObject()
                    .put("date", e.date)
                    .put("time", e.time)
                    .put("lvl", e.lvl)
                    .put("cat", e.cat)
                    .put("msg", e.msg));
        }
        return new JSONObject()
                .put("totalCount", src.size())
                .put("matchedCount", arr.length())
                .put("fileBytes", totalBytes(ctx))
                .put("entries", arr);
    }

    /** Returns chronological lines for diagnostic text / file export. */
    public static String exportRecentLines(Context ctx, int maxLines) {
        List<Entry> list = readTailEntriesFromDisk(ctx, Math.max(50, maxLines));
        if (list.isEmpty()) {
            synchronized (MEM_RING) {
                list = new ArrayList<>(MEM_RING);
            }
        }
        if (list.isEmpty()) return "（暂无运行日志记录）\n";
        int start = Math.max(0, list.size() - maxLines);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < list.size(); i++) {
            Entry e = list.get(i);
            sb.append(e.date).append(' ').append(e.time)
                    .append(" [").append(e.lvl).append('/').append(e.cat).append("] ")
                    .append(e.msg).append('\n');
        }
        return sb.toString();
    }

    public static int clearAll(Context ctx) {
        int removed = 0;
        synchronized (MEM_RING) {
            removed = MEM_RING.size();
            MEM_RING.clear();
        }
        if (ctx != null) {
            for (File f : listLogFiles(logDir(ctx))) {
                if (f.delete()) removed = Math.max(removed, 1);
            }
        }
        return removed;
    }
}
