package cn.tongshi.lookup;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Lightweight HTTPS update checker with Gitee + CDN mirrors.
 * Fetches a static update.json (zero API keys), supports forceUpdate/minVersionCode,
 * remote notices, remote CSV column header aliases, and verified in-app APK downloads.
 */
public final class UpdateChecker {
    public static final String DEFAULT_DOWNLOAD_URL = "https://www.pgyer.com/diannengbiaosucha";
    public static final String PGYER_CHECK_URL = "https://www.pgyer.com/apiv2/app/check";
    static final String[] MANIFEST_URLS = {
            "https://gitee.com/qqpeoij/StateGrid-Meter-Lookup/raw/main/update.json",
            "https://cdn.jsdelivr.net/gh/qqpeoij/StateGrid-Meter-Lookup@main/update.json",
            "https://fastly.jsdelivr.net/gh/qqpeoij/StateGrid-Meter-Lookup@main/update.json",
            "https://raw.githubusercontent.com/qqpeoij/StateGrid-Meter-Lookup/main/update.json"
    };
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 4000;
    private static final int APK_READ_TIMEOUT_MS = 15000;
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final long MAX_APK_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_REDIRECTS = 5;

    public static final class RemoteNotice {
        public final String id;
        public final String title;
        public final String content;
        public final String level;
        public final String url;

        public RemoteNotice(String id, String title, String content, String level, String url) {
            this.id = id == null ? "" : id.trim();
            this.title = title == null ? "" : title.trim();
            this.content = content == null ? "" : content.trim();
            this.level = level == null ? "info" : level.trim();
            this.url = url == null || url.trim().isEmpty() ? "" : sanitizeDownloadUrl(url);
        }

