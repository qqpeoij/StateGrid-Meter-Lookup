package cn.tongshi.lookup;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Portable local notes/status + box GPS backup and restore.
 * Supports optional AES-256-GCM password encryption (PBKDF2WithHmacSHA256, 100k iterations)
 * while staying 100% backward compatible with plaintext tongshi-notes-v1 backups.
 */
public final class NoteBackup {
    private static final int MAX_JSON_BYTES = 16 * 1024 * 1024;
    private static final int PBKDF2_ITERATIONS = 100_000;
    private static final String SCHEMA_PLAIN = "tongshi-notes-v1";
    private static final String SCHEMA_ENCRYPTED = "tongshi-notes-encrypted-v1";

    public static final class PasswordRequiredException extends IOException {
        public final boolean wrongPassword;
        public PasswordRequiredException(boolean wrongPassword) {
            super(wrongPassword ? "备份密码不正确，请重试。" : "此备注备份包已加密，请输入密码后导入。");
            this.wrongPassword = wrongPassword;
        }
    }

    private NoteBackup() {}

    public static void exportJson(SQLiteDatabase db, String datasetId, String datasetName, OutputStream out)
            throws IOException, JSONException {
        exportJson(db, datasetId, datasetName, out, null, true);
    }

    public static void exportJson(SQLiteDatabase db, String datasetId, String datasetName,
                                  OutputStream out, String password, boolean includeLocations)
            throws IOException, JSONException {
        JSONArray items = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT r.account,r.asset,r.name,n.phone,n.remark,COALESCE(n.status,''),n.updatedAt,COALESCE(n.author,'') "
                        + "FROM notes n JOIN records r ON r.dataset_id=n.dataset_id AND r.id=n.record_id "
                        + "WHERE n.dataset_id=? AND (n.remark<>'' OR n.phone<>'' OR COALESCE(n.status,'')<>'') "
                        + "ORDER BY r.id",
                new String[]{datasetId})) {
            while (c.moveToNext()) {
                items.put(new JSONObject()
                        .put("account", c.getString(0))
                        .put("asset", c.getString(1))
                        .put("name", c.getString(2))
                        .put("phone", c.getString(3))
                        .put("remark", c.getString(4))
                        .put("status", normalizeStatus(c.getString(5)))
                        .put("updatedAt", c.getLong(6))
                        .put("author", c.getString(7)));
            }
        }
        JSONObject root = new JSONObject()
                .put("schema", SCHEMA_PLAIN)
                .put("version", 3)
                .put("exportedAt", System.currentTimeMillis())
                .put("sourceDatabase", datasetName == null ? "" : datasetName)
                .put("items", items);
        if (includeLocations) {
            JSONArray locs = new JSONArray();
            try (Cursor c = db.rawQuery(
                    "SELECT boxAsset,lat,lng,accuracy,label,updatedAt,COALESCE(author,''),COALESCE(source,'') FROM box_locations ORDER BY updatedAt DESC",
                    null)) {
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
            } catch (RuntimeException ignored) {}
            if (locs.length() > 0) root.put("boxLocations", locs);
        }
        byte[] payload = root.toString(2).getBytes(StandardCharsets.UTF_8);
        String cleanPwd = password == null ? "" : password.trim();
        if (!cleanPwd.isEmpty()) {
            payload = encryptEnvelope(payload, cleanPwd).getBytes(StandardCharsets.UTF_8);
        }
        out.write(payload);
        out.flush();
    }

    public static JSONObject importJson(SQLiteDatabase db, String targetDatasetId, InputStream in, boolean overwrite)
            throws IOException, JSONException {
        return importJson(db, targetDatasetId, in, overwrite, null);
    }

    public static JSONObject importJson(SQLiteDatabase db, String targetDatasetId, InputStream in,
                                        boolean overwrite, String password)
            throws IOException, JSONException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        int total = 0, n;
        while ((n = in.read(chunk)) != -1) {
            total += n;
            if (total > MAX_JSON_BYTES) throw new IOException("备注备份文件超过 16MB 限制。");
            buf.write(chunk, 0, n);
        }
        String text = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim();
        if (text.startsWith("\uFEFF")) text = text.substring(1).trim();
        JSONObject root;
        try {
            root = new JSONObject(text);
        } catch (JSONException e) {
            throw new IOException("备份文件格式无效，请选择由本软件导出的 JSON 备注备份包。", e);
        }
        if (SCHEMA_ENCRYPTED.equals(root.optString("schema"))) {
            String cleanPwd = password == null ? "" : password.trim();
            if (cleanPwd.isEmpty()) throw new PasswordRequiredException(false);
            byte[] decrypted = decryptEnvelope(root, cleanPwd);
            try {
                root = new JSONObject(new String(decrypted, StandardCharsets.UTF_8));
            } catch (JSONException e) {
                throw new PasswordRequiredException(true);
            }
        }
        if (!SCHEMA_PLAIN.equals(root.optString("schema")) || !root.has("items")) {
            throw new IOException("不是有效的电能表速查备注备份文件。");
        }
        JSONArray items = root.getJSONArray("items");

        Map<String, Long> byComposite = new HashMap<>();
        Map<String, Long> byAccount = new HashMap<>();
        Map<String, Long> byAsset = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT id,account,asset FROM records WHERE dataset_id=?",
                new String[]{targetDatasetId})) {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String acc = c.getString(1).trim().toLowerCase(Locale.ROOT);
                String ass = c.getString(2).trim().toLowerCase(Locale.ROOT);
                if (!acc.isEmpty() && !ass.isEmpty()) byComposite.putIfAbsent(acc + '\u0001' + ass, id);
                if (!acc.isEmpty() && !byAccount.containsKey(acc)) byAccount.put(acc, id);
                if (!ass.isEmpty() && !byAsset.containsKey(ass)) byAsset.put(ass, id);
            }
        }

        Set<Long> existing = new HashSet<>();
        try (Cursor c = db.rawQuery(
                "SELECT record_id FROM notes WHERE dataset_id=? AND (remark<>'' OR phone<>'' OR COALESCE(status,'')<>'')",
                new String[]{targetDatasetId})) {
            while (c.moveToNext()) existing.add(c.getLong(0));
        }

        int imported = 0, updated = 0, skipped = 0, unmatched = 0, locationsImported = 0;
        long now = System.currentTimeMillis();
        db.beginTransaction();
        try {
            try (SQLiteStatement insert = db.compileStatement(
                    "INSERT OR REPLACE INTO notes(dataset_id,record_id,phone,remark,status,author,updatedAt) VALUES(?,?,?,?,?,?,?)")) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) continue;
                    String acc = item.optString("account", "").trim().toLowerCase(Locale.ROOT);
                    String ass = item.optString("asset", "").trim().toLowerCase(Locale.ROOT);
                    String phone = trimMax(item.optString("phone", ""), 40);
                    String remark = trimMax(item.optString("remark", ""), 500);
                    String status = normalizeStatus(item.optString("status", ""));
                    String author = trimMax(item.optString("author", ""), 24);
                    if (phone.isEmpty() && remark.isEmpty() && status.isEmpty()) continue;

                    Long targetId = (!acc.isEmpty() && !ass.isEmpty()) ? byComposite.get(acc + '\u0001' + ass) : null;
                    if (targetId == null && !ass.isEmpty()) targetId = byAsset.get(ass);
                    if (targetId == null && !acc.isEmpty()) targetId = byAccount.get(acc);
                    if (targetId == null) {
                        unmatched++;
                        continue;
                    }
                    boolean hadExisting = existing.contains(targetId);
                    if (hadExisting && !overwrite) {
                        skipped++;
                        continue;
                    }
                    existing.add(targetId);
                    insert.clearBindings();
                    insert.bindString(1, targetDatasetId);
                    insert.bindLong(2, targetId);
                    insert.bindString(3, phone);
                    insert.bindString(4, remark);
                    insert.bindString(5, status);
                    insert.bindString(6, author);
                    insert.bindLong(7, item.optLong("updatedAt", now));
                    insert.executeInsert();
                    if (hadExisting) updated++;
                    else imported++;
                }
            }
            JSONArray locs = root.optJSONArray("boxLocations");
            if (locs != null && locs.length() > 0) {
                try (SQLiteStatement locSt = db.compileStatement(
                        "INSERT OR REPLACE INTO box_locations(boxAsset,lat,lng,accuracy,label,author,updatedAt,source) VALUES(?,?,?,?,?,?,?,?)")) {
                    for (int i = 0; i < locs.length(); i++) {
                        JSONObject lo = locs.optJSONObject(i);
                        if (lo == null) continue;
                        String box = lo.optString("boxAsset", "").trim();
                        double lat = lo.optDouble("lat", Double.NaN);
                        double lng = lo.optDouble("lng", Double.NaN);
                        if (box.isEmpty() || Double.isNaN(lat) || Double.isNaN(lng)) continue;
                        if (Math.abs(lat) > 90 || Math.abs(lng) > 180) continue;
                        locSt.clearBindings();
                        locSt.bindString(1, box);
                        locSt.bindString(2, String.valueOf(lat));
                        locSt.bindString(3, String.valueOf(lng));
                        locSt.bindString(4, String.valueOf(lo.optDouble("accuracy", 0)));
                        locSt.bindString(5, trimMax(lo.optString("label", ""), 120));
                        locSt.bindString(6, trimMax(lo.optString("author", ""), 24));
                        locSt.bindLong(7, lo.optLong("updatedAt", now));
                        locSt.bindString(8, trimMax(lo.optString("source", ""), 16));
                        locSt.executeInsert();
                        locationsImported++;
                    }
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }

        long noteCount = 0;
        try (Cursor c = db.rawQuery(
                "SELECT COUNT(*) FROM notes WHERE dataset_id=? AND (remark<>'' OR phone<>'' OR COALESCE(status,'')<>'')",
                new String[]{targetDatasetId})) {
            if (c.moveToFirst()) noteCount = c.getLong(0);
        }
        return new JSONObject()
                .put("imported", imported)
                .put("updated", updated)
                .put("skipped", skipped)
                .put("unmatched", unmatched)
                .put("locationsImported", locationsImported)
                .put("noteCount", noteCount);
    }

    public static String encryptEnvelope(byte[] plaintext, String password) throws IOException, JSONException {
        try {
            byte[] salt = new byte[16];
            byte[] iv = new byte[12];
            SecureRandom rng = new SecureRandom();
            rng.nextBytes(salt);
            rng.nextBytes(iv);
            SecretKeySpec key = deriveKey(password, salt, PBKDF2_ITERATIONS);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(plaintext);
            return new JSONObject()
                    .put("schema", SCHEMA_ENCRYPTED)
                    .put("alg", "AES-256-GCM")
                    .put("iter", PBKDF2_ITERATIONS)
                    .put("salt", Base64.getEncoder().encodeToString(salt))
                    .put("iv", Base64.getEncoder().encodeToString(iv))
                    .put("data", Base64.getEncoder().encodeToString(ct))
                    .toString(2);
        } catch (JSONException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("备份包加密失败：" + e.getMessage(), e);
        }
    }

    public static byte[] decryptEnvelope(JSONObject env, String password) throws IOException {
        try {
            int iter = Math.max(10_000, Math.min(500_000, env.optInt("iter", PBKDF2_ITERATIONS)));
            byte[] salt = Base64.getDecoder().decode(env.getString("salt"));
            byte[] iv = Base64.getDecoder().decode(env.getString("iv"));
            byte[] ct = Base64.getDecoder().decode(env.getString("data"));
            SecretKeySpec key = deriveKey(password, salt, iter);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return cipher.doFinal(ct);
        } catch (Exception e) {
            throw new PasswordRequiredException(true);
        }
    }

    private static SecretKeySpec deriveKey(String password, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, 256);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] keyBytes = skf.generateSecret(spec).getEncoded();
            return new SecretKeySpec(keyBytes, "AES");
        } finally {
            spec.clearPassword();
        }
    }

    public static String normalizeStatus(String status) {
        if (status == null) return "";
        String s = status.trim().toLowerCase(Locale.ROOT);
        if ("ok".equals(s) || "issue".equals(s) || "replace".equals(s)
                || "fault".equals(s) || "unreachable".equals(s)) return s;
        return "";
    }

    public static boolean isIssueStatus(String status) {
        String s = normalizeStatus(status);
        return "issue".equals(s) || "replace".equals(s) || "fault".equals(s) || "unreachable".equals(s);
    }

    public static String statusLabel(String status) {
        String s = normalizeStatus(status);
        switch (s) {
            case "ok": return "已核实";
            case "replace": return "待换表";
            case "fault": return "表计故障";
            case "unreachable": return "用户失联";
            case "issue": return "待消缺";
            default: return "";
        }
    }

    private static String trimMax(String v, int max) {
        if (v == null) return "";
        String t = v.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
