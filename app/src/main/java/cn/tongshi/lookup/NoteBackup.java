package cn.tongshi.lookup;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Portable local notes/status backup and restore across devices or team members. */
public final class NoteBackup {
    private static final int MAX_JSON_BYTES = 16 * 1024 * 1024;

    private NoteBackup() {}

    public static void exportJson(SQLiteDatabase db, String datasetId, String datasetName, OutputStream out)
            throws IOException, JSONException {
        JSONArray items = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT r.account,r.asset,r.name,n.phone,n.remark,COALESCE(n.status,''),n.updatedAt "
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
                        .put("updatedAt", c.getLong(6)));
            }
        }
        JSONObject root = new JSONObject()
                .put("schema", "tongshi-notes-v1")
                .put("version", 1)
                .put("exportedAt", System.currentTimeMillis())
                .put("sourceDatabase", datasetName == null ? "" : datasetName)
                .put("items", items);
        out.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    public static JSONObject importJson(SQLiteDatabase db, String targetDatasetId, InputStream in, boolean overwrite)
            throws IOException, JSONException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        int total = 0, n;
        while ((n = in.read(chunk)) != -1) {
            total += n;
            if (total > MAX_JSON_BYTES) {
                throw new IOException("备注备份文件超过 16MB 限制。");
            }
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
        if (!"tongshi-notes-v1".equals(root.optString("schema")) || !root.has("items")) {
            throw new IOException("不是有效的电能表速查备注备份文件。");
        }
        JSONArray items = root.getJSONArray("items");

        Map<String, Long> byAccount = new HashMap<>();
        Map<String, Long> byAsset = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT id,account,asset FROM records WHERE dataset_id=?",
                new String[]{targetDatasetId})) {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String acc = c.getString(1).trim().toLowerCase(Locale.ROOT);
                String ass = c.getString(2).trim().toLowerCase(Locale.ROOT);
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

        int imported = 0, updated = 0, skipped = 0, unmatched = 0;
        long now = System.currentTimeMillis();
        db.beginTransaction();
        try {
            try (SQLiteStatement insert = db.compileStatement(
                    "INSERT OR REPLACE INTO notes(dataset_id,record_id,phone,remark,status,updatedAt) VALUES(?,?,?,?,?,?)")) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) continue;
                    String acc = item.optString("account", "").trim().toLowerCase(Locale.ROOT);
                    String ass = item.optString("asset", "").trim().toLowerCase(Locale.ROOT);
                    String phone = trimMax(item.optString("phone", ""), 40);
                    String remark = trimMax(item.optString("remark", ""), 500);
                    String status = normalizeStatus(item.optString("status", ""));
                    if (phone.isEmpty() && remark.isEmpty() && status.isEmpty()) continue;

                    Long targetId = !acc.isEmpty() ? byAccount.get(acc) : null;
                    if (targetId == null && !ass.isEmpty()) targetId = byAsset.get(ass);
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
                    insert.bindLong(6, now);
                    insert.executeInsert();
                    if (hadExisting) updated++;
                    else imported++;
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
                .put("noteCount", noteCount);
    }

    public static String normalizeStatus(String status) {
        if (status == null) return "";
        String s = status.trim().toLowerCase(Locale.ROOT);
        if ("ok".equals(s) || "issue".equals(s)) return s;
        return "";
    }

    private static String trimMax(String v, int max) {
        if (v == null) return "";
        String t = v.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
