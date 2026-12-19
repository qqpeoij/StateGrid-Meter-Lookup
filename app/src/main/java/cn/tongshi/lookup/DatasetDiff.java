package cn.tongshi.lookup;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Compares two local datasets by account number to surface added/removed/meter-changed/phone-changed rows. */
public final class DatasetDiff {
    private static final int PREVIEW_LIMIT = 200;

    private static final class Entry {
        final long id;
        final String account, name, asset, phone, area;

        Entry(long id, String account, String name, String asset, String phone, String area) {
            this.id = id;
            this.account = account;
            this.name = name;
            this.asset = asset;
            this.phone = phone;
            this.area = area;
        }
    }

    private static final class DiffResult {
        final String oldName, newName;
        final List<Entry> added = new ArrayList<>();
        final List<Entry> removed = new ArrayList<>();
        final List<Entry[]> meterChanged = new ArrayList<>();
        final List<Entry[]> phoneChanged = new ArrayList<>();

        DiffResult(String oldName, String newName) {
            this.oldName = oldName;
            this.newName = newName;
        }
    }

    private DatasetDiff() {}

    public static JSONObject compare(SQLiteDatabase db, String oldDbId, String newDbId) throws JSONException {
        DiffResult diff = compute(db, oldDbId, newDbId);
        JSONArray addedArr = new JSONArray();
        for (int i = 0; i < diff.added.size() && i < PREVIEW_LIMIT; i++) {
            Entry e = diff.added.get(i);
            addedArr.put(new JSONObject().put("id", e.id).put("account", e.account).put("name", e.name)
                    .put("asset", e.asset).put("phone", e.phone).put("area", e.area));
        }
        JSONArray removedArr = new JSONArray();
        for (int i = 0; i < diff.removed.size() && i < PREVIEW_LIMIT; i++) {
            Entry e = diff.removed.get(i);
            removedArr.put(new JSONObject().put("id", e.id).put("account", e.account).put("name", e.name)
                    .put("asset", e.asset).put("phone", e.phone).put("area", e.area));
        }
        JSONArray meterArr = new JSONArray();
        for (int i = 0; i < diff.meterChanged.size() && i < PREVIEW_LIMIT; i++) {
            Entry oldE = diff.meterChanged.get(i)[0], newE = diff.meterChanged.get(i)[1];
            meterArr.put(new JSONObject().put("id", newE.id).put("account", newE.account).put("name", newE.name)
                    .put("oldAsset", oldE.asset).put("newAsset", newE.asset).put("area", newE.area));
        }
        JSONArray phoneArr = new JSONArray();
        for (int i = 0; i < diff.phoneChanged.size() && i < PREVIEW_LIMIT; i++) {
            Entry oldE = diff.phoneChanged.get(i)[0], newE = diff.phoneChanged.get(i)[1];
            phoneArr.put(new JSONObject().put("id", newE.id).put("account", newE.account).put("name", newE.name)
                    .put("oldPhone", oldE.phone).put("newPhone", newE.phone).put("area", newE.area));
        }
        return new JSONObject()
                .put("oldDatabaseId", oldDbId)
                .put("newDatabaseId", newDbId)
                .put("oldName", diff.oldName)
                .put("newName", diff.newName)
                .put("addedCount", diff.added.size())
                .put("removedCount", diff.removed.size())
                .put("meterChangedCount", diff.meterChanged.size())
                .put("phoneChangedCount", diff.phoneChanged.size())
                .put("added", addedArr)
                .put("removed", removedArr)
                .put("meterChanged", meterArr)
                .put("phoneChanged", phoneArr);
    }

    public static void exportDiffCsv(SQLiteDatabase db, String oldDbId, String newDbId, OutputStream out)
            throws IOException {
        DiffResult diff = compute(db, oldDbId, newDbId);
        Writer writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        writer.write('\uFEFF');
        writeRow(writer, new String[]{"变更类型", "户号", "户名", "旧电表资产号", "新电表资产号", "旧手机号", "新手机号", "台区"});
        for (Entry e : diff.added) {
            writeRow(writer, new String[]{"新增户", e.account, e.name, "", e.asset, "", e.phone, e.area});
        }
        for (Entry e : diff.removed) {
            writeRow(writer, new String[]{"减少/疑似销户", e.account, e.name, e.asset, "", e.phone, "", e.area});
        }
        for (Entry[] pair : diff.meterChanged) {
            writeRow(writer, new String[]{"换表变更", pair[1].account, pair[1].name, pair[0].asset, pair[1].asset, pair[0].phone, pair[1].phone, pair[1].area});
        }
        for (Entry[] pair : diff.phoneChanged) {
            writeRow(writer, new String[]{"电话变更", pair[1].account, pair[1].name, pair[0].asset, pair[1].asset, pair[0].phone, pair[1].phone, pair[1].area});
        }
        writer.flush();
    }

    private static DiffResult compute(SQLiteDatabase db, String oldDbId, String newDbId) {
        String oldName = dbName(db, oldDbId);
        String newName = dbName(db, newDbId);
        Map<String, Entry> oldMap = loadEntries(db, oldDbId);
        Map<String, Entry> newMap = loadEntries(db, newDbId);

        DiffResult diff = new DiffResult(oldName, newName);
        for (Map.Entry<String, Entry> en : newMap.entrySet()) {
            Entry oldE = oldMap.get(en.getKey());
            Entry newE = en.getValue();
            if (oldE == null) {
                diff.added.add(newE);
            } else {
                if (!oldE.asset.equalsIgnoreCase(newE.asset)) {
                    diff.meterChanged.add(new Entry[]{oldE, newE});
                }
                if (!oldE.phone.equals(newE.phone)) {
                    diff.phoneChanged.add(new Entry[]{oldE, newE});
                }
            }
        }
        for (Map.Entry<String, Entry> en : oldMap.entrySet()) {
            if (!newMap.containsKey(en.getKey())) {
                diff.removed.add(en.getValue());
            }
        }
        return diff;
    }

    private static String dbName(SQLiteDatabase db, String id) {
        try (Cursor c = db.rawQuery("SELECT name FROM datasets WHERE id=?", new String[]{id})) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    private static Map<String, Entry> loadEntries(SQLiteDatabase db, String datasetId) {
        Map<String, Entry> map = new LinkedHashMap<>();
        try (Cursor c = db.rawQuery(
                "SELECT id,account,name,asset,phone,area FROM records WHERE dataset_id=? ORDER BY id",
                new String[]{datasetId})) {
            while (c.moveToNext()) {
                String acc = c.getString(1).trim().toLowerCase(Locale.ROOT);
                if (acc.isEmpty()) continue;
                map.putIfAbsent(acc, new Entry(c.getLong(0), c.getString(1).trim(), c.getString(2).trim(),
                        c.getString(3).trim(), c.getString(4).trim(), c.getString(5).trim()));
            }
        }
        return map;
    }

    private static void writeRow(Writer writer, String[] cols) throws IOException {
        for (int i = 0; i < cols.length; i++) {
            if (i > 0) writer.write(',');
            writer.write('"');
            writer.write((cols[i] == null ? "" : cols[i]).replace("\"", "\"\""));
            writer.write('"');
        }
        writer.write("\r\n");
    }
}
