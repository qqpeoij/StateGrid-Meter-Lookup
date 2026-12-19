package cn.tongshi.lookup;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Lightweight HTTPS update checker with domestic CDN mirrors.
 * Fetches a static update.json (zero API keys) and opens Pgyer for domestic download.
 */
public final class UpdateChecker {
    public static final String DEFAULT_DOWNLOAD_URL = "https://www.pgyer.com/diannengbiaosucha";
    static final String[] MANIFEST_URLS = {
            "https://cdn.jsdelivr.net/gh/qqpeoij/StateGrid-Meter-Lookup@main/update.json",
            "https://fastly.jsdelivr.net/gh/qqpeoij/StateGrid-Meter-Lookup@main/update.json",
            "https://raw.githubusercontent.com/qqpeoij/StateGrid-Meter-Lookup/main/update.json"
    };
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 4000;
    private static final int MAX_BYTES = 32 * 1024;

    public static final class UpdateInfo {
        public final boolean hasUpdate;
        public final int versionCode;
        public final String versionName;
        public final String changelog;
        public final String downloadUrl;
        public final String releaseDate;

        public UpdateInfo(boolean hasUpdate, int versionCode, String versionName,
                          String changelog, String downloadUrl, String releaseDate) {
            this.hasUpdate = hasUpdate;
            this.versionCode = versionCode;
            this.versionName = versionName == null ? "" : versionName;
            this.changelog = changelog == null ? "" : changelog;
            this.downloadUrl = sanitizeDownloadUrl(downloadUrl);
            this.releaseDate = releaseDate == null ? "" : releaseDate;
        }
    }

    public interface Callback {
        void onSuccess(UpdateInfo info);
        void onError(String reason);
    }

    private UpdateChecker() {}

    public static String sanitizeDownloadUrl(String raw) {
        if (raw == null) return DEFAULT_DOWNLOAD_URL;
        String trimmed = raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://www.pgyer.com/")
                || lower.startsWith("https://pgyer.com/")
                || lower.startsWith("https://github.com/qqpeoij/stategrid-meter-lookup/")) {
            return trimmed;
        }
        return DEFAULT_DOWNLOAD_URL;
    }

    public static UpdateInfo parseManifest(String jsonText, int currentVersionCode) throws JSONException {
        if (jsonText == null || jsonText.trim().isEmpty()) {
            throw new JSONException("Empty update manifest");
        }
        JSONObject obj = new JSONObject(jsonText);
        int remoteCode = obj.optInt("versionCode", 0);
        String versionName = obj.optString("versionName", "").trim();
        String changelog = obj.optString("changelog", "").trim();
        String releaseDate = obj.optString("releaseDate", "").trim();
        String downloadUrl = sanitizeDownloadUrl(obj.optString("downloadUrl", DEFAULT_DOWNLOAD_URL));
        boolean hasUpdate = remoteCode > currentVersionCode;
        return new UpdateInfo(hasUpdate, remoteCode, versionName, changelog, downloadUrl, releaseDate);
    }

    public static void checkAsync(int currentVersionCode, Callback callback) {
        Thread t = new Thread(() -> {
            String lastError = "无法连接更新服务器";
            for (String endpoint : MANIFEST_URLS) {
                try {
                    String body = fetchHttpsText(endpoint);
                    UpdateInfo info = parseManifest(body, currentVersionCode);
                    if (callback != null) callback.onSuccess(info);
                    return;
                } catch (Exception e) {
                    String msg = e.getMessage();
                    if (msg != null && !msg.trim().isEmpty()) lastError = msg.trim();
                }
            }
            if (callback != null) callback.onError(lastError);
        }, "tongshi-update-check");
        t.setDaemon(true);
        t.start();
    }

    private static String fetchHttpsText(String urlString) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int total = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_BYTES) throw new IOException("更新描述文件过大");
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
