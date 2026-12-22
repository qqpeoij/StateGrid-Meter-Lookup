package cn.tongshi.lookup;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-server encrypted multi-user sync over Jianguoyun / generic WebDAV.
 * Syncs ONLY incremental field work data (box/meter GPS + notes/status keyed by account/asset),
 * NEVER customer names or addresses, always AES-256-GCM encrypted via NoteBackup.
 */
public final class WebDavSync {
    public static final String QR_PREFIX = "TONGSHI_SYNC:v1:";
    public static final String BUNDLE_QR_PREFIX = "TONGSHI_BUNDLE:v1:";
    public static final String DEFAULT_BUNDLE_FILE = "team-bundle.tsbundle";
    public static final String DEFAULT_JIANGUOYUN_SUBDIR = "TongshiLookupSync/";
    private static final String SCHEMA_SYNC = "tongshi-sync-v1";
    private static final String SCHEMA_BUNDLE = "tongshi-team-bundle-v1";
    private static final String SCHEMA_ENCRYPTED = "tongshi-notes-encrypted-v1";
    private static final int TIMEOUT_MS = 45_000;
    private static final int MAX_SYNC_BYTES = 32 * 1024 * 1024;
    private static final int MAX_BUNDLE_CSV_BYTES = 64 * 1024 * 1024;
    private static final Pattern HREF_PATTERN = Pattern.compile("<[^:>]*:?href[^>]*>([^<]+)</[^:>]*:?href>", Pattern.CASE_INSENSITIVE);

    private WebDavSync() {}

    public static String normalizeWebDavUrl(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "";
        if (!s.endsWith("/")) s += "/";
        if ("https://dav.jianguoyun.com/dav/".equalsIgnoreCase(s)) {
            s = "https://dav.jianguoyun.com/dav/" + DEFAULT_JIANGUOYUN_SUBDIR;
        }
        return s;
    }

    public static String deriveEnvelopePassword(String webDavPass, String syncKey) {
        String k = syncKey == null ? "" : syncKey.trim();
        if (!k.isEmpty()) return k;
        return "ts-dav:" + (webDavPass == null ? "" : webDavPass.trim());
    }

    public static String encodeConfigQr(String url, String user, String pass, String syncKey) throws JSONException {
        String normUrl = normalizeWebDavUrl(url);
        String u = user == null ? "" : user.trim();
        String p = pass == null ? "" : pass.trim();
        String k = syncKey == null ? "" : syncKey.trim();
        if (normUrl.isEmpty() || u.isEmpty() || p.isEmpty()) {
            throw new IllegalArgumentException("WebDAV 地址、账号和应用密码不能为空");
        }
        JSONObject obj = new JSONObject().put("u", normUrl).put("n", u).put("p", p);
        if (!k.isEmpty()) obj.put("k", k);
        String b64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(obj.toString().getBytes(StandardCharsets.UTF_8));
        return QR_PREFIX + b64;
    }

