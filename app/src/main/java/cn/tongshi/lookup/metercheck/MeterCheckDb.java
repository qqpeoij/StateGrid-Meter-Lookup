package cn.tongshi.lookup.metercheck;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure local SQLite store (v2) adding:
 * - customer_name (户名/俗称) & box_asset_no (表箱号) & skip_reason (免扫原因)
 * - dedicated STATUS_SKIPPED (偏远免扫) never inflating real-scan MATCHED rate
 * - incremental import preview & progress-preserving upsert
 * - multi-district auto-split import
 * - meter-box grouping progress summary
 */
public final class MeterCheckDb extends SQLiteOpenHelper {
    private static final String DB_NAME = "metercheck-local.db";
    private static final int DB_VERSION = 4;

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_MATCHED = "MATCHED";
    public static final String STATUS_MISSING = "MISSING";
    public static final String STATUS_SKIPPED = "SKIPPED";

    public static final String MATCH_EXACT = "EXACT";
    public static final String MATCH_DUPLICATE = "DUPLICATE";
    public static final String MATCH_MANUAL = "MANUAL";
    public static final String MATCH_FUZZY_PENDING = "SUSPECT";
    public static final String MATCH_FUZZY_CONFIRMED = "FUZZY_CONFIRMED";
    public static final String MATCH_OTHER_DISTRICT = "OTHER_DISTRICT";
    public static final String MATCH_EXTRA = "EXTRA";

    private static volatile MeterCheckDb instance;
    private final Context appCtx;

    public static MeterCheckDb get(Context ctx) {
        if (instance == null) {
            synchronized (MeterCheckDb.class) {
                if (instance == null) instance = new MeterCheckDb(ctx.getApplicationContext());
            }
        }
        return instance;
    }

    private MeterCheckDb(Context ctx) {
        super(ctx, DB_NAME, null, DB_VERSION);
        this.appCtx = ctx;
    }

