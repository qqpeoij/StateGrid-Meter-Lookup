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
        Map<String, List<Entry>> oldMap = loadEntriesByAccount(db, oldDbId);
        Map<String, List<Entry>> newMap = loadEntriesByAccount(db, newDbId);

        DiffResult diff = new DiffResult(oldName, newName);
        for (Map.Entry<String, List<Entry>> en : newMap.entrySet()) {
            List<Entry> oldList = oldMap.get(en.getKey());
            List<Entry> newList = en.getValue();
            if (oldList == null || oldList.isEmpty()) {
                diff.added.addAll(newList);
            } else if (oldList.size() == 1 && newList.size() == 1) {
                Entry oldE = oldList.get(0), newE = newList.get(0);
                if (!oldE.asset.equalsIgnoreCase(newE.asset)) {
                    diff.meterChanged.add(new Entry[]{oldE, newE});
                }
                if (!oldE.phone.equals(newE.phone)) {
                    diff.phoneChanged.add(new Entry[]{oldE, newE});
                }
            } else {
                // Multi-meter account (一户多表): match identical assets first, then pair remaining as replacements.
                List<Entry> oldRem = new ArrayList<>();
                Map<String, Entry> newByAsset = new LinkedHashMap<>();
                for (Entry ne : newList) newByAsset.put(ne.asset.toLowerCase(Locale.ROOT), ne);
                for (Entry oe : oldList) {
                    String ak = oe.asset.toLowerCase(Locale.ROOT);
                    Entry matchedNew = newByAsset.remove(ak);
                    if (matchedNew != null) {
                        if (!oe.phone.equals(matchedNew.phone)) {
                            diff.phoneChanged.add(new Entry[]{oe, matchedNew});
                        }
                    } else {
                        oldRem.add(oe);
                    }
                }
                List<Entry> newRem = new ArrayList<>(newByAsset.values());
                int paired = Math.min(oldRem.size(), newRem.size());
                for (int i = 0; i < paired; i++) {
                    diff.meterChanged.add(new Entry[]{oldRem.get(i), newRem.get(i)});
                    if (!oldRem.get(i).phone.equals(newRem.get(i).phone)) {
                        diff.phoneChanged.add(new Entry[]{oldRem.get(i), newRem.get(i)});
                    }
                }
                for (int i = paired; i < newRem.size(); i++) diff.added.add(newRem.get(i));
                for (int i = paired; i < oldRem.size(); i++) diff.removed.add(oldRem.get(i));
            }
        }
        for (Map.Entry<String, List<Entry>> en : oldMap.entrySet()) {
            if (!newMap.containsKey(en.getKey())) {
                diff.removed.addAll(en.getValue());
            }
        }
        return diff;
    }

    private static String dbName(SQLiteDatabase db, String id) {
        try (Cursor c = db.rawQuery("SELECT name FROM datasets WHERE id=?", new String[]{id})) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    private static Map<String, List<Entry>> loadEntriesByAccount(SQLiteDatabase db, String datasetId) {
        Map<String, List<Entry>> map = new LinkedHashMap<>();
        try (Cursor c = db.rawQuery(
                "SELECT id,account,name,asset,phone,area FROM records WHERE dataset_id=? ORDER BY id",
                new String[]{datasetId})) {
            while (c.moveToNext()) {
                String acc = c.getString(1).trim().toLowerCase(Locale.ROOT);
                if (acc.isEmpty()) continue;
                List<Entry> list = map.get(acc);
                if (list == null) { list = new ArrayList<>(); map.put(acc, list); }
                list.add(new Entry(c.getLong(0), c.getString(1).trim(), c.getString(2).trim(),
                        c.getString(3).trim(), c.getString(4).trim(), c.getString(5).trim()));
            }
        }
        return map;
    }

    private static String excelSafeId(String value) {
        if (value == null || value.isEmpty() || value.startsWith("=\"")) return value == null ? "" : value;
        boolean allDigits = true;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < '0' || ch > '9') { allDigits = false; break; }
        }
        if (allDigits && ((value.length() > 1 && value.charAt(0) == '0') || value.length() >= 12)) {
            return "=\"" + value + "\"";
        }
        return value;
    }

    private static void writeRow(Writer writer, String[] cols) throws IOException {
        for (int i = 0; i < cols.length; i++) {
            if (i > 0) writer.write(',');
            String val = cols[i] == null ? "" : cols[i];
            if (i == 1 || i == 3 || i == 4) val = excelSafeId(val);
            writer.write('"');
            writer.write(val.replace("\"", "\"\""));
            writer.write('"');
        }
        writer.write("\r\n");
    }
}