    public static JSONObject decodeConfigQr(String raw) {
        if (raw == null) throw new IllegalArgumentException("二维码内容为空");
        String trimmed = raw.trim();
        if (!trimmed.startsWith(QR_PREFIX)) {
            throw new IllegalArgumentException("不是有效的电能表速查同步配置二维码");
        }
        String b64 = trimmed.substring(QR_PREFIX.length()).trim();
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(b64);
            JSONObject obj = new JSONObject(new String(decoded, StandardCharsets.UTF_8));
            String url = normalizeWebDavUrl(obj.optString("u", ""));
            String user = obj.optString("n", "").trim();
            String pass = obj.optString("p", "").trim();
            String syncKey = obj.optString("k", "").trim();
            if (!(url.startsWith("https://") || url.startsWith("http://")) || user.isEmpty() || pass.isEmpty()) {
                throw new IllegalArgumentException("二维码中的 WebDAV 配置不完整");
            }
            return new JSONObject()
                    .put("url", url)
                    .put("user", user)
                    .put("pass", pass)
                    .put("syncKey", syncKey);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("同步配置二维码解析失败：" + e.getMessage(), e);
        }
    }

    public static boolean isConfigQr(String value) {
        return value != null && value.trim().startsWith(QR_PREFIX);
    }

    public static boolean isBundleQr(String value) {
        return value != null && value.trim().startsWith(BUNDLE_QR_PREFIX);
    }

    public static boolean isAnyTeamQr(String value) {
        return isConfigQr(value) || isBundleQr(value);
    }

    /** Encodes WebDAV + bundle filename into a QR payload (NEVER includes the share password). */
    public static String encodeBundleQr(String url, String user, String pass, String bundleFile, String syncKey)
            throws JSONException {
        String normUrl = normalizeWebDavUrl(url);
        String u = user == null ? "" : user.trim();
        String p = pass == null ? "" : pass.trim();
        String b = sanitizeBundleFile(bundleFile);
        String k = syncKey == null ? "" : syncKey.trim();
        if (normUrl.isEmpty() || u.isEmpty() || p.isEmpty()) {
            throw new IllegalArgumentException("WebDAV 地址、账号和应用密码不能为空");
        }
        JSONObject obj = new JSONObject().put("u", normUrl).put("n", u).put("p", p).put("b", b);
        if (!k.isEmpty()) obj.put("k", k);
        String b64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(obj.toString().getBytes(StandardCharsets.UTF_8));
        return BUNDLE_QR_PREFIX + b64;
    }

    public static JSONObject decodeBundleQr(String raw) {
        if (raw == null) throw new IllegalArgumentException("二维码内容为空");
        String trimmed = raw.trim();
        if (!trimmed.startsWith(BUNDLE_QR_PREFIX)) {
            throw new IllegalArgumentException("不是有效的班组分享二维码");
        }
        String b64 = trimmed.substring(BUNDLE_QR_PREFIX.length()).trim();
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(b64);
            JSONObject obj = new JSONObject(new String(decoded, StandardCharsets.UTF_8));
            String url = normalizeWebDavUrl(obj.optString("u", ""));
            String user = obj.optString("n", "").trim();
            String pass = obj.optString("p", "").trim();
            String bundleFile = sanitizeBundleFile(obj.optString("b", DEFAULT_BUNDLE_FILE));
            String syncKey = obj.optString("k", "").trim();
            if (!(url.startsWith("https://") || url.startsWith("http://")) || user.isEmpty() || pass.isEmpty()) {
                throw new IllegalArgumentException("二维码中的班组配置不完整");
            }
            return new JSONObject()
                    .put("url", url)
                    .put("user", user)
                    .put("pass", pass)
                    .put("bundleFile", bundleFile)
                    .put("syncKey", syncKey);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("班组分享二维码解析失败：" + e.getMessage(), e);
        }
    }

    private static String sanitizeBundleFile(String name) {
        String b = (name == null || name.trim().isEmpty()) ? DEFAULT_BUNDLE_FILE : name.trim();
        if (b.contains("..") || b.contains("/") || b.contains("\\")) {
            throw new IllegalArgumentException("分享包文件名无效");
        }
        return b;
    }

    /** Packs dataset CSV (GZIP) + optional AMap Key into an AES-256-GCM password-encrypted team bundle. */
    public static byte[] packEncryptedBundle(String datasetName, byte[] csvUtf8, String amapKey, String sharePassword)
            throws IOException, JSONException {
        return packEncryptedBundle(datasetName, csvUtf8, amapKey, null, null, sharePassword);
    }

    /** Packs dataset CSV (GZIP) + optional AMap Key + software settings into an AES-256-GCM password-encrypted team bundle. */
    public static byte[] packEncryptedBundle(String datasetName, byte[] csvUtf8, String amapKey,
                                             JSONObject nativeSettings, JSONObject uiSettings,
                                             String sharePassword)
            throws IOException, JSONException {
        String pwd = sharePassword == null ? "" : sharePassword.trim();
        if (pwd.length() < 4) throw new IllegalArgumentException("分享密码至少需要 4 位字符");
        if (csvUtf8 == null || csvUtf8.length == 0) throw new IllegalArgumentException("数据库内容为空");

        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(gzOut)) {
            gz.write(csvUtf8);
        }
        String csvGzipB64 = Base64.getEncoder().encodeToString(gzOut.toByteArray());
        JSONObject root = new JSONObject()
                .put("schema", SCHEMA_BUNDLE)
                .put("createdAt", System.currentTimeMillis())
                .put("datasetName", (datasetName == null || datasetName.trim().isEmpty()) ? "班组共享数据库" : datasetName.trim())
                .put("amapKey", amapKey == null ? "" : amapKey.trim())
                .put("csvGzipB64", csvGzipB64);
        if (nativeSettings != null) {
            JSONObject cleanNative = new JSONObject(nativeSettings.toString());
            String[] stripKeys = {"webDavUrl", "webDavUser", "webDavPassMasked", "webDavDeviceId", "webDavLastSyncAt", "webDavAuthor", "webDavPendingUpload", "amapKey", "amapKeyMasked", "amapKeySet"};
            for (String k : stripKeys) cleanNative.remove(k);
            root.put("nativeSettings", cleanNative);
        }
        if (uiSettings != null) {
            root.put("uiSettings", uiSettings);
        }
        byte[] plain = root.toString().getBytes(StandardCharsets.UTF_8);
        return NoteBackup.encryptEnvelope(plain, pwd).getBytes(StandardCharsets.UTF_8);
    }

    /** Decrypts and validates a team bundle with the share password. */
    public static JSONObject unpackEncryptedBundle(byte[] encryptedBytes, String sharePassword)
            throws IOException, JSONException {
        String pwd = sharePassword == null ? "" : sharePassword.trim();
        if (pwd.isEmpty()) throw new NoteBackup.PasswordRequiredException(false);
        String text = new String(encryptedBytes, StandardCharsets.UTF_8).trim();
        JSONObject env;
        try {
            env = new JSONObject(text);
        } catch (JSONException e) {
            throw new IOException("班组分享包格式无效", e);
        }
        if (!SCHEMA_ENCRYPTED.equals(env.optString("schema"))) {
            throw new IOException("班组分享包未加密或版本不兼容");
        }
        byte[] plain = NoteBackup.decryptEnvelope(env, pwd);
        JSONObject root;
        try {
            root = new JSONObject(new String(plain, StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new NoteBackup.PasswordRequiredException(true);
        }
        if (!SCHEMA_BUNDLE.equals(root.optString("schema")) || !root.has("csvGzipB64")) {
            throw new IOException("无效的班组分享包内容");
        }
        return root;
    }

    public static byte[] gunzipBase64(String b64) throws IOException {
        byte[] compressed = Base64.getDecoder().decode(b64 == null ? "" : b64.trim());
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int total = 0, n;
            while ((n = gz.read(buf)) != -1) {
                total += n;
                if (total > MAX_BUNDLE_CSV_BYTES) throw new IOException("解压后数据库超过 64MB 安全限制");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    public static JSONObject uploadTeamBundle(String rawUrl, String user, String pass,
                                              String bundleFile, byte[] encryptedBundle) throws IOException, JSONException {
        String url = normalizeWebDavUrl(rawUrl);
        String safeFile = sanitizeBundleFile(bundleFile);
        String u = user == null ? "" : user.trim();
        String p = pass == null ? "" : pass.trim();
        HttpResponse mk = request("MKCOL", url, u, p, Collections.emptyMap(), null);
        if (mk.status == 401 || mk.status == 403) {
            throw new IOException("坚果云账号或应用密码不正确（HTTP " + mk.status + "）");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        HttpResponse put = request("PUT", url + safeFile, u, p, headers, encryptedBundle);
        if (put.status == 401 || put.status == 403) {
            throw new IOException("坚果云写入被拒绝（HTTP " + put.status + "）");
        }
        if (put.status < 200 || put.status >= 300) {
            throw new IOException("上传班组分享包失败（HTTP " + put.status + "）");
        }
        return new JSONObject()
                .put("ok", true)
                .put("url", url)
                .put("bundleFile", safeFile)
                .put("bytes", encryptedBundle.length);
    }

    public static byte[] downloadTeamBundle(String rawUrl, String user, String pass,
                                            String bundleFile) throws IOException {
        String url = normalizeWebDavUrl(rawUrl);
        String safeFile = sanitizeBundleFile(bundleFile);
        HttpResponse get = request("GET", url + safeFile, user.trim(), pass.trim(), Collections.emptyMap(), null);
        if (get.status == 401 || get.status == 403) {
            throw new IOException("坚果云账号或应用密码不正确（HTTP " + get.status + "）");
        }
        if (get.status == 404) {
            throw new IOException("坚果云目录下未找到加密数据库分享包，请让同事先打包上传");
        }
        if (get.status < 200 || get.status >= 300 || get.body.length == 0) {
            throw new IOException("下载班组分享包失败（HTTP " + get.status + "）");
        }
        return get.body;
    }

    public static List<String> parsePropfindTsyncFiles(String xml) {
        if (xml == null || xml.isEmpty()) return Collections.emptyList();
        Set<String> files = new LinkedHashSet<>();
        Matcher m = HREF_PATTERN.matcher(xml);
        while (m.find()) {
            String href = m.group(1).trim();
            if (href.endsWith("/")) continue;
            int slash = href.lastIndexOf('/');
            String base = slash >= 0 ? href.substring(slash + 1) : href;
            try {
                base = URLDecoder.decode(base, "UTF-8");
            } catch (Exception ignored) {}
            if (base.toLowerCase(Locale.ROOT).endsWith(".tsync") && !base.contains("..")) {
                files.add(base);
            }
        }
        return new ArrayList<>(files);
    }

    /** Exports encrypted sync payload (NO customer names or addresses). */
    public static byte[] exportSyncPayload(SQLiteDatabase db, String datasetId, String deviceId, String envPassword)
            throws IOException, JSONException {
        JSONArray locs = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset,lat,lng,accuracy,label,updatedAt,COALESCE(author,'') FROM box_locations ORDER BY updatedAt DESC", null)) {
            while (c.moveToNext()) {
                locs.put(new JSONObject()
                        .put("boxAsset", c.getString(0))
                        .put("lat", Double.parseDouble(c.getString(1)))
                        .put("lng", Double.parseDouble(c.getString(2)))
                        .put("accuracy", Double.parseDouble(c.getString(3)))
                        .put("label", c.getString(4))
                        .put("updatedAt", c.getLong(5))
                        .put("author", c.getString(6)));
            }
        }
        JSONArray deletedLocs = new JSONArray();
        long cutoff = System.currentTimeMillis() - 90L * 24L * 3600L * 1000L;
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset,deletedAt FROM location_deletions WHERE deletedAt >= ? ORDER BY deletedAt DESC",
                new String[]{String.valueOf(cutoff)})) {
            while (c.moveToNext()) {
                deletedLocs.put(new JSONObject()
                        .put("boxAsset", c.getString(0))
                        .put("deletedAt", c.getLong(1)));
            }
        } catch (RuntimeException ignored) {}
        JSONArray notes = new JSONArray();
        if (datasetId != null && !datasetId.isEmpty()) {
            try (Cursor c = db.rawQuery(
                    "SELECT r.account,r.asset,n.phone,n.remark,COALESCE(n.status,''),n.updatedAt,COALESCE(n.author,'') "
                            + "FROM notes n JOIN records r ON r.dataset_id=n.dataset_id AND r.id=n.record_id "
                            + "WHERE n.dataset_id=? AND (n.remark<>'' OR n.phone<>'' OR COALESCE(n.status,'')<>'')",
                    new String[]{datasetId})) {
                while (c.moveToNext()) {
                    notes.put(new JSONObject()
                            .put("account", c.getString(0))
                            .put("asset", c.getString(1))
                            .put("phone", c.getString(2))
                            .put("remark", c.getString(3))
                            .put("status", NoteBackup.normalizeStatus(c.getString(4)))
                            .put("updatedAt", c.getLong(5))
                            .put("author", c.getString(6)));
                }
            }
        }
        JSONObject root = new JSONObject()
                .put("schema", SCHEMA_SYNC)
                .put("deviceId", deviceId == null ? "" : deviceId)
                .put("exportedAt", System.currentTimeMillis())
                .put("boxLocations", locs)
                .put("deletedLocations", deletedLocs)
                .put("notes", notes);
        byte[] plain = root.toString().getBytes(StandardCharsets.UTF_8);
        return NoteBackup.encryptEnvelope(plain, envPassword).getBytes(StandardCharsets.UTF_8);
    }

    /** Decrypts and merges peer sync payload using Last-Write-Wins timestamps + location deletion tombstones. */
    public static JSONObject mergeSyncPayload(SQLiteDatabase db, String datasetId, byte[] rawBytes, String envPassword)
            throws IOException, JSONException {
        if (rawBytes == null || rawBytes.length == 0) {
            return new JSONObject().put("locationsMerged", 0).put("notesMerged", 0).put("locationsDeleted", 0);
        }
        String text = new String(rawBytes, StandardCharsets.UTF_8).trim();
        JSONObject env = new JSONObject(text);
        if (!SCHEMA_ENCRYPTED.equals(env.optString("schema"))) {
            throw new IOException("同步文件未加密或格式不兼容");
        }
        byte[] decrypted = NoteBackup.decryptEnvelope(env, envPassword);
        JSONObject root = new JSONObject(new String(decrypted, StandardCharsets.UTF_8));
        if (!SCHEMA_SYNC.equals(root.optString("schema"))) {
            throw new IOException("无效的同步包格式");
        }

        int locMerged = 0, notesMerged = 0, locDeleted = 0;
        Map<String, Long> localLocTs = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT boxAsset,updatedAt FROM box_locations", null)) {
            while (c.moveToNext()) localLocTs.put(c.getString(0).trim().toLowerCase(Locale.ROOT), c.getLong(1));
        }
        Map<String, Long> localDelTs = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT boxAsset,deletedAt FROM location_deletions", null)) {
            while (c.moveToNext()) localDelTs.put(c.getString(0).trim().toLowerCase(Locale.ROOT), c.getLong(1));
        } catch (RuntimeException ignored) {}

        db.beginTransaction();
        try {
            // 1. Apply remote location deletions first (prevents zombie resurrection)
            JSONArray dels = root.optJSONArray("deletedLocations");
            if (dels != null && dels.length() > 0) {
                try (SQLiteStatement tombSt = db.compileStatement(
                        "INSERT OR REPLACE INTO location_deletions(boxAsset,deletedAt) VALUES(?,?)")) {
                    for (int i = 0; i < dels.length(); i++) {
                        JSONObject dl = dels.optJSONObject(i);
                        if (dl == null) continue;
                        String box = dl.optString("boxAsset", "").trim();
                        long delTs = dl.optLong("deletedAt", 0L);
                        if (box.isEmpty() || delTs <= 0L) continue;
                        String key = box.toLowerCase(Locale.ROOT);
                        Long curDel = localDelTs.get(key);
                        if (curDel == null || delTs > curDel) {
                            tombSt.clearBindings();
                            tombSt.bindString(1, box);
                            tombSt.bindLong(2, delTs);
                            tombSt.executeInsert();
                            localDelTs.put(key, delTs);
                        }
                        Long curLoc = localLocTs.get(key);
                        if (curLoc != null && delTs > curLoc) {
                            db.delete("box_locations", "boxAsset=? COLLATE NOCASE", new String[]{box});
                            localLocTs.remove(key);
                            locDeleted++;
                        }
                    }
                }
            }

            // 2. Merge remote box/meter locations (skip if tombstoned newer than updatedAt)
            JSONArray locs = root.optJSONArray("boxLocations");
            if (locs != null && locs.length() > 0) {
                try (SQLiteStatement st = db.compileStatement(
                        "INSERT OR REPLACE INTO box_locations(boxAsset,lat,lng,accuracy,label,updatedAt,author) VALUES(?,?,?,?,?,?,?)")) {
                    for (int i = 0; i < locs.length(); i++) {
                        JSONObject lo = locs.optJSONObject(i);
                        if (lo == null) continue;
                        String box = lo.optString("boxAsset", "").trim();
                        double lat = lo.optDouble("lat", Double.NaN);
                        double lng = lo.optDouble("lng", Double.NaN);
                        long remoteTs = lo.optLong("updatedAt", 0L);
                        if (box.isEmpty() || Double.isNaN(lat) || Double.isNaN(lng)) continue;
                        if (Math.abs(lat) > 90 || Math.abs(lng) > 180) continue;
                        String key = box.toLowerCase(Locale.ROOT);
                        Long delTs = localDelTs.get(key);
                        if (delTs != null && delTs >= remoteTs) continue;
                        Long curTs = localLocTs.get(key);
                        if (curTs != null && curTs >= remoteTs) continue;
                        st.clearBindings();
                        st.bindString(1, box);
                        st.bindString(2, String.valueOf(lat));
                        st.bindString(3, String.valueOf(lng));
                        st.bindString(4, String.valueOf(lo.optDouble("accuracy", 0)));
                        st.bindString(5, trimMax(lo.optString("label", ""), 120));
                        st.bindLong(6, remoteTs);
                        st.bindString(7, trimMax(lo.optString("author", ""), 24));
                        st.executeInsert();
                        localLocTs.put(key, remoteTs);
                        locMerged++;
                    }
                }
            }

            // 3. Merge remote notes with author attribution
            JSONArray notes = root.optJSONArray("notes");
            if (notes != null && notes.length() > 0 && datasetId != null && !datasetId.isEmpty()) {
                Map<String, Long> byComposite = new HashMap<>();
                Map<String, Long> byAccount = new HashMap<>();
                Map<String, Long> byAsset = new HashMap<>();
                try (Cursor c = db.rawQuery("SELECT id,account,asset FROM records WHERE dataset_id=?",
                        new String[]{datasetId})) {
                    while (c.moveToNext()) {
                        long id = c.getLong(0);
                        String acc = c.getString(1).trim().toLowerCase(Locale.ROOT);
                        String ass = c.getString(2).trim().toLowerCase(Locale.ROOT);
                        if (!acc.isEmpty() && !ass.isEmpty()) byComposite.putIfAbsent(acc + '\u0001' + ass, id);
                        if (!acc.isEmpty() && !byAccount.containsKey(acc)) byAccount.put(acc, id);
                        if (!ass.isEmpty() && !byAsset.containsKey(ass)) byAsset.put(ass, id);
                    }
                }
                Map<Long, Long> localNoteTs = new HashMap<>();
                try (Cursor c = db.rawQuery("SELECT record_id,updatedAt FROM notes WHERE dataset_id=?",
                        new String[]{datasetId})) {
                    while (c.moveToNext()) localNoteTs.put(c.getLong(0), c.getLong(1));
                }
                try (SQLiteStatement st = db.compileStatement(
                        "INSERT OR REPLACE INTO notes(dataset_id,record_id,phone,remark,status,updatedAt,author) VALUES(?,?,?,?,?,?,?)")) {
                    for (int i = 0; i < notes.length(); i++) {
                        JSONObject no = notes.optJSONObject(i);
                        if (no == null) continue;
                        String acc = no.optString("account", "").trim().toLowerCase(Locale.ROOT);
                        String ass = no.optString("asset", "").trim().toLowerCase(Locale.ROOT);
                        long remoteTs = no.optLong("updatedAt", 0L);
                        Long targetId = (!acc.isEmpty() && !ass.isEmpty()) ? byComposite.get(acc + '\u0001' + ass) : null;
                        if (targetId == null && !ass.isEmpty()) targetId = byAsset.get(ass);
                        if (targetId == null && !acc.isEmpty()) targetId = byAccount.get(acc);
                        if (targetId == null) continue;
                        Long curTs = localNoteTs.get(targetId);
                        if (curTs != null && curTs >= remoteTs) continue;
                        st.clearBindings();
                        st.bindString(1, datasetId);
                        st.bindLong(2, targetId);
                        st.bindString(3, trimMax(no.optString("phone", ""), 40));
                        st.bindString(4, trimMax(no.optString("remark", ""), 500));
                        st.bindString(5, NoteBackup.normalizeStatus(no.optString("status", "")));
                        st.bindLong(6, remoteTs);
                        st.bindString(7, trimMax(no.optString("author", ""), 24));
                        st.executeInsert();
                        localNoteTs.put(targetId, remoteTs);
                        notesMerged++;
                    }
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return new JSONObject()
                .put("locationsMerged", locMerged)
                .put("notesMerged", notesMerged)
                .put("locationsDeleted", locDeleted);
    }

    public static JSONObject testConnection(String rawUrl, String user, String pass) throws IOException, JSONException {
        String url = normalizeWebDavUrl(rawUrl);
        if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            throw new IOException("WebDAV 地址必须以 https:// 或 http:// 开头");
        }
        if (user == null || user.trim().isEmpty() || pass == null || pass.trim().isEmpty()) {
            throw new IOException("请填写 WebDAV 账号和应用密码");
        }
        HttpResponse mk = request("MKCOL", url, user.trim(), pass.trim(), Collections.emptyMap(), null);
        if (mk.status == 401 || mk.status == 403) {
            throw new IOException("坚果云账号或应用密码不正确（HTTP " + mk.status + "）");
        }
        // MKCOL returns 201 (created), 405 (already exists), 301/302 (exists), 200/204
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Depth", "1");
        headers.put("Content-Type", "application/xml; charset=utf-8");
        byte[] propBody = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<propfind xmlns=\"DAV:\"><prop><getcontentlength/><getlastmodified/></prop></propfind>")
                .getBytes(StandardCharsets.UTF_8);
        HttpResponse pf = request("PROPFIND", url, user.trim(), pass.trim(), headers, propBody);
        if (pf.status == 401 || pf.status == 403) {
            throw new IOException("坚果云账号或应用密码不正确（HTTP " + pf.status + "）");
        }
        if (pf.status != 207 && pf.status != 200) {
            throw new IOException("连接 WebDAV 目录失败（HTTP " + pf.status + "）");
        }
        List<String> files = parsePropfindTsyncFiles(new String(pf.body, StandardCharsets.UTF_8));
        return new JSONObject()
                .put("ok", true)
                .put("url", url)
                .put("status", pf.status)
                .put("fileCount", files.size());
    }

    public static JSONObject syncWithCredentials(DataStore store, String datasetId,
                                                 String rawUrl, String user, String pass,
                                                 String syncKey, String deviceId) throws IOException, JSONException {
        String url = normalizeWebDavUrl(rawUrl);
        if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            throw new IOException("WebDAV 地址必须以 https:// 或 http:// 开头");
        }
        if (user == null || user.trim().isEmpty() || pass == null || pass.trim().isEmpty()) {
            throw new IOException("尚未配置坚果云 / WebDAV 同步信息");
        }
        String u = user.trim();
        String p = pass.trim();
        String envPwd = deriveEnvelopePassword(p, syncKey);
        String ownFile = "dev-" + (deviceId == null || deviceId.trim().isEmpty() ? "unknown" : deviceId.trim()) + ".tsync";

        HttpResponse mk = request("MKCOL", url, u, p, Collections.emptyMap(), null);
        if (mk.status == 401 || mk.status == 403) {
            throw new IOException("坚果云账号或应用密码不正确（HTTP " + mk.status + "）");
        }

        // 1. Upload own encrypted incremental snapshot
        byte[] myPayload = store.exportSyncBytes(datasetId, deviceId, envPwd);
        Map<String, String> putHeaders = new LinkedHashMap<>();
        putHeaders.put("Content-Type", "application/json; charset=utf-8");
        HttpResponse putResp = request("PUT", url + ownFile, u, p, putHeaders, myPayload);
        if (putResp.status == 401 || putResp.status == 403) {
            throw new IOException("坚果云写入被拒绝（HTTP " + putResp.status + "）");
        }
        if (putResp.status < 200 || putResp.status >= 300) {
            throw new IOException("上传同步包失败（HTTP " + putResp.status + "）");
        }

        // 2. List all peer .tsync files and merge newer records
        Map<String, String> pfHeaders = new LinkedHashMap<>();
        pfHeaders.put("Depth", "1");
        pfHeaders.put("Content-Type", "application/xml; charset=utf-8");
        byte[] propBody = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<propfind xmlns=\"DAV:\"><prop><getcontentlength/></prop></propfind>")
                .getBytes(StandardCharsets.UTF_8);
        HttpResponse pf = request("PROPFIND", url, u, p, pfHeaders, propBody);
        if (pf.status != 207 && pf.status != 200) {
            throw new IOException("读取同步目录失败（HTTP " + pf.status + "）");
        }
        List<String> files = parsePropfindTsyncFiles(new String(pf.body, StandardCharsets.UTF_8));
        int peersDownloaded = 0, locMerged = 0, notesMerged = 0, locDeleted = 0, decryptErrors = 0;
        for (String name : files) {
            if (ownFile.equalsIgnoreCase(name)) continue;
            HttpResponse getResp = request("GET", url + name, u, p, Collections.emptyMap(), null);
            if (getResp.status >= 200 && getResp.status < 300 && getResp.body.length > 0) {
                try {
                    JSONObject merged = store.mergeSyncBytes(datasetId, getResp.body, envPwd);
                    locMerged += merged.optInt("locationsMerged", 0);
                    notesMerged += merged.optInt("notesMerged", 0);
                    locDeleted += merged.optInt("locationsDeleted", 0);
                    peersDownloaded++;
                } catch (IOException ignored) {
                    decryptErrors++;
                }
            }
        }
        long now = System.currentTimeMillis();
        return new JSONObject()
                .put("ok", true)
                .put("uploaded", true)
                .put("peerFiles", peersDownloaded)
                .put("locationsMerged", locMerged)
                .put("notesMerged", notesMerged)
                .put("locationsDeleted", locDeleted)
                .put("decryptErrors", decryptErrors)
                .put("syncedAt", now);
    }

    static final class HttpResponse {
        final int status;
        final byte[] body;
        HttpResponse(int status, byte[] body) {
            this.status = status;
            this.body = body == null ? new byte[0] : body;
        }
    }

    /** Minimal pure-Java HTTP/1.1 client supporting ALL WebDAV verbs (MKCOL/PROPFIND/PUT/GET) on Android & JDK 17. */
    static HttpResponse request(String method, String urlStr, String user, String pass,
                                Map<String, String> extraHeaders, byte[] body) throws IOException {
        URI uri = URI.create(urlStr);
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        if (host == null || host.isEmpty()) throw new IOException("无效的 WebDAV 地址");
        int port = uri.getPort() > 0 ? uri.getPort() : (https ? 443 : 80);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) path += "?" + uri.getRawQuery();

        String auth = Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
        byte[] payload = body == null ? new byte[0] : body;

        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), TIMEOUT_MS);
            raw.setSoTimeout(TIMEOUT_MS);
            Socket sock = raw;
            if (https) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(raw, host, port, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setServerNames(Collections.singletonList(new SNIHostName(host)));
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                sock = ssl;
            }

            StringBuilder req = new StringBuilder();
            req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            boolean defaultPort = (https && port == 443) || (!https && port == 80);
            req.append("Host: ").append(host).append(defaultPort ? "" : ":" + port).append("\r\n");
            req.append("Authorization: Basic ").append(auth).append("\r\n");
            req.append("User-Agent: TongshiLookup/3.1\r\n");
            req.append("Connection: close\r\n");
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            if (payload.length > 0 || "PUT".equalsIgnoreCase(method)) {
                req.append("Content-Length: ").append(payload.length).append("\r\n");
            }
            req.append("\r\n");

            OutputStream out = sock.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (payload.length > 0) out.write(payload);
            out.flush();

            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            String statusLine = readLineAscii(in);
            if (statusLine == null || statusLine.isEmpty()) {
                throw new IOException("WebDAV 服务器无响应");
            }
            int status = parseStatusCode(statusLine);
            Map<String, String> respHeaders = new HashMap<>();
            String line;
            while ((line = readLineAscii(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    respHeaders.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT),
                            line.substring(idx + 1).trim());
                }
            }
            byte[] respBody;
            if ("chunked".equalsIgnoreCase(respHeaders.getOrDefault("transfer-encoding", ""))) {
                respBody = readChunkedBody(in);
            } else if (respHeaders.containsKey("content-length")) {
                int len = Math.min(MAX_SYNC_BYTES, Math.max(0, Integer.parseInt(respHeaders.get("content-length"))));
                respBody = readExact(in, len);
            } else {
                respBody = readRemaining(in);
            }
            return new HttpResponse(status, respBody);
        }
    }

    private static int parseStatusCode(String statusLine) throws IOException {
        String[] parts = statusLine.split("\\s+");
        if (parts.length < 2) throw new IOException("无效的 HTTP 响应：" + statusLine);
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IOException("无效的 HTTP 状态码：" + statusLine, e);
        }
    }

    private static String readLineAscii(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b, prev = -1;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = buf.toByteArray();
                int len = (prev == '\r' && bytes.length > 0) ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            buf.write(b);
            prev = b;
            if (buf.size() > 8192) throw new IOException("HTTP 响应头过长");
        }
        return buf.size() == 0 ? null : new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLineAscii(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            int size = Integer.parseInt(sizeLine.trim(), 16);
            if (size == 0) break;
            if (out.size() + size > MAX_SYNC_BYTES) throw new IOException("同步包超过大小限制");
            out.write(readExact(in, size));
            readLineAscii(in); // trailing CRLF
        }
        return out.toByteArray();
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(len);
        byte[] buf = new byte[Math.min(8192, Math.max(1, len))];
        int remaining = len;
        while (remaining > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, remaining));
            if (n == -1) break;
            out.write(buf, 0, n);
            remaining -= n;
        }
        return out.toByteArray();
    }

    private static byte[] readRemaining(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > MAX_SYNC_BYTES) throw new IOException("同步包超过大小限制");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String trimMax(String v, int max) {
        if (v == null) return "";
        String t = v.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