    @Override public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE districts ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "name TEXT NOT NULL,"
                + "note TEXT NOT NULL DEFAULT '',"
                + "prefix_override TEXT NOT NULL DEFAULT '',"
                + "created_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL"
                + ")");
        db.execSQL("CREATE TABLE meters ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "district_id INTEGER NOT NULL,"
                + "asset_no TEXT NOT NULL,"
                + "original_ocr_no TEXT NOT NULL DEFAULT '',"
                + "account_no TEXT NOT NULL DEFAULT '',"
                + "customer_name TEXT NOT NULL DEFAULT '',"
                + "address TEXT NOT NULL DEFAULT '',"
                + "box_asset_no TEXT NOT NULL DEFAULT '',"
                + "meter_phase TEXT NOT NULL DEFAULT '',"
                + "is_pv INTEGER NOT NULL DEFAULT 0,"
                + "status TEXT NOT NULL DEFAULT 'PENDING',"
                + "skip_reason TEXT NOT NULL DEFAULT '',"
                + "verify_method TEXT NOT NULL DEFAULT '',"
                + "tags_json TEXT NOT NULL DEFAULT '[]',"
                + "remark TEXT NOT NULL DEFAULT '',"
                + "ocr_crop_path TEXT NOT NULL DEFAULT '',"
                + "low_conf_indices TEXT NOT NULL DEFAULT '',"
                + "evidence_photos_json TEXT NOT NULL DEFAULT '[]',"
                + "extra_json TEXT NOT NULL DEFAULT '{}',"
                + "verified_at INTEGER NOT NULL DEFAULT 0,"
                + "created_at INTEGER NOT NULL,"
                + "FOREIGN KEY(district_id) REFERENCES districts(id) ON DELETE CASCADE"
                + ")");
        db.execSQL("CREATE INDEX idx_meters_dist_asset ON meters(district_id, asset_no)");
        db.execSQL("CREATE INDEX idx_meters_asset ON meters(asset_no)");
        db.execSQL("CREATE INDEX idx_meters_dist_status ON meters(district_id, status)");
        db.execSQL("CREATE INDEX idx_meters_dist_box ON meters(district_id, box_asset_no)");

        db.execSQL("CREATE TABLE scan_records ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "district_id INTEGER NOT NULL,"
                + "scanned_asset_no TEXT NOT NULL,"
                + "match_type TEXT NOT NULL,"
                + "matched_meter_id INTEGER NOT NULL DEFAULT 0,"
                + "source_district_id INTEGER NOT NULL DEFAULT 0,"
                + "source_district_name TEXT NOT NULL DEFAULT '',"
                + "source_account_no TEXT NOT NULL DEFAULT '',"
                + "source_address TEXT NOT NULL DEFAULT '',"
                + "tags_json TEXT NOT NULL DEFAULT '[]',"
                + "remark TEXT NOT NULL DEFAULT '',"
                + "evidence_photos_json TEXT NOT NULL DEFAULT '[]',"
                + "scanned_at INTEGER NOT NULL,"
                + "FOREIGN KEY(district_id) REFERENCES districts(id) ON DELETE CASCADE"
                + ")");
        db.execSQL("CREATE INDEX idx_scans_dist_type ON scan_records(district_id, match_type)");
        db.execSQL("CREATE INDEX idx_scans_dist_asset ON scan_records(district_id, scanned_asset_no)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            safeAddColumn(db, "meters", "customer_name", "TEXT NOT NULL DEFAULT ''");
            safeAddColumn(db, "meters", "box_asset_no", "TEXT NOT NULL DEFAULT ''");
            safeAddColumn(db, "meters", "skip_reason", "TEXT NOT NULL DEFAULT ''");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_meters_dist_box ON meters(district_id, box_asset_no)");
        }
        if (oldVersion < 3) {
            safeAddColumn(db, "meters", "meter_phase", "TEXT NOT NULL DEFAULT ''");
            safeAddColumn(db, "meters", "is_pv", "INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion < 4) {
            safeAddColumn(db, "meters", "extra_json", "TEXT NOT NULL DEFAULT '{}'");
            safeAddColumn(db, "districts", "prefix_override", "TEXT NOT NULL DEFAULT ''");
        }
    }

    private static void safeAddColumn(SQLiteDatabase db, String table, String col, String def) {
        Set<String> cols = new HashSet<>();
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (c.moveToNext()) cols.add(c.getString(1));
        }
        if (!cols.contains(col)) {
            db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + col + " " + def);
        }
    }

    // ==================== DISTRICTS ====================

    public long createDistrict(String name, String note) {
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("name", name == null ? "" : name.trim());
        cv.put("note", note == null ? "" : note.trim());
        cv.put("created_at", now);
        cv.put("updated_at", now);
        return getWritableDatabase().insert("districts", null, cv);
    }

    public long findOrCreateDistrict(String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) clean = "未命名台区";
        try (Cursor c = getReadableDatabase().rawQuery("SELECT id FROM districts WHERE name=? LIMIT 1", new String[]{clean})) {
            if (c.moveToFirst()) return c.getLong(0);
        }
        return createDistrict(clean, "由表格批量拆分创建");
    }

    public void renameDistrict(long id, String name, String note) {
        ContentValues cv = new ContentValues();
        cv.put("name", name == null ? "" : name.trim());
        cv.put("note", note == null ? "" : note.trim());
        cv.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update("districts", cv, "id=?", new String[]{String.valueOf(id)});
    }

    public String getDistrictName(long id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT name FROM districts WHERE id=?", new String[]{String.valueOf(id)})) {
            if (c.moveToFirst()) return c.getString(0);
        }
        return "";
    }

    public String getDistrictPrefixes(long id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT prefix_override FROM districts WHERE id=?", new String[]{String.valueOf(id)})) {
            if (c.moveToFirst()) return c.getString(0) == null ? "" : c.getString(0).trim();
        } catch (Exception ignored) {}
        return "";
    }

    public void setDistrictPrefixes(long id, String prefixes) {
        ContentValues cv = new ContentValues();
        cv.put("prefix_override", prefixes == null ? "" : prefixes.trim());
        cv.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update("districts", cv, "id=?", new String[]{String.valueOf(id)});
    }

    /** Infers the dominant 12/10/8/6-digit asset prefix(es) of a district for one-tap whitelist filling. */
    public String autoDetectDistrictPrefix(long districtId) {
        List<String> all = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT asset_no FROM meters WHERE district_id=?", new String[]{String.valueOf(districtId)})) {
            while (c.moveToNext()) all.add(c.getString(0));
        }
        AssetNoRules.BatchPrefixReport rep = AssetNoRules.analyzeBatchPrefixes(all);
        return rep.dominantPrefix == null ? "" : rep.dominantPrefix;
    }

    /** Returns sorted unique extra_json column names present in a district (or across all districts if id<=0). */
    public JSONArray getDistrictExtraColumns(long districtId) {
        java.util.LinkedHashSet<String> cols = new java.util.LinkedHashSet<>();
        String sql = districtId > 0
                ? "SELECT extra_json FROM meters WHERE district_id=? AND extra_json!='{}' LIMIT 80"
                : "SELECT extra_json FROM meters WHERE extra_json!='{}' LIMIT 120";
        String[] args = districtId > 0 ? new String[]{String.valueOf(districtId)} : null;
        try (Cursor c = getReadableDatabase().rawQuery(sql, args)) {
            while (c.moveToNext()) {
                String raw = c.getString(0);
                if (raw == null || raw.isEmpty() || "{}".equals(raw)) continue;
                try {
                    JSONObject obj = new JSONObject(raw);
                    java.util.Iterator<String> it = obj.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        if (k != null && !k.trim().isEmpty()) cols.add(k.trim());
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        JSONArray out = new JSONArray();
        for (String k : cols) out.put(k);
        return out;
    }

    public JSONObject getPhotoStats() {
        File dir = new File(appCtx.getFilesDir(), "mc-photos");
        int count = 0;
        long bytes = 0L;
        if (dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile()) { count++; bytes += f.length(); }
                }
            }
        }
        JSONObject o = new JSONObject();
        try { o.put("count", count); o.put("bytes", bytes); } catch (Exception ignored) {}
        return o;
    }

    public int cleanupAllPhotos() {
        File dir = new File(appCtx.getFilesDir(), "mc-photos");
        int removed = 0;
        if (dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.delete()) removed++;
                }
            }
        }
        ContentValues cv = new ContentValues();
        cv.put("evidence_photos_json", "[]");
        getWritableDatabase().update("meters", cv, null, null);
        getWritableDatabase().update("scan_records", cv, null, null);
        return removed;
    }

    public JSONArray listDistricts() {
        JSONArray arr = new JSONArray();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery("SELECT id,name,note,prefix_override,created_at,updated_at FROM districts ORDER BY updated_at DESC, id DESC", null)) {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                JSONObject o = new JSONObject();
                try {
                    o.put("id", id);
                    o.put("name", c.getString(1));
                    o.put("note", c.getString(2));
                    o.put("prefixOverride", c.getString(3) == null ? "" : c.getString(3));
                    o.put("createdAt", c.getLong(4));
                    o.put("updatedAt", c.getLong(5));
                    o.put("stats", getDistrictStats(id));
                } catch (Exception ignored) {}
                arr.put(o);
            }
        }
        return arr;
    }

    public JSONObject getDistrictStats(long districtId) {
        SQLiteDatabase db = getReadableDatabase();
        int total = 0, matched = 0, skipped = 0, pending = 0, missing = 0;
        try (Cursor c = db.rawQuery(
                "SELECT status, COUNT(*) FROM meters WHERE district_id=? GROUP BY status",
                new String[]{String.valueOf(districtId)})) {
            while (c.moveToNext()) {
                String st = c.getString(0);
                int cnt = c.getInt(1);
                total += cnt;
                if (STATUS_MATCHED.equals(st)) matched += cnt;
                else if (STATUS_SKIPPED.equals(st)) skipped += cnt;
                else if (STATUS_MISSING.equals(st)) missing += cnt;
                else pending += cnt;
            }
        }
        int suspect = 0, otherDistrict = 0, extra = 0;
        try (Cursor c = db.rawQuery(
                "SELECT match_type, COUNT(DISTINCT scanned_asset_no) FROM scan_records WHERE district_id=? GROUP BY match_type",
                new String[]{String.valueOf(districtId)})) {
            while (c.moveToNext()) {
                String mt = c.getString(0);
                int cnt = c.getInt(1);
                if (MATCH_FUZZY_PENDING.equals(mt)) suspect += cnt;
                else if (MATCH_OTHER_DISTRICT.equals(mt)) otherDistrict += cnt;
                else if (MATCH_EXTRA.equals(mt)) extra += cnt;
            }
        }
        int boxCount = 0;
        try (Cursor c = db.rawQuery(
                "SELECT COUNT(DISTINCT box_asset_no) FROM meters WHERE district_id=? AND box_asset_no!=''",
                new String[]{String.valueOf(districtId)})) {
            if (c.moveToFirst()) boxCount = c.getInt(0);
        }
        int singleTotal = 0, threeTotal = 0, pvTotal = 0;
        int unvSingle = 0, unvThree = 0, unvPv = 0;
        try (Cursor c = db.rawQuery(
                "SELECT meter_phase, is_pv, status, COUNT(*) FROM meters WHERE district_id=? GROUP BY meter_phase, is_pv, status",
                new String[]{String.valueOf(districtId)})) {
            while (c.moveToNext()) {
                String ph = c.getString(0);
                boolean pv = c.getInt(1) == 1;
                String st = c.getString(2);
                int cnt = c.getInt(3);
                boolean isUnv = STATUS_PENDING.equals(st) || STATUS_MISSING.equals(st);
                if ("SINGLE".equals(ph)) { singleTotal += cnt; if (isUnv) unvSingle += cnt; }
                else if ("THREE".equals(ph)) { threeTotal += cnt; if (isUnv) unvThree += cnt; }
                if (pv) { pvTotal += cnt; if (isUnv) unvPv += cnt; }
            }
        }
        JSONObject o = new JSONObject();
        try {
            o.put("total", total);
            o.put("matched", matched);
            o.put("skipped", skipped);
            o.put("pending", pending);
            o.put("missing", missing);
            o.put("unverified", pending + missing);
            o.put("suspect", suspect);
            o.put("otherDistrict", otherDistrict);
            o.put("extra", extra);
            o.put("extraTotal", otherDistrict + extra);
            o.put("boxCount", boxCount);
            o.put("singleTotal", singleTotal);
            o.put("threeTotal", threeTotal);
            o.put("pvTotal", pvTotal);
            o.put("unvSingle", unvSingle);
            o.put("unvThree", unvThree);
            o.put("unvPv", unvPv);
        } catch (Exception ignored) {}
        return o;
    }

    public void touchDistrict(long districtId) {
        ContentValues cv = new ContentValues();
        cv.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update("districts", cv, "id=?", new String[]{String.valueOf(districtId)});
    }

    public void deleteDistrict(long districtId) {
        List<String> filesToDelete = new ArrayList<>();
        SQLiteDatabase db = getWritableDatabase();
        try (Cursor c = db.rawQuery("SELECT ocr_crop_path, evidence_photos_json FROM meters WHERE district_id=?",
                new String[]{String.valueOf(districtId)})) {
            while (c.moveToNext()) {
                String crop = c.getString(0);
                if (crop != null && !crop.isEmpty()) filesToDelete.add("crops/" + crop);
                addJsonFiles(filesToDelete, "photos/", c.getString(1));
            }
        }
        try (Cursor c = db.rawQuery("SELECT evidence_photos_json FROM scan_records WHERE district_id=?",
                new String[]{String.valueOf(districtId)})) {
            while (c.moveToNext()) addJsonFiles(filesToDelete, "photos/", c.getString(0));
        }
        db.delete("districts", "id=?", new String[]{String.valueOf(districtId)});
        deletePrivateFiles(filesToDelete);
    }

    public void wipeAllData() {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("scan_records", null, null);
            db.delete("meters", null, null);
            db.delete("districts", null, null);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        deleteDirContents(new File(appCtx.getFilesDir(), "mc-crops"));
        deleteDirContents(new File(appCtx.getFilesDir(), "mc-photos"));
        deleteDirContents(new File(appCtx.getFilesDir(), "exports"));
        deleteDirContents(new File(appCtx.getCacheDir(), "tmp-camera"));
    }

    // ==================== IMPORT & INCREMENTAL DIFF ====================

    /** Previews how incoming rows compare with an existing district BEFORE writing to DB. */
    public JSONObject previewIncrementalImport(long districtId, JSONArray rows) {
        Map<String, String> existing = new HashMap<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT asset_no, status FROM meters WHERE district_id=?",
                new String[]{String.valueOf(districtId)})) {
            while (c.moveToNext()) existing.put(c.getString(0), c.getString(1));
        }
        Set<String> incomingSet = new HashSet<>();
        int added = 0, existingKeep = 0, matchedKeep = 0;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null) continue;
            String asset = AssetNoRules.stripWhitespaceAndFullWidth(r.optString("assetNo", ""));
            if (asset.isEmpty() || !incomingSet.add(asset)) continue;
            if (existing.containsKey(asset)) {
                existingKeep++;
                if (STATUS_MATCHED.equals(existing.get(asset)) || STATUS_SKIPPED.equals(existing.get(asset))) {
                    matchedKeep++;
                }
            } else {
                added++;
            }
        }
        int notInNew = 0;
        for (String old : existing.keySet()) {
            if (!incomingSet.contains(old)) notInNew++;
        }
        JSONObject out = new JSONObject();
        try {
            out.put("existingTotal", existing.size());
            out.put("incomingUnique", incomingSet.size());
            out.put("added", added);
            out.put("updatedKeepProgress", existingKeep);
            out.put("preservedDone", matchedKeep);
            out.put("notInNew", notInNew);
        } catch (Exception ignored) {}
        return out;
    }

    /** Progress-preserving upsert: existing MATCHED/SKIPPED/MISSING statuses, tags, remarks & photos stay intact! */
    public JSONObject importMeters(long districtId, JSONArray rows) {
        SQLiteDatabase db = getWritableDatabase();
        int inserted = 0, updated = 0, skipped = 0;
        long now = System.currentTimeMillis();
        Map<String, Long> existing = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT id, asset_no FROM meters WHERE district_id=?", new String[]{String.valueOf(districtId)})) {
            while (c.moveToNext()) existing.put(c.getString(1), c.getLong(0));
        }

        db.beginTransaction();
        try {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r == null) continue;
                String asset = AssetNoRules.stripWhitespaceAndFullWidth(r.optString("assetNo", ""));
                if (asset.isEmpty()) { skipped++; continue; }
                String account = r.optString("accountNo", "").trim();
                String custName = r.optString("customerName", "").trim();
                String address = r.optString("address", "").trim();
                String boxNo = AssetNoRules.stripWhitespaceAndFullWidth(r.optString("boxAssetNo", ""));
                String phase = r.optString("meterPhase", "").trim();
                boolean isPv = r.optBoolean("isPv", false);
                String cropPath = r.optString("cropPath", "").trim();
                String lowConf = r.optString("lowConfIndices", "").trim();
                String origOcr = r.optString("originalOcrNo", "").trim();
                String extraJson = r.optString("extraJson", "").trim();
                if (extraJson.isEmpty()) extraJson = "{}";

                Long prevId = existing.get(asset);
                if (prevId != null) {
                    // Only enrich metadata; NEVER overwrite status/tags/remark/photos/verified_at!
                    ContentValues cv = new ContentValues();
                    if (!account.isEmpty()) cv.put("account_no", account);
                    if (!custName.isEmpty()) cv.put("customer_name", custName);
                    if (!address.isEmpty()) cv.put("address", address);
                    if (!boxNo.isEmpty()) cv.put("box_asset_no", boxNo);
                    if (!phase.isEmpty()) cv.put("meter_phase", phase);
                    if (isPv) cv.put("is_pv", 1);
                    if (!cropPath.isEmpty()) cv.put("ocr_crop_path", cropPath);
                    if (!lowConf.isEmpty()) cv.put("low_conf_indices", lowConf);
                    if (!"{}".equals(extraJson)) cv.put("extra_json", extraJson);
                    if (cv.size() > 0) {
                        db.update("meters", cv, "id=?", new String[]{String.valueOf(prevId)});
                        updated++;
                    } else {
                        skipped++;
                    }
                    continue;
                }
                ContentValues cv = new ContentValues();
                cv.put("district_id", districtId);
                cv.put("asset_no", asset);
                cv.put("original_ocr_no", origOcr.isEmpty() ? asset : origOcr);
                cv.put("account_no", account);
                cv.put("customer_name", custName);
                cv.put("address", address);
                cv.put("box_asset_no", boxNo);
                cv.put("meter_phase", phase);
                cv.put("is_pv", isPv ? 1 : 0);
                cv.put("status", STATUS_PENDING);
                cv.put("ocr_crop_path", cropPath);
                cv.put("low_conf_indices", lowConf);
                cv.put("extra_json", extraJson);
                cv.put("created_at", now);
                long newId = db.insert("meters", null, cv);
                existing.put(asset, newId);
                inserted++;
            }
            ContentValues dcv = new ContentValues();
            dcv.put("updated_at", now);
            db.update("districts", dcv, "id=?", new String[]{String.valueOf(districtId)});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        JSONObject out = new JSONObject();
        try {
            out.put("inserted", inserted);
            out.put("updated", updated);
            out.put("skipped", skipped);
        } catch (Exception ignored) {}
        return out;
    }

    /** Auto-splits incoming rows containing `districtName` into separate district tasks in one tap! */
    public JSONObject importSplitByDistrict(JSONArray rows, String fallbackDistrictName) {
        Map<String, JSONArray> grouped = new LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null) continue;
            String dName = r.optString("districtName", "").trim();
            if (dName.isEmpty()) dName = (fallbackDistrictName == null || fallbackDistrictName.trim().isEmpty()) ? "未命名台区" : fallbackDistrictName.trim();
            JSONArray bucket = grouped.get(dName);
            if (bucket == null) { bucket = new JSONArray(); grouped.put(dName, bucket); }
            bucket.put(r);
        }
        int totalInserted = 0, totalUpdated = 0;
        long firstDistId = -1L;
        String firstDistName = "";
        for (Map.Entry<String, JSONArray> e : grouped.entrySet()) {
            long did = findOrCreateDistrict(e.getKey());
            if (firstDistId < 0) { firstDistId = did; firstDistName = e.getKey(); }
            JSONObject res = importMeters(did, e.getValue());
            totalInserted += res.optInt("inserted");
            totalUpdated += res.optInt("updated");
        }
        JSONObject out = new JSONObject();
        try {
            out.put("districtCount", grouped.size());
            out.put("inserted", totalInserted);
            out.put("updated", totalUpdated);
            out.put("firstDistrictId", firstDistId);
            out.put("firstDistrictName", firstDistName);
        } catch (Exception ignored) {}
        return out;
    }

    // ==================== 3-TIER SCAN MATCHING ====================

    public JSONObject verifyScan(long districtId, String rawInput, int fuzzyDist, boolean persistUnmatched) {
        String asset = AssetNoRules.extractBarcodeAssetNo(rawInput);
        long now = System.currentTimeMillis();
        JSONObject res = new JSONObject();
        SQLiteDatabase db = getWritableDatabase();
        try {
            res.put("scannedAssetNo", asset);
            res.put("rawInput", rawInput == null ? "" : rawInput);
            res.put("validLength", AssetNoRules.isValidAssetNo(asset));
            if (asset.isEmpty()) {
                res.put("resultType", "INVALID");
                res.put("message", "未识别到有效条码内容");
                return res;
            }

            // Tier 1: exact match (note: SKIPPED meters automatically promote to MATCHED when scanned!)
            try (Cursor c = db.rawQuery(
                    "SELECT id,status,account_no,customer_name,address,box_asset_no,meter_phase,is_pv,extra_json,verified_at "
                            + "FROM meters WHERE district_id=? AND asset_no=? LIMIT 1",
                    new String[]{String.valueOf(districtId), asset})) {
                if (c.moveToFirst()) {
                    long mid = c.getLong(0);
                    String status = c.getString(1);
                    String account = c.getString(2);
                    String custName = c.getString(3);
                    String address = c.getString(4);
                    String boxNo = c.getString(5);
                    String phase = c.getString(6);
                    boolean isPv = c.getInt(7) == 1;
                    String extraJson = c.getString(8);
                    long prevTime = c.getLong(9);
                    res.put("boxAssetNo", boxNo == null ? "" : boxNo);
                    res.put("meterPhase", phase);
                    res.put("isPv", isPv);
                    res.put("extraJson", extraJson == null ? "{}" : extraJson);
                    if (STATUS_MATCHED.equals(status)) {
                        res.put("resultType", MATCH_DUPLICATE);
                        res.put("meterId", mid);
                        res.put("accountNo", account);
                        res.put("customerName", custName);
                        res.put("address", address);
                        res.put("prevVerifiedAt", prevTime);
                        res.put("message", "该表已核对过");
                        return res;
                    }
                    boolean wasSkipped = STATUS_SKIPPED.equals(status);
                    ContentValues cv = new ContentValues();
                    cv.put("status", STATUS_MATCHED);
                    cv.put("skip_reason", "");
                    cv.put("verify_method", "SCAN");
                    cv.put("verified_at", now);
                    db.update("meters", cv, "id=?", new String[]{String.valueOf(mid)});
                    db.delete("scan_records", "district_id=? AND match_type=? AND scanned_asset_no=?",
                            new String[]{String.valueOf(districtId), MATCH_FUZZY_PENDING, asset});
                    insertScanRecord(db, districtId, asset, MATCH_EXACT, mid, 0, "", "", "", now);
                    touchDistrict(districtId);
                    res.put("resultType", MATCH_EXACT);
                    res.put("meterId", mid);
                    res.put("accountNo", account);
                    res.put("customerName", custName);
                    res.put("address", address);
                    res.put("message", wasSkipped ? "本台区 · 已由免扫转为实扫核对" : "本台区 · 核对成功");
                    return res;
                }
            }

            // Tier 2: fuzzy match against non-MATCHED meters (includes PENDING, MISSING, SKIPPED)
            if (fuzzyDist > 0) {
                List<AssetNoRules.MeterLite> unverified = new ArrayList<>();
                Map<Long, String> cropMap = new HashMap<>();
                try (Cursor c = db.rawQuery(
                        "SELECT id,asset_no,account_no,address,ocr_crop_path FROM meters "
                                + "WHERE district_id=? AND status!=?",
                        new String[]{String.valueOf(districtId), STATUS_MATCHED})) {
                    while (c.moveToNext()) {
                        long mid = c.getLong(0);
                        unverified.add(new AssetNoRules.MeterLite(mid, c.getString(1), c.getString(2), c.getString(3)));
                        cropMap.put(mid, c.getString(4));
                    }
                }
                List<AssetNoRules.FuzzyCandidate> cands = AssetNoRules.findFuzzyCandidates(asset, unverified, fuzzyDist);
                if (!cands.isEmpty()) {
                    JSONArray candArr = new JSONArray();
                    for (AssetNoRules.FuzzyCandidate fc : cands) {
                        JSONObject co = new JSONObject();
                        co.put("meterId", fc.meterId);
                        co.put("assetNo", fc.assetNo);
                        co.put("accountNo", fc.accountNo);
                        co.put("address", fc.address);
                        co.put("distance", fc.distance);
                        co.put("diffPositions", AssetNoRules.joinInts(fc.diffPositions));
                        String cp = cropMap.get(fc.meterId);
                        co.put("cropPath", cp == null ? "" : cp);
                        candArr.put(co);
                    }
                    if (persistUnmatched) {
                        upsertScanRecord(db, districtId, asset, MATCH_FUZZY_PENDING, cands.get(0).meterId,
                                0, "", "", "", now);
                        touchDistrict(districtId);
                    }
                    res.put("resultType", MATCH_FUZZY_PENDING);
                    res.put("candidates", candArr);
                    res.put("message", "疑似 OCR 误差，请核对原图切片");
                    return res;
                }
            }

            // Tier 3: cross-district reverse lookup
            try (Cursor c = db.rawQuery(
                    "SELECT m.district_id, d.name, m.account_no, m.address "
                            + "FROM meters m INNER JOIN districts d ON m.district_id=d.id "
                            + "WHERE m.district_id!=? AND m.asset_no=? LIMIT 1",
                    new String[]{String.valueOf(districtId), asset})) {
                if (c.moveToFirst()) {
                    long srcDistId = c.getLong(0);
                    String srcDistName = c.getString(1);
                    String srcAcc = c.getString(2);
                    String srcAddr = c.getString(3);
                    if (persistUnmatched) {
                        upsertScanRecord(db, districtId, asset, MATCH_OTHER_DISTRICT, 0,
                                srcDistId, srcDistName, srcAcc, srcAddr, now);
                        touchDistrict(districtId);
                    }
                    res.put("resultType", MATCH_OTHER_DISTRICT);
                    res.put("sourceDistrictId", srcDistId);
                    res.put("sourceDistrictName", srcDistName);
                    res.put("sourceAccountNo", srcAcc);
                    res.put("sourceAddress", srcAddr);
                    res.put("message", "串台区 · 属【" + srcDistName + "】");
                    return res;
                }
            }

            if (persistUnmatched) {
                upsertScanRecord(db, districtId, asset, MATCH_EXTRA, 0, 0, "", "", "", now);
                touchDistrict(districtId);
            }
            res.put("resultType", MATCH_EXTRA);
            res.put("message", "不在本台区（多出/盘盈）");
            return res;
        } catch (Exception e) {
            try { res.put("resultType", "ERROR"); res.put("message", e.getMessage()); } catch (Exception ignored) {}
            return res;
        }
    }

    public JSONObject confirmFuzzyMatch(long districtId, String scannedAssetNo, long meterId) {
        long now = System.currentTimeMillis();
        String asset = AssetNoRules.extractBarcodeAssetNo(scannedAssetNo);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String prevNo = "";
            try (Cursor c = db.rawQuery("SELECT asset_no, original_ocr_no FROM meters WHERE id=? AND district_id=?",
                    new String[]{String.valueOf(meterId), String.valueOf(districtId)})) {
                if (c.moveToFirst()) prevNo = c.getString(1).isEmpty() ? c.getString(0) : c.getString(1);
            }
            ContentValues cv = new ContentValues();
            cv.put("asset_no", asset);
            cv.put("original_ocr_no", prevNo);
            cv.put("status", STATUS_MATCHED);
            cv.put("skip_reason", "");
            cv.put("verify_method", "FUZZY_CONFIRMED");
            cv.put("verified_at", now);
            db.update("meters", cv, "id=? AND district_id=?", new String[]{String.valueOf(meterId), String.valueOf(districtId)});
            db.delete("scan_records", "district_id=? AND scanned_asset_no=? AND match_type=?",
                    new String[]{String.valueOf(districtId), asset, MATCH_FUZZY_PENDING});
            insertScanRecord(db, districtId, asset, MATCH_FUZZY_CONFIRMED, meterId, 0, "", "", "", now);
            touchDistrict(districtId);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return getDistrictStats(districtId);
    }

    public JSONObject rejectFuzzyMatch(long districtId, String scannedAssetNo) {
        String asset = AssetNoRules.extractBarcodeAssetNo(scannedAssetNo);
        SQLiteDatabase db = getWritableDatabase();
        db.delete("scan_records", "district_id=? AND scanned_asset_no=? AND match_type=?",
                new String[]{String.valueOf(districtId), asset, MATCH_FUZZY_PENDING});
        return verifyScan(districtId, asset, 0, true);
    }

    public void manualVerifyMeter(long districtId, long meterId, String tagIfDamaged) {
        long now = System.currentTimeMillis();
        SQLiteDatabase db = getWritableDatabase();
        String asset = "";
        JSONArray tags = new JSONArray();
        try (Cursor c = db.rawQuery("SELECT asset_no, tags_json FROM meters WHERE id=? AND district_id=?",
                new String[]{String.valueOf(meterId), String.valueOf(districtId)})) {
            if (c.moveToFirst()) {
                asset = c.getString(0);
                try { tags = new JSONArray(c.getString(1)); } catch (Exception ignored) {}
            }
        }
        if (tagIfDamaged != null && !tagIfDamaged.trim().isEmpty()) {
            boolean exists = false;
            for (int i = 0; i < tags.length(); i++) if (tagIfDamaged.equals(tags.optString(i))) exists = true;
            if (!exists) tags.put(tagIfDamaged.trim());
        }
        ContentValues cv = new ContentValues();
        cv.put("status", STATUS_MATCHED);
        cv.put("skip_reason", "");
        cv.put("verify_method", "MANUAL");
        cv.put("tags_json", tags.toString());
        cv.put("verified_at", now);
        db.update("meters", cv, "id=? AND district_id=?", new String[]{String.valueOf(meterId), String.valueOf(districtId)});
        if (!asset.isEmpty()) insertScanRecord(db, districtId, asset, MATCH_MANUAL, meterId, 0, "", "", "", now);
        touchDistrict(districtId);
    }

    /** Marks one or many meters as SKIPPED (偏远免扫/未赴现场) with reason & optional remark. */
    public int batchSkipMeters(long districtId, JSONArray meterIds, String reason, String remark) {
        if (meterIds == null || meterIds.length() == 0) return 0;
        SQLiteDatabase db = getWritableDatabase();
        int updated = 0;
        db.beginTransaction();
        try {
            for (int i = 0; i < meterIds.length(); i++) {
                long mid = meterIds.optLong(i, -1L);
                if (mid <= 0) continue;
                ContentValues cv = new ContentValues();
                cv.put("status", STATUS_SKIPPED);
                cv.put("skip_reason", reason == null || reason.trim().isEmpty() ? "偏远未去" : reason.trim());
                if (remark != null && !remark.trim().isEmpty()) cv.put("remark", remark.trim());
                cv.put("verified_at", 0L);
                updated += db.update("meters", cv, "id=? AND district_id=?",
                        new String[]{String.valueOf(mid), String.valueOf(districtId)});
            }
            touchDistrict(districtId);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return updated;
    }

    /** Reverts batch-skipped meters back to UNVERIFIED (used by v4.1 Sonner Undo toast). */
    public int batchUnskipMeters(long districtId, JSONArray meterIds) {
        if (meterIds == null || meterIds.length() == 0) return 0;
        SQLiteDatabase db = getWritableDatabase();
        int updated = 0;
        db.beginTransaction();
        try {
            for (int i = 0; i < meterIds.length(); i++) {
                long mid = meterIds.optLong(i, -1L);
                if (mid <= 0) continue;
                ContentValues cv = new ContentValues();
                cv.put("status", STATUS_PENDING);
                cv.put("skip_reason", "");
                updated += db.update("meters", cv, "id=? AND district_id=? AND status=?",
                        new String[]{String.valueOf(mid), String.valueOf(districtId), STATUS_SKIPPED});
            }
            touchDistrict(districtId);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return updated;
    }

    // ==================== QUERIES & UPDATES ====================

    public JSONArray queryMeters(long districtId, String filter, String query) {
        return queryMeters(districtId, filter, "", query);
    }

    public JSONArray queryMeters(long districtId, String filter, String typeFilter, String query) {
        JSONArray arr = new JSONArray();
        SQLiteDatabase db = getReadableDatabase();
        StringBuilder sql = new StringBuilder(
                "SELECT id,asset_no,original_ocr_no,account_no,customer_name,address,box_asset_no,"
                        + "meter_phase,is_pv,status,skip_reason,verify_method,tags_json,remark,ocr_crop_path,"
                        + "low_conf_indices,evidence_photos_json,verified_at,extra_json "
                        + "FROM meters WHERE district_id=?");
        List<String> args = new ArrayList<>();
        args.add(String.valueOf(districtId));
        if ("matched".equals(filter)) {
            sql.append(" AND status=?");
            args.add(STATUS_MATCHED);
        } else if ("skipped".equals(filter)) {
            sql.append(" AND status=?");
            args.add(STATUS_SKIPPED);
        } else if ("unverified".equals(filter)) {
            sql.append(" AND status IN (?,?)");
            args.add(STATUS_PENDING);
            args.add(STATUS_MISSING);
        } else if ("missing".equals(filter)) {
            sql.append(" AND status=?");
            args.add(STATUS_MISSING);
        } else if ("pending".equals(filter)) {
            sql.append(" AND status=?");
            args.add(STATUS_PENDING);
        }
        if ("single".equals(typeFilter)) {
            sql.append(" AND meter_phase='SINGLE'");
        } else if ("three".equals(typeFilter)) {
            sql.append(" AND meter_phase='THREE'");
        } else if ("pv".equals(typeFilter)) {
            sql.append(" AND is_pv=1");
        }
        String q = query == null ? "" : query.trim();
        if (!q.isEmpty()) {
            sql.append(" AND (asset_no LIKE ? OR account_no LIKE ? OR customer_name LIKE ? OR address LIKE ? OR box_asset_no LIKE ? OR remark LIKE ? OR skip_reason LIKE ?)");
            String like = "%" + q + "%";
            for (int k = 0; k < 7; k++) args.add(like);
        }
        sql.append(" ORDER BY CASE status WHEN 'MISSING' THEN 0 WHEN 'PENDING' THEN 1 WHEN 'SKIPPED' THEN 2 ELSE 3 END, id ASC");

        try (Cursor c = db.rawQuery(sql.toString(), args.toArray(new String[0]))) {
            while (c.moveToNext()) arr.put(meterCursorToJson(c));
        }
        return arr;
    }

    /** Returns progress grouped by meter-box asset number (spots whole missed boxes immediately). */
    public JSONArray queryBoxGroups(long districtId) {
        JSONArray arr = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT CASE WHEN box_asset_no='' THEN '（未标表箱号）' ELSE box_asset_no END AS bx, "
                        + "COUNT(*), "
                        + "SUM(CASE WHEN status='MATCHED' THEN 1 ELSE 0 END), "
                        + "SUM(CASE WHEN status='SKIPPED' THEN 1 ELSE 0 END), "
                        + "SUM(CASE WHEN status IN ('PENDING','MISSING') THEN 1 ELSE 0 END), "
                        + "MIN(NULLIF(address,'')) "
                        + "FROM meters WHERE district_id=? GROUP BY bx "
                        + "ORDER BY SUM(CASE WHEN status IN ('PENDING','MISSING') THEN 1 ELSE 0 END) DESC, bx ASC",
                new String[]{String.valueOf(districtId)})) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                try {
                    o.put("boxNo", c.getString(0));
                    o.put("isEmptyBox", "（未标表箱号）".equals(c.getString(0)));
                    o.put("total", c.getInt(1));
                    o.put("matched", c.getInt(2));
                    o.put("skipped", c.getInt(3));
                    o.put("unverified", c.getInt(4));
                    o.put("addressSample", c.isNull(5) ? "" : c.getString(5));
                } catch (Exception ignored) {}
                arr.put(o);
            }
        }
        return arr;
    }

    public JSONArray queryUnmatchedScans(long districtId, String filter, String query) {
        JSONArray arr = new JSONArray();
        SQLiteDatabase db = getReadableDatabase();
        StringBuilder sql = new StringBuilder(
                "SELECT id,scanned_asset_no,match_type,matched_meter_id,source_district_id,"
                        + "source_district_name,source_account_no,source_address,tags_json,remark,"
                        + "evidence_photos_json,scanned_at FROM scan_records WHERE district_id=?");
        List<String> args = new ArrayList<>();
        args.add(String.valueOf(districtId));
        if ("suspect".equals(filter)) {
            sql.append(" AND match_type=?");
            args.add(MATCH_FUZZY_PENDING);
        } else if ("extra".equals(filter)) {
            sql.append(" AND match_type IN (?,?)");
            args.add(MATCH_OTHER_DISTRICT);
            args.add(MATCH_EXTRA);
        } else {
            sql.append(" AND match_type IN (?,?,?)");
            args.add(MATCH_FUZZY_PENDING);
            args.add(MATCH_OTHER_DISTRICT);
            args.add(MATCH_EXTRA);
        }
        String q = query == null ? "" : query.trim();
        if (!q.isEmpty()) {
            sql.append(" AND (scanned_asset_no LIKE ? OR source_district_name LIKE ? OR source_account_no LIKE ? OR source_address LIKE ? OR remark LIKE ?)");
            String like = "%" + q + "%";
            for (int k = 0; k < 5; k++) args.add(like);
        }
        sql.append(" ORDER BY scanned_at DESC, id DESC");

        try (Cursor c = db.rawQuery(sql.toString(), args.toArray(new String[0]))) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                try {
                    long matchedMid = c.getLong(3);
                    o.put("id", c.getLong(0));
                    o.put("scannedAssetNo", c.getString(1));
                    o.put("matchType", c.getString(2));
                    o.put("matchedMeterId", matchedMid);
                    o.put("sourceDistrictId", c.getLong(4));
                    o.put("sourceDistrictName", c.getString(5));
                    o.put("sourceAccountNo", c.getString(6));
                    o.put("sourceAddress", c.getString(7));
                    o.put("tags", parseJsonArray(c.getString(8)));
                    o.put("remark", c.getString(9));
                    o.put("evidencePhotos", parseJsonArray(c.getString(10)));
                    o.put("scannedAt", c.getLong(11));
                    if (MATCH_FUZZY_PENDING.equals(c.getString(2)) && matchedMid > 0) {
                        o.put("candidate", getMeterById(matchedMid));
                    }
                } catch (Exception ignored) {}
                arr.put(o);
            }
        }
        return arr;
    }

    public JSONArray globalSearchMeters(String query) {
        JSONArray arr = new JSONArray();
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return arr;
        String like = "%" + q + "%";
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT m.id, m.district_id, d.name, m.asset_no, m.account_no, m.customer_name, m.address, m.box_asset_no, m.status "
                        + "FROM meters m INNER JOIN districts d ON m.district_id=d.id "
                        + "WHERE m.asset_no LIKE ? OR m.account_no LIKE ? OR m.customer_name LIKE ? OR m.address LIKE ? OR m.box_asset_no LIKE ? "
                        + "ORDER BY m.status DESC LIMIT 50",
                new String[]{like, like, like, like, like})) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                try {
                    o.put("id", c.getLong(0));
                    o.put("districtId", c.getLong(1));
                    o.put("districtName", c.getString(2));
                    o.put("assetNo", c.getString(3));
                    o.put("accountNo", c.getString(4));
                    o.put("customerName", c.getString(5));
                    o.put("address", c.getString(6));
                    o.put("boxAssetNo", c.getString(7));
                    o.put("status", c.getString(8));
                } catch (Exception ignored) {}
                arr.put(o);
            }
        }
        return arr;
    }

    public JSONObject getMeterById(long meterId) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,asset_no,original_ocr_no,account_no,customer_name,address,box_asset_no,"
                        + "meter_phase,is_pv,status,skip_reason,verify_method,tags_json,remark,ocr_crop_path,"
                        + "low_conf_indices,evidence_photos_json,verified_at,extra_json "
                        + "FROM meters WHERE id=?",
                new String[]{String.valueOf(meterId)})) {
            if (c.moveToFirst()) return meterCursorToJson(c);
        }
        return new JSONObject();
    }

    public void updateMeterDetails(long meterId, String assetNo, String accountNo, String customerName,
                                   String address, String boxAssetNo, String meterPhase, boolean isPv,
                                   String status, String skipReason, JSONArray tags, String remark) {
        ContentValues cv = new ContentValues();
        if (assetNo != null && !assetNo.trim().isEmpty()) {
            cv.put("asset_no", AssetNoRules.stripWhitespaceAndFullWidth(assetNo));
        }
        if (accountNo != null) cv.put("account_no", accountNo.trim());
        if (customerName != null) cv.put("customer_name", customerName.trim());
        if (address != null) cv.put("address", address.trim());
        if (boxAssetNo != null) cv.put("box_asset_no", AssetNoRules.stripWhitespaceAndFullWidth(boxAssetNo));
        if (meterPhase != null) cv.put("meter_phase", meterPhase.trim());
        cv.put("is_pv", isPv ? 1 : 0);
        if (status != null && !status.isEmpty()) {
            cv.put("status", status);
            if (STATUS_MATCHED.equals(status)) {
                cv.put("verified_at", System.currentTimeMillis());
                cv.put("skip_reason", "");
            } else if (STATUS_SKIPPED.equals(status)) {
                cv.put("verified_at", 0L);
                cv.put("skip_reason", skipReason == null || skipReason.trim().isEmpty() ? "偏远未去" : skipReason.trim());
            } else {
                cv.put("verified_at", 0L);
                cv.put("skip_reason", "");
            }
        } else if (skipReason != null) {
            cv.put("skip_reason", skipReason.trim());
        }
        if (tags != null) cv.put("tags_json", tags.toString());
        if (remark != null) cv.put("remark", remark.trim());
        getWritableDatabase().update("meters", cv, "id=?", new String[]{String.valueOf(meterId)});
    }

    public void appendMeterPhoto(long meterId, String fileName) {
        SQLiteDatabase db = getWritableDatabase();
        JSONArray photos = new JSONArray();
        try (Cursor c = db.rawQuery("SELECT evidence_photos_json FROM meters WHERE id=?", new String[]{String.valueOf(meterId)})) {
            if (c.moveToFirst()) photos = parseJsonArray(c.getString(0));
        }
        photos.put(fileName);
        ContentValues cv = new ContentValues();
        cv.put("evidence_photos_json", photos.toString());
        db.update("meters", cv, "id=?", new String[]{String.valueOf(meterId)});
    }

    public void updateScanRecordDetails(long scanId, JSONArray tags, String remark) {
        ContentValues cv = new ContentValues();
        if (tags != null) cv.put("tags_json", tags.toString());
        if (remark != null) cv.put("remark", remark.trim());
        getWritableDatabase().update("scan_records", cv, "id=?", new String[]{String.valueOf(scanId)});
    }

    public void appendScanRecordPhoto(long scanId, String fileName) {
        SQLiteDatabase db = getWritableDatabase();
        JSONArray photos = new JSONArray();
        try (Cursor c = db.rawQuery("SELECT evidence_photos_json FROM scan_records WHERE id=?", new String[]{String.valueOf(scanId)})) {
            if (c.moveToFirst()) photos = parseJsonArray(c.getString(0));
        }
        photos.put(fileName);
        ContentValues cv = new ContentValues();
        cv.put("evidence_photos_json", photos.toString());
        db.update("scan_records", cv, "id=?", new String[]{String.valueOf(scanId)});
    }

    public void deleteScanRecord(long scanId) {
        List<String> files = new ArrayList<>();
        SQLiteDatabase db = getWritableDatabase();
        try (Cursor c = db.rawQuery("SELECT evidence_photos_json FROM scan_records WHERE id=?", new String[]{String.valueOf(scanId)})) {
            if (c.moveToFirst()) addJsonFiles(files, "photos/", c.getString(0));
        }
        db.delete("scan_records", "id=?", new String[]{String.valueOf(scanId)});
        deletePrivateFiles(files);
    }

    public JSONObject exportSnapshot(long districtId) {
        JSONObject snap = new JSONObject();
        try {
            snap.put("districtName", getDistrictName(districtId));
            snap.put("stats", getDistrictStats(districtId));
            snap.put("matched", queryMeters(districtId, "matched", ""));
            snap.put("skipped", queryMeters(districtId, "skipped", ""));
            snap.put("unverified", queryMeters(districtId, "unverified", ""));
            snap.put("suspect", queryUnmatchedScans(districtId, "suspect", ""));
            snap.put("extra", queryUnmatchedScans(districtId, "extra", ""));
        } catch (Exception ignored) {}
        return snap;
    }

    private void insertScanRecord(SQLiteDatabase db, long districtId, String asset, String matchType,
                                  long matchedMeterId, long srcDistId, String srcDistName,
                                  String srcAcc, String srcAddr, long now) {
        ContentValues cv = new ContentValues();
        cv.put("district_id", districtId);
        cv.put("scanned_asset_no", asset);
        cv.put("match_type", matchType);
        cv.put("matched_meter_id", matchedMeterId);
        cv.put("source_district_id", srcDistId);
        cv.put("source_district_name", srcDistName == null ? "" : srcDistName);
        cv.put("source_account_no", srcAcc == null ? "" : srcAcc);
        cv.put("source_address", srcAddr == null ? "" : srcAddr);
        cv.put("scanned_at", now);
        db.insert("scan_records", null, cv);
    }

    private void upsertScanRecord(SQLiteDatabase db, long districtId, String asset, String matchType,
                                  long matchedMeterId, long srcDistId, String srcDistName,
                                  String srcAcc, String srcAddr, long now) {
        try (Cursor c = db.rawQuery(
                "SELECT id FROM scan_records WHERE district_id=? AND scanned_asset_no=? AND match_type=? LIMIT 1",
                new String[]{String.valueOf(districtId), asset, matchType})) {
            if (c.moveToFirst()) {
                ContentValues cv = new ContentValues();
                cv.put("scanned_at", now);
                db.update("scan_records", cv, "id=?", new String[]{String.valueOf(c.getLong(0))});
                return;
            }
        }
        insertScanRecord(db, districtId, asset, matchType, matchedMeterId, srcDistId, srcDistName, srcAcc, srcAddr, now);
    }

    private static JSONObject meterCursorToJson(Cursor c) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", c.getLong(0));
            o.put("assetNo", c.getString(1));
            o.put("originalOcrNo", c.getString(2));
            o.put("accountNo", c.getString(3));
            o.put("customerName", c.getString(4));
            o.put("address", c.getString(5));
            o.put("boxAssetNo", c.getString(6));
            o.put("meterPhase", c.getString(7));
            o.put("isPv", c.getInt(8) == 1);
            o.put("status", c.getString(9));
            o.put("skipReason", c.getString(10));
            o.put("verifyMethod", c.getString(11));
            o.put("tags", parseJsonArray(c.getString(12)));
            o.put("remark", c.getString(13));
            o.put("cropPath", c.getString(14));
            o.put("lowConfIndices", c.getString(15));
            o.put("evidencePhotos", parseJsonArray(c.getString(16)));
            o.put("verifiedAt", c.getLong(17));
            o.put("extraJson", c.getColumnCount() > 18 && c.getString(18) != null ? c.getString(18) : "{}");
        } catch (Exception ignored) {}
        return o;
    }

    private static JSONArray parseJsonArray(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new JSONArray();
        try { return new JSONArray(raw); } catch (Exception e) { return new JSONArray(); }
    }

    private void addJsonFiles(List<String> out, String prefix, String rawJson) {
        JSONArray arr = parseJsonArray(rawJson);
        for (int i = 0; i < arr.length(); i++) {
            String f = arr.optString(i, "").trim();
            if (!f.isEmpty()) out.add(prefix + f);
        }
    }

    private void deletePrivateFiles(List<String> relPaths) {
        File base = appCtx.getFilesDir();
        for (String rel : relPaths) {
            try { File f = new File(base, rel); if (f.isFile()) f.delete(); } catch (Exception ignored) {}
        }
    }

    private static void deleteDirContents(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) deleteDirContents(f);
            f.delete();
        }
    }

    public long getStorageUsedBytes() {
        return dirSize(new File(appCtx.getFilesDir(), "mc-crops"))
                + dirSize(new File(appCtx.getFilesDir(), "mc-photos"))
                + dirSize(new File(appCtx.getFilesDir(), "exports"))
                + appCtx.getDatabasePath(DB_NAME).length();
    }

    private static long dirSize(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        if (dir.isFile()) return dir.length();
        long sum = 0L;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) sum += dirSize(f);
        return sum;
    }
}