        public JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("id", id)
                    .put("title", title)
                    .put("content", content)
                    .put("level", level)
                    .put("url", url);
        }
    }

    public static final class UpdateInfo {
        public final boolean hasUpdate;
        public final boolean forceUpdate;
        public final int versionCode;
        public final int minVersionCode;
        public final String versionName;
        public final String changelog;
        public final String downloadUrl;
        public final String apkUrl;
        public final String sha256;
        public final long apkSize;
        public final String releaseDate;
        public final RemoteNotice notice;
        public final String headerAliasesJson;
        public final String sourceMirror;

        public UpdateInfo(boolean hasUpdate, boolean forceUpdate, int versionCode, int minVersionCode,
                          String versionName, String changelog, String downloadUrl, String apkUrl,
                          String sha256, long apkSize, String releaseDate, RemoteNotice notice,
                          String headerAliasesJson, String sourceMirror) {
            this.hasUpdate = hasUpdate;
            this.forceUpdate = forceUpdate;
            this.versionCode = versionCode;
            this.minVersionCode = minVersionCode;
            this.versionName = versionName == null ? "" : versionName;
            this.changelog = changelog == null ? "" : changelog;
            this.downloadUrl = sanitizeDownloadUrl(downloadUrl);
            this.apkUrl = sanitizeApkUrl(apkUrl);
            this.sha256 = normalizeSha256(sha256);
            this.apkSize = Math.max(0L, apkSize);
            this.releaseDate = releaseDate == null ? "" : releaseDate;
            this.notice = notice;
            this.headerAliasesJson = headerAliasesJson == null ? "" : headerAliasesJson;
            this.sourceMirror = sourceMirror == null ? "" : sourceMirror;
        }
    }

    public interface Callback {
        void onSuccess(UpdateInfo info);
        void onError(String reason);
    }

    public interface DownloadCallback {
        void onProgress(int percent, long downloaded, long total);
        void onComplete(File apkFile);
        void onError(String reason);
    }

    private UpdateChecker() {}

    public static String sanitizeDownloadUrl(String raw) {
        if (raw == null) return DEFAULT_DOWNLOAD_URL;
        String trimmed = raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://www.pgyer.com/")
                || lower.startsWith("https://pgyer.com/")
                || lower.startsWith("https://github.com/qqpeoij/stategrid-meter-lookup/")
                || lower.startsWith("https://gitee.com/qqpeoij/stategrid-meter-lookup/")) {
            return trimmed;
        }
        return DEFAULT_DOWNLOAD_URL;
    }

    public static String sanitizeApkUrl(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://github.com/qqpeoij/stategrid-meter-lookup/")
                || lower.startsWith("https://objects.githubusercontent.com/")
                || lower.startsWith("https://gitee.com/qqpeoij/stategrid-meter-lookup/")
                || lower.startsWith("https://www.pgyer.com/")
                || lower.startsWith("https://pgyer.com/")
                || lower.startsWith("https://cdn.jsdelivr.net/gh/qqpeoij/stategrid-meter-lookup@")) {
            return trimmed;
        }
        return "";
    }

    private static boolean isAllowedRedirectHost(String urlString) {
        try {
            URL u = new URL(urlString);
            if (!"https".equalsIgnoreCase(u.getProtocol())) return false;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            return host.equals("github.com")
                    || host.endsWith(".githubusercontent.com")
                    || host.equals("gitee.com")
                    || host.endsWith(".gitee.com")
                    || host.equals("pgyer.com")
                    || host.endsWith(".pgyer.com")
                    || host.equals("cdn.jsdelivr.net")
                    || host.equals("fastly.jsdelivr.net")
                    || host.endsWith(".aliyuncs.com")
                    || host.endsWith(".myqcloud.com");
        } catch (Exception e) {
            return false;
        }
    }

    public static String normalizeSha256(String raw) {
        if (raw == null) return "";
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return clean.matches("^[0-9a-f]{64}$") ? clean : "";
    }

    public static UpdateInfo parseManifest(String jsonText, int currentVersionCode) throws JSONException {
        return parseManifest(jsonText, currentVersionCode, "");
    }

    public static UpdateInfo parseManifest(String jsonText, int currentVersionCode, String sourceMirror)
            throws JSONException {
        if (jsonText == null || jsonText.trim().isEmpty()) {
            throw new JSONException("Empty update manifest");
        }
        JSONObject obj = new JSONObject(jsonText);
        int remoteCode = obj.optInt("versionCode", 0);
        int minCode = obj.optInt("minVersionCode", 0);
        boolean manifestForce = obj.optBoolean("forceUpdate", false);
        String versionName = obj.optString("versionName", "").trim();
        String changelog = obj.optString("changelog", "").trim();
        String releaseDate = obj.optString("releaseDate", "").trim();
        String downloadUrl = sanitizeDownloadUrl(obj.optString("downloadUrl", DEFAULT_DOWNLOAD_URL));
        String apkUrl = sanitizeApkUrl(obj.optString("apkUrl", ""));
        String sha256 = normalizeSha256(obj.optString("sha256", ""));
        long apkSize = obj.optLong("apkSize", 0L);

        boolean hasUpdate = remoteCode > currentVersionCode;
        boolean forceUpdate = (minCode > 0 && currentVersionCode < minCode) || (hasUpdate && manifestForce);

        RemoteNotice notice = null;
        JSONObject noticeObj = obj.optJSONObject("notice");
        if (noticeObj != null) {
            String nId = noticeObj.optString("id", "").trim();
            String nTitle = noticeObj.optString("title", "").trim();
            String nContent = noticeObj.optString("content", "").trim();
            if (!nId.isEmpty() && (!nTitle.isEmpty() || !nContent.isEmpty())) {
                notice = new RemoteNotice(nId, nTitle, nContent,
                        noticeObj.optString("level", "info"),
                        noticeObj.optString("url", ""));
            }
        }

        String headerAliasesJson = "";
        JSONObject aliasObj = obj.optJSONObject("headerAliases");
        if (aliasObj != null && aliasObj.length() > 0) {
            headerAliasesJson = aliasObj.toString();
        }

        return new UpdateInfo(hasUpdate, forceUpdate, remoteCode, minCode, versionName, changelog,
                downloadUrl, apkUrl, sha256, apkSize, releaseDate, notice, headerAliasesJson, sourceMirror);
    }

    public static UpdateInfo parsePgyerCheckResponse(String jsonText, int currentVersionCode) throws JSONException {
        if (jsonText == null || jsonText.trim().isEmpty()) {
            throw new JSONException("Empty Pgyer response");
        }
        JSONObject root = new JSONObject(jsonText);
        if (root.optInt("code", -1) != 0) {
            throw new JSONException("Pgyer API error: " + root.optString("message", "code=" + root.optInt("code")));
        }
        JSONObject data = root.getJSONObject("data");
        int remoteCode = 0;
        String verNoRaw = data.optString("buildVersionNo", "").trim();
        if (!verNoRaw.isEmpty()) {
            try { remoteCode = Integer.parseInt(verNoRaw); } catch (NumberFormatException ignored) {}
        }
        String versionName = data.optString("buildVersion", "").trim();
        String changelog = data.optString("buildUpdateDescription", "").trim();
        boolean hasUpdate = remoteCode > currentVersionCode
                || (remoteCode == 0 && data.optBoolean("buildHaveNewVersion", false));
        return new UpdateInfo(hasUpdate, false, remoteCode, 0, versionName, changelog,
                DEFAULT_DOWNLOAD_URL, "", "", 0L, "", null, "", "pgyer.com");
    }

    public static UpdateInfo checkPgyerBlocking(String apiKey, String appKey, int currentVersionCode)
            throws IOException, JSONException {
        String ak = apiKey == null ? "" : apiKey.trim();
        String pk = appKey == null ? "" : appKey.trim();
        if (ak.isEmpty() || pk.isEmpty()) throw new IOException("Pgyer keys not configured");
        String body = "_api_key=" + java.net.URLEncoder.encode(ak, "UTF-8")
                + "&appKey=" + java.net.URLEncoder.encode(pk, "UTF-8");
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) new URL(PGYER_CHECK_URL).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "TongshiLookup/3.1");
            conn.setFixedLengthStreamingMode(payload.length);
            try (java.io.OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("Pgyer HTTP " + code);
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int total = 0, n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_MANIFEST_BYTES) throw new IOException("Pgyer 响应过大");
                    out.write(buf, 0, n);
                }
                return parsePgyerCheckResponse(new String(out.toByteArray(), StandardCharsets.UTF_8), currentVersionCode);
            }
        } finally {
            conn.disconnect();
        }
    }

    public static void checkAsync(int currentVersionCode, Callback callback) {
        checkAsync("", "", currentVersionCode, callback);
    }

    public static void checkAsync(String pgyerApiKey, String pgyerAppKey, int currentVersionCode, Callback callback) {
        Thread t = new Thread(() -> {
            String lastError = "无法连接更新服务器";
            // 1. Primary fast domestic path: Pgyer official check API (when injected locally at build time)
            if (pgyerApiKey != null && !pgyerApiKey.trim().isEmpty()
                    && pgyerAppKey != null && !pgyerAppKey.trim().isEmpty()) {
                try {
                    UpdateInfo pg = checkPgyerBlocking(pgyerApiKey, pgyerAppKey, currentVersionCode);
                    if (callback != null) callback.onSuccess(pg);
                    return;
                } catch (Exception e) {
                    String msg = e.getMessage();
                    if (msg != null && !msg.trim().isEmpty()) lastError = msg.trim();
                }
            }
            // 2. Fallback: static update.json mirrors (picks highest versionCode)
            UpdateInfo best = null;
            for (String endpoint : MANIFEST_URLS) {
                try {
                    String body = fetchHttpsText(endpoint);
                    UpdateInfo info = parseManifest(body, currentVersionCode, hostOf(endpoint));
                    if (best == null || info.versionCode > best.versionCode) {
                        best = info;
                    }
                    // Authoritative origin reached; no need to keep polling further mirrors.
                    if (endpoint.contains("raw.githubusercontent.com") || (best != null && best.hasUpdate && endpoint.contains("gitee.com"))) {
                        break;
                    }
                } catch (Exception e) {
                    String msg = e.getMessage();
                    if (msg != null && !msg.trim().isEmpty()) lastError = msg.trim();
                }
            }
            if (best != null) {
                if (callback != null) callback.onSuccess(best);
            } else {
                if (callback != null) callback.onError(lastError);
            }
        }, "tongshi-update-check");
        t.setDaemon(true);
        t.start();
    }

    public static void downloadApkAsync(String apkUrl, String expectedSha256, File destFile, DownloadCallback cb) {
        Thread t = new Thread(() -> {
            try {
                File result = downloadApkBlocking(apkUrl, expectedSha256, destFile, cb);
                if (cb != null) cb.onComplete(result);
            } catch (Exception e) {
                if (destFile != null && destFile.exists()) destFile.delete();
                if (cb != null) cb.onError(e.getMessage() == null ? "下载失败，请尝试在浏览器打开蒲公英下载" : e.getMessage());
            }
        }, "tongshi-apk-download");
        t.setDaemon(true);
        t.start();
    }

    static File downloadApkBlocking(String apkUrl, String expectedSha256, File destFile, DownloadCallback cb)
            throws IOException {
        String safe = sanitizeApkUrl(apkUrl);
        if (safe.isEmpty()) throw new IOException("当前版本未提供直链，请点击前往蒲公英下载");
        File parent = destFile.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("无法创建更新下载目录");
        }
        String normSha = normalizeSha256(expectedSha256);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("设备不支持 SHA-256 校验", e);
        }

        HttpURLConnection conn = openWithRedirects(safe, APK_READ_TIMEOUT_MS);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("下载失败（HTTP " + code + "）");
            long totalLen = conn.getContentLengthLong();
            if (totalLen > MAX_APK_BYTES) throw new IOException("安装包大小异常，已中止下载");
            long downloaded = 0L;
            int lastPct = -1;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(destFile)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    downloaded += n;
                    if (downloaded > MAX_APK_BYTES) throw new IOException("安装包超过 64MB 限制");
                    digest.update(buf, 0, n);
                    out.write(buf, 0, n);
                    int pct = totalLen > 0 ? (int) Math.min(100, downloaded * 100 / totalLen) : -1;
                    if (cb != null && (pct != lastPct || downloaded == totalLen)) {
                        lastPct = pct;
                        cb.onProgress(pct, downloaded, totalLen);
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
        if (destFile.length() < 10240) {
            destFile.delete();
            throw new IOException("下载文件不完整，请前往蒲公英下载");
        }
        if (!normSha.isEmpty()) {
            String actual = toHex(digest.digest());
            if (!normSha.equals(actual)) {
                destFile.delete();
                throw new IOException("安装包 SHA-256 校验不匹配，已自动删除以保障安全");
            }
        }
        return destFile;
    }

    private static HttpURLConnection openWithRedirects(String urlString, int readTimeoutMs) throws IOException {
        return openWithRedirects(urlString, readTimeoutMs, null);
    }

    private static HttpURLConnection openWithRedirects(String urlString, int readTimeoutMs, String acceptHeader)
            throws IOException {
        String current = urlString;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (!isAllowedRedirectHost(current)) {
                throw new IOException("已拦截非白名单跳转域名");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs);
            conn.setUseCaches(false);
            if (acceptHeader != null && !acceptHeader.isEmpty()) {
                conn.setRequestProperty("Accept", acceptHeader);
            }
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("User-Agent", "TongshiLookup/3.1");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty()) throw new IOException("重定向地址为空");
                current = new URL(new URL(current), loc.trim()).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("下载跳转次数过多");
    }

    private static String fetchHttpsText(String urlString) throws IOException {
        HttpURLConnection conn = openWithRedirects(urlString, READ_TIMEOUT_MS, "application/json");
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int total = 0, n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_MANIFEST_BYTES) throw new IOException("更新描述文件过大");
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String hostOf(String urlString) {
        try { return new URL(urlString).getHost(); } catch (Exception e) { return ""; }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }
}
