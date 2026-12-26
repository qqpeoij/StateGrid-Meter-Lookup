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
        return packEncryptedBundle(datasetName, csvUtf8, amapKey, nativeSettings, uiSettings, null, sharePassword);
    }

    /** Packs dataset CSV (GZIP) + optional AMap Key + software settings + optional MeterCheck/tool settings. */
    public static byte[] packEncryptedBundle(String datasetName, byte[] csvUtf8, String amapKey,
                                             JSONObject nativeSettings, JSONObject uiSettings,
                                             JSONObject meterCheckSettings,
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
        if (meterCheckSettings != null) {
            root.put("meterCheckSettings", meterCheckSettings);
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
                "SELECT boxAsset,lat,lng,accuracy,label,updatedAt,COALESCE(author,''),COALESCE(source,'') FROM box_locations ORDER BY updatedAt DESC", null)) {
            while (c.moveToNext()) {
                locs.put(new JSONObject()
                        .put("boxAsset", c.getString(0))
                        .put("lat", Double.parseDouble(c.getString(1)))
                        .put("lng", Double.parseDouble(c.getString(2)))
                        .put("accuracy", Double.parseDouble(c.getString(3)))
                        .put("label", c.getString(4))
                        .put("updatedAt", c.getLong(5))
                        .put("author", c.getString(6))
                        .put("source", c.getString(7)));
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
        JSONArray boxProfiles = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset,tags,note,updatedAt,COALESCE(author,'') FROM box_profiles ORDER BY updatedAt DESC", null)) {
            while (c.moveToNext()) {
                boxProfiles.put(new JSONObject()
                        .put("boxAsset", c.getString(0))
                        .put("tags", c.getString(1))
                        .put("note", c.getString(2))
                        .put("updatedAt", c.getLong(3))
                        .put("author", c.getString(4)));
            }
        } catch (RuntimeException ignored) {}

        JSONArray footprints = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT target_key,scannedAt,COALESCE(author,'') FROM scan_footprints ORDER BY scannedAt DESC LIMIT 5000", null)) {
            while (c.moveToNext()) {
                footprints.put(new JSONObject()
                        .put("targetKey", c.getString(0))
                        .put("scannedAt", c.getLong(1))
                        .put("author", c.getString(2)));
            }
        } catch (RuntimeException ignored) {}

        JSONArray boxPhotoIndex = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset,sha1,updatedAt,COALESCE(author,'') FROM box_photos WHERE boxAsset NOT LIKE 'survey:%' COLLATE NOCASE ORDER BY updatedAt DESC", null)) {
            while (c.moveToNext()) {
                boxPhotoIndex.put(new JSONObject()
                        .put("boxAsset", c.getString(0))
                        .put("sha1", c.getString(1))
                        .put("updatedAt", c.getLong(2))
                        .put("author", c.getString(3)));
            }
        } catch (RuntimeException ignored) {}

        JSONArray overrides = new JSONArray();
        if (datasetId != null && !datasetId.isEmpty()) {
            try (Cursor c = db.rawQuery(
                    "SELECT anchor_acc,anchor_ass,col_key,col_index,orig_value,new_value,reverted,updatedAt,COALESCE(author,'') "
                            + "FROM field_overrides WHERE dataset_id=? ORDER BY updatedAt ASC",
                    new String[]{datasetId})) {
                while (c.moveToNext()) {
                    overrides.put(new JSONObject()
                            .put("anchorAcc", c.getString(0))
                            .put("anchorAss", c.getString(1))
                            .put("colKey", c.getString(2))
                            .put("colIndex", c.getInt(3))
                            .put("origValue", c.getString(4))
                            .put("newValue", c.getString(5))
                            .put("reverted", c.getInt(6) == 1)
                            .put("updatedAt", c.getLong(7))
                            .put("author", c.getString(8)));
                }
            } catch (RuntimeException ignored) {}
        }

        JSONObject customTagsSync = null;
        try (Cursor c = db.rawQuery("SELECT value FROM meta WHERE key='customTagsSync'", null)) {
            if (c.moveToFirst() && c.getString(0) != null && !c.getString(0).isEmpty()) {
                customTagsSync = new JSONObject(c.getString(0));
            }
        } catch (Exception ignored) {}

        JSONObject root = new JSONObject()
                .put("schema", SCHEMA_SYNC)
                .put("deviceId", deviceId == null ? "" : deviceId)
                .put("exportedAt", System.currentTimeMillis())
                .put("boxLocations", locs)
                .put("deletedLocations", deletedLocs)
                .put("notes", notes)
                .put("boxProfiles", boxProfiles)
                .put("scanFootprints", footprints)
                .put("boxPhotoIndex", boxPhotoIndex)
                .put("fieldOverrides", overrides);
        if (customTagsSync != null) root.put("customTagsSync", customTagsSync);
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

        int locMerged = 0, notesMerged = 0, locDeleted = 0, profilesMerged = 0, footprintsMerged = 0, overridesMerged = 0, photosDeleted = 0;
        JSONArray pendingPhotos = new JSONArray();
        boolean customTagsMerged = false;
        Map<String, Long> localLocTs = new HashMap<>();
        Map<String, String> localLocSrc = new HashMap<>();
        Map<String, Double> localLocAcc = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT boxAsset,updatedAt,COALESCE(source,''),accuracy FROM box_locations", null)) {
            while (c.moveToNext()) {
                String k = c.getString(0).trim().toLowerCase(Locale.ROOT);
                localLocTs.put(k, c.getLong(1));
                localLocSrc.put(k, c.getString(2));
                double acc = 0;
                try { acc = Double.parseDouble(c.getString(3)); } catch (Exception ignored) {}
                localLocAcc.put(k, acc);
            }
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

            // 2. Merge remote box/meter locations (skip if tombstoned newer than updatedAt, protect local manual 1m pins from auto overwrite)
            JSONArray locs = root.optJSONArray("boxLocations");
            if (locs != null && locs.length() > 0) {
                try (SQLiteStatement st = db.compileStatement(
                        "INSERT OR REPLACE INTO box_locations(boxAsset,lat,lng,accuracy,label,updatedAt,author,source) VALUES(?,?,?,?,?,?,?,?)")) {
                    for (int i = 0; i < locs.length(); i++) {
                        JSONObject lo = locs.optJSONObject(i);
                        if (lo == null) continue;
                        String box = lo.optString("boxAsset", "").trim();
                        double lat = lo.optDouble("lat", Double.NaN);
                        double lng = lo.optDouble("lng", Double.NaN);
                        long remoteTs = lo.optLong("updatedAt", 0L);
                        String remoteSrc = trimMax(lo.optString("source", ""), 16);
                        if (box.isEmpty() || Double.isNaN(lat) || Double.isNaN(lng)) continue;
                        if (Math.abs(lat) > 90 || Math.abs(lng) > 180) continue;
                        String key = box.toLowerCase(Locale.ROOT);
                        Long delTs = localDelTs.get(key);
                        if (delTs != null && delTs >= remoteTs) continue;
                        String curSrc = localLocSrc.get(key);
                        double curAcc = localLocAcc.containsKey(key) ? localLocAcc.get(key) : 0.0;
                        double remoteAcc = lo.optDouble("accuracy", 0);
                        boolean localManual = DataStore.isManualCalibrated(curSrc, curAcc);
                        boolean remoteManual = DataStore.isManualCalibrated(remoteSrc, remoteAcc);
                        // Protect local manual (±1m) pin from ANY non-manual remote source (auto/network/gnss/kml/legacy)
                        if (localManual && !remoteManual) continue;
                        Long curTs = localLocTs.get(key);
                        if (curTs != null && curTs >= remoteTs) continue;
                        st.clearBindings();
                        st.bindString(1, box);
                        st.bindString(2, String.valueOf(lat));
                        st.bindString(3, String.valueOf(lng));
                        st.bindString(4, String.valueOf(remoteAcc));
                        st.bindString(5, trimMax(lo.optString("label", ""), 120));
                        st.bindLong(6, remoteTs);
                        st.bindString(7, trimMax(lo.optString("author", ""), 24));
                        st.bindString(8, remoteSrc);
                        st.executeInsert();
                        localLocTs.put(key, remoteTs);
                        localLocSrc.put(key, remoteSrc);
                        localLocAcc.put(key, remoteAcc);
                        locMerged++;
                    }
                }
            }

            // 3. Merge remote notes with author attribution (avoid scanning 35k+ records when few/no notes need merging)
            JSONArray notes = root.optJSONArray("notes");
            if (notes != null && notes.length() > 0 && datasetId != null && !datasetId.isEmpty()) {
                Map<Long, Long> localNoteTs = new HashMap<>();
                try (Cursor c = db.rawQuery("SELECT record_id,updatedAt FROM notes WHERE dataset_id=?",
                        new String[]{datasetId})) {
                    while (c.moveToNext()) localNoteTs.put(c.getLong(0), c.getLong(1));
                }
                if (notes.length() <= 40) {
                    try (SQLiteStatement st = db.compileStatement(
                            "INSERT OR REPLACE INTO notes(dataset_id,record_id,phone,remark,status,updatedAt,author) VALUES(?,?,?,?,?,?,?)")) {
                        for (int i = 0; i < notes.length(); i++) {
                            JSONObject no = notes.optJSONObject(i);
                            if (no == null) continue;
                            String acc = no.optString("account", "").trim();
                            String ass = no.optString("asset", "").trim();
                            long remoteTs = no.optLong("updatedAt", 0L);
                            Long targetId = resolveTargetRecordIdIndexed(db, datasetId, acc, ass);
                            if (targetId == null) continue;
                            Long curTs = localNoteTs.get(targetId);
                            if (curTs != null && curTs >= remoteTs) continue;
                            st.clearBindings();
                            st.bindString(1, datasetId);
                            st.bindLong(2, targetId);
                            st.bindString(3, trimMax(no.optString("phone", ""), 40));
                            st.bindString(4, trimMax(no.optString("remark", ""), 500));
                            st.bindString(5, NoteBackup.normalizeStatus(no.optString( "status", "")));
                            st.bindLong(6, remoteTs);
                            st.bindString(7, trimMax(no.optString("author", ""), 24));
                            st.executeInsert();
                            localNoteTs.put(targetId, remoteTs);
                            notesMerged++;
                        }
                    }
                } else {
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
            }
            // 4. Merge shared box profiles (tool warnings + location mnemonics, latest wins)
            JSONArray bps = root.optJSONArray("boxProfiles");
            if (bps != null && bps.length() > 0) {
                Map<String, Long> localBpTs = new HashMap<>();
                try (Cursor c = db.rawQuery("SELECT boxAsset,updatedAt FROM box_profiles", null)) {
                    while (c.moveToNext()) localBpTs.put(c.getString(0).trim().toLowerCase(Locale.ROOT), c.getLong(1));
                } catch (RuntimeException ignored) {}
                try (SQLiteStatement st = db.compileStatement(
                        "INSERT OR REPLACE INTO box_profiles(boxAsset,tags,note,updatedAt,author) VALUES(?,?,?,?,?)")) {
                    for (int i = 0; i < bps.length(); i++) {
                        JSONObject bp = bps.optJSONObject(i);
                        if (bp == null) continue;
                        String box = bp.optString("boxAsset", "").trim();
                        long rTs = bp.optLong("updatedAt", 0L);
                        if (box.isEmpty() || rTs <= 0L) continue;
                        String low = box.toLowerCase(Locale.ROOT);
                        Long curTs = localBpTs.get(low);
                        if (curTs != null && curTs >= rTs) continue;
                        st.clearBindings();
                        st.bindString(1, box);
                        st.bindString(2, trimMax(bp.optString("tags", "[]"), 1200));
                        st.bindString(3, trimMax(bp.optString("note", ""), 300));
                        st.bindLong(4, rTs);
                        st.bindString(5, trimMax(bp.optString("author", ""), 24));
                        st.executeInsert();
                        localBpTs.put(low, rTs);
                        profilesMerged++;
                    }
                } catch (RuntimeException ignored) {}
            }

            // 5. Merge live scan footprints ("who verified this meter/box recently")
            JSONArray fps = root.optJSONArray("scanFootprints");
            if (fps != null && fps.length() > 0) {
                Map<String, Long> localFpTs = new HashMap<>();
                try (Cursor c = db.rawQuery("SELECT target_key,scannedAt FROM scan_footprints", null)) {
                    while (c.moveToNext()) localFpTs.put(c.getString(0).trim().toLowerCase(Locale.ROOT), c.getLong(1));
                } catch (RuntimeException ignored) {}
                try (SQLiteStatement st = db.compileStatement(
                        "INSERT OR REPLACE INTO scan_footprints(target_key,scannedAt,author) VALUES(?,?,?)")) {
                    for (int i = 0; i < fps.length(); i++) {
                        JSONObject fp = fps.optJSONObject(i);
                        if (fp == null) continue;
                        String tk = fp.optString("targetKey", "").trim().toLowerCase(Locale.ROOT);
                        long rTs = fp.optLong("scannedAt", 0L);
                        if (tk.isEmpty() || rTs <= 0L) continue;
                        Long curTs = localFpTs.get(tk);
                        if (curTs != null && curTs >= rTs) continue;
                        st.clearBindings();
                        st.bindString(1, tk);
                        st.bindLong(2, rTs);
                        st.bindString(3, trimMax(fp.optString("author", ""), 24));
                        st.executeInsert();
                        localFpTs.put(tk, rTs);
                        footprintsMerged++;
                    }
                } catch (RuntimeException ignored) {}
            }

            // 6. Merge box environment photo index (deletion tombstones applied immediately; newer blobs queued for download)
            JSONArray pIdx = root.optJSONArray("boxPhotoIndex");
            if (pIdx != null && pIdx.length() > 0) {
                Map<String, long[]> localPh = new HashMap<>();
                Map<String, String> localSha = new HashMap<>();
                try (Cursor c = db.rawQuery("SELECT boxAsset,updatedAt,sha1 FROM box_photos", null)) {
                    while (c.moveToNext()) {
                        String k = c.getString(0).trim().toLowerCase(Locale.ROOT);
                        localPh.put(k, new long[]{c.getLong(1)});
                        localSha.put(k, c.getString(2));
                    }
                } catch (RuntimeException ignored) {}
                for (int i = 0; i < pIdx.length(); i++) {
                    JSONObject pi = pIdx.optJSONObject(i);
                    if (pi == null) continue;
                    String box = pi.optString("boxAsset", "").trim();
                    String sha = pi.optString("sha1", "").trim();
                    long rTs = pi.optLong("updatedAt", 0L);
                    String auth = trimMax(pi.optString("author", ""), 24);
                    if (box.isEmpty() || rTs <= 0L) continue;
                    String low = box.toLowerCase(Locale.ROOT);
                    long curTs = localPh.containsKey(low) ? localPh.get(low)[0] : 0L;
                    if (curTs >= rTs) continue;
                    if (sha.isEmpty()) {
                        try (SQLiteStatement st = db.compileStatement(
                                "INSERT OR REPLACE INTO box_photos(boxAsset,sha1,jpeg_b64,updatedAt,author) VALUES(?,'','',?,?)")) {
                            st.bindString(1, box);
                            st.bindLong(2, rTs);
                            st.bindString(3, auth);
                            st.executeInsert();
                            localPh.put(low, new long[]{rTs});
                            localSha.put(low, "");
                            photosDeleted++;
                        } catch (RuntimeException ignored) {}
                    } else if (!sha.equals(localSha.get(low))) {
                        pendingPhotos.put(new JSONObject()
                                .put("boxAsset", box)
                                .put("sha1", sha)
                                .put("updatedAt", rTs)
                                .put("author", auth));
                    }
                }
            }

            // 7. Merge custom quick tags configured in Settings (latest wins)
            JSONObject rTags = root.optJSONObject("customTagsSync");
            if (rTags != null && rTags.optJSONObject("tags") != null) {
                long rTs = rTags.optLong("updatedAt", 0L);
                long lTs = 0L;
                try (Cursor c = db.rawQuery("SELECT value FROM meta WHERE key='customTagsSync'", null)) {
                    if (c.moveToFirst()) lTs = new JSONObject(c.getString(0)).optLong("updatedAt", 0L);
                } catch (Exception ignored) {}
                if (rTs > lTs) {
                    try (SQLiteStatement st = db.compileStatement("INSERT OR REPLACE INTO meta(key,value) VALUES('customTagsSync',?)")) {
                        st.bindString(1, rTags.toString());
                        st.executeInsert();
                        customTagsMerged = true;
                    } catch (RuntimeException ignored) {}
                }
            }

            // 8. Merge record field overrides (whoever edited latest wins)
            JSONArray ovs = root.optJSONArray("fieldOverrides");
            if (ovs != null && ovs.length() > 0 && datasetId != null && !datasetId.isEmpty()) {
                overridesMerged += mergeRemoteFieldOverrides(db, datasetId, ovs);
            }

            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return new JSONObject()
                .put("locationsMerged", locMerged)
                .put("notesMerged", notesMerged)
                .put("locationsDeleted", locDeleted)
                .put("profilesMerged", profilesMerged)
                .put("footprintsMerged", footprintsMerged)
                .put("overridesMerged", overridesMerged)
                .put("photosDeleted", photosDeleted)
                .put("customTagsMerged", customTagsMerged)
                .put("pendingPhotos", pendingPhotos);
    }

    private static Long resolveTargetRecordIdIndexed(SQLiteDatabase db, String datasetId, String acc, String ass) {
        if (!acc.isEmpty() && !ass.isEmpty()) {
            try (Cursor c = db.rawQuery(
                    "SELECT id FROM records WHERE dataset_id=? AND account=? COLLATE NOCASE AND asset=? COLLATE NOCASE ORDER BY id LIMIT 1",
                    new String[]{datasetId, acc, ass})) {
                if (c.moveToFirst()) return c.getLong(0);
            }
        }
        if (!ass.isEmpty()) {
            try (Cursor c = db.rawQuery(
                    "SELECT id FROM records WHERE dataset_id=? AND asset=? COLLATE NOCASE ORDER BY id LIMIT 1",
                    new String[]{datasetId, ass})) {
                if (c.moveToFirst()) return c.getLong(0);
            }
        }
        if (!acc.isEmpty()) {
            try (Cursor c = db.rawQuery(
                    "SELECT id FROM records WHERE dataset_id=? AND account=? COLLATE NOCASE ORDER BY id LIMIT 1",
                    new String[]{datasetId, acc})) {
                if (c.moveToFirst()) return c.getLong(0);
            }
        }
        return null;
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

        // 1. Upload any local shared box environment photos not yet uploaded
        uploadLocalBoxPhotos(store, url, u, p, envPwd);

        // 2. Upload own encrypted incremental snapshot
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

        // 3. List all peer .tsync files and merge newer records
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
        String propXml = new String(pf.body, StandardCharsets.UTF_8);
        List<String> files = parsePropfindTsyncFiles(propXml);
        int peersDownloaded = 0, locMerged = 0, notesMerged = 0, locDeleted = 0, decryptErrors = 0;
        int profilesMerged = 0, footprintsMerged = 0, overridesMerged = 0, photosMerged = 0, photosDeleted = 0;
        boolean customTagsMerged = false;
        Map<String, JSONObject> latestPhotoWanted = new LinkedHashMap<>();
        for (String name : files) {
            if (ownFile.equalsIgnoreCase(name)) continue;
            HttpResponse getResp = request("GET", url + name, u, p, Collections.emptyMap(), null);
            if (getResp.status >= 200 && getResp.status < 300 && getResp.body.length > 0) {
                try {
                    JSONObject merged = store.mergeSyncBytes(datasetId, getResp.body, envPwd);
                    locMerged += merged.optInt("locationsMerged", 0);
                    notesMerged += merged.optInt("notesMerged", 0);
                    locDeleted += merged.optInt("locationsDeleted", 0);
                    profilesMerged += merged.optInt("profilesMerged", 0);
                    footprintsMerged += merged.optInt("footprintsMerged", 0);
                    overridesMerged += merged.optInt("overridesMerged", 0);
                    photosDeleted += merged.optInt("photosDeleted", 0);
                    if (merged.optBoolean("customTagsMerged", false)) customTagsMerged = true;
                    JSONArray pend = merged.optJSONArray("pendingPhotos");
                    if (pend != null) {
                        for (int i = 0; i < pend.length(); i++) {
                            JSONObject pi = pend.optJSONObject(i);
                            if (pi == null) continue;
                            String bk = pi.optString("boxAsset", "").trim().toLowerCase(Locale.ROOT);
                            JSONObject prev = latestPhotoWanted.get(bk);
                            if (prev == null || pi.optLong("updatedAt", 0L) > prev.optLong("updatedAt", 0L)) {
                                latestPhotoWanted.put(bk, pi);
                            }
                        }
                    }
                    peersDownloaded++;
                } catch (IOException ignored) {
                    decryptErrors++;
                }
            }
        }
        for (JSONObject pi : latestPhotoWanted.values()) {
            if (downloadAndSavePeerBoxPhoto(store, url, u, p, envPwd, pi)) {
                photosMerged++;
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
                .put("profilesMerged", profilesMerged)
                .put("footprintsMerged", footprintsMerged)
                .put("overridesMerged", overridesMerged)
                .put("photosMerged", photosMerged)
                .put("photosDeleted", photosDeleted)
                .put("customTagsMerged", customTagsMerged)
                .put("decryptErrors", decryptErrors)
                .put("syncedAt", now);
    }

    private static String boxImageRemoteName(String boxAsset) {
        return "boximg-" + DataStore.sha1Hex(boxAsset.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)) + ".tsimg";
    }

    private static void uploadLocalBoxPhotos(DataStore store, String url, String u, String p, String envPwd) {
        List<String[]> toUpload = new ArrayList<>();
        synchronized (store) {
            SQLiteDatabase db = store.rawDbForSyncLocked();
            Map<String, String> uploadedSha = new HashMap<>();
            try (Cursor c = db.rawQuery("SELECT key,value FROM meta WHERE key LIKE 'uploadedBoxImg:%'", null)) {
                while (c.moveToNext()) uploadedSha.put(c.getString(0), c.getString(1));
            } catch (RuntimeException ignored) {}
            try (Cursor c = db.rawQuery("SELECT boxAsset,sha1,jpeg_b64 FROM box_photos WHERE sha1<>'' AND jpeg_b64<>'' AND boxAsset NOT LIKE 'survey:%' COLLATE NOCASE", null)) {
                while (c.moveToNext()) {
                    String box = c.getString(0);
                    String sha = c.getString(1);
                    String metaKey = "uploadedBoxImg:" + box.trim().toLowerCase(Locale.ROOT);
                    if (!sha.equals(uploadedSha.get(metaKey))) {
                        toUpload.add(new String[]{box, sha, c.getString(2), metaKey});
                    }
                }
            } catch (RuntimeException ignored) {}
        }
        Map<String, String> hdrs = new LinkedHashMap<>();
        hdrs.put("Content-Type", "application/json; charset=utf-8");
        for (String[] item : toUpload) {
            try {
                JSONObject payload = new JSONObject()
                        .put("boxAsset", item[0])
                        .put("sha1", item[1])
                        .put("jpegB64", item[2]);
                byte[] enc = NoteBackup.encryptEnvelope(payload.toString().getBytes(StandardCharsets.UTF_8), envPwd)
                        .getBytes(StandardCharsets.UTF_8);
                HttpResponse resp = request("PUT", url + boxImageRemoteName(item[0]), u, p, hdrs, enc);
                if (resp.status >= 200 && resp.status < 300) {
                    synchronized (store) {
                        SQLiteDatabase db = store.rawDbForSyncLocked();
                        try (SQLiteStatement st = db.compileStatement("INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)")) {
                            st.bindString(1, item[3]);
                            st.bindString(2, item[1]);
                            st.executeInsert();
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    private static boolean downloadAndSavePeerBoxPhoto(DataStore store, String url, String u, String p,
                                                       String envPwd, JSONObject pi) {
        String box = pi.optString("boxAsset", "").trim();
        String expectedSha = pi.optString("sha1", "").trim();
        long rTs = pi.optLong("updatedAt", 0L);
        String author = trimMax(pi.optString("author", ""), 24);
        if (box.isEmpty() || expectedSha.isEmpty()) return false;
        try {
            HttpResponse get = request("GET", url + boxImageRemoteName(box), u, p, Collections.emptyMap(), null);
            if (get.status < 200 || get.status >= 300 || get.body.length == 0) return false;
            JSONObject env = new JSONObject(new String(get.body, StandardCharsets.UTF_8).trim());
            byte[] dec = NoteBackup.decryptEnvelope(env, envPwd);
            JSONObject obj = new JSONObject(new String(dec, StandardCharsets.UTF_8));
            String b64 = obj.optString("jpegB64", "");
            if (b64.isEmpty()) return false;
            byte[] bytes = Base64.getDecoder().decode(b64);
            String actualSha = DataStore.sha1Hex(bytes);
            if (!expectedSha.equals(actualSha)) return false;
            synchronized (store) {
                SQLiteDatabase db = store.rawDbForSyncLocked();
                try (SQLiteStatement st = db.compileStatement(
                        "INSERT OR REPLACE INTO box_photos(boxAsset,sha1,jpeg_b64,updatedAt,author) VALUES(?,?,?,?,?)")) {
                    st.bindString(1, box);
                    st.bindString(2, actualSha);
                    st.bindString(3, b64);
                    st.bindLong(4, rTs);
                    st.bindString(5, author);
                    st.executeInsert();
                }
                try (SQLiteStatement mst = db.compileStatement("INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)")) {
                    mst.bindString(1, "uploadedBoxImg:" + box.toLowerCase(Locale.ROOT));
                    mst.bindString(2, actualSha);
                    mst.executeInsert();
                }
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static int mergeRemoteFieldOverrides(SQLiteDatabase db, String datasetId, JSONArray ovs) throws JSONException {
        List<String> headerLabels = new ArrayList<>();
        try (Cursor hc = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{datasetId})) {
            if (!hc.moveToFirst()) return 0;
            JSONArray hArr = new JSONArray(hc.getString(0));
            for (int i = 0; i < hArr.length(); i++) headerLabels.add(hArr.optString(i, ""));
        }
        int accCol = CsvParser.findColumn(headerLabels, "account", "custno", "户号", "用户编号", "客户编号", "客户号", "用户号", "电力户号");
        int nameCol = CsvParser.findColumn(headerLabels, "户名", "custname", "用户名称", "客户名称", "用户名", "客户姓名", "用户姓名");
        int assetCol = CsvParser.findColumn(headerLabels, "asset", "资产号", "资产编号", "电表资产号", "表计资产号", "电能表资产号", "assetno", "assetnumber", "资产编码");
        int areaCol = CsvParser.findColumn(headerLabels, "台区", "台区名称", "tgname", "台区名", "供电台区");
        int stdCol = CsvParser.findStandardAreaColumn(headerLabels);
        int addrCol = CsvParser.findAddressColumn(headerLabels);
        int areaCodeCol = CsvParser.findAreaCodeColumn(headerLabels);
        int boxCol = CsvParser.findBoxAssetColumn(headerLabels);
        int rowCol = CsvParser.findBoxRowColumn(headerLabels);
        int colCol = CsvParser.findBoxColumnColumn(headerLabels);
        int phoneCol = -1;
        for (int i = 0; i < headerLabels.size(); i++) {
            String low = headerLabels.get(i).toLowerCase(Locale.ROOT);
            if (low.contains("手机") || low.contains("电话") || low.contains("联系")
                    || low.contains("phone") || low.contains("mobile") || low.contains("tel")) {
                phoneCol = i;
                break;
            }
        }

        int applied = 0;
        for (int i = 0; i < ovs.length(); i++) {
            JSONObject ov = ovs.optJSONObject(i);
            if (ov == null) continue;
            String aAcc = ov.optString("anchorAcc", "").trim();
            String aAss = ov.optString("anchorAss", "").trim();
            String key = ov.optString("colKey", "").trim();
            String newVal = ov.optString("newValue", "");
            String origVal = ov.optString("origValue", "");
            boolean reverted = ov.optBoolean("reverted", false);
            long rTs = ov.optLong("updatedAt", 0L);
            String author = trimMax(ov.optString("author", ""), 24);
            if (key.isEmpty() || rTs <= 0L) continue;

            Long recId = findAnchoredRecordId(db, datasetId, aAcc, aAss);
            if (recId == null) continue;

            long localTs = 0L;
            try (Cursor lc = db.rawQuery(
                    "SELECT updatedAt FROM field_overrides WHERE dataset_id=? AND record_id=? AND col_key=?",
                    new String[]{datasetId, String.valueOf(recId), key})) {
                if (lc.moveToFirst()) localTs = lc.getLong(0);
            }
            if (localTs >= rTs) continue;

            String acc, nm, ass, ar, ph, bx, br, bc, ac, sa, ad, rawStr;
            try (Cursor rc = db.rawQuery(
                    "SELECT account,name,asset,area,phone,boxAsset,boxRow,boxColumn,areaCode,standardArea,address,raw "
                            + "FROM records WHERE dataset_id=? AND id=?",
                    new String[]{datasetId, String.valueOf(recId)})) {
                if (!rc.moveToFirst()) continue;
                acc = rc.getString(0); nm = rc.getString(1); ass = rc.getString(2); ar = rc.getString(3);
                ph = rc.getString(4); bx = rc.getString(5); br = rc.getString(6); bc = rc.getString(7);
                ac = rc.getString(8); sa = rc.getString(9); ad = rc.getString(10); rawStr = rc.getString(11);
            }
            try (SQLiteStatement anc = db.compileStatement(
                    "INSERT OR IGNORE INTO record_anchors(dataset_id,record_id,orig_account,orig_asset) VALUES(?,?,?,?)")) {
                anc.bindString(1, datasetId);
                anc.bindLong(2, recId);
                anc.bindString(3, aAcc.isEmpty() ? acc : aAcc);
                anc.bindString(4, aAss.isEmpty() ? ass : aAss);
                anc.executeInsert();
            }

            JSONArray rawArr = new JSONArray(rawStr);
            String valToSet = reverted ? origVal : newVal;
            int targetRawCol = -1;
            if (key.startsWith("raw:")) {
                try { targetRawCol = Integer.parseInt(key.substring(4)); } catch (NumberFormatException ignored) {}
                if (targetRawCol < 0 || targetRawCol >= headerLabels.size()) continue;
                while (rawArr.length() <= targetRawCol) rawArr.put("");
                rawArr.put(targetRawCol, valToSet);
                if (targetRawCol == accCol) acc = CsvParser.normalizeIdentifier(valToSet);
                if (targetRawCol == nameCol) nm = valToSet;
                if (targetRawCol == assetCol) ass = CsvParser.normalizeIdentifier(valToSet);
                if (targetRawCol == areaCol) ar = valToSet;
                if (targetRawCol == stdCol) { sa = valToSet; if (areaCol < 0) ar = valToSet; }
                if (targetRawCol == addrCol) ad = valToSet;
                if (targetRawCol == areaCodeCol) ac = CsvParser.normalizeIdentifier(valToSet);
                if (targetRawCol == boxCol) bx = CsvParser.normalizeIdentifier(valToSet);
                if (targetRawCol == rowCol) br = valToSet;
                if (targetRawCol == colCol) bc = valToSet;
                if (targetRawCol == phoneCol) {
                    List<String> extracted = PhoneNumbers.extractAll(valToSet);
                    ph = extracted.isEmpty() ? valToSet.replaceAll("[^0-9+]", "") : extracted.get(0);
                }
            } else {
                switch (key) {
                    case "account": acc = CsvParser.normalizeIdentifier(valToSet); targetRawCol = accCol; break;
                    case "name": nm = valToSet; targetRawCol = nameCol; break;
                    case "asset": ass = CsvParser.normalizeIdentifier(valToSet); targetRawCol = assetCol; break;
                    case "area":
                        ar = valToSet; targetRawCol = areaCol >= 0 ? areaCol : stdCol;
                        if (areaCol < 0 && stdCol >= 0) sa = valToSet;
                        break;
                    case "phone":
                        List<String> extracted = PhoneNumbers.extractAll(valToSet);
                        ph = extracted.isEmpty() ? valToSet.replaceAll("[^0-9+]", "") : extracted.get(0);
                        targetRawCol = phoneCol;
                        break;
                    case "boxAsset": bx = CsvParser.normalizeIdentifier(valToSet); targetRawCol = boxCol; break;
                    case "boxRow": br = valToSet; targetRawCol = rowCol; break;
                    case "boxColumn": bc = valToSet; targetRawCol = colCol; break;
                    case "address": ad = valToSet; targetRawCol = addrCol; break;
                    default: continue;
                }
                if (targetRawCol >= 0 && targetRawCol < headerLabels.size()) {
                    while (rawArr.length() <= targetRawCol) rawArr.put("");
                    rawArr.put(targetRawCol, valToSet);
                }
            }

            String namePy = PinyinHelper.initials(nm);
            String areaForPy = !ar.trim().isEmpty() ? ar.trim() : sa.trim();
            String areaPy = PinyinHelper.initials(areaForPy);
            String tail5 = ass.trim().length() >= 5
                    ? ass.trim().substring(ass.trim().length() - 5).toLowerCase(Locale.ROOT)
                    : ass.trim().toLowerCase(Locale.ROOT);

            try (SQLiteStatement up = db.compileStatement(
                    "UPDATE records SET account=?,name=?,asset=?,area=?,phone=?,boxAsset=?,boxRow=?,boxColumn=?,"
                            + "areaCode=?,standardArea=?,address=?,namePinyin=?,areaPinyin=?,assetTail5=?,raw=? "
                            + "WHERE dataset_id=? AND id=?")) {
                up.bindString(1, acc); up.bindString(2, nm); up.bindString(3, ass); up.bindString(4, ar);
                up.bindString(5, ph); up.bindString(6, bx); up.bindString(7, br); up.bindString(8, bc);
                up.bindString(9, ac); up.bindString(10, sa); up.bindString(11, ad);
                up.bindString(12, namePy); up.bindString(13, areaPy); up.bindString(14, tail5);
                up.bindString(15, rawArr.toString());
                up.bindString(16, datasetId); up.bindLong(17, recId);
                up.executeUpdateDelete();
            }
            try (SQLiteStatement ovSt = db.compileStatement(
                    "INSERT OR REPLACE INTO field_overrides(dataset_id,record_id,anchor_acc,anchor_ass,col_key,col_index,orig_value,new_value,reverted,updatedAt,author) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
                ovSt.bindString(1, datasetId);
                ovSt.bindLong(2, recId);
                ovSt.bindString(3, aAcc);
                ovSt.bindString(4, aAss);
                ovSt.bindString(5, key);
                ovSt.bindLong(6, targetRawCol);
                ovSt.bindString(7, origVal);
                ovSt.bindString(8, valToSet);
                ovSt.bindLong(9, reverted ? 1 : 0);
                ovSt.bindLong(10, rTs);
                ovSt.bindString(11, author);
                ovSt.executeInsert();
            }
            applied++;
        }
        return applied;
    }

    private static Long findAnchoredRecordId(SQLiteDatabase db, String datasetId, String aAcc, String aAss) {
        if (!aAcc.isEmpty() && !aAss.isEmpty()) {
            try (Cursor c = db.rawQuery(
                    "SELECT record_id FROM record_anchors WHERE dataset_id=? AND orig_account=? COLLATE NOCASE AND orig_asset=? COLLATE NOCASE LIMIT 1",
                    new String[]{datasetId, aAcc, aAss})) {
                if (c.moveToFirst()) return c.getLong(0);
            }
        }
        if (!aAss.isEmpty()) {
            try (Cursor c = db.rawQuery(
                    "SELECT record_id FROM record_anchors WHERE dataset_id=? AND orig_asset=? COLLATE NOCASE LIMIT 1",
                    new String[]{datasetId, aAss})) {
                if (c.moveToFirst()) return c.getLong(0);
            }
        }
        if (!aAcc.isEmpty()) {
            try (Cursor c = db.rawQuery(
                    "SELECT record_id FROM record_anchors WHERE dataset_id=? AND orig_account=? COLLATE NOCASE LIMIT 1",
                    new String[]{datasetId, aAcc})) {
                if (c.moveToFirst()) return c.getLong(0);
            }
        }
        return resolveTargetRecordIdIndexed(db, datasetId, aAcc, aAss);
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
