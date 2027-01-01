package cn.tongshi.lookup;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Local, offline database. All calls belong on the application's single data worker. */
public final class DataStore {
    static final String DATABASE_NAME = "tongshi-local.db";
    public static final String BUNDLED_TEMPLATE_NAME = "数据导入模板（示例）";
    private static final String BUNDLED_SEED_MARKER = "bundledSeed:testing-11-v1";
    private static final int ID_CHUNK = 400;
    private static final int MAX_ADVANCED_CONDITIONS = 20;
    private static final int SUGGEST_CACHE_MAX_COLUMNS = 6;
    private static final int SUGGEST_CACHE_MAX_DISTINCT = 20000;
    private static final int MEM_INDEX_MAX_ROWS = 250000;

    public interface ImportProgress {
        void onProgress(int importedRows);
    }

    private final Context context;
    private SQLiteDatabase db;
    private volatile boolean ready;
    private volatile String activeId = "";
    private volatile FastSearchIndex memIndex;
    private volatile boolean lastFastOpen;
    private volatile Set<String> locatedKeysSnapshot = Collections.emptySet();
    private final java.util.concurrent.ConcurrentHashMap<Long, String> activeManualTagsCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Long, String[]> activeTasksCache = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile String activeHomeCardColsCsv = "";
    private volatile String overlaysDatasetId = "";
    private volatile boolean overlaysReady = false;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> datasetCountCache = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean cowRebuildRunning;
    private String scanProfileDatabaseId;
    private JSONObject cachedScanProfile;
    private String advancedCacheKey = "";
    private final List<Long> advancedCacheIds = new ArrayList<>();
    private String suggestCacheDatasetId = "";
    private final Map<Integer, List<FieldValueCount>> suggestCache =
            new LinkedHashMap<Integer, List<FieldValueCount>>(8, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Integer, List<FieldValueCount>> eldest) {
                    return size() > SUGGEST_CACHE_MAX_COLUMNS;
                }
            };

    public DataStore(Context context) { this.context = context.getApplicationContext(); }

    public void ensureSeed() throws IOException, JSONException {
        if (ready) return;
        synchronized (this) {
            if (ready) return;
            long t0 = System.currentTimeMillis();
            try {
                openDatabase();
                if (!lastFastOpen) {
                    migrateLegacy();
                }
                activeId = meta("activeDataset", "");
                if (!"1".equals(meta(BUNDLED_SEED_MARKER, ""))) {
                    try (InputStream input = context.getAssets().open("seed.csv")) {
                        importCsvStream(input, BUNDLED_TEMPLATE_NAME, false, BUNDLED_SEED_MARKER, null);
                    }
                    putMeta("bundledTemplateRenamed:v3", "1");
                } else {
                    if (!lastFastOpen && !"1".equals(meta("bundledTemplateRenamed:v3", ""))) {
                        try (SQLiteStatement st = db.compileStatement(
                                "UPDATE datasets SET name=?,source=? WHERE name='测试用户数据库11条' AND source='测试用户数据库11条'")) {
                            st.bindString(1, BUNDLED_TEMPLATE_NAME);
                            st.bindString(2, BUNDLED_TEMPLATE_NAME);
                            st.executeUpdateDelete();
                        }
                        putMeta("bundledTemplateRenamed:v3", "1");
                    }
                    boolean activeOk = false;
                    if (activeId != null && !activeId.isEmpty()) {
                        try (Cursor ac = db.rawQuery("SELECT 1 FROM datasets WHERE id=? AND COALESCE(deletedAt,0)=0 LIMIT 1", new String[]{activeId})) {
                            activeOk = ac.moveToFirst();
                        }
                    }
                    if (!activeOk) {
                        activeId = mostRecentDataset();
                        putMeta("activeDataset", activeId);
                    }
                }
                ready = true;
                try { android.util.Log.i("TSBOOT", "ensureSeed ms=" + (System.currentTimeMillis() - t0) + " fastOpen=" + lastFastOpen); }
                catch (Throwable ignored) {}
            } catch (IOException | JSONException | RuntimeException error) {
                closeDatabase();
                ready = false;
                throw error;
            }
        }
    }

    /** Deferred non-critical housekeeping run well after cold start so search gets 100% CPU/IO on launch. */
    public void runDeferredStartupMaintenance() {
        try {
            synchronized (this) {
                if (!ready || db == null) return;
                purgeExpiredTrashedDatabases(7L * 24L * 3600L * 1000L);
                clearStaleImportCache(24L * 3600L * 1000L);
                cleanAllDatasetsV423Locked();
            }
        } catch (Throwable ignored) {}
    }

    private void requireReady() {
        if (ready) return;
        try { ensureSeed(); }
        catch (IOException | JSONException error) { throw new IllegalStateException(error.getMessage(), error); }
    }

    private void openDatabase() throws IOException {
        if (db != null) return;
        File path = context.getDatabasePath(DATABASE_NAME);
        File directory = path.getParentFile();
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建应用数据库目录。");
        db = SQLiteDatabase.openDatabase(path.getPath(), null, SQLiteDatabase.CREATE_IF_NECESSARY,
                database -> { throw new android.database.sqlite.SQLiteDatabaseCorruptException("数据库校验失败，原文件已保留。"); });
        try { db.getClass().getMethod("enableWriteAheadLogging").invoke(db); } catch (Throwable ignored) {}
        try (Cursor wal = db.rawQuery("PRAGMA journal_mode=WAL", null)) { wal.moveToFirst(); } catch (RuntimeException ignored) {}
        try { db.execSQL("PRAGMA synchronous=NORMAL"); } catch (RuntimeException ignored) {}
        try { db.execSQL("PRAGMA temp_store=MEMORY"); } catch (RuntimeException ignored) {}
        try { db.execSQL("PRAGMA cache_size=-16000"); } catch (RuntimeException ignored) {}
        db.setForeignKeyConstraintsEnabled(true);
        try {
            if (db.getVersion() >= 5 && "v460b".equals(meta("schema_fast_ver", ""))) {
                lastFastOpen = true;
                return;
            }
        } catch (RuntimeException ignored) {}
        lastFastOpen = false;
        db.beginTransaction();
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS datasets(id TEXT PRIMARY KEY,name TEXT NOT NULL,source TEXT NOT NULL,headers TEXT NOT NULL,encoding TEXT NOT NULL,createdAt INTEGER NOT NULL,isDemo INTEGER NOT NULL DEFAULT 0)");
            db.execSQL("CREATE TABLE IF NOT EXISTS records(id INTEGER PRIMARY KEY AUTOINCREMENT,dataset_id TEXT NOT NULL REFERENCES datasets(id),account TEXT NOT NULL,name TEXT NOT NULL,asset TEXT NOT NULL,area TEXT NOT NULL,phone TEXT NOT NULL DEFAULT '',boxAsset TEXT NOT NULL DEFAULT '',boxRow TEXT NOT NULL DEFAULT '',boxColumn TEXT NOT NULL DEFAULT '',areaCode TEXT NOT NULL DEFAULT '',standardArea TEXT NOT NULL DEFAULT '',address TEXT NOT NULL DEFAULT '',namePinyin TEXT NOT NULL DEFAULT '',areaPinyin TEXT NOT NULL DEFAULT '',raw TEXT NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS records_account ON records(dataset_id,account COLLATE NOCASE)");
            db.execSQL("CREATE INDEX IF NOT EXISTS records_name ON records(dataset_id,name COLLATE NOCASE)");
            db.execSQL("CREATE INDEX IF NOT EXISTS records_asset ON records(dataset_id,asset COLLATE NOCASE)");
            db.execSQL("CREATE INDEX IF NOT EXISTS records_dataset_id ON records(dataset_id,id)");
            db.execSQL("CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY,value TEXT NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS history(id INTEGER PRIMARY KEY AUTOINCREMENT,dataset_id TEXT NOT NULL REFERENCES datasets(id),query TEXT NOT NULL,mode TEXT NOT NULL,recordId INTEGER NOT NULL,name TEXT NOT NULL,account TEXT NOT NULL,area TEXT NOT NULL,time INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS history_dataset_time ON history(dataset_id,time DESC,id DESC)");
            db.execSQL("CREATE TABLE IF NOT EXISTS notes(dataset_id TEXT NOT NULL REFERENCES datasets(id),record_id INTEGER NOT NULL,phone TEXT NOT NULL DEFAULT '',remark TEXT NOT NULL DEFAULT '',status TEXT NOT NULL DEFAULT '',updatedAt INTEGER NOT NULL,PRIMARY KEY(dataset_id,record_id))");
            db.execSQL("CREATE TABLE IF NOT EXISTS box_locations(boxAsset TEXT PRIMARY KEY,lat REAL NOT NULL,lng REAL NOT NULL,accuracy REAL NOT NULL DEFAULT 0,label TEXT NOT NULL DEFAULT '',updatedAt INTEGER NOT NULL,author TEXT NOT NULL DEFAULT '')");
            db.execSQL("CREATE TABLE IF NOT EXISTS location_deletions(boxAsset TEXT PRIMARY KEY,deletedAt INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS record_photos(id INTEGER PRIMARY KEY AUTOINCREMENT,dataset_id TEXT NOT NULL REFERENCES datasets(id),record_id INTEGER NOT NULL,file_name TEXT NOT NULL,caption TEXT NOT NULL DEFAULT '',createdAt INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS record_photos_lookup ON record_photos(dataset_id,record_id)");
            db.execSQL("CREATE TABLE IF NOT EXISTS task_items(dataset_id TEXT NOT NULL REFERENCES datasets(id),record_id INTEGER NOT NULL,sort_order INTEGER NOT NULL DEFAULT 0,addedAt INTEGER NOT NULL,PRIMARY KEY(dataset_id,record_id))");
            db.execSQL("CREATE TABLE IF NOT EXISTS favorites(dataset_id TEXT NOT NULL REFERENCES datasets(id),record_id INTEGER NOT NULL,createdAt INTEGER NOT NULL,PRIMARY KEY(dataset_id,record_id))");
            db.execSQL("CREATE TABLE IF NOT EXISTS record_anchors(dataset_id TEXT NOT NULL,record_id INTEGER NOT NULL,orig_account TEXT NOT NULL DEFAULT '',orig_asset TEXT NOT NULL DEFAULT '',PRIMARY KEY(dataset_id,record_id))");
            db.execSQL("CREATE TABLE IF NOT EXISTS field_overrides(dataset_id TEXT NOT NULL,record_id INTEGER NOT NULL,anchor_acc TEXT NOT NULL DEFAULT '',anchor_ass TEXT NOT NULL DEFAULT '',col_key TEXT NOT NULL,col_index INTEGER NOT NULL DEFAULT -1,orig_value TEXT NOT NULL DEFAULT '',new_value TEXT NOT NULL DEFAULT '',reverted INTEGER NOT NULL DEFAULT 0,updatedAt INTEGER NOT NULL,author TEXT NOT NULL DEFAULT '',PRIMARY KEY(dataset_id,record_id,col_key))");
            db.execSQL("CREATE TABLE IF NOT EXISTS box_profiles(boxAsset TEXT PRIMARY KEY,tags TEXT NOT NULL DEFAULT '',note TEXT NOT NULL DEFAULT '',updatedAt INTEGER NOT NULL,author TEXT NOT NULL DEFAULT '')");
            db.execSQL("CREATE TABLE IF NOT EXISTS box_photos(boxAsset TEXT PRIMARY KEY,sha1 TEXT NOT NULL DEFAULT '',jpeg_b64 TEXT NOT NULL DEFAULT '',updatedAt INTEGER NOT NULL,author TEXT NOT NULL DEFAULT '')");
            db.execSQL("CREATE TABLE IF NOT EXISTS scan_footprints(target_key TEXT PRIMARY KEY,scannedAt INTEGER NOT NULL,author TEXT NOT NULL DEFAULT '')");
            upgradeBoxAssets();
            upgradeBoxPositions();
            upgradeLocationFields();
            upgradePinyinFields();
            upgradeNotesStatus();
            upgradeV320Columns();
            upgradeAssetTailIndex();
            upgradeV410Tags();
            upgradeV450SurveyAndLocations();
            cn.tongshi.lookup.core.db.SchemaMigrations.runPostOpenMigrations(context, db);
            putMeta("schema_fast_ver", "v460b");
            db.setVersion(5);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    private void upgradeV450SurveyAndLocations() {
        ensureColumn("box_locations", "source", "TEXT NOT NULL DEFAULT ''");
        db.execSQL("CREATE TABLE IF NOT EXISTS survey_projects("
                + "id TEXT PRIMARY KEY,"
                + "name TEXT NOT NULL,"
                + "areaName TEXT NOT NULL DEFAULT '',"
                + "note TEXT NOT NULL DEFAULT '',"
                + "createdAt INTEGER NOT NULL,"
                + "updatedAt INTEGER NOT NULL,"
                + "deletedAt INTEGER NOT NULL DEFAULT 0)");
        ensureColumn("survey_projects", "deletedAt", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn("survey_projects", "boundArea", "TEXT NOT NULL DEFAULT ''");
        db.execSQL("CREATE TABLE IF NOT EXISTS survey_boxes("
                + "id TEXT PRIMARY KEY,"
                + "project_id TEXT NOT NULL,"
                + "boxNo TEXT NOT NULL,"
                + "specLabel TEXT NOT NULL DEFAULT '6位(2×3)',"
                + "totalSlots INTEGER NOT NULL DEFAULT 6,"
                + "gridRows INTEGER NOT NULL DEFAULT 2,"
                + "gridCols INTEGER NOT NULL DEFAULT 3,"
                + "lat REAL NOT NULL DEFAULT 0,"
                + "lng REAL NOT NULL DEFAULT 0,"
                + "accuracy REAL NOT NULL DEFAULT 0,"
                + "locSource TEXT NOT NULL DEFAULT '',"
                + "locLabel TEXT NOT NULL DEFAULT '',"
                + "remark TEXT NOT NULL DEFAULT '',"
                + "tags TEXT NOT NULL DEFAULT '',"
                + "createdAt INTEGER NOT NULL,"
                + "updatedAt INTEGER NOT NULL,"
                + "deletedAt INTEGER NOT NULL DEFAULT 0)");
        ensureColumn("survey_boxes", "tags", "TEXT NOT NULL DEFAULT ''");
        ensureColumn("survey_boxes", "deletedAt", "INTEGER NOT NULL DEFAULT 0");
        db.execSQL("CREATE INDEX IF NOT EXISTS survey_boxes_proj ON survey_boxes(project_id)");
        db.execSQL("CREATE TABLE IF NOT EXISTS survey_slots("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "box_id TEXT NOT NULL,"
                + "project_id TEXT NOT NULL,"
                + "slotIndex INTEGER NOT NULL,"
                + "rowNo INTEGER NOT NULL,"
                + "colNo INTEGER NOT NULL,"
                + "state TEXT NOT NULL DEFAULT 'empty',"
                + "asset TEXT NOT NULL DEFAULT '',"
                + "account TEXT NOT NULL DEFAULT '',"
                + "custName TEXT NOT NULL DEFAULT '',"
                + "voltage TEXT NOT NULL DEFAULT '',"
                + "matchedDb INTEGER NOT NULL DEFAULT 0,"
                + "slotNote TEXT NOT NULL DEFAULT '',"
                + "slotStatus TEXT NOT NULL DEFAULT '',"
                + "updatedAt INTEGER NOT NULL,"
                + "UNIQUE(box_id,slotIndex))");
        ensureColumn("survey_slots", "slotStatus", "TEXT NOT NULL DEFAULT ''");
        db.execSQL("CREATE INDEX IF NOT EXISTS survey_slots_proj ON survey_slots(project_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS survey_slots_box ON survey_slots(box_id)");
    }

    private void upgradeV410Tags() {
        ensureColumn("records", "autoTags", "TEXT NOT NULL DEFAULT ''");
        db.execSQL("CREATE TABLE IF NOT EXISTS record_tags(dataset_id TEXT NOT NULL,record_id INTEGER NOT NULL,tags TEXT NOT NULL DEFAULT '',updatedAt INTEGER NOT NULL,PRIMARY KEY(dataset_id,record_id))");
        ensureColumn("task_items", "tags", "TEXT NOT NULL DEFAULT ''");
        ensureColumn("task_items", "note", "TEXT NOT NULL DEFAULT ''");
    }

    private void upgradeV320Columns() {
        ensureColumn("datasets", "deletedAt", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn("box_locations", "author", "TEXT NOT NULL DEFAULT ''");
        ensureColumn("notes", "author", "TEXT NOT NULL DEFAULT ''");
    }

    private void upgradeAssetTailIndex() {
        ensureColumn("records", "assetTail5", "TEXT NOT NULL DEFAULT ''");
        if (!"1".equals(meta("assetTail5Backfilled:v1", ""))) {
            db.execSQL("UPDATE records SET assetTail5=LOWER(CASE WHEN LENGTH(asset)>=5 THEN SUBSTR(asset,LENGTH(asset)-4) ELSE asset END) WHERE assetTail5='' AND asset<>''");
            putMeta("assetTail5Backfilled:v1", "1");
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS records_asset_tail5 ON records(dataset_id,assetTail5)");
    }

    private static String computeAssetTail5(String asset) {
        if (asset == null) return "";
        String t = asset.trim().toLowerCase(Locale.ROOT);
        return t.length() >= 5 ? t.substring(t.length() - 5) : t;
    }

    private void ensureColumn(String table, String column, String definition) {
        boolean exists = false;
        try (Cursor cols = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (cols.moveToNext()) {
                if (column.equalsIgnoreCase(cols.getString(1))) { exists = true; break; }
            }
        }
        if (!exists) {
            db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        }
    }

    private void upgradeBoxAssets() {
        boolean hasColumn = false;
        try (Cursor columns = db.rawQuery("PRAGMA table_info(records)", null)) {
            while (columns.moveToNext()) if ("boxAsset".equals(columns.getString(1))) hasColumn = true;
        }
        if (!hasColumn) db.execSQL("ALTER TABLE records ADD COLUMN boxAsset TEXT NOT NULL DEFAULT ''");
        if (!hasColumn || !"1".equals(meta("boxAssetsBackfilled:v1", ""))) {
            try (Cursor datasets = db.rawQuery("SELECT id,headers FROM datasets", null);
                 SQLiteStatement statement = db.compileStatement("UPDATE records SET boxAsset=? WHERE dataset_id=? AND id=?")) {
                while (datasets.moveToNext()) {
                    int boxColumn;
                    try {
                        JSONArray headers = new JSONArray(datasets.getString(1));
                        List<String> labels = new ArrayList<>();
                        for (int i = 0; i < headers.length(); i++) labels.add(headers.optString(i));
                        boxColumn = CsvParser.findBoxAssetColumn(labels);
                    } catch (JSONException invalidHeaders) { continue; }
                    if (boxColumn < 0) continue;
                    String datasetId = datasets.getString(0);
                    try (Cursor records = db.rawQuery("SELECT id,raw FROM records WHERE dataset_id=?", new String[]{datasetId})) {
                        while (records.moveToNext()) {
                            String box = recoverBoxAsset(records.getString(1), boxColumn);
                            if (box.isEmpty()) continue;
                            statement.clearBindings(); statement.bindString(1, box); statement.bindString(2, datasetId);
                            statement.bindLong(3, records.getLong(0)); statement.executeUpdateDelete();
                        }
                    }
                }
            }
            putMeta("boxAssetsBackfilled:v1", "1");
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS records_box_asset ON records(dataset_id,boxAsset COLLATE NOCASE)");
    }

    private static String recoverBoxAsset(String raw, int column) {
        if (column < 0) return "";
        try {
            String value = CsvParser.normalizeIdentifier(extractRawField(raw, column));
            return CsvParser.isScientificIdentifier(value) ? "" : value;
        } catch (RuntimeException invalidRaw) { return ""; }
    }

    private void upgradeBoxPositions() {
        boolean hasRow = false, hasColumn = false;
        try (Cursor columns = db.rawQuery("PRAGMA table_info(records)", null)) {
            while (columns.moveToNext()) {
                if ("boxRow".equals(columns.getString(1))) hasRow = true;
                if ("boxColumn".equals(columns.getString(1))) hasColumn = true;
            }
        }
        if (!hasRow) db.execSQL("ALTER TABLE records ADD COLUMN boxRow TEXT NOT NULL DEFAULT ''");
        if (!hasColumn) db.execSQL("ALTER TABLE records ADD COLUMN boxColumn TEXT NOT NULL DEFAULT ''");
        if (hasRow && hasColumn && "1".equals(meta("boxPositionsBackfilled:v1", ""))) return;
        try (Cursor datasets = db.rawQuery("SELECT id,headers FROM datasets", null);
             SQLiteStatement statement = db.compileStatement("UPDATE records SET boxRow=?,boxColumn=? WHERE dataset_id=? AND id=?")) {
            while (datasets.moveToNext()) {
                int rowColumn, columnColumn;
                try {
                    JSONArray headers = new JSONArray(datasets.getString(1));
                    List<String> labels = new ArrayList<>();
                    for (int i = 0; i < headers.length(); i++) labels.add(headers.optString(i));
                    rowColumn = CsvParser.findBoxRowColumn(labels);
                    columnColumn = CsvParser.findBoxColumnColumn(labels);
                } catch (JSONException invalidHeaders) { continue; }
                if (rowColumn < 0 && columnColumn < 0) continue;
                String datasetId = datasets.getString(0);
                try (Cursor records = db.rawQuery("SELECT id,raw FROM records WHERE dataset_id=?", new String[]{datasetId})) {
                    while (records.moveToNext()) {
                        String raw = records.getString(1);
                        statement.clearBindings();
                        statement.bindString(1, recoverPosition(raw, rowColumn));
                        statement.bindString(2, recoverPosition(raw, columnColumn));
                        statement.bindString(3, datasetId); statement.bindLong(4, records.getLong(0));
                        statement.executeUpdateDelete();
                    }
                }
            }
        }
        putMeta("boxPositionsBackfilled:v1", "1");
    }

    private static String recoverPosition(String raw, int column) {
        if (column < 0) return "";
        return extractRawField(raw, column).trim();
    }

    private void upgradeLocationFields() {
        boolean hasAreaCode = false, hasStandardArea = false, hasAddress = false;
        try (Cursor columns = db.rawQuery("PRAGMA table_info(records)", null)) {
            while (columns.moveToNext()) {
                String name = columns.getString(1);
                if ("areaCode".equals(name)) hasAreaCode = true;
                if ("standardArea".equals(name)) hasStandardArea = true;
                if ("address".equals(name)) hasAddress = true;
            }
        }
        if (!hasAreaCode) db.execSQL("ALTER TABLE records ADD COLUMN areaCode TEXT NOT NULL DEFAULT ''");
        if (!hasStandardArea) db.execSQL("ALTER TABLE records ADD COLUMN standardArea TEXT NOT NULL DEFAULT ''");
        if (!hasAddress) db.execSQL("ALTER TABLE records ADD COLUMN address TEXT NOT NULL DEFAULT ''");
        if (hasAreaCode && hasStandardArea && hasAddress
                && "1".equals(meta("locationFieldsBackfilled:v1", ""))) {
            createLocationIndexes();
            return;
        }
        try (Cursor datasets = db.rawQuery("SELECT id,headers FROM datasets", null);
             SQLiteStatement statement = db.compileStatement(
                     "UPDATE records SET areaCode=?,standardArea=?,address=? WHERE dataset_id=? AND id=?")) {
            while (datasets.moveToNext()) {
                int areaCodeColumn, standardAreaColumn, addressColumn;
                try {
                    JSONArray headers = new JSONArray(datasets.getString(1));
                    List<String> labels = new ArrayList<>();
                    for (int i = 0; i < headers.length(); i++) labels.add(headers.optString(i));
                    areaCodeColumn = CsvParser.findAreaCodeColumn(labels);
                    standardAreaColumn = CsvParser.findStandardAreaColumn(labels);
                    addressColumn = CsvParser.findAddressColumn(labels);
                } catch (JSONException invalidHeaders) { continue; }
                if (areaCodeColumn < 0 && standardAreaColumn < 0 && addressColumn < 0) continue;
                String datasetId = datasets.getString(0);
                try (Cursor records = db.rawQuery("SELECT id,raw FROM records WHERE dataset_id=?", new String[]{datasetId})) {
                    while (records.moveToNext()) {
                        String raw = records.getString(1);
                        statement.clearBindings();
                        statement.bindString(1, recoverLocation(raw, areaCodeColumn, true));
                        statement.bindString(2, recoverLocation(raw, standardAreaColumn, false));
                        statement.bindString(3, recoverLocation(raw, addressColumn, false));
                        statement.bindString(4, datasetId);
                        statement.bindLong(5, records.getLong(0));
                        statement.executeUpdateDelete();
                    }
                }
            }
        }
        putMeta("locationFieldsBackfilled:v1", "1");
        createLocationIndexes();
    }

    private static String recoverLocation(String raw, int column, boolean identifier) {
        if (column < 0) return "";
        String value = extractRawField(raw, column).trim();
        return identifier ? CsvParser.normalizeIdentifier(value) : value;
    }

    private void createLocationIndexes() {
        db.execSQL("CREATE INDEX IF NOT EXISTS records_area_code ON records(dataset_id,areaCode COLLATE NOCASE)");
        db.execSQL("CREATE INDEX IF NOT EXISTS records_area ON records(dataset_id,area COLLATE NOCASE)");
        db.execSQL("CREATE INDEX IF NOT EXISTS records_standard_area ON records(dataset_id,standardArea COLLATE NOCASE)");
        db.execSQL("CREATE INDEX IF NOT EXISTS records_address ON records(dataset_id,address COLLATE NOCASE)");
    }

    private void upgradePinyinFields() {
        boolean hasNamePy = false, hasAreaPy = false;
        try (Cursor columns = db.rawQuery("PRAGMA table_info(records)", null)) {
            while (columns.moveToNext()) {
                String col = columns.getString(1);
                if ("namePinyin".equals(col)) hasNamePy = true;
                if ("areaPinyin".equals(col)) hasAreaPy = true;
            }
        }
        if (!hasNamePy) db.execSQL("ALTER TABLE records ADD COLUMN namePinyin TEXT NOT NULL DEFAULT ''");
        if (!hasAreaPy) db.execSQL("ALTER TABLE records ADD COLUMN areaPinyin TEXT NOT NULL DEFAULT ''");
        if (!hasNamePy || !hasAreaPy || !"1".equals(meta("pinyinBackfilled:v1", ""))) {
            try (Cursor records = db.rawQuery("SELECT dataset_id,id,name,area,standardArea FROM records", null);
                 SQLiteStatement st = db.compileStatement("UPDATE records SET namePinyin=?,areaPinyin=? WHERE dataset_id=? AND id=?")) {
                while (records.moveToNext()) {
                    String namePy = PinyinHelper.initials(records.getString(2));
                    String areaText = records.getString(3).trim();
                    if (areaText.isEmpty()) areaText = records.getString(4).trim();
                    String areaPy = PinyinHelper.initials(areaText);
                    if (namePy.isEmpty() && areaPy.isEmpty()) continue;
                    st.clearBindings();
                    st.bindString(1, namePy);
                    st.bindString(2, areaPy);
                    st.bindString(3, records.getString(0));
                    st.bindLong(4, records.getLong(1));
                    st.executeUpdateDelete();
                }
            }
            putMeta("pinyinBackfilled:v1", "1");
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS records_name_pinyin ON records(dataset_id,namePinyin)");
        db.execSQL("CREATE INDEX IF NOT EXISTS records_area_pinyin ON records(dataset_id,areaPinyin)");
    }

    private void upgradeNotesStatus() {
        boolean hasStatus = false;
        try (Cursor columns = db.rawQuery("PRAGMA table_info(notes)", null)) {
            while (columns.moveToNext()) {
                if ("status".equals(columns.getString(1))) hasStatus = true;
            }
        }
        if (!hasStatus) db.execSQL("ALTER TABLE notes ADD COLUMN status TEXT NOT NULL DEFAULT ''");
    }

    public String activeDatabaseId() {
        if (ready) return activeId;
        synchronized (this) {
            requireReady();
            return activeId;
        }
    }

    private long cachedDatasetRowCountLocked(String datasetId) {
        if (datasetId == null || datasetId.isEmpty()) return 0L;
        FastSearchIndex cur = this.memIndex;
        if (cur != null && datasetId.equals(cur.datasetId)) {
            long sz = cur.size;
            datasetCountCache.put(datasetId, sz);
            return sz;
        }
        Long mem = datasetCountCache.get(datasetId);
        if (mem != null && mem >= 0L) return mem;
        String stored = meta("ds_row_count:" + datasetId, "");
        if (!stored.isEmpty()) {
            try {
                long parsed = Long.parseLong(stored);
                if (parsed >= 0L) {
                    datasetCountCache.put(datasetId, parsed);
                    return parsed;
                }
            } catch (NumberFormatException ignored) {}
        }
        long cnt = count("SELECT COUNT(*) FROM records WHERE dataset_id=?", new String[]{datasetId});
        if (cnt >= 0L) {
            datasetCountCache.put(datasetId, cnt);
            putMeta("ds_row_count:" + datasetId, String.valueOf(cnt));
        }
        return cnt;
    }

    private void invalidateDatasetRowCountLocked(String datasetId) {
        if (datasetId == null || datasetId.isEmpty()) return;
        datasetCountCache.remove(datasetId);
        try { db.delete("meta", "key=?", new String[]{"ds_row_count:" + datasetId}); }
        catch (RuntimeException ignored) {}
    }

    private void refreshLocatedKeysCacheLocked() {
        Set<String> next = new HashSet<>();
        try (Cursor c = db.rawQuery("SELECT boxAsset FROM box_locations", null)) {
            while (c.moveToNext()) {
                String b = c.getString(0);
                if (b == null) continue;
                int alt = b.indexOf("#alt");
                String norm = (alt > 0 ? b.substring(0, alt) : b).trim().toLowerCase(Locale.ROOT);
                if (!norm.isEmpty()) next.add(norm);
            }
        } catch (RuntimeException ignored) {}
        locatedKeysSnapshot = next;
    }

    private void refreshActiveOverlaysLocked(String datasetId) {
        refreshLocatedKeysCacheLocked();
        activeHomeCardColsCsv = meta("homeCardCols", "");
        activeManualTagsCache.clear();
        activeTasksCache.clear();
        if (datasetId != null && !datasetId.isEmpty()) {
            try (Cursor c = db.rawQuery("SELECT record_id,COALESCE(tags,'') FROM record_tags WHERE dataset_id=?",
                    new String[]{datasetId})) {
                while (c.moveToNext()) {
                    String tags = c.getString(1);
                    if (tags != null && !tags.isEmpty()) activeManualTagsCache.put(c.getLong(0), tags);
                }
            } catch (RuntimeException ignored) {}
            try (Cursor c = db.rawQuery("SELECT record_id,COALESCE(tags,''),COALESCE(note,'') FROM task_items WHERE dataset_id=?",
                    new String[]{datasetId})) {
                while (c.moveToNext()) {
                    activeTasksCache.put(c.getLong(0), new String[]{
                            c.getString(1) == null ? "" : c.getString(1),
                            c.getString(2) == null ? "" : c.getString(2)
                    });
                }
            } catch (RuntimeException ignored) {}
        }
        overlaysDatasetId = datasetId == null ? "" : datasetId;
        overlaysReady = true;
    }

    public synchronized JSONObject stats() throws JSONException {
        requireReady();
        if (activeId.isEmpty()) return new JSONObject().put("databaseId", "").put("databaseName", "")
                .put("count", 0).put("source", "").put("updatedAt", 0).put("isDemo", false).put("encrypted", false)
                .put("noteCount", 0).put("fields", new JSONArray());
        try (Cursor cursor = db.rawQuery("SELECT name,source,createdAt,isDemo FROM datasets WHERE id=?", new String[]{activeId})) {
            if (!cursor.moveToFirst()) throw new IllegalStateException("当前数据库不存在，请重新选择数据库。");
            long noteCount = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND (remark<>'' OR phone<>'' OR COALESCE(status,'')<>'')", new String[]{activeId});
            return new JSONObject().put("databaseId", activeId).put("databaseName", cursor.getString(0))
                    .put("count", cachedDatasetRowCountLocked(activeId))
                    .put("noteCount", noteCount)
                    .put("source", cursor.getString(1)).put("updatedAt", cursor.getLong(2)).put("isDemo", cursor.getInt(3) == 1)
                    .put("encrypted", false).put("fields", fields());
        }
    }

    private JSONArray fields() throws JSONException {
        JSONArray out = new JSONArray();
        try (Cursor cursor = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{activeId})) {
            if (!cursor.moveToFirst()) return out;
            JSONArray headers = new JSONArray(cursor.getString(0));
            List<String> used = new ArrayList<>();
            for (int i = 0; i < headers.length(); i++) {
                String raw = headers.optString(i, "").trim();
                if (raw.isEmpty()) continue;
                String label = displayLabel(raw);
                if (label.isEmpty()) continue;
                String unique = label;
                int suffix = 2;
                while (used.contains(unique)) unique = label + "（" + suffix++ + "）";
                used.add(unique);
                out.put(new JSONObject().put("index", i).put("label", unique));
            }
        }
        return out;
    }

    public synchronized JSONArray listDatabases() throws JSONException {
        requireReady();
        JSONArray result = new JSONArray();
        try (Cursor cursor = db.rawQuery("SELECT d.id,d.name,d.source,d.createdAt,d.isDemo,(SELECT COUNT(*) FROM notes n WHERE n.dataset_id=d.id AND (n.remark<>'' OR n.phone<>'' OR COALESCE(n.status,'')<>'')) FROM datasets d WHERE COALESCE(d.deletedAt,0)=0 ORDER BY d.createdAt DESC,d.rowid DESC", null)) {
            while (cursor.moveToNext()) {
                String dId = cursor.getString(0);
                result.put(new JSONObject().put("id", dId).put("name", cursor.getString(1))
                        .put("source", cursor.getString(2)).put("createdAt", cursor.getLong(3)).put("isDemo", cursor.getInt(4) == 1)
                        .put("count", cachedDatasetRowCountLocked(dId)).put("noteCount", cursor.getLong(5)).put("active", activeId.equals(dId)));
            }
        }
        return result;
    }

    public synchronized JSONObject renameDatabase(String id, String requestedName) throws JSONException {
        requireReady();
        getDatabaseName(id);
        String name = requestedName == null ? "" : requestedName.trim();
        if (name.isEmpty()) throw new IllegalArgumentException("数据库名称不能为空。");
        if (name.length() > 80) throw new IllegalArgumentException("数据库名称不能超过 80 个字。");
        if (count("SELECT COUNT(*) FROM datasets WHERE name=? AND id<>?", new String[]{name, id}) > 0) {
            throw new IllegalArgumentException("已有同名数据库“" + name + "”，请换一个名称。");
        }
        db.execSQL("UPDATE datasets SET name=? WHERE id=?", new Object[]{name, id});
        return stats();
    }

    public synchronized JSONObject scanProfile() throws JSONException {
        requireReady();
        if (cachedScanProfile != null && activeId.equals(scanProfileDatabaseId))
            return new JSONObject(cachedScanProfile.toString());
        boolean[] present = new boolean[129];
        boolean numeric = true;
        int validCount = 0;
        try (Cursor cursor = db.rawQuery("SELECT asset,COUNT(*) FROM records WHERE dataset_id=? AND asset<>'' GROUP BY asset UNION ALL SELECT boxAsset,COUNT(*) FROM records WHERE dataset_id=? AND boxAsset<>'' GROUP BY boxAsset", new String[]{activeId, activeId})) {
            while (cursor.moveToNext()) {
                String value = cursor.getString(0).trim();
                if (!ScanRules.isUsableIdentifier(value)) continue;
                present[value.length()] = true;
                validCount += cursor.getInt(1);
                if (!ScanRules.isAsciiDigits(value)) numeric = false;
            }
        }
        JSONArray lengths = new JSONArray();
        for (int length = 1; length < present.length; length++) if (present[length]) lengths.put(length);
        cachedScanProfile = new JSONObject().put("lengths", lengths).put("numericOnly", validCount > 0 && numeric)
                .put("enabled", lengths.length() > 0).put("count", validCount);
        scanProfileDatabaseId = activeId;
        return new JSONObject(cachedScanProfile.toString());
    }

    public synchronized JSONObject switchDatabase(String id) throws JSONException {
        requireReady();
        if (id == null || count("SELECT COUNT(*) FROM datasets WHERE id=? AND COALESCE(deletedAt,0)=0", new String[]{id}) != 1)
            throw new IllegalArgumentException("数据库不存在，请刷新列表后重试。");
        putMeta("activeDataset", id);
        activeId = id;
        cleanDatasetV423Locked(id);
        clearAdvancedCache();
        return stats();
    }

    public synchronized String getDatabaseName(String id) {
        requireReady();
        if (id != null && !id.isEmpty()) {
            try (Cursor cursor = db.rawQuery("SELECT name FROM datasets WHERE id=?", new String[]{id})) {
                if (cursor.moveToFirst()) return cursor.getString(0);
            }
        }
        throw new IllegalArgumentException("数据库不存在，请刷新列表后重试。");
    }

    private File photoDir() {
        File dbDir = context.getDatabasePath(DATABASE_NAME).getParentFile();
        File appRoot = dbDir != null && dbDir.getParentFile() != null ? dbDir.getParentFile() : dbDir;
        File dir = new File(new File(appRoot, "files"), "photos");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    public synchronized JSONObject deleteDatabase(String id) throws JSONException {
        requireReady();
        getDatabaseName(id);
        List<String> orphanPhotos = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT file_name FROM record_photos WHERE dataset_id=?", new String[]{id})) {
            while (c.moveToNext()) orphanPhotos.add(c.getString(0));
        }
        String nextActive = activeId;
        db.beginTransaction();
        try {
            db.delete("notes", "dataset_id=?", new String[]{id});
            db.delete("record_photos", "dataset_id=?", new String[]{id});
            db.delete("task_items", "dataset_id=?", new String[]{id});
            db.delete("favorites", "dataset_id=?", new String[]{id});
            db.delete("record_anchors", "dataset_id=?", new String[]{id});
            db.delete("field_overrides", "dataset_id=?", new String[]{id});
            db.delete("history", "dataset_id=?", new String[]{id});
            db.delete("records", "dataset_id=?", new String[]{id});
            db.delete("datasets", "id=?", new String[]{id});
            db.delete("meta", "key=?", new String[]{"filterPresets:" + id});
            db.delete("meta", "key IN (?,?,?,?)", new String[]{
                    "idx_rev:" + id, "diag_rev:" + id, "diag_cache:" + id, "clean_v423:" + id
            });
            if (id.equals(activeId)) nextActive = mostRecentDataset();
            JSONObject state;
            try { state = new JSONObject(meta("uiState", "{}")); }
            catch (JSONException invalidState) { state = new JSONObject(); }
            if (id.equals(activeId) || id.equals(state.optString("databaseId")))
                db.delete("meta", "key=?", new String[]{"uiState"});
            putMeta("activeDataset", nextActive);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        File photoDir = photoDir();
        for (String fn : orphanPhotos) {
            if (fn != null && !fn.isEmpty() && !fn.contains("..") && !fn.contains("/")) {
                File f = new File(photoDir, fn);
                if (f.exists()) f.delete();
            }
        }
        activeId = nextActive;
        try {
            File idxFile = indexFile(id);
            if (idxFile.exists()) //noinspection ResultOfMethodCallIgnored
                idxFile.delete();
        } catch (Throwable ignored) {}
        clearAdvancedCache();
        try { db.execSQL("VACUUM"); } catch (RuntimeException ignored) {}
        return stats();
    }

    public synchronized JSONObject trashDatabase(String id) throws JSONException {
        requireReady();
        getDatabaseName(id);
        long now = System.currentTimeMillis();
        String nextActive = activeId;
        db.beginTransaction();
        try {
            db.execSQL("UPDATE datasets SET deletedAt=? WHERE id=?", new Object[]{now, id});
            if (id.equals(activeId)) nextActive = mostRecentDataset();
            putMeta("activeDataset", nextActive);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        activeId = nextActive;
        clearAdvancedCache();
        return stats();
    }

    public synchronized JSONArray listTrashedDatabases() throws JSONException {
        requireReady();
        JSONArray arr = new JSONArray();
        long now = System.currentTimeMillis();
        long sevenDays = 7L * 24L * 3600L * 1000L;
        try (Cursor c = db.rawQuery(
                "SELECT d.id,d.name,d.deletedAt,(SELECT COUNT(*) FROM records r WHERE r.dataset_id=d.id) "
                        + "FROM datasets d WHERE COALESCE(d.deletedAt,0)>0 ORDER BY d.deletedAt DESC", null)) {
            while (c.moveToNext()) {
                long deletedAt = c.getLong(2);
                long remainMs = Math.max(0L, sevenDays - (now - deletedAt));
                int daysLeft = (int) Math.max(1L, Math.ceil(remainMs / (24.0 * 3600.0 * 1000.0)));
                arr.put(new JSONObject()
                        .put("id", c.getString(0))
                        .put("name", c.getString(1))
                        .put("deletedAt", deletedAt)
                        .put("count", c.getLong(3))
                        .put("daysLeft", daysLeft));
            }
        }
        return arr;
    }

    public synchronized JSONObject restoreDatabase(String id) throws JSONException {
        requireReady();
        getDatabaseName(id);
        db.execSQL("UPDATE datasets SET deletedAt=0 WHERE id=?", new Object[]{id});
        activeId = id;
        putMeta("activeDataset", id);
        cleanDatasetV423Locked(id);
        clearAdvancedCache();
        return stats();
    }

    public synchronized int purgeExpiredTrashedDatabases(long maxAgeMs) throws JSONException {
        long cutoff = System.currentTimeMillis() - maxAgeMs;
        List<String> expired = new ArrayList<>();
        try (Cursor c = db.rawQuery(
                "SELECT id FROM datasets WHERE COALESCE(deletedAt,0)>0 AND deletedAt<?",
                new String[]{String.valueOf(cutoff)})) {
            while (c.moveToNext()) expired.add(c.getString(0));
        }
        for (String id : expired) {
            try { deleteDatabase(id); } catch (RuntimeException ignored) {}
        }
        return expired.size();
    }

    public synchronized String findPreviousDatasetByName(String name, String excludeId) {
        requireReady();
        if (name == null || name.trim().isEmpty()) return "";
        String base = name.trim().replaceFirst("（\\d+）$", "").trim();
        try (Cursor c = db.rawQuery(
                "SELECT id FROM datasets WHERE (name=? OR name LIKE ?) AND id<>? AND COALESCE(deletedAt,0)=0 ORDER BY createdAt DESC,rowid DESC LIMIT 1",
                new String[]{base, base + "（%", excludeId == null ? "" : excludeId})) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    private String mostRecentDataset() {
        try (Cursor cursor = db.rawQuery("SELECT id FROM datasets WHERE COALESCE(deletedAt,0)=0 ORDER BY createdAt DESC,rowid DESC LIMIT 1", null)) {
            return cursor.moveToFirst() ? cursor.getString(0) : "";
        }
    }

    /** Writes UTF-8 BOM CSV; includes local notes/backup phone columns only if notes exist for exported rows. */
    public synchronized void exportCsv(String databaseId, OutputStream output) throws IOException, JSONException {
        requireReady();
        if (databaseId == null || databaseId.isEmpty()) throw new IOException("暂无数据库，请先导入 CSV 后再导出。");
        getDatabaseName(databaseId);
        if (count("SELECT COUNT(*) FROM records WHERE dataset_id=?", new String[]{databaseId}) == 0)
            throw new IOException("这个数据库没有可导出的数据。");
        boolean includeNotes = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND (remark<>'' OR phone<>'' OR COALESCE(status,'')<>'')", new String[]{databaseId}) > 0;
        boolean includeStatus = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND COALESCE(status,'')<>''", new String[]{databaseId}) > 0;
        exportIdsToCsv(databaseId, null, includeNotes, includeStatus, null, output);
    }

    public synchronized void exportFilteredCsv(String databaseId, String query, String requestedMode,
                                  String filtersJson, boolean allFields, OutputStream output) throws IOException, JSONException {
        requireReady();
        if (databaseId == null || databaseId.isEmpty()) throw new IOException("暂无数据库，请先导入资料后再导出。");
        getDatabaseName(databaseId);
        List<Long> matched = collectAllMatchingIds(databaseId, query, requestedMode, filtersJson, allFields);
        if (matched.isEmpty()) throw new IOException("当前筛选结果为空，没有可导出的记录。");
        boolean includeNotes = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND (remark<>'' OR phone<>'' OR COALESCE(status,'')<>'')", new String[]{databaseId}) > 0;
        boolean includeStatus = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND COALESCE(status,'')<>''", new String[]{databaseId}) > 0;
        exportIdsToCsv(databaseId, matched, includeNotes, includeStatus, null, output);
    }

    public synchronized void exportBatchScanCsv(String databaseId, String barcodesJson, OutputStream output) throws IOException, JSONException {
        requireReady();
        if (databaseId == null || databaseId.isEmpty()) throw new IOException("暂无数据库，请先导入资料后再导出。");
        getDatabaseName(databaseId);
        String prev = activeId;
        activeId = databaseId;
        JSONObject batch;
        try {
            batch = batchScanSearch(barcodesJson);
        } finally {
            activeId = prev;
        }
        JSONArray items = batch.getJSONArray("items");
        JSONArray unmatched = batch.getJSONArray("unmatched");
        if (items.length() == 0 && unmatched.length() == 0) {
            throw new IOException("没有可导出的扫码记录。");
        }
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) ids.add(items.getJSONObject(i).getLong("id"));
        List<String> unmatchedList = new ArrayList<>();
        for (int i = 0; i < unmatched.length(); i++) unmatchedList.add(unmatched.getString(i));
        boolean includeNotes = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND (remark<>'' OR phone<>'' OR COALESCE(status,'')<>'')", new String[]{databaseId}) > 0;
        boolean includeStatus = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND COALESCE(status,'')<>''", new String[]{databaseId}) > 0;
        exportIdsToCsv(databaseId, ids, includeNotes, includeStatus, unmatchedList, output);
    }

    private void exportIdsToCsv(String databaseId, List<Long> ids, boolean includeNotes, boolean includeStatus, List<String> unmatchedCodes, OutputStream output) throws IOException, JSONException {
        JSONArray headers;
        try (Cursor cursor = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{databaseId})) {
            if (!cursor.moveToFirst()) throw new IOException("数据库不存在，请刷新后重试。");
            headers = new JSONArray(cursor.getString(0));
        }
        int expectedLen = headers.length();
        List<String> headerList = new ArrayList<>(expectedLen);
        for (int i = 0; i < expectedLen; i++) headerList.add(headers.optString(i, ""));
        int accCol = CsvParser.findColumn(headerList, "account", "custno", "户号", "用户编号", "客户编号", "客户号", "用户号", "电力户号");
        int assetCol = CsvParser.findColumn(headerList, "asset", "资产号", "资产编号", "电表资产号", "表计资产号", "电能表资产号", "assetno", "assetnumber", "资产编码");
        int boxCol = CsvParser.findBoxAssetColumn(headerList);
        JSONArray outHeaders = new JSONArray(headers.toString());
        if (includeNotes) {
            outHeaders.put("本地备注");
            outHeaders.put("备用电话");
        }
        if (includeStatus) {
            outHeaders.put("巡检状态");
        }
        Writer writer = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        writer.write('\uFEFF');
        writeCsvRow(writer, outHeaders);

        if (ids == null) {
            String sql = (includeNotes || includeStatus)
                    ? "SELECT r.raw, COALESCE(n.remark,''), COALESCE(n.phone,''), COALESCE(n.status,'') FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? ORDER BY r.id"
                    : "SELECT raw FROM records WHERE dataset_id=? ORDER BY id";
            try (Cursor cursor = db.rawQuery(sql, new String[]{databaseId})) {
                while (cursor.moveToNext()) {
                    writeExportCursorRow(writer, cursor, expectedLen, accCol, assetCol, boxCol, includeNotes, includeStatus);
                }
            }
        } else if (!ids.isEmpty()) {
            for (int start = 0; start < ids.size(); start += ID_CHUNK) {
                int end = Math.min(ids.size(), start + ID_CHUNK);
                StringBuilder sql = new StringBuilder((includeNotes || includeStatus)
                        ? "SELECT r.raw, COALESCE(n.remark,''), COALESCE(n.phone,''), COALESCE(n.status,'') FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? AND r.id IN ("
                        : "SELECT raw FROM records WHERE dataset_id=? AND id IN (");
                List<String> args = new ArrayList<>();
                args.add(databaseId);
                for (int i = start; i < end; i++) {
                    if (i > start) sql.append(',');
                    sql.append('?');
                    args.add(String.valueOf(ids.get(i)));
                }
                sql.append((includeNotes || includeStatus) ? ") ORDER BY r.id" : ") ORDER BY id");
                try (Cursor cursor = db.rawQuery(sql.toString(), array(args))) {
                    while (cursor.moveToNext()) {
                        writeExportCursorRow(writer, cursor, expectedLen, accCol, assetCol, boxCol, includeNotes, includeStatus);
                    }
                }
            }
        }
        if (unmatchedCodes != null && !unmatchedCodes.isEmpty()) {
            for (String code : unmatchedCodes) {
                JSONArray tail = new JSONArray();
                tail.put("未匹配条码：" + code);
                for (int i = 1; i < outHeaders.length(); i++) tail.put("");
                writeCsvRow(writer, tail);
            }
        }
        writer.flush();
    }

    private static void writeExportCursorRow(Writer writer, Cursor cursor, int expectedLen,
                                             int accCol, int assetCol, int boxCol,
                                             boolean includeNotes, boolean includeStatus) throws IOException, JSONException {
        JSONArray row = new JSONArray(cursor.getString(0));
        if (row.length() != expectedLen) throw new IOException("有一条记录的列数与表头不一致，无法完整导出。");
        if (accCol >= 0 && accCol < expectedLen) row.put(accCol, excelSafeExportId(row.optString(accCol, "")));
        if (assetCol >= 0 && assetCol < expectedLen) row.put(assetCol, excelSafeExportId(row.optString(assetCol, "")));
        if (boxCol >= 0 && boxCol < expectedLen) row.put(boxCol, excelSafeExportId(row.optString(boxCol, "")));
        if (includeNotes) {
            row.put(cursor.getString(1));
            row.put(cursor.getString(2));
        }
        if (includeStatus) {
            row.put(NoteBackup.statusLabel(cursor.getString(3)));
        }
        writeCsvRow(writer, row);
    }

    private static String excelSafeExportId(String value) {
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

    private static void writeCsvRow(Writer writer, JSONArray values) throws IOException {
        for (int i = 0; i < values.length(); i++) {
            if (i > 0) writer.write(',');
            writer.write('"');
            writer.write(values.optString(i, "").replace("\"", "\"\""));
            writer.write('"');
        }
        writer.write("\r\n");
    }

    public synchronized JSONObject importCsv(InputStream input, String source) throws IOException, JSONException {
        return importFile(input, source, null);
    }

    public synchronized JSONObject importFile(InputStream input, String source, ImportProgress progress) throws IOException, JSONException {
        requireReady();
        BufferedInputStream bis = new BufferedInputStream(input, 32768);
        bis.mark(16);
        byte[] magic = new byte[4];
        int read = bis.read(magic);
        bis.reset();

        String lowerSource = source == null ? "" : source.trim().toLowerCase(Locale.ROOT);
        boolean isZip = read >= 4 && magic[0] == 'P' && magic[1] == 'K' && magic[2] == 3 && magic[3] == 4;
        boolean isOle = read >= 4 && (magic[0] & 255) == 0xD0 && (magic[1] & 255) == 0xCF && (magic[2] & 255) == 0x11 && (magic[3] & 255) == 0xE0;
        if (isOle || lowerSource.endsWith(".xls")) {
            throw new IOException("暂不支持旧版 .xls 格式，请用 Excel 另存为 .xlsx 或 CSV 后导入。原数据未变更。");
        }
        if (isZip || lowerSource.endsWith(".xlsx")) {
            return importXlsxStream(bis, source, progress);
        }
        return importCsvStream(bis, source, false, null, progress);
    }

    public synchronized File importCacheDir() {
        File dir = new File(context.getDatabasePath(DATABASE_NAME).getParentFile(), "import-tmp");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    /** Removes leftover temporary CSV/XLSX parser cache files without touching databases or notes. */
    public synchronized JSONObject clearImportCache() throws JSONException {
        File dir = importCacheDir();
        int files = 0;
        long bytes = 0;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isFile()) {
                    long len = child.length();
                    if (child.delete()) { files++; bytes += len; }
                }
            }
        }
        return new JSONObject().put("clearedFiles", files).put("freedBytes", bytes);
    }

    public synchronized int clearStaleImportCache(long maxAgeMs) {
        File dir = importCacheDir();
        File[] children = dir.listFiles();
        if (children == null) return 0;
        long cutoff = System.currentTimeMillis() - Math.max(0L, maxAgeMs);
        int removed = 0;
        for (File child : children) {
            if (child.isFile() && child.lastModified() < cutoff && child.delete()) {
                removed++;
            }
        }
        return removed;
    }

    public synchronized JSONObject importXlsxFile(File xlsxFile, String source, String sheetPath, ImportProgress progress) throws IOException, JSONException {
        requireReady();
        String[] encodingHolder = {"XLSX"};
        int[] areaColHolder = {-1};
        importFromConsumer(source, false, null, progress, encodingHolder, areaColHolder,
                consumer -> XlsxParser.streamFile(xlsxFile, sheetPath, consumer));
        return stats().put("encoding", encodingHolder[0]).put("missingArea", areaColHolder[0] < 0);
    }

    private JSONObject importXlsxStream(InputStream input, String source, ImportProgress progress) throws IOException, JSONException {
        String[] encodingHolder = {"XLSX"};
        int[] areaColHolder = {-1};
        File cacheDir = importCacheDir();
        importFromConsumer(source, false, null, progress, encodingHolder, areaColHolder,
                consumer -> XlsxParser.stream(input, cacheDir, null, consumer));
        return stats().put("encoding", encodingHolder[0]).put("missingArea", areaColHolder[0] < 0);
    }

    private JSONObject importCsvStream(InputStream input, String source, boolean demo, String seedMarker, ImportProgress progress) throws IOException, JSONException {
        String[] encodingHolder = {"UTF-8"};
        int[] areaColHolder = {-1};
        File cacheDir = importCacheDir();
        importFromConsumer(source, demo, seedMarker, progress, encodingHolder, areaColHolder,
                consumer -> CsvParser.stream(input, cacheDir, consumer));
        return stats().put("encoding", encodingHolder[0]).put("missingArea", areaColHolder[0] < 0);
    }

    private interface StreamDriver {
        void drive(CsvParser.StreamConsumer consumer) throws IOException;
    }

    private static String resolveCleanName(CsvParser.TableMeta meta, List<String> row) {
        String n = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.nameColumn));
        if (n.isEmpty() && meta.standardNameColumn >= 0) {
            n = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.standardNameColumn));
        }
        return n;
    }

    private void cleanAllDatasetsV423Locked() {
        List<String> dsIds = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT id FROM datasets WHERE COALESCE(deletedAt,0)=0", null)) {
            while (c.moveToNext()) dsIds.add(c.getString(0));
        } catch (Exception ignored) { return; }
        for (String dsId : dsIds) {
            try { cleanDatasetV423Locked(dsId); } catch (Exception ignored) {}
        }
    }

    /**
     * One-time idempotent cleanup per dataset (v4.2.3):
     * 1) Purges gateway/assessment meter rows (公用配变 / 考核关口 / 变电站 / 分元件 / 线路损失电量)
     * 2) Recovers "#N/A" customer names from `标准户名`
     * 3) Normalizes "#N/A" placeholders in boxAsset/boxRow/boxColumn/area/standardArea/address to ""
     */
    private void cleanDatasetV423Locked(String dsId) {
        if (dsId == null || dsId.isEmpty()) return;
        String flagKey = "clean_v423:" + dsId;
        if ("1".equals(meta(flagKey, ""))) return;

        String[] headers = loadDatasetHeaders(dsId);
        boolean hasGwHeader = false;
        int stdNameCol = -1;
        for (int i = 0; i < headers.length; i++) {
            String h = headers[i] == null ? "" : headers[i].replaceAll("\\s+", "");
            if (cn.tongshi.lookup.core.repo.MeterCategoryRules.isGatewayHeader(h)) hasGwHeader = true;
            if (stdNameCol < 0 && (h.equals("标准户名") || h.equals("标准用户名称") || h.equals("标准客户名称") || h.equalsIgnoreCase("standardname"))) {
                stdNameCol = i;
            }
        }

        List<Long> gwIds = new ArrayList<>();
        if (hasGwHeader) {
            try (Cursor c = db.rawQuery(
                    "SELECT id,raw FROM records WHERE dataset_id=? AND ("
                            + "raw LIKE '%关口%' OR raw LIKE '%公用配变%' OR raw LIKE '%变电站%' "
                            + "OR raw LIKE '%分元件%' OR raw LIKE '%损失电量%' OR raw LIKE '%配变关口%' OR raw LIKE '%台区考核%')",
                    new String[]{dsId})) {
                while (c.moveToNext()) {
                    long rid = c.getLong(0);
                    String[] vals = parseRawValues(c.getString(1));
                    if (cn.tongshi.lookup.core.repo.MeterCategoryRules.isGatewayMeter(headers, vals)) {
                        gwIds.add(rid);
                    }
                }
            } catch (Exception ignored) {}
        }

        List<long[]> fixNameIds = new ArrayList<>();
        List<String> fixNameVals = new ArrayList<>();
        List<String> fixNamePys = new ArrayList<>();
        try (Cursor c = db.rawQuery(
                "SELECT id,raw FROM records WHERE dataset_id=? AND (TRIM(name)='' OR UPPER(TRIM(name)) IN ('#N/A','N/A','NA','NULL','NONE','-','--','—','/','无','空','暂无','未填'))",
                new String[]{dsId})) {
            while (c.moveToNext()) {
                long rid = c.getLong(0);
                String[] vals = parseRawValues(c.getString(1));
                String fallback = (stdNameCol >= 0 && stdNameCol < vals.length)
                        ? cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(vals[stdNameCol]) : "";
                fixNameIds.add(new long[]{rid});
                fixNameVals.add(fallback);
                fixNamePys.add(PinyinHelper.initials(fallback));
            }
        } catch (Exception ignored) {}

        int removedGw = gwIds.size();
        db.beginTransaction();
        try {
            if (!gwIds.isEmpty()) {
                String[] childTables = {"records", "notes", "favorites", "task_items", "record_tags", "field_overrides", "record_anchors"};
                for (int start = 0; start < gwIds.size(); start += ID_CHUNK) {
                    int end = Math.min(gwIds.size(), start + ID_CHUNK);
                    StringBuilder inSql = new StringBuilder();
                    for (int i = start; i < end; i++) {
                        if (i > start) inSql.append(',');
                        inSql.append(gwIds.get(i));
                    }
                    String idList = inSql.toString();
                    for (String tbl : childTables) {
                        String idCol = "records".equals(tbl) ? "id" : "record_id";
                        try {
                            db.execSQL("DELETE FROM " + tbl + " WHERE dataset_id=? AND " + idCol + " IN (" + idList + ")", new Object[]{dsId});
                        } catch (Exception ignored) {}
                    }
                }
            }
            if (!fixNameIds.isEmpty()) {
                try (SQLiteStatement up = db.compileStatement("UPDATE records SET name=?,namePinyin=? WHERE id=?")) {
                    for (int i = 0; i < fixNameIds.size(); i++) {
                        up.clearBindings();
                        up.bindString(1, fixNameVals.get(i));
                        up.bindString(2, fixNamePys.get(i));
                        up.bindLong(3, fixNameIds.get(i)[0]);
                        up.executeUpdateDelete();
                    }
                }
            }
            db.execSQL("UPDATE records SET boxAsset='' WHERE dataset_id=? AND boxAsset<>'' AND UPPER(TRIM(boxAsset)) IN ('#N/A','N/A','NA','NULL','NONE','-','--','—','/','无','空','暂无','未填','0')",
                    new Object[]{dsId});
            String[] cleanCols = {"boxRow", "boxColumn", "area", "standardArea", "address"};
            for (String col : cleanCols) {
                db.execSQL("UPDATE records SET " + col + "='' WHERE dataset_id=? AND " + col + "<>'' AND UPPER(TRIM(" + col + ")) IN ('#N/A','N/A','NA','NULL','NONE','-','--','—','/','无','空','暂无','未填')",
                        new Object[]{dsId});
            }
            putMeta(flagKey, "1");
            bumpIndexRev(dsId);
            db.delete("meta", "key IN (?,?)", new String[]{"diag_rev:" + dsId, "diag_cache:" + dsId});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        try {
            File idxFile = indexFile(dsId);
            if (idxFile.exists()) //noinspection ResultOfMethodCallIgnored
                idxFile.delete();
        } catch (Throwable ignored) {}
        invalidateDatasetRowCountLocked(dsId);
        if (dsId.equals(activeId)) {
            cachedScanProfile = null;
            advancedCacheKey = "";
            advancedCacheIds.clear();
            scheduleCopyOnWriteIndexRebuild(dsId);
        }
        try {
            android.util.Log.i("TSCLEAN", "CLEAN_V423 ds=" + dsId + " removedGw=" + removedGw + " fixedNames=" + fixNameIds.size());
        } catch (Throwable ignored) {}
    }

    private void importFromConsumer(String source, boolean demo, String seedMarker, ImportProgress progress,
                                    String[] encodingOut, int[] areaColOut, StreamDriver driver) throws IOException {
        clearAdvancedCache();
        String normalizedSource = source == null || source.trim().isEmpty() ? "导入的 CSV" : source.trim();
        String id = UUID.randomUUID().toString();
        String base = normalizedSource.replaceFirst("(?i)\\.(csv|xlsx)$", "");
        String name = availableName(base);
        db.beginTransaction();
        try {
            final CsvParser.TableMeta[] metaHolder = {null};
            final String[][] headersHolder = {new String[0]};
            final SQLiteStatement[] stmtHolder = {null};
            final int[] countHolder = {0};
            try {
                driver.drive(new CsvParser.StreamConsumer() {
                    @Override public void onMeta(CsvParser.TableMeta meta) {
                        metaHolder[0] = meta;
                        headersHolder[0] = meta.headers.toArray(new String[0]);
                        encodingOut[0] = meta.encoding;
                        areaColOut[0] = meta.areaColumn;
                        insertDataset(id, name, normalizedSource, new JSONArray(meta.headers).toString(),
                                meta.encoding, System.currentTimeMillis(), demo);
                        stmtHolder[0] = db.compileStatement("INSERT INTO records(dataset_id,account,name,asset,area,phone,boxAsset,boxRow,boxColumn,areaCode,standardArea,address,namePinyin,areaPinyin,assetTail5,raw,autoTags) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
                    }

                    @Override public void onRow(List<String> row) {
                        CsvParser.TableMeta meta = metaHolder[0];
                        String[] headersArr = headersHolder[0];
                        String[] rowArr = row.toArray(new String[0]);
                        if (cn.tongshi.lookup.core.repo.MeterCategoryRules.isGatewayMeter(headersArr, rowArr)) {
                            return;
                        }
                        SQLiteStatement statement = stmtHolder[0];
                        statement.clearBindings();
                        statement.bindString(1, id);
                        statement.bindString(2, meta.value(row, meta.accountColumn));
                        String custName = resolveCleanName(meta, row);
                        statement.bindString(3, custName);
                        String assetVal = meta.value(row, meta.assetColumn);
                        statement.bindString(4, assetVal);
                        String areaVal = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.areaColumn));
                        statement.bindString(5, areaVal);
                        String rawPhone = meta.value(row, meta.phoneColumn);
                        String primaryPhone = PhoneNumbers.normalize(rawPhone);
                        if (primaryPhone.isEmpty()) {
                            List<String> phones = PhoneNumbers.extractAll(rawPhone);
                            if (!phones.isEmpty()) primaryPhone = phones.get(0);
                        }
                        statement.bindString(6, primaryPhone);
                        statement.bindString(7, cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(meta.value(row, meta.boxAssetColumn)));
                        statement.bindString(8, cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.boxRowColumn)));
                        statement.bindString(9, cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.boxColumnColumn)));
                        statement.bindString(10, CsvParser.normalizeIdentifier(meta.value(row, meta.areaCodeColumn)));
                        String stdArea = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.standardAreaColumn));
                        statement.bindString(11, stdArea);
                        statement.bindString(12, cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.addressColumn)));
                        statement.bindString(13, PinyinHelper.initials(custName));
                        statement.bindString(14, PinyinHelper.initials(areaVal.isEmpty() ? stdArea : areaVal));
                        statement.bindString(15, computeAssetTail5(assetVal));
                        statement.bindString(16, new JSONArray(row).toString());
                        String autoTags = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(headersArr, rowArr);
                        statement.bindString(17, autoTags);
                        statement.executeInsert();
                        int c = ++countHolder[0];
                        if (progress != null && c % 2000 == 0) progress.onProgress(c);
                    }
                });
            } finally {
                if (stmtHolder[0] != null) stmtHolder[0].close();
            }
            putMeta("clean_v423:" + id, "1");
            putMeta("activeDataset", id);
            if (seedMarker != null) putMeta(seedMarker, "1");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        activeId = id;
    }

    private String availableName(String base) {
        if (base.isEmpty()) base = "导入的数据库";
        String name = base;
        int suffix = 2;
        while (count("SELECT COUNT(*) FROM datasets WHERE name=?", new String[]{name}) > 0) name = base + "（" + suffix++ + "）";
        return name;
    }

    private void insertDataset(String id, String name, String source, String headers, String encoding, long createdAt, boolean demo) {
        ContentValues values = new ContentValues();
        values.put("id", id); values.put("name", name); values.put("source", source); values.put("headers", headers);
        values.put("encoding", encoding); values.put("createdAt", createdAt); values.put("isDemo", demo ? 1 : 0);
        db.insertOrThrow("datasets", null, values);
    }

    public JSONObject search(String query, String requestedMode, int requestedLimit, int requestedOffset) throws JSONException {
        FastSearchIndex idx = this.memIndex;
        if (ready && overlaysReady && idx != null && !idx.datasetId.isEmpty()
                && idx.datasetId.equals(this.activeId) && idx.datasetId.equals(this.overlaysDatasetId)) {
            String mode = normalizeMode(requestedMode);
            if (!"scan".equals(mode)) {
                long t0 = System.currentTimeMillis();
                JSONObject res = idx.searchEnriched(
                        query, mode, Math.max(1, Math.min(200, requestedLimit)), Math.max(0, requestedOffset), false,
                        activeHomeCardColsCsv, locatedKeysSnapshot, activeManualTagsCache, activeTasksCache);
                long ms = System.currentTimeMillis() - t0;
                if (ms >= 8) {
                    try { android.util.Log.i("TSSEARCH", "ram mode=" + mode + " total=" + res.optLong("total") + " ms=" + ms); }
                    catch (Throwable ignored) {}
                }
                return res;
            }
        }
        synchronized (this) {
            requireReady();
            FastSearchIndex built = ensureMemIndexLocked(activeId);
            if (built != null) {
                String mode = normalizeMode(requestedMode);
                if (!"scan".equals(mode)) {
                    return built.searchEnriched(
                            query, mode, Math.max(1, Math.min(200, requestedLimit)), Math.max(0, requestedOffset), false,
                            activeHomeCardColsCsv, locatedKeysSnapshot, activeManualTagsCache, activeTasksCache);
                }
            }
            JSONObject res = searchIn(activeId, query, requestedMode, requestedLimit, requestedOffset, null);
            enrichSearchResultSafe(activeId, res);
            return res;
        }
    }

    /** Single-shot cold-start bundle: returns state + stats + first 60 home cards + history in 1 bridge call. */
    public JSONObject bootstrapHome() throws JSONException {
        long t0 = System.currentTimeMillis();
        JSONObject uiState;
        JSONObject st;
        JSONArray hist;
        JSONObject initialSearch;
        synchronized (this) {
            requireReady();
            ensureMemIndexLocked(activeId);
            uiState = loadUiState();
            st = stats();
            hist = history();
        }
        initialSearch = search("", "all", 60, 0);
        try { android.util.Log.i("TSBOOT", "bootstrapHome ms=" + (System.currentTimeMillis() - t0) + " rows=" + st.optLong("count")); }
        catch (Throwable ignored) {}
        return new JSONObject()
                .put("state", uiState)
                .put("stats", st)
                .put("initialSearch", initialSearch)
                .put("history", hist);
    }

    public synchronized void warmSearchIndex() {
        requireReady();
        ensureMemIndexLocked(activeId);
    }

    /** Atomically rebuilds and swaps the active in-memory index in background without ever blanking memIndex. */
    private void scheduleCopyOnWriteIndexRebuild(final String targetDatasetId) {
        if (targetDatasetId == null || targetDatasetId.isEmpty() || !targetDatasetId.equals(this.activeId)) return;
        if (cowRebuildRunning) return;
        cowRebuildRunning = true;
        Thread t = new Thread(() -> {
            try {
                final SQLiteDatabase targetDb;
                final int expectedRows;
                final int rev;
                synchronized (DataStore.this) {
                    if (!ready || db == null || !targetDatasetId.equals(activeId)) return;
                    targetDb = db;
                    expectedRows = (int) Math.min(MEM_INDEX_MAX_ROWS, cachedDatasetRowCountLocked(targetDatasetId));
                    rev = indexRev(targetDatasetId);
                }
                long t0 = System.currentTimeMillis();
                FastSearchIndex rebuilt = FastSearchIndex.build(targetDb, targetDatasetId, expectedRows);
                synchronized (DataStore.this) {
                    if (ready && targetDatasetId.equals(activeId)) {
                        refreshActiveOverlaysLocked(targetDatasetId);
                        memIndex = rebuilt;
                    }
                }
                saveIndexAsync(rebuilt, rev);
                try { android.util.Log.i("TSIDX", "COW_SWAP rows=" + rebuilt.size + " rev=" + rev + " ms=" + (System.currentTimeMillis() - t0)); }
                catch (Throwable ignored) {}
            } catch (Throwable ignored) {
            } finally {
                cowRebuildRunning = false;
            }
        }, "tsidx-cow");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Delayed non-blocking autoTags backfill (safe chunks of 1500 rows so UI never stalls). */
    public void runAutoTagsBackfillIfNeeded() {
        final String target;
        final SQLiteDatabase targetDb;
        synchronized (this) {
            if (!ready || activeId.isEmpty() || db == null) return;
            target = activeId;
            targetDb = db;
        }
        String metaKey = "autotags_v411_" + target;
        String[] headers;
        synchronized (this) {
            try (Cursor mc = targetDb.rawQuery("SELECT value FROM meta WHERE key=?", new String[]{metaKey})) {
                if (mc.moveToFirst() && "1".equals(mc.getString(0))) return;
            } catch (Exception ignored) { return; }
            try (Cursor hc = targetDb.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{target})) {
                if (!hc.moveToFirst()) return;
                JSONArray hArr = new JSONArray(hc.getString(0));
                headers = new String[hArr.length()];
                for (int i = 0; i < hArr.length(); i++) headers[i] = hArr.optString(i, "");
            } catch (Exception e) { return; }
            try { targetDb.execSQL("UPDATE records SET autoTags='' WHERE dataset_id=?", new String[]{target}); }
            catch (Exception ignored) {}
        }
        List<String> pvAliases = new ArrayList<>();
        List<String> evAliases = new ArrayList<>();
        try {
            String rawAlias = AppSettings.remoteHeaderAliases(context);
            if (rawAlias != null && !rawAlias.isEmpty()) {
                JSONObject ao = new JSONObject(rawAlias);
                JSONArray pa = ao.optJSONArray("pv");
                if (pa != null) for (int i = 0; i < pa.length(); i++) pvAliases.add(pa.optString(i, ""));
                JSONArray ea = ao.optJSONArray("ev");
                if (ea != null) for (int i = 0; i < ea.length(); i++) evAliases.add(ea.optString(i, ""));
            }
        } catch (Exception ignored) {}

        long lastId = 0L;
        final int CHUNK = 1500;
        while (true) {
            List<long[]> idBatch = new ArrayList<>();
            List<String> tagBatch = new ArrayList<>();
            synchronized (this) {
                if (!ready || db == null) return;
                try (Cursor c = db.rawQuery(
                        "SELECT id,raw FROM records WHERE dataset_id=? AND id>? ORDER BY id LIMIT " + CHUNK,
                        new String[]{target, String.valueOf(lastId)})) {
                    while (c.moveToNext()) {
                        long rid = c.getLong(0);
                        lastId = rid;
                        idBatch.add(new long[]{rid});
                        tagBatch.add(c.getString(1));
                    }
                } catch (Exception ignored) { return; }
            }
            if (idBatch.isEmpty()) break;
            List<Long> updIds = new ArrayList<>();
            List<String> updTags = new ArrayList<>();
            for (int i = 0; i < idBatch.size(); i++) {
                String rawJson = tagBatch.get(i);
                if (rawJson == null || rawJson.isEmpty()) continue;
                try {
                    JSONArray rowArr = new JSONArray(rawJson);
                    String[] vals = new String[rowArr.length()];
                    for (int j = 0; j < rowArr.length(); j++) vals[j] = rowArr.optString(j, "");
                    String csv = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(
                            headers, vals, pvAliases, evAliases);
                    if (!csv.isEmpty()) {
                        updIds.add(idBatch.get(i)[0]);
                        updTags.add(csv);
                    }
                } catch (Exception ignored) {}
            }
            if (!updIds.isEmpty()) {
                synchronized (this) {
                    if (!ready || db == null) return;
                    db.beginTransaction();
                    try (SQLiteStatement up = db.compileStatement("UPDATE records SET autoTags=? WHERE id=?")) {
                        for (int i = 0; i < updIds.size(); i++) {
                            up.clearBindings();
                            up.bindString(1, updTags.get(i));
                            up.bindLong(2, updIds.get(i));
                            up.executeUpdateDelete();
                        }
                        db.setTransactionSuccessful();
                    } catch (Exception ignored) {
                    } finally {
                        db.endTransaction();
                    }
                }
            }
            if (idBatch.size() < CHUNK) break;
            try { Thread.sleep(25); } catch (InterruptedException e) { return; }
        }
        synchronized (this) {
            if (!ready || db == null) return;
            putMeta(metaKey, "1");
            advancedCacheKey = "";
        }
    }

    private File indexFile(String datasetId) {
        String safe = String.valueOf(datasetId == null ? "" : datasetId).replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(new File(context.getFilesDir(), "search_idx"), safe + ".tsidx");
    }

    private int indexRev(String datasetId) {
        try { return Integer.parseInt(meta("idx_rev:" + datasetId, "1")); }
        catch (Exception ignored) { return 1; }
    }

    private int bumpIndexRev(String datasetId) {
        int next = indexRev(datasetId) + 1;
        putMeta("idx_rev:" + datasetId, String.valueOf(next));
        return next;
    }

    private void saveIndexAsync(final FastSearchIndex idx, final int rev) {
        if (idx == null || idx.datasetId == null || idx.datasetId.isEmpty()) return;
        final File target = indexFile(idx.datasetId);
        Thread t = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            boolean ok = idx.saveToFile(target, rev);
            try { android.util.Log.i("TSIDX", "SAVE ok=" + ok + " rows=" + idx.size + " rev=" + rev + " ms=" + (System.currentTimeMillis() - t0)); }
            catch (Throwable ignored) {}
        }, "tsidx-save");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private FastSearchIndex ensureMemIndexLocked(String datasetId) {
        if (datasetId == null || datasetId.isEmpty()) return null;
        FastSearchIndex cur = this.memIndex;
        if (cur != null && datasetId.equals(cur.datasetId)) {
            if (!overlaysReady || !datasetId.equals(overlaysDatasetId)) {
                refreshActiveOverlaysLocked(datasetId);
            }
            return cur;
        }
        long rowCount = cachedDatasetRowCountLocked(datasetId);
        if (rowCount < 0 || rowCount > MEM_INDEX_MAX_ROWS) return null;
        int rev = indexRev(datasetId);
        File snap = indexFile(datasetId);
        long t0 = System.currentTimeMillis();
        FastSearchIndex loaded = FastSearchIndex.loadFromFile(snap, datasetId, (int) rowCount, rev);
        if (loaded != null) {
            refreshActiveOverlaysLocked(datasetId);
            try { android.util.Log.i("TSIDX", "HIT rows=" + loaded.size + " ms=" + (System.currentTimeMillis() - t0)); }
            catch (Throwable ignored) {}
            if (datasetId.equals(this.activeId)) this.memIndex = loaded;
            return loaded;
        }
        FastSearchIndex built = FastSearchIndex.build(db, datasetId, (int) rowCount);
        refreshActiveOverlaysLocked(datasetId);
        try { android.util.Log.i("TSIDX", "BUILD rows=" + built.size + " ms=" + (System.currentTimeMillis() - t0)); }
        catch (Throwable ignored) {}
        if (datasetId.equals(this.activeId)) {
            this.memIndex = built;
        }
        saveIndexAsync(built, rev);
        return built;
    }

    public synchronized JSONObject searchAdvanced(String query, String requestedMode, int requestedLimit, int requestedOffset,
                                     String areaCode, String area, String address) throws JSONException {
        requireReady();
        return searchIn(activeId, query, requestedMode, requestedLimit, requestedOffset,
                new SearchFilters(areaCode, area, address));
    }

    private static String[] splitTokens(String q) {
        if (q == null || q.isEmpty()) return new String[0];
        String[] parts = CsvParser.normalizeWidthAndSpaces(q).trim().split("\\s+");
        List<String> out = new ArrayList<>();
        for (String p : parts) if (!p.isEmpty()) out.add(p);
        return out.toArray(new String[0]);
    }

    private JSONObject searchIn(String datasetId, String query, String requestedMode, int requestedLimit,
                                int requestedOffset, SearchFilters filters) throws JSONException {
        String q = CsvParser.normalizeWidthAndSpaces(query).trim();
        String mode = normalizeMode(requestedMode);
        int limit = Math.max(1, Math.min(200, requestedLimit)), offset = Math.max(0, requestedOffset);
        if ("scan".equals(mode)) return scanSearch(datasetId, q, limit, offset);
        if ("tail".equals(mode)) return tailSearch(q, limit, offset);
        if ("boxExact".equals(mode)) return exactBoxSearch(datasetId, q, limit, offset);
        boolean hasFilters = filters != null && !filters.empty();
        if (!q.isEmpty() && !hasFilters && ("all".equals(mode) || "box".equals(mode)) &&
                count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE", new String[]{datasetId, q}) > 0)
            return exactBoxSearch(datasetId, q, limit, offset);

        StringBuilder base = new StringBuilder("r.dataset_id=?");
        List<String> baseArgs = new ArrayList<>();
        baseArgs.add(datasetId);
        if (hasFilters) appendAdvancedFilters(base, baseArgs, filters);
        JSONArray items = new JSONArray();
        String fromJoin = "records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id";
        String selectCols = "r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,'')";

        if (q.isEmpty()) {
            List<String> args = new ArrayList<>(baseArgs);
            int fetchLimit = offset == 0 ? limit + 1 : limit;
            args.add(String.valueOf(fetchLimit)); args.add(String.valueOf(offset));
            boolean hadMore = appendItemsProbed(items, datasetId,
                    "SELECT " + selectCols + " FROM " + fromJoin + " WHERE " + base + " ORDER BY r.id LIMIT ? OFFSET ?",
                    array(args), limit);
            long total = (offset == 0 && !hadMore)
                    ? items.length()
                    : count("SELECT COUNT(*) FROM " + fromJoin + " WHERE " + base, array(baseArgs));
            return result(datasetId, items, total, offset, 0);
        }

        String[] tokens = splitTokens(q);
        boolean multiToken = tokens.length > 1;
        String[] exactCols = "all".equals(mode) ? new String[]{"r.account", "r.name", "r.asset", "r.boxAsset"}
                : new String[]{"box".equals(mode) ? "r.boxAsset" : "r." + mode};
        String[] tokenCols = "all".equals(mode)
                ? new String[]{"r.account", "r.name", "r.asset", "r.boxAsset", "r.area", "r.standardArea", "r.address", "n.remark", "n.phone"}
                : ("name".equals(mode)
                    ? new String[]{"r.name", "n.remark"}
                    : new String[]{"box".equals(mode) ? "r.boxAsset" : "r." + mode});

        StringBuilder exact = new StringBuilder("(");
        List<String> exactArgs = new ArrayList<>();
        for (int i = 0; i < exactCols.length; i++) {
            if (i > 0) exact.append(" OR ");
            exact.append(exactCols[i]).append(" = ? COLLATE NOCASE");
            exactArgs.add(q);
        }
        exact.append(')');

        StringBuilder contains = new StringBuilder("(");
        List<String> containsArgs = new ArrayList<>();
        for (int t = 0; t < tokens.length; t++) {
            if (t > 0) contains.append(" AND ");
            String pattern = likePattern(tokens[t]);
            contains.append('(');
            for (int c = 0; c < tokenCols.length; c++) {
                if (c > 0) contains.append(" OR ");
                contains.append(tokenCols[c]).append(" LIKE ? ESCAPE '\\'");
                containsArgs.add(pattern);
            }
            if (("all".equals(mode) || "name".equals(mode)) && PinyinHelper.isAsciiLetters(tokens[t])) {
                String pyPattern = likePattern(tokens[t].toLowerCase(Locale.ROOT));
                contains.append(" OR r.namePinyin LIKE ? ESCAPE '\\'");
                containsArgs.add(pyPattern);
                if ("all".equals(mode)) {
                    contains.append(" OR r.areaPinyin LIKE ? ESCAPE '\\'");
                    containsArgs.add(pyPattern);
                }
            }
            contains.append(')');
        }
        contains.append(')');

        int fetchLimit = offset == 0 ? limit + 1 : limit;
        List<String> selectArgs = new ArrayList<>(exactArgs);
        selectArgs.addAll(baseArgs);
        selectArgs.addAll(containsArgs);
        selectArgs.add(String.valueOf(fetchLimit));
        selectArgs.add(String.valueOf(offset));

        long[] exactHitCounter = {0};
        boolean[] hadExtraRow = {false};
        String sql = "SELECT " + selectCols + ",r.address,r.namePinyin,r.areaPinyin,(CASE WHEN " + exact + " THEN 1 ELSE 0 END) AS isExact"
                + " FROM " + fromJoin + " WHERE " + base + " AND " + contains
                + " ORDER BY isExact DESC, r.id LIMIT ? OFFSET ?";
        try (Cursor cursor = db.rawQuery(sql, array(selectArgs))) {
            while (cursor.moveToNext()) {
                if (items.length() < limit) {
                    JSONObject item = summaryWithNotes(cursor, datasetId);
                    if (cursor.getInt(15) == 1) exactHitCounter[0]++;
                    if ("all".equals(mode)) {
                        attachMatchedHintForSummary(item, tokens, cursor);
                    } else if (!cursor.getString(9).isEmpty() || !cursor.getString(10).isEmpty()) {
                        attachMatchedNoteHint(item, tokens, cursor.getString(9), cursor.getString(10));
                    }
                    attachPinyinHintIfNeeded(item, tokens, mode, cursor.getString(13), cursor.getString(14));
                    items.put(item);
                } else {
                    hadExtraRow[0] = true;
                }
            }
        }

        long total, exactCount;
        if (offset == 0 && !hadExtraRow[0]) {
            total = items.length();
            exactCount = exactHitCounter[0];
        } else {
            List<String> countArgs = new ArrayList<>(exactArgs);
            countArgs.addAll(baseArgs);
            countArgs.addAll(containsArgs);
            String countSql = "SELECT COUNT(*), COALESCE(SUM(CASE WHEN " + exact + " THEN 1 ELSE 0 END), 0)"
                    + " FROM " + fromJoin + " WHERE " + base + " AND " + contains;
            try (Cursor cursor = db.rawQuery(countSql, array(countArgs))) {
                if (cursor.moveToFirst()) {
                    total = cursor.getLong(0);
                    exactCount = cursor.getLong(1);
                } else {
                    total = 0;
                    exactCount = 0;
                }
            }
        }

        JSONObject result = result(datasetId, items, total, offset, exactCount);
        if ("box".equals(mode) && !hasFilters && exactCount > 0 && exactCount == total)
            result.put("matchType", "box").put("boxAsset", q);
        return result;
    }

    private static void attachMatchedHintForSummary(JSONObject item, String[] tokens, Cursor cursor) throws JSONException {
        String remark = cursor.getString(9);
        String notePhone = cursor.getString(10);
        String address = cursor.getColumnCount() > 12 ? cursor.getString(12) : "";
        JSONArray hints = new JSONArray();
        for (String tok : tokens) {
            String low = tok.toLowerCase(Locale.ROOT);
            if (!remark.isEmpty() && remark.toLowerCase(Locale.ROOT).contains(low)) {
                addUniqueHint(hints, "本地备注", remark);
            } else if (!notePhone.isEmpty() && notePhone.toLowerCase(Locale.ROOT).contains(low)) {
                addUniqueHint(hints, "备用电话", notePhone);
            } else if (!address.isEmpty() && address.toLowerCase(Locale.ROOT).contains(low)
                    && !item.optString("area").toLowerCase(Locale.ROOT).contains(low)) {
                addUniqueHint(hints, "地址", address);
            }
        }
        if (hints.length() > 0) item.put("matchedFields", hints);
    }

    private static void attachPinyinHintIfNeeded(JSONObject item, String[] tokens, String mode, String namePy, String areaPy) throws JSONException {
        if (!"all".equals(mode) && !"name".equals(mode)) return;
        JSONArray hints = item.optJSONArray("matchedFields");
        if (hints == null) hints = new JSONArray();
        for (String tok : tokens) {
            if (!PinyinHelper.isAsciiLetters(tok)) continue;
            String low = tok.toLowerCase(Locale.ROOT);
            boolean direct = item.optString("account").toLowerCase(Locale.ROOT).contains(low)
                    || item.optString("name").toLowerCase(Locale.ROOT).contains(low)
                    || item.optString("asset").toLowerCase(Locale.ROOT).contains(low)
                    || item.optString("boxAsset").toLowerCase(Locale.ROOT).contains(low)
                    || item.optString("area").toLowerCase(Locale.ROOT).contains(low);
            if (direct) continue;
            if (!namePy.isEmpty() && namePy.contains(low)) {
                addUniqueHint(hints, "拼音匹配", item.optString("name"));
            } else if ("all".equals(mode) && !areaPy.isEmpty() && areaPy.contains(low)) {
                addUniqueHint(hints, "台区拼音", item.optString("area"));
            }
        }
        if (hints.length() > 0) item.put("matchedFields", hints);
    }

    private static void attachMatchedNoteHint(JSONObject item, String[] tokens, String remark, String notePhone) throws JSONException {
        JSONArray hints = new JSONArray();
        for (String tok : tokens) {
            String low = tok.toLowerCase(Locale.ROOT);
            if (!remark.isEmpty() && remark.toLowerCase(Locale.ROOT).contains(low)
                    && !item.optString("name").toLowerCase(Locale.ROOT).contains(low)) {
                addUniqueHint(hints, "本地备注", remark);
            }
            if (!notePhone.isEmpty() && notePhone.toLowerCase(Locale.ROOT).contains(low)) {
                addUniqueHint(hints, "备用电话", notePhone);
            }
        }
        if (hints.length() > 0) item.put("matchedFields", hints);
    }

    private static void addUniqueHint(JSONArray hints, String label, String value) throws JSONException {
        if (hints.length() >= 2) return;
        for (int i = 0; i < hints.length(); i++) {
            if (label.equals(hints.getJSONObject(i).optString("label"))) return;
        }
        hints.put(new JSONObject().put("label", label).put("value", value));
    }

    private static String likePattern(String value) {
        return "%" + value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    private static void appendAdvancedFilters(StringBuilder sql, List<String> args, SearchFilters filters) {
        if (!filters.areaCode.isEmpty()) {
            sql.append(" AND r.areaCode LIKE ? ESCAPE '\\'");
            args.add(likePattern(filters.areaCode));
        }
        if (!filters.area.isEmpty()) {
            sql.append(" AND (r.area LIKE ? ESCAPE '\\' OR r.standardArea LIKE ? ESCAPE '\\')");
            String pattern = likePattern(filters.area);
            args.add(pattern); args.add(pattern);
        }
        if (!filters.address.isEmpty()) {
            sql.append(" AND r.address LIKE ? ESCAPE '\\'");
            args.add(likePattern(filters.address));
        }
    }

    private static final class SearchFilters {
        final String areaCode, area, address;
        SearchFilters(String areaCode, String area, String address) {
            this.areaCode = clean(areaCode);
            this.area = clean(area);
            this.address = clean(address);
        }
        boolean empty() { return areaCode.isEmpty() && area.isEmpty() && address.isEmpty(); }
        private static String clean(String value) { return value == null ? "" : value.trim(); }
    }

    /** Dynamic all-column filtering; uses lock-free FastSearchIndex v2 when filters are empty for zero-spinner allFields search. */
    public JSONObject searchAdvanced(String query, String requestedMode, int requestedLimit, int requestedOffset,
                                     String filtersJson, boolean allFields) throws JSONException {
        List<AdvancedCondition> filters = parseAdvancedFilters(filtersJson);
        int limit = Math.max(1, Math.min(200, requestedLimit)), offset = Math.max(0, requestedOffset);
        String q = query == null ? "" : query.trim();
        if (filters.isEmpty() && !allFields) return search(q, requestedMode, limit, offset);
        String mode = normalizeMode(requestedMode);
        // When mode is a specific single field (e.g. name/account/asset/box), allFields does not change scope.
        if (filters.isEmpty() && !"all".equals(mode)) return search(q, mode, limit, offset);
        if (filters.isEmpty() && allFields && q.isEmpty()) return search("", mode, limit, offset);

        if (filters.isEmpty() && allFields) {
            FastSearchIndex idx = this.memIndex;
            if (ready && overlaysReady && idx != null && !idx.datasetId.isEmpty()
                    && idx.datasetId.equals(this.activeId) && idx.datasetId.equals(this.overlaysDatasetId)) {
                long t0 = System.currentTimeMillis();
                JSONObject res = idx.searchEnriched(
                        q, mode, limit, offset, true,
                        activeHomeCardColsCsv, locatedKeysSnapshot, activeManualTagsCache, activeTasksCache);
                long ms = System.currentTimeMillis() - t0;
                try { android.util.Log.i("TSSEARCH", "ramAll qlen=" + q.length() + " total=" + res.optLong("total") + " ms=" + ms); }
                catch (Throwable ignored) {}
                return res.put("advanced", true);
            }
            synchronized (this) {
                requireReady();
                FastSearchIndex built = ensureMemIndexLocked(activeId);
                if (built != null) {
                    return built.searchEnriched(
                            q, mode, limit, offset, true,
                            activeHomeCardColsCsv, locatedKeysSnapshot, activeManualTagsCache, activeTasksCache)
                            .put("advanced", true);
                }
                List<Long> matched = fastAllFieldsIds(activeId, q);
                long total = matched.size();
                JSONArray items = new JSONArray();
                if (offset < total) {
                    int end = Math.min(matched.size(), offset + limit);
                    List<Long> page = new ArrayList<>(matched.subList(offset, end));
                    appendItemsForIds(items, page);
                    attachAllFieldHints(items, splitTokens(q));
                }
                JSONObject outRes = result(activeId, items, total, offset, 0).put("advanced", true);
                enrichSearchResultSafe(activeId, outRes);
                return outRes;
            }
        }

        synchronized (this) {
            requireReady();
            List<Long> base = filters.isEmpty() ? allRecordIds() : advancedFilterIds(filters);
            if (base.isEmpty()) return result(activeId, new JSONArray(), 0, offset, 0).put("advanced", true);
            List<Long> matched = q.isEmpty()
                    ? base
                    : filterAdvancedIdsByQuery(base, q, mode, allFields);
            long total = matched.size();
            JSONArray items = new JSONArray();
            if (offset < total) {
                int end = Math.min(matched.size(), offset + limit);
                List<Long> page = new ArrayList<>(matched.subList(offset, end));
                appendItemsForIds(items, page);
                if (!q.isEmpty() && allFields) {
                    attachAllFieldHints(items, splitTokens(q));
                }
            }
            JSONObject outRes = result(activeId, items, total, offset, 0).put("advanced", true);
            enrichSearchResultSafe(activeId, outRes);
            return outRes;
        }
    }

    public synchronized JSONObject countAdvanced(String query, String requestedMode, String filtersJson, boolean allFields) throws JSONException {
        requireReady();
        List<AdvancedCondition> filters = parseAdvancedFilters(filtersJson);
        String q = query == null ? "" : query.trim();
        long total;
        if (filters.isEmpty() && !allFields) {
            total = search(q, requestedMode, 1, 0).optLong("total", 0);
        } else if (filters.isEmpty() && allFields) {
            String mode = normalizeMode(requestedMode);
            if (!"all".equals(mode) || q.isEmpty()) {
                total = search(q, mode, 1, 0).optLong("total", 0);
            } else {
                FastSearchIndex built = ensureMemIndexLocked(activeId);
                total = built != null
                        ? built.search(q, mode, 1, 0, true).optLong("total", 0)
                        : fastAllFieldsIds(activeId, q).size();
            }
        } else {
            List<Long> base = filters.isEmpty() ? allRecordIds() : advancedFilterIds(filters);
            if (base.isEmpty()) total = 0;
            else if (q.isEmpty()) total = base.size();
            else total = filterAdvancedIdsByQuery(base, q, normalizeMode(requestedMode), allFields).size();
        }
        return new JSONObject().put("total", total);
    }

    private List<Long> allRecordIds() {
        List<Long> ids = new ArrayList<>();
        try (Cursor cursor = db.rawQuery("SELECT id FROM records WHERE dataset_id=? ORDER BY id", new String[]{activeId})) {
            while (cursor.moveToNext()) ids.add(cursor.getLong(0));
        }
        return ids;
    }

    private List<Long> collectAllMatchingIds(String databaseId, String query, String requestedMode,
                                             String filtersJson, boolean allFields) {
        String prev = activeId;
        activeId = databaseId;
        try {
            List<AdvancedCondition> filters = parseAdvancedFilters(filtersJson);
            String q = query == null ? "" : query.trim();
            String mode = normalizeMode(requestedMode);
            if (filters.isEmpty() && !allFields) {
                if (q.isEmpty()) return allRecordIds();
                String[] tokens = splitTokens(q);
                String[] tokenCols = "all".equals(mode)
                        ? new String[]{"r.account", "r.name", "r.asset", "r.boxAsset", "r.area", "r.standardArea", "r.address", "n.remark", "n.phone"}
                        : ("name".equals(mode)
                            ? new String[]{"r.name", "n.remark"}
                            : new String[]{"box".equals(mode) ? "r.boxAsset" : "r." + mode});
                StringBuilder sql = new StringBuilder("SELECT r.id FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=?");
                List<String> args = new ArrayList<>();
                args.add(databaseId);
                for (String tok : tokens) {
                    String pat = likePattern(tok);
                    sql.append(" AND (");
                    for (int c = 0; c < tokenCols.length; c++) {
                        if (c > 0) sql.append(" OR ");
                        sql.append(tokenCols[c]).append(" LIKE ? ESCAPE '\\'");
                        args.add(pat);
                    }
                    if (("all".equals(mode) || "name".equals(mode)) && PinyinHelper.isAsciiLetters(tok)) {
                        String pyPat = likePattern(tok.toLowerCase(Locale.ROOT));
                        sql.append(" OR r.namePinyin LIKE ? ESCAPE '\\'");
                        args.add(pyPat);
                        if ("all".equals(mode)) {
                            sql.append(" OR r.areaPinyin LIKE ? ESCAPE '\\'");
                            args.add(pyPat);
                        }
                    }
                    sql.append(')');
                }
                sql.append(" ORDER BY r.id");
                List<Long> out = new ArrayList<>();
                try (Cursor cursor = db.rawQuery(sql.toString(), array(args))) {
                    while (cursor.moveToNext()) out.add(cursor.getLong(0));
                }
                return out;
            }
            List<Long> base = filters.isEmpty() ? allRecordIds() : advancedFilterIds(filters);
            return q.isEmpty() ? base : filterAdvancedIdsByQuery(base, q, mode, allFields);
        } finally {
            activeId = prev;
        }
    }

    private List<AdvancedCondition> parseAdvancedFilters(String json) {
        List<AdvancedCondition> result = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return result;
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length() && i < MAX_ADVANCED_CONDITIONS; i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                int index = item.optInt("i", -1);
                String op = item.optString("op", "contains");
                if (index == -2 && "hasNote".equals(op)) {
                    result.add(new AdvancedCondition(-2, "hasNote", Collections.emptyList()));
                    continue;
                }
                if (index == -3 && "missingPhone".equals(op)) {
                    result.add(new AdvancedCondition(-3, "missingPhone", Collections.emptyList()));
                    continue;
                }
                if (index == -4 && "missingBoxPos".equals(op)) {
                    result.add(new AdvancedCondition(-4, "missingBoxPos", Collections.emptyList()));
                    continue;
                }
                if (index == -5 && "statusOk".equals(op)) {
                    result.add(new AdvancedCondition(-5, "statusOk", Collections.emptyList()));
                    continue;
                }
                if (index == -6 && "statusIssue".equals(op)) {
                    result.add(new AdvancedCondition(-6, "statusIssue", Collections.emptyList()));
                    continue;
                }
                if (index == -7 && "statusReplace".equals(op)) {
                    result.add(new AdvancedCondition(-7, "statusReplace", Collections.emptyList()));
                    continue;
                }
                if (index == -8 && "statusFault".equals(op)) {
                    result.add(new AdvancedCondition(-8, "statusFault", Collections.emptyList()));
                    continue;
                }
                if (index == -9 && "statusUnreachable".equals(op)) {
                    result.add(new AdvancedCondition(-9, "statusUnreachable", Collections.emptyList()));
                    continue;
                }
                if (index == -10 && "tag".equals(op)) {
                    String singleTag = cn.tongshi.lookup.core.repo.MeterCategoryRules.normalizeTagKey(item.optString("v", ""));
                    if (!singleTag.isEmpty()) {
                        result.add(new AdvancedCondition(-10, "tag", Collections.singletonList(singleTag)));
                    }
                    continue;
                }
                if (index < 0) continue;
                if (!"contains".equals(op) && !"equals".equals(op)
                        && !"notContains".equals(op) && !"notEquals".equals(op)
                        && !"empty".equals(op) && !"notEmpty".equals(op)) continue;
                List<String> values = new ArrayList<>();
                JSONArray vs = item.optJSONArray("vs");
                if (vs != null) {
                    for (int j = 0; j < vs.length(); j++) {
                        String val = vs.optString(j, "").trim();
                        if (!val.isEmpty() && !values.contains(val)) values.add(val);
                    }
                }
                String single = item.optString("v", "").trim();
                if (!single.isEmpty() && !values.contains(single)) values.add(single);
                if (("contains".equals(op) || "equals".equals(op)
                        || "notContains".equals(op) || "notEquals".equals(op)) && values.isEmpty()) continue;
                result.add(new AdvancedCondition(index, op, values));
            }
        } catch (JSONException ignored) {}
        return result;
    }

    private List<Long> advancedFilterIds(List<AdvancedCondition> filters) {
        String key = advancedKey(filters);
        if (key.equals(advancedCacheKey)) return advancedCacheIds;

        // Strict tag filter (cond.index == -10) evaluated against FastSearchIndex v2 autoTags + manual record_tags
        Set<Long> tagAllowedIds = null;
        for (AdvancedCondition cond : filters) {
            if (cond.index == -10 && !cond.values.isEmpty()) {
                String tk = cond.values.get(0);
                Set<Long> manualIds = new HashSet<>();
                try (Cursor tc = db.rawQuery(
                        "SELECT record_id FROM record_tags WHERE dataset_id=? AND (',' || COALESCE(tags,'') || ',') LIKE ?",
                        new String[]{activeId, "%," + tk + ",%"})) {
                    while (tc.moveToNext()) manualIds.add(tc.getLong(0));
                } catch (Exception ignored) {}
                FastSearchIndex idx = ensureMemIndexLocked(activeId);
                Set<Long> matchedSet = new HashSet<>();
                if (idx != null) {
                    matchedSet.addAll(idx.matchTagIds(tk, manualIds));
                } else {
                    String[] headers = loadDatasetHeaders(activeId);
                    try (Cursor rc = db.rawQuery("SELECT id,raw FROM records WHERE dataset_id=?", new String[]{activeId})) {
                        while (rc.moveToNext()) {
                            long rid = rc.getLong(0);
                            if (manualIds.contains(rid)) { matchedSet.add(rid); continue; }
                            String autoCsv = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(headers, parseRawValues(rc.getString(1)));
                            if (cn.tongshi.lookup.core.repo.MeterCategoryRules.hasTag(autoCsv, tk)) matchedSet.add(rid);
                        }
                    } catch (Exception ignored) {}
                }
                if (tagAllowedIds == null) tagAllowedIds = matchedSet;
                else tagAllowedIds.retainAll(matchedSet);
            }
        }
        if (tagAllowedIds != null && tagAllowedIds.isEmpty()) {
            advancedCacheKey = key;
            advancedCacheIds.clear();
            return advancedCacheIds;
        }

        // Safe SQL pre-filtering for special system flags (-2/-3/-4) and indexed columns whose stored strings align with raw cells.
        Map<Integer, String> indexToSqlCol = safeIndexedColumnsForActive();
        StringBuilder sql = new StringBuilder("SELECT id,raw FROM records WHERE dataset_id=?");
        List<String> args = new ArrayList<>();
        args.add(activeId);
        List<AdvancedCondition> remaining = new ArrayList<>();
        for (AdvancedCondition cond : filters) {
            if (cond.index == -10) continue;
            if (cond.index == -2) {
                sql.append(" AND EXISTS (SELECT 1 FROM notes n2 WHERE n2.dataset_id=records.dataset_id AND n2.record_id=records.id AND (n2.remark<>'' OR n2.phone<>'' OR COALESCE(n2.status,'')<>''))");
                continue;
            }
            if (cond.index == -3) {
                sql.append(" AND TRIM(phone)=''");
                continue;
            }
            if (cond.index == -4) {
                sql.append(" AND TRIM(boxAsset)<>'' AND (TRIM(boxRow)='' OR TRIM(boxColumn)='')");
                continue;
            }
            if (cond.index == -5) {
                sql.append(" AND EXISTS (SELECT 1 FROM notes n2 WHERE n2.dataset_id=records.dataset_id AND n2.record_id=records.id AND n2.status='ok')");
                continue;
            }
            if (cond.index == -6) {
                sql.append(" AND EXISTS (SELECT 1 FROM notes n2 WHERE n2.dataset_id=records.dataset_id AND n2.record_id=records.id AND n2.status IN ('issue','replace','fault','unreachable'))");
                continue;
            }
            if (cond.index == -7) {
                sql.append(" AND EXISTS (SELECT 1 FROM notes n2 WHERE n2.dataset_id=records.dataset_id AND n2.record_id=records.id AND n2.status='replace')");
                continue;
            }
            if (cond.index == -8) {
                sql.append(" AND EXISTS (SELECT 1 FROM notes n2 WHERE n2.dataset_id=records.dataset_id AND n2.record_id=records.id AND n2.status='fault')");
                continue;
            }
            if (cond.index == -9) {
                sql.append(" AND EXISTS (SELECT 1 FROM notes n2 WHERE n2.dataset_id=records.dataset_id AND n2.record_id=records.id AND n2.status='unreachable')");
                continue;
            }
            String col = indexToSqlCol.get(cond.index);
            if (col != null && ("contains".equals(cond.op) || "equals".equals(cond.op)
                    || "empty".equals(cond.op) || "notEmpty".equals(cond.op))) {
                appendSafeSqlCondition(sql, args, col, cond);
                continue;
            }
            remaining.add(cond);
        }
        sql.append(" ORDER BY id");

        List<Long> found = new ArrayList<>();
        try (Cursor cursor = db.rawQuery(sql.toString(), array(args))) {
            while (cursor.moveToNext()) {
                long rid = cursor.getLong(0);
                if (tagAllowedIds != null && !tagAllowedIds.contains(rid)) continue;
                if (remaining.isEmpty()) {
                    found.add(rid);
                    continue;
                }
                String raw = cursor.getString(1);
                boolean matches = true;
                for (AdvancedCondition filter : remaining) {
                    if (!filter.matches(raw)) { matches = false; break; }
                }
                if (matches) found.add(rid);
            }
        }
        advancedCacheKey = key;
        advancedCacheIds.clear();
        advancedCacheIds.addAll(found);
        return advancedCacheIds;
    }

    private Map<Integer, String> safeIndexedColumnsForActive() {
        Map<Integer, String> map = new HashMap<>();
        try (Cursor cursor = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{activeId})) {
            if (!cursor.moveToFirst()) return map;
            JSONArray headers = new JSONArray(cursor.getString(0));
            List<String> labels = new ArrayList<>();
            for (int i = 0; i < headers.length(); i++) labels.add(headers.optString(i));
            int nameCol = CsvParser.findColumn(labels, "户名", "custname", "用户名称", "客户名称", "用户名", "客户姓名", "用户姓名");
            int areaCol = CsvParser.findColumn(labels, "台区", "台区名称", "tgname", "台区名", "供电台区");
            int stdCol = CsvParser.findStandardAreaColumn(labels);
            int addrCol = CsvParser.findAddressColumn(labels);
            int rowCol = CsvParser.findBoxRowColumn(labels);
            int colCol = CsvParser.findBoxColumnColumn(labels);
            if (nameCol >= 0) map.put(nameCol, "name");
            if (areaCol >= 0) map.put(areaCol, "area");
            if (stdCol >= 0) map.put(stdCol, "standardArea");
            if (addrCol >= 0) map.put(addrCol, "address");
            if (rowCol >= 0) map.put(rowCol, "boxRow");
            if (colCol >= 0) map.put(colCol, "boxColumn");
        } catch (JSONException ignored) {}
        return map;
    }

    private static void appendSafeSqlCondition(StringBuilder sql, List<String> args, String col, AdvancedCondition cond) {
        if ("empty".equals(cond.op)) {
            sql.append(" AND TRIM(").append(col).append(")=''");
            return;
        }
        if ("notEmpty".equals(cond.op)) {
            sql.append(" AND TRIM(").append(col).append(")<>''");
            return;
        }
        sql.append(" AND (");
        for (int i = 0; i < cond.values.size(); i++) {
            if (i > 0) sql.append(" OR ");
            if ("equals".equals(cond.op)) {
                sql.append(col).append("=? COLLATE NOCASE");
                args.add(cond.values.get(i));
            } else {
                sql.append(col).append(" LIKE ? ESCAPE '\\'");
                args.add(likePattern(cond.values.get(i)));
            }
        }
        sql.append(')');
    }

    private String advancedKey(List<AdvancedCondition> filters) {
        StringBuilder key = new StringBuilder(activeId);
        for (AdvancedCondition filter : filters) {
            key.append('|').append(filter.index).append(':').append(filter.op.length()).append(':').append(filter.op);
            for (String v : filter.values) key.append(':').append(v.length()).append(':').append(v);
        }
        return key.toString();
    }

    private List<Long> filterAdvancedIdsByQuery(List<Long> ids, String query, String mode, boolean allFields) {
        String[] tokens = splitTokens(query);
        if (tokens.length == 0) return ids;
        String[] needles = new String[tokens.length];
        for (int i = 0; i < tokens.length; i++) needles[i] = tokens[i].toLowerCase(Locale.ROOT);
        boolean multiToken = needles.length > 1;
        List<Long> matched = new ArrayList<>();
        for (int start = 0; start < ids.size(); start += ID_CHUNK) {
            int end = Math.min(ids.size(), start + ID_CHUNK);
            List<Long> chunk = ids.subList(start, end);
            StringBuilder sql = new StringBuilder(allFields
                    ? "SELECT r.id,r.raw,COALESCE(n.remark,''),COALESCE(n.phone,'') FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? AND r.id IN ("
                    : "SELECT r.id,r.account,r.name,r.asset,r.boxAsset,r.area,r.address,COALESCE(n.remark,''),COALESCE(n.phone,''),r.namePinyin,r.areaPinyin FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? AND r.id IN (");
            List<String> args = new ArrayList<>();
            args.add(activeId);
            for (int i = 0; i < chunk.size(); i++) {
                if (i > 0) sql.append(',');
                sql.append('?');
                args.add(String.valueOf(chunk.get(i)));
            }
            sql.append(") ORDER BY r.id");
            try (Cursor cursor = db.rawQuery(sql.toString(), array(args))) {
                while (cursor.moveToNext()) {
                    boolean match;
                    if (allFields) {
                        match = matchesAllFieldsTokens(cursor.getString(1), cursor.getString(2), cursor.getString(3), needles);
                    } else {
                        match = summaryMatchesTokens(cursor, needles, mode, multiToken);
                    }
                    if (match) matched.add(cursor.getLong(0));
                }
            }
        }
        return matched;
    }

    private static boolean matchesAllFieldsTokens(String raw, String remark, String notePhone, String[] needles) {
        String remarkLow = remark.toLowerCase(Locale.ROOT);
        String notePhoneLow = notePhone.toLowerCase(Locale.ROOT);
        if (raw.indexOf("\\u") < 0 && raw.indexOf("\\/") < 0) {
            String rawLow = raw.toLowerCase(Locale.ROOT);
            for (String needle : needles) {
                if (!remarkLow.contains(needle) && !notePhoneLow.contains(needle) && !rawLow.contains(needle)) {
                    return false;
                }
            }
        }
        try {
            JSONArray row = new JSONArray(raw);
            for (String needle : needles) {
                boolean tokenHit = (!remarkLow.isEmpty() && remarkLow.contains(needle))
                        || (!notePhoneLow.isEmpty() && notePhoneLow.contains(needle));
                if (!tokenHit) {
                    for (int i = 0; i < row.length(); i++) {
                        if (row.optString(i, "").toLowerCase(Locale.ROOT).contains(needle)) {
                            tokenHit = true;
                            break;
                        }
                    }
                }
                if (!tokenHit) return false;
            }
            return true;
        } catch (JSONException ignored) { return false; }
    }

    private static boolean summaryMatchesTokens(Cursor cursor, String[] needles, String mode, boolean multiToken) {
        for (String needle : needles) {
            boolean hit = false;
            if ("all".equals(mode)) {
                int maxCol = multiToken ? 8 : 4;
                for (int i = 1; i <= maxCol; i++) {
                    if (cursor.getString(i).toLowerCase(Locale.ROOT).contains(needle)) { hit = true; break; }
                }
                if (!hit && !multiToken) {
                    if (cursor.getString(7).toLowerCase(Locale.ROOT).contains(needle)
                            || cursor.getString(8).toLowerCase(Locale.ROOT).contains(needle)) hit = true;
                }
                if (!hit && PinyinHelper.isAsciiLetters(needle)) {
                    if (cursor.getString(9).contains(needle) || cursor.getString(10).contains(needle)) hit = true;
                }
            } else {
                int column = "name".equals(mode) ? 2 : "asset".equals(mode) ? 3 : "box".equals(mode) ? 4 : 1;
                hit = cursor.getString(column).toLowerCase(Locale.ROOT).contains(needle)
                        || ("name".equals(mode) && cursor.getString(7).toLowerCase(Locale.ROOT).contains(needle))
                        || ("name".equals(mode) && PinyinHelper.isAsciiLetters(needle) && cursor.getString(9).contains(needle));
            }
            if (!hit) return false;
        }
        return true;
    }

    private void attachAllFieldHints(JSONArray items, String[] tokens) throws JSONException {
        if (items.length() == 0 || tokens.length == 0) return;
        List<String> labels = new ArrayList<>();
        try (Cursor ds = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{activeId})) {
            if (!ds.moveToFirst()) return;
            JSONArray headers = new JSONArray(ds.getString(0));
            for (int i = 0; i < headers.length(); i++) labels.add(displayLabel(headers.optString(i, "")));
        }
        StringBuilder sql = new StringBuilder("SELECT r.id,r.raw,COALESCE(n.remark,''),COALESCE(n.phone,'') FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? AND r.id IN (");
        List<String> args = new ArrayList<>();
        args.add(activeId);
        Map<Long, JSONObject> byId = new HashMap<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject obj = items.getJSONObject(i);
            long id = obj.getLong("id");
            byId.put(id, obj);
            if (i > 0) sql.append(',');
            sql.append('?');
            args.add(String.valueOf(id));
        }
        sql.append(')');
        try (Cursor cursor = db.rawQuery(sql.toString(), array(args))) {
            while (cursor.moveToNext()) {
                JSONObject item = byId.get(cursor.getLong(0));
                if (item == null) continue;
                JSONArray row = new JSONArray(cursor.getString(1));
                String remark = cursor.getString(2);
                String notePhone = cursor.getString(3);
                JSONArray hints = new JSONArray();
                for (String tok : tokens) {
                    String needle = tok.toLowerCase(Locale.ROOT);
                    if (!remark.isEmpty() && remark.toLowerCase(Locale.ROOT).contains(needle)) {
                        addUniqueHint(hints, "本地备注", remark);
                    }
                    if (!notePhone.isEmpty() && notePhone.toLowerCase(Locale.ROOT).contains(needle)) {
                        addUniqueHint(hints, "备用电话", notePhone);
                    }
                    for (int i = 0; i < row.length() && i < labels.size(); i++) {
                        String val = row.optString(i, "");
                        if (!val.isEmpty() && val.toLowerCase(Locale.ROOT).contains(needle)) {
                            String label = labels.get(i);
                            if (label.isEmpty() || "户名".equals(label) || "户号".equals(label) || "电表资产号".equals(label)
                                    || "电能表资产号".equals(label) || "资产号".equals(label) || "表箱资产号".equals(label)
                                    || "电表箱资产号".equals(label)) continue;
                            addUniqueHint(hints, label, val.trim());
                            break;
                        }
                    }
                }
                if (hints.length() > 0) item.put("matchedFields", hints);
            }
        }
    }

    private void appendItemsForIds(JSONArray items, List<Long> ids) throws JSONException {
        for (int start = 0; start < ids.size(); start += ID_CHUNK) {
            int end = Math.min(ids.size(), start + ID_CHUNK);
            StringBuilder sql = new StringBuilder("SELECT r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,'') FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? AND r.id IN (");
            List<String> args = new ArrayList<>();
            args.add(activeId);
            for (int i = start; i < end; i++) {
                if (i > start) sql.append(',');
                sql.append('?');
                args.add(String.valueOf(ids.get(i)));
            }
            sql.append(") ORDER BY r.id");
            appendItems(items, activeId, sql.toString(), array(args), Integer.MAX_VALUE);
        }
    }

    /** Single-cursor SQLite LIKE pre-filtered all-column search (replaces 86-query chunked scan). */
    private List<Long> fastAllFieldsIds(String datasetId, String query) {
        String[] tokens = splitTokens(query);
        if (tokens.length == 0) return allRecordIds();
        String[] needles = new String[tokens.length];
        for (int i = 0; i < tokens.length; i++) needles[i] = tokens[i].toLowerCase(Locale.ROOT);
        StringBuilder sql = new StringBuilder(
                "SELECT r.id,r.raw,COALESCE(n.remark,''),COALESCE(n.phone,'') "
                        + "FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id "
                        + "WHERE r.dataset_id=?");
        List<String> args = new ArrayList<>();
        args.add(datasetId);
        for (String tok : tokens) {
            // JSONArray only escapes '/' as '\/' and '"'/'\\'; normal Chinese/digits/letters match directly in SQLite C engine.
            if (tok.indexOf('/') < 0 && tok.indexOf('\\') < 0 && tok.indexOf('"') < 0) {
                String pat = likePattern(tok);
                sql.append(" AND (r.raw LIKE ? ESCAPE '\\' OR COALESCE(n.remark,'') LIKE ? ESCAPE '\\' OR COALESCE(n.phone,'') LIKE ? ESCAPE '\\')");
                args.add(pat);
                args.add(pat);
                args.add(pat);
            }
        }
        sql.append(" ORDER BY r.id");
        List<Long> matched = new ArrayList<>();
        try (Cursor cursor = db.rawQuery(sql.toString(), array(args))) {
            while (cursor.moveToNext()) {
                if (matchesAllFieldsTokens(cursor.getString(1), cursor.getString(2), cursor.getString(3), needles)) {
                    matched.add(cursor.getLong(0));
                }
            }
        }
        return matched;
    }

    private void clearAdvancedCache() {
        advancedCacheKey = "";
        advancedCacheIds.clear();
        suggestCacheDatasetId = "";
        suggestCache.clear();
        memIndex = null;
    }

    public synchronized JSONObject suggestFieldValues(int fieldIndex, String query, int requestedLimit) throws JSONException {
        requireReady();
        int limit = Math.max(1, Math.min(50, requestedLimit));
        String q = query == null ? "" : query.trim();
        String needle = q.toLowerCase(Locale.ROOT);
        JSONObject out = new JSONObject().put("databaseId", activeId).put("fieldIndex", fieldIndex)
                .put("query", q).put("totalMatches", 0).put("items", new JSONArray());
        if (activeId.isEmpty() || fieldIndex < 0) return out;
        int headerCount = headerCount(activeId);
        if (fieldIndex >= headerCount) return out;

        if (!activeId.equals(suggestCacheDatasetId)) {
            suggestCacheDatasetId = activeId;
            suggestCache.clear();
        }

        List<FieldValueCount> distinct = suggestCache.get(fieldIndex);
        if (distinct == null) {
            distinct = buildSuggestIndex(fieldIndex);
            if (distinct != null) suggestCache.put(fieldIndex, distinct);
        }

        List<FieldValueCount> matches = distinct != null
                ? filterCachedSuggestions(distinct, needle)
                : streamSuggestMatches(fieldIndex, needle, limit * 8);

        sortSuggestions(matches, needle);
        JSONArray items = new JSONArray();
        int shown = Math.min(limit, matches.size());
        for (int i = 0; i < shown; i++) {
            FieldValueCount entry = matches.get(i);
            items.put(new JSONObject().put("value", entry.value).put("count", entry.count));
        }
        return out.put("totalMatches", matches.size()).put("items", items);
    }

    private int headerCount(String datasetId) {
        try (Cursor cursor = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{datasetId})) {
            if (!cursor.moveToFirst()) return 0;
            return new JSONArray(cursor.getString(0)).length();
        } catch (JSONException invalid) { return 0; }
    }

    private List<FieldValueCount> buildSuggestIndex(int fieldIndex) {
        Map<String, Integer> counts = new HashMap<>();
        try (Cursor cursor = db.rawQuery("SELECT raw FROM records WHERE dataset_id=?", new String[]{activeId})) {
            while (cursor.moveToNext()) {
                String value = extractRawField(cursor.getString(0), fieldIndex).trim();
                if (value.isEmpty()) continue;
                Integer existing = counts.get(value);
                if (existing != null) counts.put(value, existing + 1);
                else if (counts.size() >= SUGGEST_CACHE_MAX_DISTINCT) return null;
                else counts.put(value, 1);
            }
        }
        List<FieldValueCount> list = new ArrayList<>(counts.size());
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String value = entry.getKey();
            list.add(new FieldValueCount(value, value.toLowerCase(Locale.ROOT), entry.getValue()));
        }
        Collections.sort(list, (a, b) -> {
            int byCount = Integer.compare(b.count, a.count);
            if (byCount != 0) return byCount;
            int byLen = Integer.compare(a.value.length(), b.value.length());
            return byLen != 0 ? byLen : a.value.compareTo(b.value);
        });
        return list;
    }

    private static List<FieldValueCount> filterCachedSuggestions(List<FieldValueCount> distinct, String needle) {
        List<FieldValueCount> matches = new ArrayList<>();
        if (needle.isEmpty()) {
            matches.addAll(distinct);
            return matches;
        }
        for (FieldValueCount entry : distinct) {
            if (entry.lower.contains(needle)) matches.add(entry);
        }
        return matches;
    }

    private List<FieldValueCount> streamSuggestMatches(int fieldIndex, String needle, int cap) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        try (Cursor cursor = db.rawQuery("SELECT raw FROM records WHERE dataset_id=? ORDER BY id", new String[]{activeId})) {
            while (cursor.moveToNext()) {
                String value = extractRawField(cursor.getString(0), fieldIndex).trim();
                if (value.isEmpty()) continue;
                if (!needle.isEmpty() && !value.toLowerCase(Locale.ROOT).contains(needle)) continue;
                Integer existing = counts.get(value);
                if (existing != null) counts.put(value, existing + 1);
                else if (counts.size() < cap) counts.put(value, 1);
            }
        }
        List<FieldValueCount> list = new ArrayList<>(counts.size());
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String value = entry.getKey();
            list.add(new FieldValueCount(value, value.toLowerCase(Locale.ROOT), entry.getValue()));
        }
        return list;
    }

    private static void sortSuggestions(List<FieldValueCount> list, String needle) {
        if (needle.isEmpty()) return;
        Collections.sort(list, (a, b) -> {
            int tierA = suggestionTier(a.lower, needle);
            int tierB = suggestionTier(b.lower, needle);
            if (tierA != tierB) return Integer.compare(tierA, tierB);
            int byCount = Integer.compare(b.count, a.count);
            if (byCount != 0) return byCount;
            int byLen = Integer.compare(a.value.length(), b.value.length());
            return byLen != 0 ? byLen : a.value.compareTo(b.value);
        });
    }

    private static int suggestionTier(String lowerValue, String needle) {
        if (lowerValue.equals(needle)) return 0;
        if (lowerValue.startsWith(needle)) return 1;
        return 2;
    }

    public static String extractRawField(String raw, int targetIndex) {
        if (raw == null || targetIndex < 0) return "";
        int len = raw.length();
        int i = 0;
        while (i < len && raw.charAt(i) <= ' ') i++;
        if (i >= len || raw.charAt(i) != '[') return "";
        i++;
        int current = 0;
        while (i < len) {
            while (i < len && raw.charAt(i) <= ' ') i++;
            if (i >= len || raw.charAt(i) == ']') return "";
            if (raw.charAt(i) == '"') {
                i++;
                if (current == targetIndex) {
                    StringBuilder out = null;
                    int start = i;
                    while (i < len) {
                        char ch = raw.charAt(i);
                        if (ch == '"') {
                            return out == null ? raw.substring(start, i) : out.append(raw, start, i).toString();
                        }
                        if (ch == '\\') {
                            if (out == null) out = new StringBuilder();
                            out.append(raw, start, i);
                            i++;
                            if (i >= len) break;
                            char esc = raw.charAt(i);
                            switch (esc) {
                                case '"': case '\\': case '/': out.append(esc); break;
                                case 'b': out.append('\b'); break;
                                case 'f': out.append('\f'); break;
                                case 'n': out.append('\n'); break;
                                case 'r': out.append('\r'); break;
                                case 't': out.append('\t'); break;
                                case 'u':
                                    if (i + 4 < len) {
                                        try { out.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16)); i += 4; }
                                        catch (NumberFormatException ignored) { return fallbackRawField(raw, targetIndex); }
                                    } else return fallbackRawField(raw, targetIndex);
                                    break;
                                default: out.append(esc); break;
                            }
                            i++;
                            start = i;
                            continue;
                        }
                        i++;
                    }
                    return fallbackRawField(raw, targetIndex);
                }
                while (i < len) {
                    char ch = raw.charAt(i++);
                    if (ch == '\\') { if (i < len) i++; }
                    else if (ch == '"') break;
                }
            } else {
                int start = i;
                while (i < len && raw.charAt(i) != ',' && raw.charAt(i) != ']') i++;
                if (current == targetIndex) {
                    String token = raw.substring(start, i).trim();
                    return "null".equals(token) ? "" : fallbackRawField(raw, targetIndex);
                }
            }
            while (i < len && raw.charAt(i) <= ' ') i++;
            if (i < len && raw.charAt(i) == ',') { i++; current++; continue; }
            break;
        }
        return "";
    }

    private static String fallbackRawField(String raw, int targetIndex) {
        try { return new JSONArray(raw).optString(targetIndex, ""); }
        catch (JSONException ignored) { return ""; }
    }

    private static final class FieldValueCount {
        final String value, lower;
        final int count;
        FieldValueCount(String value, String lower, int count) {
            this.value = value; this.lower = lower; this.count = count;
        }
    }

    private static final class AdvancedCondition {
        final int index;
        final String op;
        final List<String> values;
        final List<String> lowerValues;

        AdvancedCondition(int index, String op, List<String> values) {
            this.index = index; this.op = op; this.values = values;
            this.lowerValues = new ArrayList<>(values.size());
            for (String v : values) this.lowerValues.add(v.toLowerCase(Locale.ROOT));
        }

        boolean matches(String rawRow) {
            String raw = extractRawField(rawRow, index);
            if ("empty".equals(op)) return raw.trim().isEmpty();
            if ("notEmpty".equals(op)) return !raw.trim().isEmpty();
            String trimmed = raw.trim();
            String lower = raw.toLowerCase(Locale.ROOT);
            if ("equals".equals(op)) {
                for (String v : values) if (trimmed.equalsIgnoreCase(v)) return true;
                return false;
            }
            if ("notEquals".equals(op)) {
                for (String v : values) if (trimmed.equalsIgnoreCase(v)) return false;
                return true;
            }
            if ("notContains".equals(op)) {
                for (String low : lowerValues) if (lower.contains(low)) return false;
                return true;
            }
            for (String low : lowerValues) if (lower.contains(low)) return true;
            return false;
        }
    }

    /** Resolves an array of scanned barcodes into unique matched boxes/meters, box audit radars, and unmatched codes. */
    public synchronized JSONObject batchScanSearch(String barcodesJson) throws JSONException {
        requireReady();
        JSONArray codes;
        try { codes = new JSONArray(barcodesJson == null ? "[]" : barcodesJson); }
        catch (JSONException e) { codes = new JSONArray(); }

        Map<Long, JSONObject> matchedById = new LinkedHashMap<>();
        JSONArray unmatched = new JSONArray();
        Map<String, Integer> matchedBoxCounts = new LinkedHashMap<>();
        Set<String> seenCodes = new LinkedHashSet<>();
        Set<String> directMeterBoxes = new LinkedHashSet<>();

        for (int i = 0; i < codes.length(); i++) {
            String code = codes.optString(i, "").trim();
            if (code.isEmpty() || !seenCodes.add(code)) continue;
            JSONObject boxRes = exactBoxSearch(activeId, code, 200, 0);
            JSONArray boxItems = boxRes.getJSONArray("items");
            if (boxItems.length() > 0) {
                matchedBoxCounts.put(code, (int) boxRes.getLong("total"));
                for (int j = 0; j < boxItems.length(); j++) {
                    JSONObject item = boxItems.getJSONObject(j);
                    matchedById.put(item.getLong("id"), item);
                }
                continue;
            }
            JSONObject meterRes = scanSearch(activeId, code, 200, 0);
            JSONArray meterItems = meterRes.getJSONArray("items");
            if (meterItems.length() > 0) {
                for (int j = 0; j < meterItems.length(); j++) {
                    JSONObject item = meterItems.getJSONObject(j);
                    matchedById.put(item.getLong("id"), item);
                    String ba = item.optString("boxAsset", "").trim();
                    if (!ba.isEmpty()) directMeterBoxes.add(ba);
                }
                continue;
            }
            // Tail fallback for manual 4-8 digit tail entry when full barcode is scratched
            if (code.length() >= 4 && code.length() <= 8 && ScanRules.isAsciiDigits(code)) {
                JSONArray tailItems = new JSONArray();
                appendItems(tailItems, activeId,
                        "SELECT r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,'') FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? AND r.asset LIKE ? ORDER BY r.id LIMIT 50",
                        new String[]{activeId, "%" + code}, 50);
                if (tailItems.length() > 0) {
                    for (int j = 0; j < tailItems.length(); j++) {
                        JSONObject item = tailItems.getJSONObject(j);
                        matchedById.put(item.getLong("id"), item);
                        String ba = item.optString("boxAsset", "").trim();
                        if (!ba.isEmpty()) directMeterBoxes.add(ba);
                    }
                    continue;
                }
            }
            unmatched.put(code);
        }

        JSONArray matchedBoxes = new JSONArray();
        for (Map.Entry<String, Integer> en : matchedBoxCounts.entrySet()) {
            matchedBoxes.put(new JSONObject().put("boxAsset", en.getKey()).put("count", en.getValue()));
        }
        Set<String> allAuditBoxes = new LinkedHashSet<>(matchedBoxCounts.keySet());
        allAuditBoxes.addAll(directMeterBoxes);
        JSONArray boxAudits = buildBoxAudits(allAuditBoxes, matchedById.keySet());

        JSONArray items = new JSONArray();
        for (JSONObject obj : matchedById.values()) items.put(obj);
        return new JSONObject().put("databaseId", activeId).put("items", items)
                .put("total", items.length()).put("hasMore", false).put("exactCount", items.length())
                .put("matchType", "batch").put("totalScanned", seenCodes.size())
                .put("matchedBoxes", matchedBoxes).put("boxAudits", boxAudits).put("unmatched", unmatched);
    }

    private JSONArray buildBoxAudits(Set<String> boxes, Set<Long> scannedIds) throws JSONException {
        JSONArray audits = new JSONArray();
        for (String boxAsset : boxes) {
            if (boxAsset == null || boxAsset.isEmpty()) continue;
            int totalInBox = 0, scannedCount = 0;
            JSONArray scannedInBox = new JSONArray();
            JSONArray missingMeters = new JSONArray();
            try (Cursor c = db.rawQuery(
                    "SELECT id,account,name,asset,boxRow,boxColumn FROM records WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE ORDER BY id",
                    new String[]{activeId, boxAsset})) {
                while (c.moveToNext()) {
                    totalInBox++;
                    long id = c.getLong(0);
                    if (scannedIds.contains(id)) {
                        scannedCount++;
                        scannedInBox.put(id);
                    } else {
                        String asset = c.getString(3);
                        String tail = asset.length() > 5 ? asset.substring(asset.length() - 5) : asset;
                        missingMeters.put(new JSONObject()
                                .put("id", id)
                                .put("account", c.getString(1))
                                .put("name", c.getString(2))
                                .put("boxRow", c.getString(4))
                                .put("boxColumn", c.getString(5))
                                .put("assetTail", tail));
                    }
                }
            }
            if (totalInBox > 0) {
                audits.put(new JSONObject()
                        .put("boxAsset", boxAsset)
                        .put("totalInBox", totalInBox)
                        .put("scannedCount", scannedCount)
                        .put("missingCount", Math.max(0, totalInBox - scannedCount))
                        .put("scannedIds", scannedInBox)
                        .put("missingMeters", missingMeters));
            }
        }
        return audits;
    }

    /** Searches non-active local databases without holding DataStore monitor (WAL concurrent read, capped scan). */
    public JSONArray searchOtherDatabases(String query, String requestedMode) throws JSONException {
        JSONArray out = new JSONArray();
        String q = query == null ? "" : query.trim();
        if (q.length() < 2) return out;
        final SQLiteDatabase targetDb;
        final List<String[]> others = new ArrayList<>();
        synchronized (this) {
            requireReady();
            if (activeId.isEmpty() || db == null) return out;
            targetDb = db;
            try (Cursor c = db.rawQuery(
                    "SELECT id,name FROM datasets WHERE id<>? AND COALESCE(deletedAt,0)=0 ORDER BY createdAt DESC,rowid DESC LIMIT 6",
                    new String[]{activeId})) {
                while (c.moveToNext()) others.add(new String[]{c.getString(0), c.getString(1)});
            }
        }
        String mode = normalizeMode(requestedMode);
        String pattern = likePattern(q);
        String pyPattern = PinyinHelper.isAsciiLetters(q) ? likePattern(q.toLowerCase(Locale.ROOT)) : "";
        for (String[] ds : others) {
            String dbId = ds[0], dbName = ds[1];
            String where;
            List<String> args = new ArrayList<>();
            args.add(dbId);
            if ("scan".equals(mode)) {
                where = "(asset=? COLLATE NOCASE OR boxAsset=? COLLATE NOCASE)";
                args.add(q); args.add(q);
            } else if ("box".equals(mode) || "boxExact".equals(mode)) {
                where = "boxAsset LIKE ? ESCAPE '\\'";
                args.add(pattern);
            } else if ("account".equals(mode)) {
                where = "account LIKE ? ESCAPE '\\'";
                args.add(pattern);
            } else if ("asset".equals(mode)) {
                where = "asset LIKE ? ESCAPE '\\'";
                args.add(pattern);
            } else if ("name".equals(mode)) {
                if (pyPattern.isEmpty()) {
                    where = "name LIKE ? ESCAPE '\\'";
                    args.add(pattern);
                } else {
                    where = "(name LIKE ? ESCAPE '\\' OR namePinyin LIKE ? ESCAPE '\\')";
                    args.add(pattern); args.add(pyPattern);
                }
            } else {
                StringBuilder sb = new StringBuilder("(account LIKE ? ESCAPE '\\' OR name LIKE ? ESCAPE '\\' OR asset LIKE ? ESCAPE '\\' OR boxAsset LIKE ? ESCAPE '\\'");
                args.add(pattern); args.add(pattern); args.add(pattern); args.add(pattern);
                if (!pyPattern.isEmpty()) {
                    sb.append(" OR namePinyin LIKE ? ESCAPE '\\' OR areaPinyin LIKE ? ESCAPE '\\'");
                    args.add(pyPattern); args.add(pyPattern);
                }
                sb.append(')');
                where = sb.toString();
            }
            int found = 0;
            String sample = "";
            try (Cursor s = targetDb.rawQuery("SELECT name FROM records WHERE dataset_id=? AND " + where + " LIMIT 20", array(args))) {
                while (s.moveToNext()) {
                    if (found == 0) sample = s.getString(0);
                    found++;
                }
            } catch (RuntimeException ignored) {}
            if (found > 0) {
                out.put(new JSONObject().put("databaseId", dbId).put("databaseName", dbName)
                        .put("count", found).put("sampleName", sample));
            }
        }
        return out;
    }

    public synchronized JSONObject compareDatabases(String oldDbId, String newDbId) throws JSONException {
        requireReady();
        String oldId = oldDbId == null ? "" : oldDbId.trim();
        String newId = (newDbId == null || newDbId.trim().isEmpty()) ? activeId : newDbId.trim();
        if (oldId.isEmpty() || newId.isEmpty() || oldId.equals(newId)) {
            throw new IllegalArgumentException("请选择不同于当前库的其他数据库进行对比。");
        }
        getDatabaseName(oldId);
        getDatabaseName(newId);
        return DatasetDiff.compare(db, oldId, newId);
    }

    public synchronized void exportDiffCsv(String oldDbId, String newDbId, OutputStream output) throws IOException {
        requireReady();
        String oldId = oldDbId == null ? "" : oldDbId.trim();
        String newId = (newDbId == null || newDbId.trim().isEmpty()) ? activeId : newDbId.trim();
        if (oldId.isEmpty() || newId.isEmpty() || oldId.equals(newId)) {
            throw new IllegalArgumentException("请选择不同于当前库的其他数据库进行对比。");
        }
        getDatabaseName(oldId);
        getDatabaseName(newId);
        DatasetDiff.exportDiffCsv(db, oldId, newId, output);
    }

    public synchronized void exportNoteBackup(String databaseId, OutputStream output) throws IOException, JSONException {
        exportNoteBackup(databaseId, output, null, true);
    }

    public synchronized void exportNoteBackup(String databaseId, OutputStream output, String password, boolean includeLocations)
            throws IOException, JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        String name = getDatabaseName(target);
        NoteBackup.exportJson(db, target, name, output, password, includeLocations);
    }

    public synchronized JSONObject importNoteBackup(String databaseId, InputStream input, boolean overwrite) throws IOException, JSONException {
        return importNoteBackup(databaseId, input, overwrite, null);
    }

    public synchronized JSONObject importNoteBackup(String databaseId, InputStream input, boolean overwrite, String password)
            throws IOException, JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        getDatabaseName(target);
        JSONObject res = NoteBackup.importJson(db, target, input, overwrite, password);
        advancedCacheKey = "";
        advancedCacheIds.clear();
        if (target.equals(activeId)) { bumpIndexRev(target); memIndex = null; }
        return res;
    }

    // --- Box & lifelong account GPS coordinates (3-tier: acct:<户号> / <表箱号> / meter:<资产号>) ---
    public static String acctLocKey(String account) {
        String a = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(account);
        return a.isEmpty() ? "" : ("acct:" + a);
    }

    public static String meterLocKey(String asset) {
        String a = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(asset);
        return a.isEmpty() ? "" : ("meter:" + a);
    }

    public static boolean isManualCalibrated(String source, double accuracy) {
        return "manual".equalsIgnoreCase(source == null ? "" : source.trim())
                || (accuracy > 0 && accuracy <= 1.2);
    }

    public synchronized JSONObject saveBoxLocation(String boxAsset, double lat, double lng, double accuracy, String label)
            throws JSONException {
        return saveBoxLocation(boxAsset, lat, lng, accuracy, label, "", "");
    }

    public synchronized JSONObject saveBoxLocation(String boxAsset, double lat, double lng, double accuracy, String label, String author)
            throws JSONException {
        return saveBoxLocation(boxAsset, lat, lng, accuracy, label, author, "");
    }

    public synchronized JSONObject saveBoxLocation(String boxAsset, double lat, double lng, double accuracy, String label, String author, String source)
            throws JSONException {
        requireReady();
        String box = boxAsset == null ? "" : boxAsset.trim();
        if (box.isEmpty()) throw new IllegalArgumentException("表箱资产号不能为空");
        if (Double.isNaN(lat) || Double.isNaN(lng) || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
            throw new IllegalArgumentException("GPS 坐标无效");
        }
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);
        String cleanSource = source == null ? "" : source.trim();
        if (cleanSource.length() > 16) cleanSource = cleanSource.substring(0, 16);
        long now = System.currentTimeMillis();
        db.delete("location_deletions", "boxAsset=? COLLATE NOCASE", new String[]{box});
        try (SQLiteStatement st = db.compileStatement(
                "INSERT OR REPLACE INTO box_locations(boxAsset,lat,lng,accuracy,label,updatedAt,author,source) VALUES(?,?,?,?,?,?,?,?)")) {
            st.bindString(1, box);
            st.bindString(2, String.valueOf(lat));
            st.bindString(3, String.valueOf(lng));
            st.bindString(4, String.valueOf(accuracy));
            st.bindString(5, label == null ? "" : label.trim());
            st.bindLong(6, now);
            st.bindString(7, cleanAuthor);
            st.bindString(8, cleanSource);
            st.executeInsert();
        }
        refreshLocatedKeysCacheLocked();
        return getBoxLocation(box);
    }

    /**
     * Saves GPS for a customer record with lifelong account anchoring (`acct:<户号>`),
     * so meter replacements (`换表`) or box changes never lose the GPS pin.
     */
    public synchronized JSONObject saveRecordOrBoxLocation(
            String boxAsset, String account, String asset,
            double lat, double lng, double accuracy, String label, String author, String source, boolean linkSameBox)
            throws JSONException {
        requireReady();
        String cleanBox = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(boxAsset);
        String accKey = acctLocKey(account);
        String mKey = meterLocKey(asset);
        String primaryKey = (linkSameBox && !cleanBox.isEmpty()) ? cleanBox
                : (!accKey.isEmpty() ? accKey : mKey);
        if (primaryKey.isEmpty()) throw new IllegalArgumentException("缺少表箱资产号、户号或电表资产号");

        JSONObject saved = saveBoxLocation(primaryKey, lat, lng, accuracy, label, author, source);
        if (!accKey.isEmpty() && !accKey.equalsIgnoreCase(primaryKey)) {
            saveBoxLocation(accKey, lat, lng, accuracy, label, author, source);
        }
        return saved;
    }

    /** Deletes location across all 3 key tiers (box / acct:<户号> / meter:<资产号>) and records tombstones. */
    public synchronized void deleteRecordLocations(String boxAsset, String account, String asset) {
        requireReady();
        String cleanBox = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(boxAsset);
        if (!cleanBox.isEmpty()) deleteBoxLocation(cleanBox);
        String accKey = acctLocKey(account);
        if (!accKey.isEmpty()) deleteBoxLocation(accKey);
        String mKey = meterLocKey(asset);
        if (!mKey.isEmpty()) deleteBoxLocation(mKey);
    }

    /**
     * Safely saves a fast hybrid fix (e.g. Wi-Fi/Cell) without downgrading existing manual 1m pins
     * or noticeably higher-accuracy satellite fixes.
     */
    public synchronized JSONObject saveFastLocationRespectingLock(
            String boxAsset, String account, String asset,
            double lat, double lng, double accuracy, String label, String author, String source)
            throws JSONException {
        requireReady();
        String cleanBox = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(boxAsset);
        String accKey = acctLocKey(account);
        String mKey = meterLocKey(asset);
        String primaryKey = !cleanBox.isEmpty() ? cleanBox : (!accKey.isEmpty() ? accKey : mKey);
        if (primaryKey.isEmpty()) throw new IllegalArgumentException("缺少表箱资产号、户号或电表资产号");

        JSONArray existing = resolveRecordLocations(account, boxAsset, asset);
        if (existing.length() > 0) {
            JSONObject cur = existing.getJSONObject(0);
            String curSrc = cur.optString("source", "");
            double curAcc = cur.optDouble("accuracy", 0);
            if (isManualCalibrated(curSrc, curAcc)) {
                return new JSONObject().put("saved", false).put("reason", "manual_protected").put("location", cur);
            }
            if ("network".equalsIgnoreCase(source) && !"network".equalsIgnoreCase(curSrc)
                    && curAcc > 0 && curAcc < accuracy) {
                return new JSONObject().put("saved", false).put("reason", "better_exists").put("location", cur);
            }
        }
        JSONObject saved = saveRecordOrBoxLocation(boxAsset, account, asset, lat, lng, accuracy, label, author, source, true);
        return new JSONObject().put("saved", true).put("location", saved);
    }

    /**
     * Silent Stage-2 GPS upgrade: atomically replaces a network/coarser fix ONLY if no manual 1m pin
     * was set in the meantime and the new satellite accuracy is strictly better.
     */
    public synchronized JSONObject upgradeLocationIfBetter(
            String boxAsset, String account, String asset,
            double lat, double lng, double accuracy, String label, String author)
            throws JSONException {
        requireReady();
        JSONArray existing = resolveRecordLocations(account, boxAsset, asset);
        double oldAcc = 0;
        if (existing.length() > 0) {
            JSONObject cur = existing.getJSONObject(0);
            String curSrc = cur.optString("source", "");
            oldAcc = cur.optDouble("accuracy", 0);
            if (isManualCalibrated(curSrc, oldAcc)) {
                return new JSONObject().put("upgraded", false).put("reason", "manual_protected").put("location", cur);
            }
            if (oldAcc > 0 && accuracy >= oldAcc - 1.0 && !"network".equalsIgnoreCase(curSrc)) {
                return new JSONObject().put("upgraded", false).put("reason", "not_better").put("location", cur);
            }
            if (label == null || label.trim().isEmpty()) {
                label = cur.optString("label", "");
            }
        }
        JSONObject saved = saveRecordOrBoxLocation(boxAsset, account, asset, lat, lng, accuracy, label, author, "gnss", true);
        return new JSONObject().put("upgraded", true).put("oldAccuracy", oldAcc).put("location", saved);
    }

    /** Lists primary and alternate (#alt2..#alt5) GPS locations for a given box or meter key. */
    public synchronized JSONArray listBoxLocationsForKey(String locKey) throws JSONException {
        requireReady();
        String key = locKey == null ? "" : locKey.trim();
        JSONArray arr = new JSONArray();
        if (key.isEmpty()) return arr;
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset,lat,lng,accuracy,label,updatedAt,COALESCE(author,''),COALESCE(source,'') FROM box_locations "
                        + "WHERE boxAsset=? COLLATE NOCASE OR boxAsset LIKE ? COLLATE NOCASE "
                        + "ORDER BY CASE WHEN boxAsset=? COLLATE NOCASE THEN 0 ELSE 1 END, updatedAt DESC",
                new String[]{key, key + "#alt%", key})) {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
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
        return arr;
    }

    /** Resolves best primary + alternate locations across 3 tiers (manual calibrated wins, then newest). */
    public synchronized JSONArray resolveRecordLocations(String account, String boxAsset, String asset) throws JSONException {
        requireReady();
        List<String> keys = new ArrayList<>(3);
        String accKey = acctLocKey(account);
        String cleanBox = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(boxAsset);
        String mKey = meterLocKey(asset);
        if (!accKey.isEmpty()) keys.add(accKey);
        if (!cleanBox.isEmpty()) keys.add(cleanBox);
        if (!mKey.isEmpty()) keys.add(mKey);
        if (keys.isEmpty()) return new JSONArray();

        JSONObject bestPrimary = null;
        String bestKey = null;
        boolean bestManual = false;
        long bestTs = -1L;
        for (String k : keys) {
            JSONObject obj = getBoxLocation(k);
            if (obj == null) continue;
            boolean manual = isManualCalibrated(obj.optString("source", ""), obj.optDouble("accuracy", 0));
            long ts = obj.optLong("updatedAt", 0L);
            if (bestPrimary == null || (manual && !bestManual) || (manual == bestManual && ts > bestTs)) {
                bestPrimary = obj;
                bestKey = k;
                bestManual = manual;
                bestTs = ts;
            }
        }
        if (bestPrimary == null) return new JSONArray();
        JSONArray out = new JSONArray();
        out.put(bestPrimary);
        // Append alternates from the chosen key (if any)
        JSONArray withAlts = listBoxLocationsForKey(bestKey);
        for (int i = 1; i < withAlts.length(); i++) out.put(withAlts.getJSONObject(i));
        return out;
    }

    /**
     * Auto-saves GPS coordinates captured silently during live camera scan.
     * Protected by anti-degradation lock: never overwrites manual 1m pins or significantly higher-accuracy fixes.
     */
    public synchronized JSONObject saveAutoScanLocation(String locKey, double lat, double lng, double accuracy, String label)
            throws JSONException {
        return saveAutoScanLocation(locKey, lat, lng, accuracy, label, "");
    }

    public synchronized JSONObject saveAutoScanLocation(String locKey, double lat, double lng, double accuracy, String label, String author)
            throws JSONException {
        return saveAutoScanLocation(locKey, "", "", lat, lng, accuracy, label, author);
    }

    public synchronized JSONObject saveAutoScanLocation(String locKey, String account, String asset,
                                                        double lat, double lng, double accuracy, String label, String author)
            throws JSONException {
        return saveAutoScanLocation(locKey, account, asset, lat, lng, accuracy, label, author, "auto");
    }

    public synchronized JSONObject saveAutoScanLocation(String locKey, String account, String asset,
                                                        double lat, double lng, double accuracy, String label, String author, String sourceTag)
            throws JSONException {
        requireReady();
        String key = locKey == null ? "" : locKey.trim();
        if (key.isEmpty()) key = !acctLocKey(account).isEmpty() ? acctLocKey(account) : meterLocKey(asset);
        if (key.isEmpty()) return new JSONObject().put("saved", false);
        String effSrc = "auto_net".equalsIgnoreCase(sourceTag) ? "auto_net" : "auto";
        boolean isNetFallback = "auto_net".equals(effSrc);
        JSONArray all = listBoxLocationsForKey(key);
        long now = System.currentTimeMillis();
        String accKey = acctLocKey(account);
        if (all.length() == 0) {
            JSONObject saved = saveBoxLocation(key, lat, lng, accuracy, label, author, effSrc);
            if (!accKey.isEmpty() && !accKey.equalsIgnoreCase(key)) {
                JSONObject existingAcc = getBoxLocation(accKey);
                if (existingAcc == null || (!isManualCalibrated(existingAcc.optString("source", ""), existingAcc.optDouble("accuracy", 0))
                        && (!isNetFallback || "auto_net".equalsIgnoreCase(existingAcc.optString("source", "")))
                        && (existingAcc.optDouble("accuracy", 0) <= 0 || accuracy <= existingAcc.optDouble("accuracy", 0) + 1.5))) {
                    saveBoxLocation(accKey, lat, lng, accuracy, label, author, effSrc);
                }
            }
            return new JSONObject().put("saved", true).put("addedAlt", false).put("location", saved);
        }

        // Strict guard: hybrid/network fallback only fills blank boxes (or improves an existing auto_net point within 100m),
        // NEVER overwrites satellite/manual pins or creates noisy >100m #alt points!
        if (isNetFallback) {
            for (int i = 0; i < all.length(); i++) {
                JSONObject ex = all.getJSONObject(i);
                String exSrc = ex.optString("source", "");
                double exAcc = ex.optDouble("accuracy", 0);
                double exLat = ex.optDouble("lat", Double.NaN);
                double exLng = ex.optDouble("lng", Double.NaN);
                if (Double.isNaN(exLat) || Double.isNaN(exLng)) continue;
                double distM = CoordTransform.haversineMeters(exLat, exLng, lat, lng);
                if (distM <= 100.0 && "auto_net".equalsIgnoreCase(exSrc) && exAcc > accuracy + 3.0) {
                    JSONObject saved = saveBoxLocation(ex.getString("boxAsset"), lat, lng, accuracy, label, author, effSrc);
                    return new JSONObject().put("saved", true).put("addedAlt", false).put("location", saved);
                }
            }
            return new JSONObject().put("saved", false).put("reason", "existing_higher_trust").put("location", all.getJSONObject(0));
        }

        // Check if within 100m of any existing saved spot (anti-degradation lock)
        for (int i = 0; i < all.length(); i++) {
            JSONObject ex = all.getJSONObject(i);
            double exLat = ex.optDouble("lat", Double.NaN);
            double exLng = ex.optDouble("lng", Double.NaN);
            if (Double.isNaN(exLat) || Double.isNaN(exLng)) continue;
            double distM = CoordTransform.haversineMeters(exLat, exLng, lat, lng);
            if (distM <= 100.0) {
                double exAcc = ex.optDouble("accuracy", 0);
                String exSrc = ex.optString("source", "");
                // Never overwrite manual 1m calibrated pin!
                if (isManualCalibrated(exSrc, exAcc)) {
                    return new JSONObject().put("saved", false).put("reason", "manual_protected").put("location", ex);
                }
                // Satellite fix always upgrades a previous auto_net fallback; otherwise enforce anti-degradation lock
                boolean prevWasNet = "auto_net".equalsIgnoreCase(exSrc) || "network".equalsIgnoreCase(exSrc);
                if (!prevWasNet && exAcc > 0 && accuracy > 0 && exAcc + 1.5 < accuracy) {
                    return new JSONObject().put("saved", false).put("reason", "worse_accuracy").put("location", ex);
                }
                long age = now - ex.optLong("updatedAt", 0L);
                if (!prevWasNet && age < 5L * 60L * 1000L && exAcc > 0 && accuracy > 0 && exAcc <= accuracy) {
                    return new JSONObject().put("saved", false).put("reason", "recent_fresh").put("location", ex);
                }
                JSONObject saved = saveBoxLocation(ex.getString("boxAsset"), lat, lng, accuracy, label, author, effSrc);
                if (!accKey.isEmpty() && !accKey.equalsIgnoreCase(ex.getString("boxAsset"))) {
                    JSONObject ea = getBoxLocation(accKey);
                    if (ea == null || !isManualCalibrated(ea.optString("source", ""), ea.optDouble("accuracy", 0))) {
                        saveBoxLocation(accKey, lat, lng, accuracy, label, author, effSrc);
                    }
                }
                return new JSONObject().put("saved", true).put("addedAlt", false).put("location", saved);
            }
        }

        // > 100m away from all existing spots: save as alternate location (#alt2..#alt5)
        Set<String> used = new HashSet<>();
        String oldestAltKey = null;
        long oldestAltTs = Long.MAX_VALUE;
        for (int i = 0; i < all.length(); i++) {
            JSONObject ex = all.getJSONObject(i);
            String k = ex.getString("boxAsset");
            used.add(k.toLowerCase(Locale.ROOT));
            if (k.toLowerCase(Locale.ROOT).contains("#alt")) {
                long ts = ex.optLong("updatedAt", 0L);
                if (ts < oldestAltTs) { oldestAltTs = ts; oldestAltKey = k; }
            }
        }
        String altKey = null;
        for (int slot = 2; slot <= 5; slot++) {
            String candidate = key + "#alt" + slot;
            if (!used.contains(candidate.toLowerCase(Locale.ROOT))) { altKey = candidate; break; }
        }
        if (altKey == null) altKey = oldestAltKey != null ? oldestAltKey : (key + "#alt2");

        JSONObject primary = all.getJSONObject(0);
        double distFromPrimary = CoordTransform.haversineMeters(
                primary.optDouble("lat"), primary.optDouble("lng"), lat, lng);
        JSONObject saved = saveBoxLocation(altKey, lat, lng, accuracy, label, author, "auto");
        return new JSONObject()
                .put("saved", true)
                .put("addedAlt", true)
                .put("altKey", altKey)
                .put("distanceMeters", Math.round(distFromPrimary))
                .put("location", saved)
                .put("allLocations", listBoxLocationsForKey(key));
    }

    /** Swaps an alternate location into the primary slot atomically. */
    public synchronized JSONObject promoteAltBoxLocation(String baseKey, String altKey) throws JSONException {
        requireReady();
        JSONObject primary = getBoxLocation(baseKey);
        JSONObject alt = getBoxLocation(altKey);
        if (alt == null) throw new IllegalArgumentException("备选位置不存在");
        long now = System.currentTimeMillis();
        db.beginTransaction();
        try {
            saveBoxLocation(baseKey, alt.getDouble("lat"), alt.getDouble("lng"),
                    alt.optDouble("accuracy", 0), alt.optString("label", ""), alt.optString("author", ""));
            if (primary != null) {
                saveBoxLocation(altKey, primary.getDouble("lat"), primary.getDouble("lng"),
                        primary.optDouble("accuracy", 0), primary.optString("label", ""), primary.optString("author", ""));
            } else {
                deleteBoxLocation(altKey);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        return new JSONObject()
                .put("baseKey", baseKey)
                .put("allLocations", listBoxLocationsForKey(baseKey));
    }

    public synchronized JSONArray listLocationsNeedingGeocode(int limit) throws JSONException {
        requireReady();
        JSONArray arr = new JSONArray();
        int cap = Math.max(1, Math.min(50, limit));
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset,lat,lng,label FROM box_locations "
                        + "WHERE TRIM(label)='' OR label IN ('表箱','电表','表箱位置') LIMIT " + cap, null)) {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                        .put("boxAsset", c.getString(0))
                        .put("lat", Double.parseDouble(c.getString(1)))
                        .put("lng", Double.parseDouble(c.getString(2)))
                        .put("label", c.getString(3)));
            }
        }
        return arr;
    }

    public synchronized void updateBoxLocationLabel(String boxAsset, String newLabel) {
        requireReady();
        String box = boxAsset == null ? "" : boxAsset.trim();
        if (box.isEmpty() || newLabel == null || newLabel.trim().isEmpty()) return;
        try (SQLiteStatement st = db.compileStatement(
                "UPDATE box_locations SET label=?,updatedAt=? WHERE boxAsset=? COLLATE NOCASE")) {
            st.bindString(1, newLabel.trim());
            st.bindLong(2, System.currentTimeMillis());
            st.bindString(3, box);
            st.executeUpdateDelete();
        }
    }

    /** Fast single-record lookup for live batch scanner viewfinder feedback & TTS. */
    public synchronized JSONObject quickScanLookup(String code) throws JSONException {
        requireReady();
        String q = CsvParser.normalizeWidthAndSpaces(code).trim();
        if (q.isEmpty() || activeId.isEmpty()) return null;
        long boxCount = count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE",
                new String[]{activeId, q});
        if (boxCount > 0) {
            return new JSONObject().put("isBox", true).put("count", boxCount).put("boxAsset", q).put("matchCount", boxCount);
        }
        long matchCount = count(
                "SELECT COUNT(*) FROM records WHERE dataset_id=? AND (asset=? COLLATE NOCASE OR asset LIKE ? COLLATE NOCASE)",
                new String[]{activeId, q, "%" + q});
        try (Cursor c = db.rawQuery(
                "SELECT r.name,r.asset,r.boxAsset,r.boxRow,r.boxColumn,r.area,COALESCE(n.status,'') "
                        + "FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id "
                        + "WHERE r.dataset_id=? AND (r.asset=? COLLATE NOCASE OR r.asset LIKE ? COLLATE NOCASE) LIMIT 1",
                new String[]{activeId, q, "%" + q})) {
            if (!c.moveToFirst()) return null;
            return new JSONObject()
                    .put("isBox", false)
                    .put("matchCount", matchCount)
                    .put("name", c.getString(0))
                    .put("asset", c.getString(1))
                    .put("boxAsset", c.getString(2))
                    .put("boxRow", c.getString(3))
                    .put("boxColumn", c.getString(4))
                    .put("area", c.getString(5))
                    .put("noteStatus", NoteBackup.normalizeStatus(c.getString(6)));
        }
    }

    public synchronized byte[] exportSyncBytes(String datasetId, String deviceId, String envPassword)
            throws IOException, JSONException {
        requireReady();
        String target = (datasetId == null || datasetId.trim().isEmpty()) ? activeId : datasetId.trim();
        return WebDavSync.exportSyncPayload(db, target, deviceId, envPassword);
    }

    public synchronized JSONObject mergeSyncBytes(String datasetId, byte[] raw, String envPassword)
            throws IOException, JSONException {
        requireReady();
        String target = (datasetId == null || datasetId.trim().isEmpty()) ? activeId : datasetId.trim();
        JSONObject merged = WebDavSync.mergeSyncPayload(db, target, raw, envPassword);
        if (merged.optInt("locationsMerged", 0) > 0 || merged.optInt("locationsDeleted", 0) > 0) {
            refreshLocatedKeysCacheLocked();
        }
        if ((merged.optInt("notesMerged", 0) > 0 || merged.optInt("overridesMerged", 0) > 0) && target.equals(activeId)) {
            advancedCacheKey = "";
            advancedCacheIds.clear();
            bumpIndexRev(target);
            scheduleCopyOnWriteIndexRebuild(target);
        }
        if (merged.optInt("overridesMerged", 0) > 0 && target.equals(activeId)) {
            cachedScanProfile = null;
        }
        return merged;
    }

    public synchronized byte[] exportDatasetCsvBytes(String databaseId) throws IOException, JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.trim().isEmpty()) ? activeId : databaseId.trim();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        exportCsv(target, out);
        return out.toByteArray();
    }

    public synchronized String safeDatasetName(String databaseId) throws IOException {
        requireReady();
        String target = (databaseId == null || databaseId.trim().isEmpty()) ? activeId : databaseId.trim();
        return getDatabaseName(target);
    }

    public synchronized JSONObject getBoxLocation(String boxAsset) throws JSONException {
        requireReady();
        String box = boxAsset == null ? "" : boxAsset.trim();
        if (box.isEmpty()) return null;
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset,lat,lng,accuracy,label,updatedAt,COALESCE(author,''),COALESCE(source,'') FROM box_locations WHERE boxAsset=? COLLATE NOCASE",
                new String[]{box})) {
            if (!c.moveToFirst()) return null;
            return new JSONObject()
                    .put("boxAsset", c.getString(0))
                    .put("lat", Double.parseDouble(c.getString(1)))
                    .put("lng", Double.parseDouble(c.getString(2)))
                    .put("accuracy", Double.parseDouble(c.getString(3)))
                    .put("label", c.getString(4))
                    .put("updatedAt", c.getLong(5))
                    .put("author", c.getString(6))
                    .put("source", c.getString(7));
        }
    }

    public synchronized JSONArray listNearbyBoxes(String databaseId, double curLat, double curLng) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        boolean hasOrigin = !Double.isNaN(curLat) && !Double.isNaN(curLng) && (Math.abs(curLat) > 0.0001 || Math.abs(curLng) > 0.0001);
        List<Object[]> rawRows = new ArrayList<>();
        Set<String> presentBoxKeys = new HashSet<>();
        try (Cursor c = db.rawQuery("SELECT boxAsset,lat,lng,accuracy,label,updatedAt FROM box_locations", null)) {
            while (c.moveToNext()) {
                String box = c.getString(0);
                if (box == null || box.trim().isEmpty()) continue;
                String low = box.trim().toLowerCase(Locale.ROOT);
                if (low.contains("#alt")) continue;
                double lat = Double.parseDouble(c.getString(1));
                double lng = Double.parseDouble(c.getString(2));
                double acc = Double.parseDouble(c.getString(3));
                String label = c.getString(4);
                long updatedAt = c.getLong(5);
                rawRows.add(new Object[]{box.trim(), lat, lng, acc, label, updatedAt});
                if (!low.startsWith("acct:") && !low.startsWith("meter:")) {
                    presentBoxKeys.add(low);
                }
            }
        }
        List<JSONObject> list = new ArrayList<>();
        Set<String> emittedKeys = new HashSet<>();
        for (Object[] row : rawRows) {
            String key = (String) row[0];
            String low = key.toLowerCase(Locale.ROOT);
            double lat = (Double) row[1];
            double lng = (Double) row[2];
            double acc = (Double) row[3];
            String label = (String) row[4];
            long updatedAt = (Long) row[5];

            String displayBox = key;
            String kind = "box";
            long meters = 0;
            long recordId = 0;
            String sampleArea = "", sampleName = "";

            if (low.startsWith("acct:")) {
                String accNo = key.substring(5).trim();
                kind = "account";
                if (!target.isEmpty() && !accNo.isEmpty()) {
                    try (Cursor sc = db.rawQuery(
                            "SELECT id,name,area,boxAsset FROM records WHERE dataset_id=? AND account=? COLLATE NOCASE LIMIT 1",
                            new String[]{target, accNo})) {
                        if (sc.moveToFirst()) {
                            recordId = sc.getLong(0);
                            sampleName = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(sc.getString(1));
                            sampleArea = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(sc.getString(2));
                            String recBox = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(sc.getString(3));
                            if (!recBox.isEmpty()) {
                                String recBoxLow = recBox.toLowerCase(Locale.ROOT);
                                // Avoid duplicate entry when this customer's box is already in box_locations!
                                if (presentBoxKeys.contains(recBoxLow) || !emittedKeys.add("box:" + recBoxLow)) {
                                    continue;
                                }
                                displayBox = recBox;
                                kind = "box";
                                meters = count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE", new String[]{target, recBox});
                            } else {
                                displayBox = sampleName.isEmpty() ? ("户号 " + accNo) : sampleName;
                                meters = 1;
                            }
                        } else {
                            // Orphan acct: key not in active dataset — skip clutter if any box locations exist
                            continue;
                        }
                    }
                } else {
                    continue;
                }
            } else if (low.startsWith("meter:")) {
                String assetNo = key.substring(6).trim();
                kind = "meter";
                if (!target.isEmpty() && !assetNo.isEmpty()) {
                    try (Cursor sc = db.rawQuery(
                            "SELECT id,name,area,boxAsset FROM records WHERE dataset_id=? AND asset=? COLLATE NOCASE LIMIT 1",
                            new String[]{target, assetNo})) {
                        if (sc.moveToFirst()) {
                            recordId = sc.getLong(0);
                            sampleName = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(sc.getString(1));
                            sampleArea = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(sc.getString(2));
                            String recBox = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(sc.getString(3));
                            if (!recBox.isEmpty() && presentBoxKeys.contains(recBox.toLowerCase(Locale.ROOT))) {
                                continue;
                            }
                            displayBox = sampleName.isEmpty() ? ("电表 " + assetNo) : sampleName;
                            meters = 1;
                        } else {
                            continue;
                        }
                    }
                } else {
                    continue;
                }
            } else {
                if (!emittedKeys.add("box:" + low)) continue;
                meters = target.isEmpty() ? 0 : count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE", new String[]{target, key});
                if (meters > 0) {
                    try (Cursor sc = db.rawQuery("SELECT name,area FROM records WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE LIMIT 1", new String[]{target, key})) {
                        if (sc.moveToFirst()) {
                            sampleName = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(sc.getString(0));
                            sampleArea = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(sc.getString(1));
                        }
                    }
                }
            }
            double dist = hasOrigin ? CoordTransform.haversineMeters(curLat, curLng, lat, lng) : -1;
            list.add(new JSONObject()
                    .put("boxAsset", displayBox).put("kind", kind).put("recordId", recordId)
                    .put("lat", lat).put("lng", lng).put("accuracy", acc)
                    .put("label", label).put("updatedAt", updatedAt).put("meterCount", meters)
                    .put("sampleName", sampleName).put("sampleArea", sampleArea)
                    .put("distanceMeters", dist < 0 ? -1 : Math.round(dist)));
        }
        list.sort((a, b) -> {
            long da = a.optLong("distanceMeters", -1), db2 = b.optLong("distanceMeters", -1);
            if (da >= 0 && db2 >= 0) return Long.compare(da, db2);
            return Long.compare(b.optLong("updatedAt", 0), a.optLong("updatedAt", 0));
        });
        JSONArray arr = new JSONArray();
        for (JSONObject o : list) arr.put(o);
        return arr;
    }

    public synchronized JSONObject exportTaskReportZip(String databaseId, OutputStream out) throws IOException, JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        File photoDir = photoDir();
        int rowCount = 0, photoCount = 0;
        StringBuilder csv = new StringBuilder();
        csv.append('\uFEFF');
        csv.append("序号,户号,户名,电表资产号,表箱资产号,箱内位置,巡检状态,备用电话,现场备注,表箱坐标/地标,照片张数\r\n");
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(out)) {
            try (Cursor c = db.rawQuery(
                    "SELECT r.id,r.account,r.name,r.asset,r.boxAsset,r.boxRow,r.boxColumn,"
                            + "COALESCE(n.status,''),COALESCE(n.phone,''),COALESCE(n.remark,'') "
                            + "FROM task_items t JOIN records r ON r.dataset_id=t.dataset_id AND r.id=t.record_id "
                            + "LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id "
                            + "WHERE t.dataset_id=? ORDER BY t.sort_order ASC,t.addedAt ASC",
                    new String[]{target})) {
                while (c.moveToNext()) {
                    rowCount++;
                    long recId = c.getLong(0);
                    String acc = c.getString(1), name = c.getString(2), asset = c.getString(3);
                    String box = c.getString(4), row = c.getString(5), col = c.getString(6);
                    String st = c.getString(7), nPhone = c.getString(8), nRemark = c.getString(9);
                    String stLabel = "ok".equals(st) ? "已核实" : "issue".equals(st) ? "待消缺" : "待办";
                    String pos = (!row.isEmpty() || !col.isEmpty()) ? (row + "行" + col + "列") : "";
                    String locStr = "";
                    JSONArray locs = resolveRecordLocations(acc, box, asset);
                    if (locs.length() > 0) {
                        JSONObject loc = locs.getJSONObject(0);
                        String lbl = loc.optString("label", "");
                        locStr = String.format(Locale.ROOT, "%.6f,%.6f", loc.optDouble("lat"), loc.optDouble("lng"))
                                + (lbl.isEmpty() ? "" : " " + lbl);
                    }
                    int recPhotos = 0;
                    JSONArray phs = listRecordPhotos(target, recId);
                    for (int i = 0; i < phs.length(); i++) {
                        String fn = phs.getJSONObject(i).optString("fileName", "");
                        File f = new File(photoDir, fn);
                        if (!f.isFile()) continue;
                        recPhotos++; photoCount++;
                        String safeName = (acc + "_" + name + "_" + recPhotos + ".jpg").replaceAll("[\\\\/:*?\"<>|\\s]", "_");
                        zos.putNextEntry(new java.util.zip.ZipEntry("photos/" + safeName));
                        try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
                            byte[] buf = new byte[8192]; int n;
                            while ((n = fis.read(buf)) != -1) zos.write(buf, 0, n);
                        }
                        zos.closeEntry();
                    }
                    csv.append(rowCount).append(',')
                            .append(csvEsc(acc)).append(',').append(csvEsc(name)).append(',')
                            .append(csvEsc(asset)).append(',').append(csvEsc(box)).append(',')
                            .append(csvEsc(pos)).append(',').append(csvEsc(stLabel)).append(',')
                            .append(csvEsc(nPhone)).append(',').append(csvEsc(nRemark)).append(',')
                            .append(csvEsc(locStr)).append(',').append(recPhotos).append("\r\n");
                }
            }
            if (rowCount == 0) throw new IOException("今日任务清单为空，请先添加任务后再导出交差包。");
            zos.putNextEntry(new java.util.zip.ZipEntry("今日巡检汇总表.csv"));
            zos.write(csv.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.finish();
        }
        return new JSONObject().put("rows", rowCount).put("photos", photoCount);
    }

    private static String csvEsc(String v) {
        if (v == null) return "";
        if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
            return "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }

    public synchronized void deleteBoxLocation(String boxAsset) {
        requireReady();
        if (boxAsset == null || boxAsset.trim().isEmpty()) return;
        String key = boxAsset.trim();
        db.delete("box_locations", "boxAsset=? COLLATE NOCASE", new String[]{key});
        try (SQLiteStatement st = db.compileStatement(
                "INSERT OR REPLACE INTO location_deletions(boxAsset,deletedAt) VALUES(?,?)")) {
            st.bindString(1, key);
            st.bindLong(2, System.currentTimeMillis());
            st.executeInsert();
        }
        refreshLocatedKeysCacheLocked();
    }

    // --- Field evidence photos ---
    public synchronized JSONObject addRecordPhoto(String databaseId, long recordId, String fileName, String caption)
            throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        long now = System.currentTimeMillis();
        long photoId;
        try (SQLiteStatement st = db.compileStatement(
                "INSERT INTO record_photos(dataset_id,record_id,file_name,caption,createdAt) VALUES(?,?,?,?,?)")) {
            st.bindString(1, target);
            st.bindLong(2, recordId);
            st.bindString(3, fileName);
            st.bindString(4, caption == null ? "" : caption.trim());
            st.bindLong(5, now);
            photoId = st.executeInsert();
        }
        return new JSONObject().put("id", photoId).put("fileName", fileName)
                .put("caption", caption == null ? "" : caption.trim()).put("createdAt", now);
    }

    public synchronized JSONArray listRecordPhotos(String databaseId, long recordId) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        JSONArray arr = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT id,file_name,caption,createdAt FROM record_photos WHERE dataset_id=? AND record_id=? ORDER BY createdAt DESC,id DESC",
                new String[]{target, String.valueOf(recordId)})) {
            while (c.moveToNext()) {
                arr.put(new JSONObject()
                        .put("id", c.getLong(0))
                        .put("fileName", c.getString(1))
                        .put("caption", c.getString(2))
                        .put("createdAt", c.getLong(3)));
            }
        }
        return arr;
    }

    public synchronized String deleteRecordPhoto(String databaseId, long photoId) {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        String fileName = "";
        try (Cursor c = db.rawQuery(
                "SELECT file_name FROM record_photos WHERE dataset_id=? AND id=?",
                new String[]{target, String.valueOf(photoId)})) {
            if (c.moveToFirst()) fileName = c.getString(0);
        }
        db.delete("record_photos", "dataset_id=? AND id=?", new String[]{target, String.valueOf(photoId)});
        return fileName;
    }

    public synchronized JSONObject updateRecordPhotoCaption(String databaseId, long photoId, String caption) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        String clean = caption == null ? "" : caption.trim();
        if (clean.length() > 40) clean = clean.substring(0, 40);
        db.execSQL("UPDATE record_photos SET caption=? WHERE dataset_id=? AND id=?",
                new Object[]{clean, target, photoId});
        return new JSONObject().put("id", photoId).put("caption", clean);
    }

    // --- Star favorites ---
    public synchronized JSONObject toggleFavorite(String databaseId, long recordId) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        boolean exists = count("SELECT COUNT(*) FROM favorites WHERE dataset_id=? AND record_id=?",
                new String[]{target, String.valueOf(recordId)}) > 0;
        if (exists) {
            db.delete("favorites", "dataset_id=? AND record_id=?", new String[]{target, String.valueOf(recordId)});
        } else {
            ContentValues cv = new ContentValues();
            cv.put("dataset_id", target);
            cv.put("record_id", recordId);
            cv.put("createdAt", System.currentTimeMillis());
            db.insertWithOnConflict("favorites", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        }
        return new JSONObject().put("recordId", recordId).put("isFavorite", !exists);
    }

    public synchronized JSONArray listFavorites(String databaseId) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        JSONArray arr = new JSONArray();
        if (target.isEmpty()) return arr;
        try (Cursor c = db.rawQuery(
                "SELECT r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,"
                        + "COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,''),f.createdAt "
                        + "FROM favorites f JOIN records r ON r.dataset_id=f.dataset_id AND r.id=f.record_id "
                        + "LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id "
                        + "WHERE f.dataset_id=? ORDER BY f.createdAt DESC LIMIT 200",
                new String[]{target})) {
            while (c.moveToNext()) {
                JSONObject item = summaryWithNotes(c, target);
                item.put("favoritedAt", c.getLong(12));
                arr.put(item);
            }
        }
        return arr;
    }

    // --- Area progress stats dashboard ---
    public synchronized JSONObject listAreaStats(String databaseId, String filterQuery) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        JSONObject out = new JSONObject().put("databaseId", target).put("totalAreas", 0).put("items", new JSONArray());
        if (target.isEmpty()) return out;
        String needle = CsvParser.normalizeWidthAndSpaces(filterQuery).trim().toLowerCase(Locale.ROOT);

        Set<String> locatedBoxes = new HashSet<>();
        try (Cursor bc = db.rawQuery("SELECT boxAsset FROM box_locations", null)) {
            while (bc.moveToNext()) {
                String b = bc.getString(0);
                if (b == null || b.isEmpty()) continue;
                int alt = b.indexOf("#alt");
                String base = alt > 0 ? b.substring(0, alt) : b;
                locatedBoxes.add(base.trim().toLowerCase(Locale.ROOT));
            }
        } catch (RuntimeException ignored) {}

        final class AreaAgg {
            String area;
            int total, ok, issue, noted;
            Set<String> boxes = new HashSet<>();
            Set<String> located = new HashSet<>();
            AreaAgg(String a) { this.area = a; }
        }
        Map<String, AreaAgg> map = new HashMap<>();
        try (Cursor c = db.rawQuery(
                "SELECT CASE WHEN TRIM(r.area)<>'' THEN TRIM(r.area) ELSE TRIM(r.standardArea) END,"
                        + "TRIM(r.boxAsset),COALESCE(n.status,''),COALESCE(n.remark,''),COALESCE(n.phone,''),TRIM(r.account),TRIM(r.asset) "
                        + "FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id "
                        + "WHERE r.dataset_id=?",
                new String[]{target})) {
            while (c.moveToNext()) {
                String a = c.getString(0);
                if (cn.tongshi.lookup.core.repo.BoxAssetSanitizer.isPlaceholder(a)) a = "未填台区";
                if (!needle.isEmpty() && !a.toLowerCase(Locale.ROOT).contains(needle)) continue;
                AreaAgg agg = map.get(a);
                if (agg == null) { agg = new AreaAgg(a); map.put(a, agg); }
                agg.total++;
                String box = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(c.getString(1));
                String accKey = acctLocKey(c.getString(5)).toLowerCase(Locale.ROOT);
                String mKey = meterLocKey(c.getString(6)).toLowerCase(Locale.ROOT);
                if (!box.isEmpty()) {
                    String bk = box.toLowerCase(Locale.ROOT);
                    agg.boxes.add(bk);
                    if (locatedBoxes.contains(bk) || (!accKey.isEmpty() && locatedBoxes.contains(accKey))
                            || (!mKey.isEmpty() && locatedBoxes.contains(mKey))) {
                        agg.located.add(bk);
                    }
                }
                String st = NoteBackup.normalizeStatus(c.getString(2));
                if ("ok".equals(st)) agg.ok++;
                else if (NoteBackup.isIssueStatus(st)) agg.issue++;
                if (!st.isEmpty() || !c.getString(3).isEmpty() || !c.getString(4).isEmpty()) agg.noted++;
            }
        }
        List<AreaAgg> list = new ArrayList<>(map.values());
        Collections.sort(list, (x, y) -> {
            int cmp = Integer.compare(y.total, x.total);
            return cmp != 0 ? cmp : x.area.compareTo(y.area);
        });
        JSONArray items = new JSONArray();
        int cap = Math.min(300, list.size());
        for (int i = 0; i < cap; i++) {
            AreaAgg a = list.get(i);
            items.put(new JSONObject()
                    .put("area", a.area)
                    .put("totalCount", a.total)
                    .put("boxCount", a.boxes.size())
                    .put("locatedBoxCount", a.located.size())
                    .put("okCount", a.ok)
                    .put("issueCount", a.issue)
                    .put("notedCount", a.noted));
        }
        return out.put("totalAreas", list.size()).put("items", items);
    }

    /**
     * Read-only snapshot export of one district/area for the integrated MeterCheck module.
     * Automatically maps meter phase (单相/三相/DD/DT) and PV flags (光伏/分布式) from headers + raw columns.
     */
    public synchronized JSONArray exportAreaRowsForMeterCheck(String databaseId, String areaName) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        JSONArray out = new JSONArray();
        if (target.isEmpty() || areaName == null || areaName.trim().isEmpty()) return out;
        String wanted = areaName.trim();

        JSONArray headers = new JSONArray();
        try (Cursor hc = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{target})) {
            if (hc.moveToFirst()) headers = new JSONArray(hc.getString(0));
        }
        int phaseCol = -1, modelCol = -1, pvCol = -1, typeCol = -1, voltCol = -1;
        for (int i = 0; i < headers.length(); i++) {
            String h = headers.optString(i, "").replaceAll("\\s+", "");
            if (phaseCol < 0 && (h.contains("相别") || h.contains("相数") || h.contains("单三相") || h.contains("接线"))) phaseCol = i;
            if (typeCol < 0 && (h.contains("表型") || h.contains("表类型") || h.contains("计量方式") || h.contains("用电类别") || h.contains("用户类型"))) typeCol = i;
            if (modelCol < 0 && (h.contains("型号") || h.contains("表型号"))) modelCol = i;
            if (voltCol < 0 && (h.contains("电压") || h.contains("供电电压"))) voltCol = i;
            if (pvCol < 0 && (h.contains("光伏") || h.contains("分布式") || h.contains("并网") || h.contains("发电") || h.contains("双向"))) pvCol = i;
        }

        try (Cursor c = db.rawQuery(
                "SELECT asset,account,name,address,boxAsset,"
                        + "CASE WHEN TRIM(area)<>'' THEN TRIM(area) ELSE TRIM(standardArea) END,raw "
                        + "FROM records WHERE dataset_id=? ORDER BY boxAsset,boxRow,boxColumn,id",
                new String[]{target})) {
            while (c.moveToNext()) {
                String a = c.getString(5);
                if (a == null || a.isEmpty()) a = "未填台区";
                if (!wanted.equals(a)) continue;
                String asset = c.getString(0) == null ? "" : c.getString(0).trim();
                if (asset.isEmpty()) continue;
                String account = c.getString(1) == null ? "" : c.getString(1).trim();
                String name = c.getString(2) == null ? "" : c.getString(2).trim();
                String addr = c.getString(3) == null ? "" : c.getString(3).trim();
                String box = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(c.getString(4));
                String rawJson = c.getString(6) == null ? "[]" : c.getString(6);

                String phaseVal = "", modelVal = "", typeVal = "", pvVal = "", voltVal = "";
                try {
                    JSONArray raw = new JSONArray(rawJson);
                    if (phaseCol >= 0) phaseVal = raw.optString(phaseCol, "");
                    if (modelCol >= 0) modelVal = raw.optString(modelCol, "");
                    if (typeCol >= 0) typeVal = raw.optString(typeCol, "");
                    if (voltCol >= 0) voltVal = raw.optString(voltCol, "");
                    if (pvCol >= 0) pvVal = raw.optString(pvCol, "");
                } catch (Exception ignored) {}

                String phase = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.resolveMeterPhase(
                        phaseVal, typeVal, modelVal, voltVal);
                boolean isPv = cn.tongshi.lookup.metercheck.AssetNoRules.parseIsPv(
                        pvVal, pvCol >= 0, typeVal, addr, name, phaseVal);

                out.put(new JSONObject()
                        .put("assetNo", asset)
                        .put("accountNo", account)
                        .put("customerName", name)
                        .put("address", addr)
                        .put("boxAssetNo", box)
                        .put("districtName", a)
                        .put("meterPhase", phase)
                        .put("isPv", isPv)
                        .put("validLength", asset.length() == 22 && cn.tongshi.lookup.metercheck.AssetNoRules.isAsciiDigits(asset))
                        .put("needsReview", !(asset.length() == 22 && cn.tongshi.lookup.metercheck.AssetNoRules.isAsciiDigits(asset)))
                        .put("lowConfIndices", "")
                        .put("warning", "")
                        .put("extraJson", buildExtraJson(headers, rawJson, asset)));
            }
        }
        return out;
    }

    private static String buildExtraJson(JSONArray headers, String rawJson, String asset) {
        try {
            JSONArray raw = new JSONArray(rawJson);
            JSONObject obj = new JSONObject();
            for (int i = 0; i < headers.length(); i++) {
                String h = headers.optString(i, "").trim();
                String v = raw.optString(i, "").trim();
                if (h.isEmpty() || v.isEmpty() || v.equals(asset)) continue;
                obj.put(h, v);
            }
            return obj.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    /** Resolves a meter's boxAsset in the active lookup DB so MeterCheck GPS writes to the exact shared box key. */
    public synchronized String findBoxAssetByMeterAsset(String assetNo) {
        if (!ready || activeId.isEmpty() || assetNo == null || assetNo.trim().isEmpty()) return "";
        try (Cursor c = db.rawQuery(
                "SELECT TRIM(boxAsset) FROM records WHERE dataset_id=? AND asset=? COLLATE NOCASE LIMIT 1",
                new String[]{activeId, assetNo.trim()})) {
            if (c.moveToFirst() && c.getString(0) != null) return c.getString(0).trim();
        } catch (Exception ignored) {}
        return "";
    }

    /** Finds a record id in the active lookup DB by meter asset number (or account number fallback). */
    public synchronized JSONObject findRecordForJump(String assetNo, String accountNo) {
        if (!ready || activeId.isEmpty()) return null;
        String asset = assetNo == null ? "" : assetNo.trim();
        String acc = accountNo == null ? "" : accountNo.trim();
        try {
            if (!asset.isEmpty()) {
                try (Cursor c = db.rawQuery(
                        "SELECT id,asset,account,name,boxAsset FROM records WHERE dataset_id=? AND asset=? COLLATE NOCASE LIMIT 1",
                        new String[]{activeId, asset})) {
                    if (c.moveToFirst()) {
                        return new JSONObject().put("id", c.getLong(0)).put("asset", c.getString(1))
                                .put("account", c.getString(2)).put("name", c.getString(3))
                                .put("boxAsset", c.getString(4));
                    }
                }
            }
            if (!acc.isEmpty()) {
                try (Cursor c = db.rawQuery(
                        "SELECT id,asset,account,name,boxAsset FROM records WHERE dataset_id=? AND account=? COLLATE NOCASE LIMIT 1",
                        new String[]{activeId, acc})) {
                    if (c.moveToFirst()) {
                        return new JSONObject().put("id", c.getLong(0)).put("asset", c.getString(1))
                                .put("account", c.getString(2)).put("name", c.getString(3))
                                .put("boxAsset", c.getString(4));
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // --- Streaming GZIP local snapshots & incremental merge import ---
    private static final int MAX_SNAPSHOTS = 3;

    private File snapshotDir() {
        File dir = new File(context.getDatabasePath(DATABASE_NAME).getParentFile(), "snapshots");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    public synchronized JSONObject createDatasetSnapshot(String databaseId, String reason) throws IOException, JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        String name, source, encoding, headersJson;
        long createdAt;
        int isDemo;
        try (Cursor c = db.rawQuery("SELECT name,source,encoding,headers,createdAt,isDemo FROM datasets WHERE id=?", new String[]{target})) {
            if (!c.moveToFirst()) throw new IOException("数据库不存在，无法创建快照。");
            name = c.getString(0); source = c.getString(1); encoding = c.getString(2);
            headersJson = c.getString(3); createdAt = c.getLong(4); isDemo = c.getInt(5);
        }
        long now = System.currentTimeMillis();
        String snapId = "snap-" + now + "-" + UUID.randomUUID().toString().substring(0, 6);
        File outFile = new File(snapshotDir(), snapId + ".tsnap.gz");
        long recCount = count("SELECT COUNT(*) FROM records WHERE dataset_id=?", new String[]{target});
        JSONObject meta = new JSONObject()
                .put("snapshotId", snapId)
                .put("datasetId", target)
                .put("datasetName", name)
                .put("source", source)
                .put("encoding", encoding)
                .put("headers", new JSONArray(headersJson))
                .put("datasetCreatedAt", createdAt)
                .put("isDemo", isDemo)
                .put("reason", reason == null ? "手动备份" : reason.trim())
                .put("recordCount", recCount)
                .put("createdAt", now);
        try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                new java.util.zip.GZIPOutputStream(new java.io.FileOutputStream(outFile)), StandardCharsets.UTF_8))) {
            bw.write(meta.toString());
            bw.write('\n');
            try (Cursor c = db.rawQuery("SELECT id,raw FROM records WHERE dataset_id=? ORDER BY id", new String[]{target})) {
                while (c.moveToNext()) {
                    bw.write("R\t");
                    bw.write(String.valueOf(c.getLong(0)));
                    bw.write('\t');
                    bw.write(c.getString(1).replace("\r", "").replace("\n", ""));
                    bw.write('\n');
                }
            }
            try (Cursor c = db.rawQuery("SELECT record_id,phone,remark,COALESCE(status,''),COALESCE(author,''),updatedAt FROM notes WHERE dataset_id=?", new String[]{target})) {
                while (c.moveToNext()) {
                    JSONArray nArr = new JSONArray().put(c.getLong(0)).put(c.getString(1)).put(c.getString(2))
                            .put(c.getString(3)).put(c.getString(4)).put(c.getLong(5));
                    bw.write("N\t");
                    bw.write(nArr.toString());
                    bw.write('\n');
                }
            }
            try (Cursor c = db.rawQuery("SELECT record_id,createdAt FROM favorites WHERE dataset_id=?", new String[]{target})) {
                while (c.moveToNext()) {
                    bw.write("F\t");
                    bw.write(String.valueOf(c.getLong(0)));
                    bw.write('\t');
                    bw.write(String.valueOf(c.getLong(1)));
                    bw.write('\n');
                }
            }
            try (Cursor c = db.rawQuery("SELECT record_id,sort_order,addedAt FROM task_items WHERE dataset_id=?", new String[]{target})) {
                while (c.moveToNext()) {
                    bw.write("T\t");
                    bw.write(String.valueOf(c.getLong(0)));
                    bw.write('\t');
                    bw.write(String.valueOf(c.getInt(1)));
                    bw.write('\t');
                    bw.write(String.valueOf(c.getLong(2)));
                    bw.write('\n');
                }
            }
            bw.flush();
        }
        pruneOldSnapshots();
        return meta.put("sizeBytes", outFile.length());
    }

    private void pruneOldSnapshots() {
        File[] files = snapshotDir().listFiles((d, n) -> n.startsWith("snap-") && n.endsWith(".tsnap.gz"));
        if (files == null || files.length <= MAX_SNAPSHOTS) return;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = MAX_SNAPSHOTS; i < files.length; i++) files[i].delete();
    }

    public synchronized JSONArray listSnapshots() throws JSONException {
        File[] files = snapshotDir().listFiles((d, n) -> n.startsWith("snap-") && n.endsWith(".tsnap.gz"));
        JSONArray arr = new JSONArray();
        if (files == null) return arr;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : files) {
            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.util.zip.GZIPInputStream(new java.io.FileInputStream(f)), StandardCharsets.UTF_8))) {
                String line = br.readLine();
                if (line == null) continue;
                JSONObject meta = new JSONObject(line);
                arr.put(new JSONObject()
                        .put("snapshotId", meta.optString("snapshotId"))
                        .put("datasetId", meta.optString("datasetId"))
                        .put("datasetName", meta.optString("datasetName"))
                        .put("reason", meta.optString("reason"))
                        .put("recordCount", meta.optLong("recordCount"))
                        .put("createdAt", meta.optLong("createdAt"))
                        .put("sizeBytes", f.length()));
            } catch (Exception ignored) {}
        }
        return arr;
    }

    public synchronized JSONObject restoreSnapshot(String snapshotId) throws IOException, JSONException {
        requireReady();
        if (snapshotId == null || !snapshotId.matches("^snap-[0-9]+-[a-zA-Z0-9]+$")) {
            throw new IOException("快照 ID 无效。");
        }
        File file = new File(snapshotDir(), snapshotId + ".tsnap.gz");
        if (!file.isFile()) throw new IOException("未找到对应的本地快照文件。");
        clearAdvancedCache();
        String targetId;
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.util.zip.GZIPInputStream(new java.io.FileInputStream(file)), StandardCharsets.UTF_8))) {
            String headerLine = br.readLine();
            if (headerLine == null) throw new IOException("快照文件已损坏。");
            JSONObject meta = new JSONObject(headerLine);
            targetId = meta.getString("datasetId");
            JSONArray headersArr = meta.getJSONArray("headers");
            List<String> headers = new ArrayList<>();
            for (int i = 0; i < headersArr.length(); i++) headers.add(headersArr.optString(i, ""));
            CsvParser.TableMeta tm = new CsvParser.TableMeta(headers, meta.optString("encoding", "UTF-8"));

            db.beginTransaction();
            try {
                db.delete("notes", "dataset_id=?", new String[]{targetId});
                db.delete("favorites", "dataset_id=?", new String[]{targetId});
                db.delete("task_items", "dataset_id=?", new String[]{targetId});
                db.delete("records", "dataset_id=?", new String[]{targetId});
                ContentValues dcv = new ContentValues();
                dcv.put("id", targetId);
                dcv.put("name", meta.optString("datasetName", "已还原数据库"));
                dcv.put("source", meta.optString("source", "快照还原"));
                dcv.put("headers", headersArr.toString());
                dcv.put("encoding", meta.optString("encoding", "UTF-8"));
                dcv.put("createdAt", meta.optLong("datasetCreatedAt", System.currentTimeMillis()));
                dcv.put("isDemo", meta.optInt("isDemo", 0));
                dcv.put("deletedAt", 0);
                db.insertWithOnConflict("datasets", null, dcv, SQLiteDatabase.CONFLICT_REPLACE);

                try (SQLiteStatement rSt = db.compileStatement("INSERT INTO records(id,dataset_id,account,name,asset,area,phone,boxAsset,boxRow,boxColumn,areaCode,standardArea,address,namePinyin,areaPinyin,assetTail5,raw) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
                     SQLiteStatement nSt = db.compileStatement("INSERT OR REPLACE INTO notes(dataset_id,record_id,phone,remark,status,author,updatedAt) VALUES(?,?,?,?,?,?,?)");
                     SQLiteStatement fSt = db.compileStatement("INSERT OR REPLACE INTO favorites(dataset_id,record_id,createdAt) VALUES(?,?,?)");
                     SQLiteStatement tSt = db.compileStatement("INSERT OR REPLACE INTO task_items(dataset_id,record_id,sort_order,addedAt) VALUES(?,?,?,?)")) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.startsWith("R\t")) {
                            int tab = line.indexOf('\t', 2);
                            if (tab < 0) continue;
                            long recId = Long.parseLong(line.substring(2, tab));
                            String rawJson = line.substring(tab + 1);
                            JSONArray arr = new JSONArray(rawJson);
                            List<String> row = new ArrayList<>(arr.length());
                            for (int i = 0; i < arr.length(); i++) row.add(arr.optString(i, ""));
                            rSt.clearBindings();
                            rSt.bindLong(1, recId);
                            bindRecordValues(rSt, 2, targetId, tm, row, rawJson);
                            rSt.executeInsert();
                        } else if (line.startsWith("N\t")) {
                            JSONArray nArr = new JSONArray(line.substring(2));
                            nSt.clearBindings();
                            nSt.bindString(1, targetId);
                            nSt.bindLong(2, nArr.getLong(0));
                            nSt.bindString(3, nArr.optString(1, ""));
                            nSt.bindString(4, nArr.optString(2, ""));
                            nSt.bindString(5, NoteBackup.normalizeStatus(nArr.optString(3, "")));
                            nSt.bindString(6, nArr.optString(4, ""));
                            nSt.bindLong(7, nArr.optLong(5, System.currentTimeMillis()));
                            nSt.executeInsert();
                        } else if (line.startsWith("F\t")) {
                            String[] p = line.split("\t");
                            if (p.length >= 3) {
                                fSt.clearBindings();
                                fSt.bindString(1, targetId);
                                fSt.bindLong(2, Long.parseLong(p[1]));
                                fSt.bindLong(3, Long.parseLong(p[2]));
                                fSt.executeInsert();
                            }
                        } else if (line.startsWith("T\t")) {
                            String[] p = line.split("\t");
                            if (p.length >= 4) {
                                tSt.clearBindings();
                                tSt.bindString(1, targetId);
                                tSt.bindLong(2, Long.parseLong(p[1]));
                                tSt.bindLong(3, Long.parseLong(p[2]));
                                tSt.bindLong(4, Long.parseLong(p[3]));
                                tSt.executeInsert();
                            }
                        }
                    }
                }
                putMeta("activeDataset", targetId);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
        activeId = targetId;
        invalidateDatasetRowCountLocked(targetId);
        refreshActiveOverlaysLocked(targetId);
        clearAdvancedCache();
        return stats();
    }

    private void bindRecordValues(SQLiteStatement st, int startIdx, String datasetId,
                                  CsvParser.TableMeta meta, List<String> row, String rawJson) {
        st.bindString(startIdx, datasetId);
        st.bindString(startIdx + 1, meta.value(row, meta.accountColumn));
        String custName = resolveCleanName(meta, row);
        st.bindString(startIdx + 2, custName);
        String assetVal = meta.value(row, meta.assetColumn);
        st.bindString(startIdx + 3, assetVal);
        String areaVal = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.areaColumn));
        st.bindString(startIdx + 4, areaVal);
        String rawPhone = meta.value(row, meta.phoneColumn);
        String primaryPhone = PhoneNumbers.normalize(rawPhone);
        if (primaryPhone.isEmpty()) {
            List<String> phones = PhoneNumbers.extractAll(rawPhone);
            if (!phones.isEmpty()) primaryPhone = phones.get(0);
        }
        st.bindString(startIdx + 5, primaryPhone);
        st.bindString(startIdx + 6, cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(meta.value(row, meta.boxAssetColumn)));
        statementBindClean(st, startIdx + 7, meta.value(row, meta.boxRowColumn));
        statementBindClean(st, startIdx + 8, meta.value(row, meta.boxColumnColumn));
        st.bindString(startIdx + 9, CsvParser.normalizeIdentifier(meta.value(row, meta.areaCodeColumn)));
        String stdArea = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.standardAreaColumn));
        st.bindString(startIdx + 10, stdArea);
        st.bindString(startIdx + 11, cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(meta.value(row, meta.addressColumn)));
        st.bindString(startIdx + 12, PinyinHelper.initials(custName));
        st.bindString(startIdx + 13, PinyinHelper.initials(areaVal.isEmpty() ? stdArea : areaVal));
        st.bindString(startIdx + 14, computeAssetTail5(assetVal));
        st.bindString(startIdx + 15, rawJson);
    }

    private static void statementBindClean(SQLiteStatement st, int idx, String raw) {
        st.bindString(idx, cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(raw));
    }

    public synchronized JSONObject mergeImportFile(String targetDatasetId, InputStream input, String source,
                                      String sheetPath, ImportProgress progress) throws IOException, JSONException {
        requireReady();
        String target = (targetDatasetId == null || targetDatasetId.trim().isEmpty()) ? activeId : targetDatasetId.trim();
        String dsName = getDatabaseName(target);
        JSONObject snap = createDatasetSnapshot(target, "增量合并前自动快照");
        String snapId = snap.optString("snapshotId", "");

        BufferedInputStream bis = new BufferedInputStream(input, 32768);
        bis.mark(16);
        byte[] magic = new byte[4];
        int read = bis.read(magic);
        bis.reset();
        String lowerSource = source == null ? "" : source.trim().toLowerCase(Locale.ROOT);
        boolean isZip = read >= 4 && magic[0] == 'P' && magic[1] == 'K' && magic[2] == 3 && magic[3] == 4;
        boolean isOle = read >= 4 && (magic[0] & 255) == 0xD0 && (magic[1] & 255) == 0xCF && (magic[2] & 255) == 0x11 && (magic[3] & 255) == 0xE0;
        if (isOle || lowerSource.endsWith(".xls")) {
            throw new IOException("暂不支持旧版 .xls 格式，请用 Excel 另存为 .xlsx 或 CSV 后增量导入。");
        }
        File cacheDir = importCacheDir();
        final StreamDriver driver = (isZip || lowerSource.endsWith(".xlsx"))
                ? consumer -> XlsxParser.stream(bis, cacheDir, sheetPath, consumer)
                : consumer -> CsvParser.stream(bis, cacheDir, consumer);
        return mergeWithDriver(target, dsName, snapId, source, driver, progress);
    }

    public synchronized JSONObject mergeImportXlsxFile(String targetDatasetId, File xlsxFile, String source,
                                          String sheetPath, ImportProgress progress) throws IOException, JSONException {
        requireReady();
        String target = (targetDatasetId == null || targetDatasetId.trim().isEmpty()) ? activeId : targetDatasetId.trim();
        String dsName = getDatabaseName(target);
        JSONObject snap = createDatasetSnapshot(target, "增量合并前自动快照");
        String snapId = snap.optString("snapshotId", "");
        return mergeWithDriver(target, dsName, snapId, source,
                consumer -> XlsxParser.streamFile(xlsxFile, sheetPath, consumer), progress);
    }

    private JSONObject mergeWithDriver(String target, String dsName, String snapId, String source,
                                       StreamDriver driver, ImportProgress progress) throws IOException, JSONException {
        final class ExistingRow {
            final long id;
            final String asset;
            final String raw;
            ExistingRow(long id, String asset, String raw) { this.id = id; this.asset = asset; this.raw = raw; }
        }
        Map<String, ExistingRow> byComposite = new HashMap<>();
        Map<String, List<ExistingRow>> byAccount = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT id,account,asset,raw FROM records WHERE dataset_id=?", new String[]{target})) {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String acc = c.getString(1).trim().toLowerCase(Locale.ROOT);
                String ass = c.getString(2).trim().toLowerCase(Locale.ROOT);
                ExistingRow er = new ExistingRow(id, c.getString(2).trim(), c.getString(3));
                if (!acc.isEmpty() && !ass.isEmpty()) byComposite.putIfAbsent(acc + '\u0001' + ass, er);
                if (!acc.isEmpty()) {
                    List<ExistingRow> list = byAccount.get(acc);
                    if (list == null) { list = new ArrayList<>(); byAccount.put(acc, list); }
                    list.add(er);
                }
            }
        }
        Set<Long> matchedIds = new HashSet<>();
        int[] counters = new int[5]; // 0=added, 1=updated, 2=meterReplaced, 3=unchanged, 4=seen
        String today = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new java.util.Date());
        db.beginTransaction();
        try {
            final CsvParser.TableMeta[] metaHolder = {null};
            final String[][] headersHolder = {new String[0]};
            final SQLiteStatement[] insertHolder = {null};
            final SQLiteStatement[] updateHolder = {null};
            try {
                driver.drive(new CsvParser.StreamConsumer() {
                    @Override public void onMeta(CsvParser.TableMeta meta) {
                        metaHolder[0] = meta;
                        headersHolder[0] = meta.headers.toArray(new String[0]);
                        if (source != null && !source.trim().isEmpty()) {
                            db.execSQL("UPDATE datasets SET headers=?,encoding=?,createdAt=?,source=? WHERE id=?",
                                    new Object[]{new JSONArray(meta.headers).toString(), meta.encoding, System.currentTimeMillis(), source.trim(), target});
                        } else {
                            db.execSQL("UPDATE datasets SET headers=?,encoding=?,createdAt=? WHERE id=?",
                                    new Object[]{new JSONArray(meta.headers).toString(), meta.encoding, System.currentTimeMillis(), target});
                        }
                        insertHolder[0] = db.compileStatement("INSERT INTO records(dataset_id,account,name,asset,area,phone,boxAsset,boxRow,boxColumn,areaCode,standardArea,address,namePinyin,areaPinyin,assetTail5,raw) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
                        updateHolder[0] = db.compileStatement("UPDATE records SET dataset_id=?,account=?,name=?,asset=?,area=?,phone=?,boxAsset=?,boxRow=?,boxColumn=?,areaCode=?,standardArea=?,address=?,namePinyin=?,areaPinyin=?,assetTail5=?,raw=? WHERE id=?");
                    }

                    @Override public void onRow(List<String> row) {
                        CsvParser.TableMeta meta = metaHolder[0];
                        String accRaw = meta.value(row, meta.accountColumn).trim();
                        String assRaw = meta.value(row, meta.assetColumn).trim();
                        String accKey = accRaw.toLowerCase(Locale.ROOT);
                        String assKey = assRaw.toLowerCase(Locale.ROOT);
                        if (cn.tongshi.lookup.core.repo.MeterCategoryRules.isGatewayMeter(headersHolder[0], row.toArray(new String[0]))) {
                            ExistingRow gwHit = (!accKey.isEmpty() && !assKey.isEmpty())
                                    ? byComposite.get(accKey + '\u0001' + assKey) : null;
                            if (gwHit != null) {
                                db.delete("records", "dataset_id=? AND id=?", new String[]{target, String.valueOf(gwHit.id)});
                            }
                            return;
                        }
                        String rawJson = new JSONArray(row).toString();

                        ExistingRow hit = (!accKey.isEmpty() && !assKey.isEmpty())
                                ? byComposite.get(accKey + '\u0001' + assKey) : null;
                        if (hit != null && matchedIds.add(hit.id)) {
                            if (hit.raw.equals(rawJson)) {
                                counters[3]++;
                            } else {
                                SQLiteStatement up = updateHolder[0];
                                up.clearBindings();
                                bindRecordValues(up, 1, target, meta, row, rawJson);
                                up.bindLong(17, hit.id);
                                up.executeUpdateDelete();
                                counters[1]++;
                            }
                        } else {
                            List<ExistingRow> accRows = !accKey.isEmpty() ? byAccount.get(accKey) : null;
                            ExistingRow singleOld = null;
                            if (accRows != null && accRows.size() == 1 && !matchedIds.contains(accRows.get(0).id)) {
                                singleOld = accRows.get(0);
                            }
                            if (singleOld != null && !singleOld.asset.equalsIgnoreCase(assRaw) && !assRaw.isEmpty()) {
                                matchedIds.add(singleOld.id);
                                SQLiteStatement up = updateHolder[0];
                                up.clearBindings();
                                bindRecordValues(up, 1, target, meta, row, rawJson);
                                up.bindLong(17, singleOld.id);
                                up.executeUpdateDelete();
                                appendMeterHistoryNote(target, singleOld.id, singleOld.asset, today);
                                counters[2]++;
                            } else {
                                SQLiteStatement ins = insertHolder[0];
                                ins.clearBindings();
                                bindRecordValues(ins, 1, target, meta, row, rawJson);
                                ins.executeInsert();
                                counters[0]++;
                            }
                        }
                        counters[4]++;
                        if (progress != null && counters[4] % 2000 == 0) progress.onProgress(counters[4]);
                    }
                });
            } finally {
                if (insertHolder[0] != null) insertHolder[0].close();
                if (updateHolder[0] != null) updateHolder[0].close();
            }
            putMeta("clean_v423:" + target, "1");
            bumpIndexRev(target);
            putMeta("activeDataset", target);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        activeId = target;
        clearAdvancedCache();
        long total = count("SELECT COUNT(*) FROM records WHERE dataset_id=?", new String[]{target});
        return new JSONObject()
                .put("databaseId", target)
                .put("databaseName", dsName)
                .put("added", counters[0])
                .put("updated", counters[1])
                .put("meterReplaced", counters[2])
                .put("unchanged", counters[3])
                .put("totalCount", total)
                .put("snapshotId", snapId);
    }

    private void appendMeterHistoryNote(String datasetId, long recordId, String oldAsset, String today) {
        String existingRemark = "", existingPhone = "", existingStatus = "", existingAuthor = "";
        try (Cursor c = db.rawQuery("SELECT COALESCE(remark,''),COALESCE(phone,''),COALESCE(status,''),COALESCE(author,'') FROM notes WHERE dataset_id=? AND record_id=?",
                new String[]{datasetId, String.valueOf(recordId)})) {
            if (c.moveToFirst()) {
                existingRemark = c.getString(0);
                existingPhone = c.getString(1);
                existingStatus = c.getString(2);
                existingAuthor = c.getString(3);
            }
        }
        String tag = "[换表历史 " + today + "] 原表号:" + oldAsset;
        if (existingRemark.contains(oldAsset)) return;
        String nextRemark = existingRemark.isEmpty() ? tag : (existingRemark + "\n" + tag);
        if (nextRemark.length() > 500) nextRemark = nextRemark.substring(0, 500);
        ContentValues cv = new ContentValues();
        cv.put("dataset_id", datasetId);
        cv.put("record_id", recordId);
        cv.put("phone", existingPhone);
        cv.put("remark", nextRemark);
        cv.put("status", existingStatus);
        cv.put("author", existingAuthor);
        cv.put("updatedAt", System.currentTimeMillis());
        db.insertWithOnConflict("notes", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    // --- Daily task checklist ---
    public synchronized JSONObject toggleTaskItem(String databaseId, long recordId) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        boolean exists = count("SELECT COUNT(*) FROM task_items WHERE dataset_id=? AND record_id=?",
                new String[]{target, String.valueOf(recordId)}) > 0;
        if (exists) {
            db.delete("task_items", "dataset_id=? AND record_id=?", new String[]{target, String.valueOf(recordId)});
            if (target.equals(activeId)) activeTasksCache.remove(recordId);
        } else {
            ContentValues cv = new ContentValues();
            cv.put("dataset_id", target);
            cv.put("record_id", recordId);
            cv.put("sort_order", (int) count("SELECT COUNT(*) FROM task_items WHERE dataset_id=?", new String[]{target}));
            cv.put("addedAt", System.currentTimeMillis());
            db.insertWithOnConflict("task_items", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            if (target.equals(activeId)) activeTasksCache.put(recordId, new String[]{"", ""});
        }
        long total = count("SELECT COUNT(*) FROM task_items WHERE dataset_id=?", new String[]{target});
        return new JSONObject().put("inTask", !exists).put("totalTasks", total);
    }

    /** Extracts account, meter asset, or 4-8 digit tail codes from clean lists OR pasted WeChat paragraphs. */
    public static List<String> extractTaskTokens(String rawText) {
        Set<String> seen = new LinkedHashSet<>();
        if (rawText == null || rawText.trim().isEmpty()) return new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[A-Za-z0-9]{4,26}").matcher(rawText);
        while (m.find()) {
            String tok = m.group().trim();
            if (!tok.isEmpty()) seen.add(tok);
        }
        return new ArrayList<>(seen);
    }

    public synchronized JSONObject importTaskList(String databaseId, String rawText) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        int added = 0, alreadyIn = 0, unmatched = 0;
        long now = System.currentTimeMillis();
        int order = (int) count("SELECT COUNT(*) FROM task_items WHERE dataset_id=?", new String[]{target});
        List<String> seen = extractTaskTokens(rawText);
        db.beginTransaction();
        try {
            for (String tok : seen) {
                Long recId = null;
                try (Cursor c = db.rawQuery(
                        "SELECT id FROM records WHERE dataset_id=? AND (account=? COLLATE NOCASE OR asset=? COLLATE NOCASE) LIMIT 1",
                        new String[]{target, tok, tok})) {
                    if (c.moveToFirst()) recId = c.getLong(0);
                }
                if (recId == null && tok.length() >= 4 && tok.length() <= 8) {
                    try (Cursor c = db.rawQuery(
                            "SELECT id FROM records WHERE dataset_id=? AND asset LIKE ? LIMIT 1",
                            new String[]{target, "%" + tok})) {
                        if (c.moveToFirst()) recId = c.getLong(0);
                    }
                }
                if (recId == null) {
                    unmatched++;
                    continue;
                }
                if (count("SELECT COUNT(*) FROM task_items WHERE dataset_id=? AND record_id=?",
                        new String[]{target, String.valueOf(recId)}) > 0) {
                    alreadyIn++;
                    continue;
                }
                ContentValues cv = new ContentValues();
                cv.put("dataset_id", target);
                cv.put("record_id", recId);
                cv.put("sort_order", order++);
                cv.put("addedAt", now);
                db.insertWithOnConflict("task_items", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                added++;
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        if (target.equals(activeId)) refreshActiveOverlaysLocked(activeId);
        return new JSONObject().put("added", added).put("alreadyIn", alreadyIn).put("unmatched", unmatched)
                .put("totalTasks", count("SELECT COUNT(*) FROM task_items WHERE dataset_id=?", new String[]{target}));
    }

    public synchronized JSONObject saveTaskItemMeta(String databaseId, long recordId, String tagsCsv, String note) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        String cleanTags = tagsCsv == null ? "" : tagsCsv.trim();
        if (cleanTags.length() > 300) cleanTags = cleanTags.substring(0, 300);
        String cleanNote = note == null ? "" : note.trim();
        if (cleanNote.length() > 300) cleanNote = cleanNote.substring(0, 300);
        boolean exists = count("SELECT COUNT(*) FROM task_items WHERE dataset_id=? AND record_id=?",
                new String[]{target, String.valueOf(recordId)}) > 0;
        if (exists) {
            ContentValues cv = new ContentValues();
            cv.put("tags", cleanTags);
            cv.put("note", cleanNote);
            db.update("task_items", cv, "dataset_id=? AND record_id=?", new String[]{target, String.valueOf(recordId)});
        } else {
            ContentValues cv = new ContentValues();
            cv.put("dataset_id", target);
            cv.put("record_id", recordId);
            cv.put("sort_order", (int) count("SELECT COUNT(*) FROM task_items WHERE dataset_id=?", new String[]{target}));
            cv.put("addedAt", System.currentTimeMillis());
            cv.put("tags", cleanTags);
            cv.put("note", cleanNote);
            db.insertWithOnConflict("task_items", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        }
        if (target.equals(activeId)) activeTasksCache.put(recordId, new String[]{cleanTags, cleanNote});
        long total = count("SELECT COUNT(*) FROM task_items WHERE dataset_id=?", new String[]{target});
        return new JSONObject().put("inTask", true).put("taskTags", cleanTags).put("taskNote", cleanNote).put("totalTasks", total);
    }

    public synchronized JSONObject removeTaskItem(String databaseId, long recordId) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        db.delete("task_items", "dataset_id=? AND record_id=?", new String[]{target, String.valueOf(recordId)});
        if (target.equals(activeId)) activeTasksCache.remove(recordId);
        long total = count("SELECT COUNT(*) FROM task_items WHERE dataset_id=?", new String[]{target});
        return new JSONObject().put("inTask", false).put("totalTasks", total);
    }

    public synchronized JSONObject listTasks(String databaseId, String filter) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        String f = filter == null ? "all" : filter.trim().toLowerCase(Locale.ROOT);
        int total = 0, okCount = 0, issueCount = 0;
        JSONArray items = new JSONArray();
        try (Cursor c = db.rawQuery(
                "SELECT r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,"
                        + "COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,''),"
                        + "COALESCE(t.tags,''),COALESCE(t.note,'') "
                        + "FROM task_items t JOIN records r ON r.dataset_id=t.dataset_id AND r.id=t.record_id "
                        + "LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id "
                        + "WHERE t.dataset_id=? ORDER BY t.sort_order ASC,t.addedAt ASC",
                new String[]{target})) {
            while (c.moveToNext()) {
                total++;
                String st = NoteBackup.normalizeStatus(c.getString(11));
                if ("ok".equals(st)) okCount++;
                else if (NoteBackup.isIssueStatus(st)) issueCount++;
                boolean keep = "all".equals(f)
                        || ("todo".equals(f) && st.isEmpty())
                        || ("ok".equals(f) && "ok".equals(st))
                        || ("issue".equals(f) && NoteBackup.isIssueStatus(st));
                if (keep) {
                    JSONObject obj = summaryWithNotes(c, target);
                    String tTags = c.getString(12);
                    String tNote = c.getString(13);
                    if (tTags != null && !tTags.isEmpty()) obj.put("taskTags", tTags);
                    if (tNote != null && !tNote.isEmpty()) obj.put("taskNote", tNote);
                    items.put(obj);
                }
            }
        }
        return new JSONObject()
                .put("items", items)
                .put("total", total)
                .put("doneCount", okCount + issueCount)
                .put("okCount", okCount)
                .put("issueCount", issueCount);
    }

    public synchronized void clearTasks(String databaseId, boolean onlyDone) {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        if (onlyDone) {
            db.execSQL("DELETE FROM task_items WHERE dataset_id=? AND record_id IN "
                    + "(SELECT record_id FROM notes WHERE dataset_id=? AND COALESCE(status,'')<>'')",
                    new String[]{target, target});
        } else {
            db.delete("task_items", "dataset_id=?", new String[]{target});
        }
        if (target.equals(activeId)) refreshActiveOverlaysLocked(activeId);
    }

    /** Indexed O(log N) tail lookup for worn/unscannable meter barcodes (5+ digits hit records_asset_tail5). */
    public synchronized JSONObject tailSearch(String query, int requestedLimit, int requestedOffset) throws JSONException {
        requireReady();
        String q = CsvParser.normalizeWidthAndSpaces(query).trim();
        int limit = Math.max(1, Math.min(200, requestedLimit)), offset = Math.max(0, requestedOffset);
        JSONArray items = new JSONArray();
        if (q.isEmpty() || activeId.isEmpty()) return result(activeId, items, 0, offset, 0).put("matchType", "tail");

        String tail5 = computeAssetTail5(q);
        String suffixPat = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        String selectCols = "r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,'')";
        String fromJoin = "records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id";

        long total;
        if (q.length() >= 5) {
            total = count("SELECT COUNT(*) FROM records r WHERE r.dataset_id=? AND r.assetTail5=? AND r.asset LIKE ? ESCAPE '\\'",
                    new String[]{activeId, tail5, suffixPat});
            if (total > 0) {
                appendItems(items, activeId,
                        "SELECT " + selectCols + " FROM " + fromJoin
                                + " WHERE r.dataset_id=? AND r.assetTail5=? AND r.asset LIKE ? ESCAPE '\\' ORDER BY r.id LIMIT ? OFFSET ?",
                        new String[]{activeId, tail5, suffixPat, String.valueOf(limit), String.valueOf(offset)}, limit);
                return result(activeId, items, total, offset, total).put("matchType", "tail");
            }
        } else {
            total = count("SELECT COUNT(*) FROM records r WHERE r.dataset_id=? AND r.asset LIKE ? ESCAPE '\\'",
                    new String[]{activeId, suffixPat});
            if (total > 0) {
                appendItems(items, activeId,
                        "SELECT " + selectCols + " FROM " + fromJoin
                                + " WHERE r.dataset_id=? AND r.asset LIKE ? ESCAPE '\\' ORDER BY r.id LIMIT ? OFFSET ?",
                        new String[]{activeId, suffixPat, String.valueOf(limit), String.valueOf(offset)}, limit);
                return result(activeId, items, total, offset, total).put("matchType", "tail");
            }
        }
        // Fallback to boxAsset tail match when meter asset tail has zero hits
        total = count("SELECT COUNT(*) FROM records r WHERE r.dataset_id=? AND r.boxAsset LIKE ? ESCAPE '\\'",
                new String[]{activeId, suffixPat});
        if (total > 0) {
            appendItems(items, activeId,
                    "SELECT " + selectCols + " FROM " + fromJoin
                            + " WHERE r.dataset_id=? AND r.boxAsset LIKE ? ESCAPE '\\' ORDER BY r.id LIMIT ? OFFSET ?",
                    new String[]{activeId, suffixPat, String.valueOf(limit), String.valueOf(offset)}, limit);
            return result(activeId, items, total, offset, total).put("matchType", "tail");
        }
        return result(activeId, items, 0, offset, 0).put("matchType", "tail");
    }

    private JSONObject scanSearch(String datasetId, String query, int limit, int offset) throws JSONException {
        JSONArray items = new JSONArray();
        if (query.isEmpty()) return result(datasetId, items, 0, offset, 0).put("matchType", "asset").put("boxAsset", "");
        long total = count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE", new String[]{datasetId, query});
        boolean box = total > 0;
        String column = box ? "r.boxAsset" : "r.asset";
        if (!box) total = count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND asset=? COLLATE NOCASE", new String[]{datasetId, query});
        if (!box && total == 0 && query.length() >= 4 && query.length() <= 12 && ScanRules.isAsciiDigits(query)) {
            return tailSearch(query, limit, offset);
        }
        appendItems(items, datasetId, "SELECT r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,'') FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? AND " + column + "=? COLLATE NOCASE ORDER BY r.id LIMIT ? OFFSET ?",
                new String[]{datasetId, query, String.valueOf(limit), String.valueOf(offset)}, limit);
        return result(datasetId, items, total, offset, total).put("matchType", box ? "box" : "asset").put("boxAsset", box ? query : "");
    }

    private JSONObject exactBoxSearch(String datasetId, String query, int limit, int offset) throws JSONException {
        JSONArray items = new JSONArray();
        long total = query.isEmpty() ? 0 : count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE", new String[]{datasetId, query});
        if (total > 0) appendItems(items, datasetId,
                "SELECT r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,'') FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? AND r.boxAsset=? COLLATE NOCASE ORDER BY r.id LIMIT ? OFFSET ?",
                new String[]{datasetId, query, String.valueOf(limit), String.valueOf(offset)}, limit);
        return result(datasetId, items, total, offset, total).put("matchType", "box").put("boxAsset", query);
    }

    private JSONObject result(String datasetId, JSONArray items, long total, int offset, long exactCount) throws JSONException {
        return new JSONObject().put("databaseId", datasetId).put("items", items).put("total", total)
                .put("hasMore", offset + items.length() < total).put("exactCount", exactCount);
    }

    private void appendItems(JSONArray items, String datasetId, String sql, String[] args, int maxTake) throws JSONException {
        appendItemsProbed(items, datasetId, sql, args, maxTake);
    }

    private boolean appendItemsProbed(JSONArray items, String datasetId, String sql, String[] args, int maxTake) throws JSONException {
        boolean hadMore = false;
        try (Cursor cursor = db.rawQuery(sql, args)) {
            while (cursor.moveToNext()) {
                if (items.length() < maxTake) {
                    items.put(summaryWithNotes(cursor, datasetId));
                } else {
                    hadMore = true;
                    break;
                }
            }
        }
        return hadMore;
    }

    private JSONObject summaryWithNotes(Cursor cursor, String datasetId) throws JSONException {
        JSONObject obj = new JSONObject().put("databaseId", datasetId).put("id", cursor.getLong(0))
                .put("account", cursor.getString(1))
                .put("name", cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(cursor.getString(2)))
                .put("asset", cursor.getString(3))
                .put("area", cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(cursor.getString(4)))
                .put("phone", cursor.getString(5))
                .put("boxAsset", cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(cursor.getString(6)))
                .put("boxRow", cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(cursor.getString(7)))
                .put("boxColumn", cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(cursor.getString(8)));
        if (cursor.getColumnCount() >= 11) {
            String remark = cursor.getString(9);
            String notePhone = cursor.getString(10);
            if (remark != null && !remark.isEmpty()) obj.put("noteRemark", remark);
            if (notePhone != null && !notePhone.isEmpty()) obj.put("notePhone", notePhone);
        }
        if (cursor.getColumnCount() >= 12) {
            String st = NoteBackup.normalizeStatus(cursor.getString(11));
            if (!st.isEmpty()) obj.put("noteStatus", st);
        }
        return obj;
    }

    /** A record from another database is never returned, even if its globally unique ID is known. */
    public synchronized JSONObject detail(long id) throws JSONException {
        requireReady();
        try (Cursor cursor = db.rawQuery("SELECT r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,''),r.raw,COALESCE(n.author,''),COALESCE(n.updatedAt,0) FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id WHERE r.dataset_id=? AND r.id=?",
                new String[]{activeId, String.valueOf(id)})) {
            if (!cursor.moveToFirst()) return null;
            JSONObject result = summaryWithNotes(cursor, activeId);
            if (!cursor.getString(13).isEmpty()) result.put("noteAuthor", cursor.getString(13));
            if (cursor.getLong(14) > 0) result.put("noteUpdatedAt", cursor.getLong(14));
            String box = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(cursor.getString(6));
            result.put("boxMeterCount", box.isEmpty() ? 0 :
                    count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE", new String[]{activeId, box}));
            String accForLoc = cursor.getString(1);
            String assetForLoc = cursor.getString(3);
            JSONArray allLocs = resolveRecordLocations(accForLoc, box, assetForLoc);
            if (allLocs.length() > 0) {
                result.put("boxLocation", allLocs.getJSONObject(0));
                if (allLocs.length() > 1) {
                    JSONArray alts = new JSONArray();
                    for (int i = 1; i < allLocs.length(); i++) alts.put(allLocs.getJSONObject(i));
                    result.put("altLocations", alts);
                }
            }
            try (Cursor tc = db.rawQuery("SELECT COALESCE(tags,''),COALESCE(note,'') FROM task_items WHERE dataset_id=? AND record_id=?",
                    new String[]{activeId, String.valueOf(id)})) {
                if (tc.moveToFirst()) {
                    result.put("inTask", true);
                    result.put("taskTags", tc.getString(0));
                    result.put("taskNote", tc.getString(1));
                } else {
                    result.put("inTask", false);
                }
            } catch (Exception ignored) {
                result.put("inTask", false);
            }
            result.put("isFavorite", count("SELECT COUNT(*) FROM favorites WHERE dataset_id=? AND record_id=?",
                    new String[]{activeId, String.valueOf(id)}) > 0);
            result.put("photos", listRecordPhotos(activeId, id));
            JSONArray headers;
            try (Cursor dataset = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{activeId})) {
                if (!dataset.moveToFirst()) return null;
                headers = new JSONArray(dataset.getString(0));
            }
            JSONArray values = new JSONArray(cursor.getString(12)), fields = new JSONArray();
            List<String> used = new ArrayList<>();
            Set<String> allPhones = new LinkedHashSet<>();
            String primaryPhone = cursor.getString(5);
            if (primaryPhone != null && !primaryPhone.isEmpty()) allPhones.add(primaryPhone);
            for (int i = 0; i < headers.length(); i++) {
                String rawHeader = headers.optString(i, "").trim();
                String cellValue = values.optString(i, "");
                String base = rawHeader.isEmpty() ? "未命名列 " + (i + 1) : displayLabel(rawHeader);
                String unique = base;
                int suffix = 2;
                while (used.contains(unique)) unique = base + "（" + suffix++ + "）";
                used.add(unique);
                fields.put(new JSONObject().put("index", i).put("label", unique).put("value", cellValue));
                if (looksLikePhoneHeader(rawHeader)) {
                    allPhones.addAll(PhoneNumbers.extractAll(cellValue));
                }
            }
            if (!allPhones.isEmpty()) result.put("phones", new JSONArray(allPhones));
            result.put("fieldOverrides", queryActiveFieldOverrides(activeId, id));
            String boxProfileKey = (box != null && !box.trim().isEmpty()) ? box.trim()
                    : (assetForLoc != null && !assetForLoc.trim().isEmpty() ? "meter:" + assetForLoc.trim() : "");
            if (!boxProfileKey.isEmpty()) {
                JSONObject bp = getBoxProfileJson(boxProfileKey);
                if (bp != null) result.put("boxProfile", bp);
                JSONObject bph = getBoxPhotoMetaJson(boxProfileKey);
                if (bph != null) result.put("boxPhotoMeta", bph);
                JSONObject sph = getBoxPhotoMetaJson(boxProfileKey + ":street");
                if (sph != null) result.put("streetPhotoMeta", sph);
            }
            JSONObject fp = queryScanFootprintJson(assetForLoc, box);
            if (fp != null) result.put("scanFootprint", fp);
            attachTagsToDetail(activeId, id, result);
            return result.put("fields", fields);
        }
    }

    private static boolean looksLikePhoneHeader(String rawHeader) {
        if (rawHeader == null || rawHeader.isEmpty()) return false;
        String low = rawHeader.toLowerCase(Locale.ROOT);
        return low.contains("手机") || low.contains("电话") || low.contains("联系")
                || low.contains("phone") || low.contains("mobile") || low.contains("tel");
    }

    public synchronized JSONObject saveRecordNote(long recordId, String phone, String remark) throws JSONException {
        requireReady();
        String currentStatus = "";
        try (Cursor c = db.rawQuery("SELECT COALESCE(status,'') FROM notes WHERE dataset_id=? AND record_id=?",
                new String[]{activeId, String.valueOf(recordId)})) {
            if (c.moveToFirst()) currentStatus = NoteBackup.normalizeStatus(c.getString(0));
        }
        return saveRecordNote(recordId, phone, remark, currentStatus);
    }

    public synchronized JSONObject saveRecordNote(long recordId, String phone, String remark, String status) throws JSONException {
        return saveRecordNote(recordId, phone, remark, status, "");
    }

    public synchronized JSONObject saveRecordNote(long recordId, String phone, String remark, String status, String author) throws JSONException {
        requireReady();
        if (count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND id=?", new String[]{activeId, String.valueOf(recordId)}) != 1) {
            throw new IllegalArgumentException("当前数据库中未找到该用户记录。");
        }
        String cleanPhone = phone == null ? "" : phone.trim();
        if (cleanPhone.length() > 40) cleanPhone = cleanPhone.substring(0, 40);
        String cleanRemark = remark == null ? "" : remark.trim();
        if (cleanRemark.length() > 500) cleanRemark = cleanRemark.substring(0, 500);
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);
        String cleanStatus = NoteBackup.normalizeStatus(status);
        if (cleanPhone.isEmpty() && cleanRemark.isEmpty() && cleanStatus.isEmpty()) {
            db.delete("notes", "dataset_id=? AND record_id=?", new String[]{activeId, String.valueOf(recordId)});
        } else {
            ContentValues cv = new ContentValues();
            cv.put("dataset_id", activeId);
            cv.put("record_id", recordId);
            cv.put("phone", cleanPhone);
            cv.put("remark", cleanRemark);
            cv.put("status", cleanStatus);
            cv.put("author", cleanAuthor);
            cv.put("updatedAt", System.currentTimeMillis());
            db.insertWithOnConflict("notes", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        }
        advancedCacheKey = "";
        advancedCacheIds.clear();
        int newRev = bumpIndexRev(activeId);
        FastSearchIndex idx = this.memIndex;
        if (idx != null && activeId.equals(idx.datasetId)) {
            idx.updateNote(recordId, cleanRemark, cleanPhone, cleanStatus);
            saveIndexAsync(idx, newRev);
        }
        return detail(recordId);
    }

    /** Copies non-empty local notes from sourceDbId to targetDbId matching by account or meter asset. */
    public synchronized JSONObject migrateNotesFromDatabase(String sourceDbId, String targetDbId) throws JSONException {
        requireReady();
        String src = sourceDbId == null ? "" : sourceDbId.trim();
        String dst = (targetDbId == null || targetDbId.trim().isEmpty()) ? activeId : targetDbId.trim();
        if (src.isEmpty() || dst.isEmpty() || src.equals(dst)) {
            throw new IllegalArgumentException("请选择不同于当前库的其他源数据库。");
        }
        getDatabaseName(src);
        getDatabaseName(dst);

        Map<String, Long> dstByComposite = new HashMap<>();
        Map<String, Long> dstByAccount = new HashMap<>();
        Map<String, Long> dstByAsset = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT id,account,asset FROM records WHERE dataset_id=?", new String[]{dst})) {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String acc = c.getString(1).trim().toLowerCase(Locale.ROOT);
                String ass = c.getString(2).trim().toLowerCase(Locale.ROOT);
                if (!acc.isEmpty() && !ass.isEmpty()) dstByComposite.putIfAbsent(acc + '\u0001' + ass, id);
                if (!acc.isEmpty() && !dstByAccount.containsKey(acc)) dstByAccount.put(acc, id);
                if (!ass.isEmpty() && !dstByAsset.containsKey(ass)) dstByAsset.put(ass, id);
            }
        }
        Set<Long> existingDstNotes = new HashSet<>();
        try (Cursor c = db.rawQuery("SELECT record_id FROM notes WHERE dataset_id=? AND (remark<>'' OR phone<>'' OR COALESCE(status,'')<>'')", new String[]{dst})) {
            while (c.moveToNext()) existingDstNotes.add(c.getLong(0));
        }

        int migrated = 0, skipped = 0, unmatched = 0;
        long now = System.currentTimeMillis();
        db.beginTransaction();
        try {
            try (Cursor c = db.rawQuery("SELECT r.account,r.asset,n.phone,n.remark,COALESCE(n.status,''),COALESCE(n.author,''),n.updatedAt FROM notes n JOIN records r ON r.dataset_id=n.dataset_id AND r.id=n.record_id WHERE n.dataset_id=? AND (n.remark<>'' OR n.phone<>'' OR COALESCE(n.status,'')<>'')", new String[]{src});
                 SQLiteStatement insert = db.compileStatement("INSERT OR REPLACE INTO notes(dataset_id,record_id,phone,remark,status,author,updatedAt) VALUES(?,?,?,?,?,?,?)")) {
                while (c.moveToNext()) {
                    String acc = c.getString(0).trim().toLowerCase(Locale.ROOT);
                    String ass = c.getString(1).trim().toLowerCase(Locale.ROOT);
                    Long targetId = (!acc.isEmpty() && !ass.isEmpty()) ? dstByComposite.get(acc + '\u0001' + ass) : null;
                    if (targetId == null && !ass.isEmpty()) targetId = dstByAsset.get(ass);
                    if (targetId == null && !acc.isEmpty()) targetId = dstByAccount.get(acc);
                    if (targetId == null) { unmatched++; continue; }
                    if (existingDstNotes.contains(targetId)) { skipped++; continue; }
                    existingDstNotes.add(targetId);
                    insert.clearBindings();
                    insert.bindString(1, dst);
                    insert.bindLong(2, targetId);
                    insert.bindString(3, c.getString(2));
                    insert.bindString(4, c.getString(3));
                    insert.bindString(5, NoteBackup.normalizeStatus(c.getString(4)));
                    insert.bindString(6, c.getString(5));
                    insert.bindLong(7, c.getLong(6) > 0 ? c.getLong(6) : now);
                    insert.executeInsert();
                    migrated++;
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        advancedCacheKey = "";
        advancedCacheIds.clear();
        if (dst.equals(activeId)) { bumpIndexRev(dst); scheduleCopyOnWriteIndexRebuild(dst); }
        return new JSONObject().put("migrated", migrated).put("skipped", skipped).put("unmatched", unmatched)
                .put("noteCount", count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND (remark<>'' OR phone<>'' OR COALESCE(status,'')<>'')", new String[]{dst}));
    }

    /** Returns fast per-database health check & top area distribution metrics for Data Tab dashboard. */
    public synchronized JSONObject datasetDiagnostics(String databaseId) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        if (target.isEmpty()) return new JSONObject().put("totalRecords", 0);
        getDatabaseName(target);
        String curRev = String.valueOf(indexRev(target));
        String cachedRev = meta("diag_rev:" + target, "");
        if (curRev.equals(cachedRev)) {
            String cachedJson = meta("diag_cache:" + target, "");
            if (!cachedJson.isEmpty()) {
                try { return new JSONObject(cachedJson); } catch (JSONException ignored) {}
            }
        }
        long total = count("SELECT COUNT(*) FROM records WHERE dataset_id=?", new String[]{target});
        long distinctBoxes = count("SELECT COUNT(DISTINCT boxAsset) FROM records WHERE dataset_id=? AND TRIM(boxAsset)<>''", new String[]{target});
        long missingPhone = count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND TRIM(phone)=''", new String[]{target});
        long missingBoxPos = count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND TRIM(boxAsset)<>'' AND (TRIM(boxRow)='' OR TRIM(boxColumn)='')", new String[]{target});
        long noteCount = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND (remark<>'' OR phone<>'' OR COALESCE(status,'')<>'')", new String[]{target});
        long statusOkCount = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND status='ok'", new String[]{target});
        long statusIssueCount = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND status IN ('issue','replace','fault','unreachable')", new String[]{target});
        long statusReplaceCount = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND status='replace'", new String[]{target});
        long statusFaultCount = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND status='fault'", new String[]{target});
        long statusUnreachableCount = count("SELECT COUNT(*) FROM notes WHERE dataset_id=? AND status='unreachable'", new String[]{target});

        JSONArray topAreas = new JSONArray();
        try (Cursor c = db.rawQuery("SELECT CASE WHEN TRIM(area)<>'' THEN TRIM(area) ELSE TRIM(standardArea) END AS aName, COUNT(*) AS cnt FROM records WHERE dataset_id=? AND (TRIM(area)<>'' OR TRIM(standardArea)<>'') GROUP BY aName ORDER BY cnt DESC, aName ASC LIMIT 25", new String[]{target})) {
            while (c.moveToNext()) {
                String areaName = c.getString(0);
                if (cn.tongshi.lookup.core.repo.BoxAssetSanitizer.isPlaceholder(areaName)) continue;
                topAreas.put(new JSONObject().put("area", areaName).put("count", c.getLong(1)));
                if (topAreas.length() >= 15) break;
            }
        }

        Map<String, Integer> posCounts = new HashMap<>();
        Map<String, Integer> conflictBoxCounts = new LinkedHashMap<>();
        try (Cursor c = db.rawQuery("SELECT TRIM(boxAsset),TRIM(boxRow),TRIM(boxColumn) FROM records WHERE dataset_id=? AND TRIM(boxAsset)<>'' AND TRIM(boxRow)<>'' AND TRIM(boxColumn)<>''", new String[]{target})) {
            while (c.moveToNext()) {
                String box = c.getString(0), r = c.getString(1), col = c.getString(2);
                String posKey = box.toLowerCase(Locale.ROOT) + '\u0001' + r + '\u0001' + col;
                Integer prev = posCounts.get(posKey);
                if (prev == null) posCounts.put(posKey, 1);
                else {
                    posCounts.put(posKey, prev + 1);
                    if (prev == 1 && conflictBoxCounts.size() < 20) {
                        conflictBoxCounts.put(box, (conflictBoxCounts.containsKey(box) ? conflictBoxCounts.get(box) : 0) + 1);
                    }
                }
            }
        }
        JSONArray duplicatePosBoxes = new JSONArray();
        for (Map.Entry<String, Integer> e : conflictBoxCounts.entrySet()) {
            duplicatePosBoxes.put(new JSONObject().put("boxAsset", e.getKey()).put("conflicts", e.getValue()));
        }

        JSONObject diagOut = new JSONObject().put("databaseId", target).put("totalRecords", total)
                .put("distinctBoxes", distinctBoxes).put("missingPhoneCount", missingPhone)
                .put("missingBoxPosCount", missingBoxPos).put("noteCount", noteCount)
                .put("statusOkCount", statusOkCount).put("statusIssueCount", statusIssueCount)
                .put("statusReplaceCount", statusReplaceCount).put("statusFaultCount", statusFaultCount)
                .put("statusUnreachableCount", statusUnreachableCount)
                .put("topAreas", topAreas).put("duplicatePosBoxes", duplicatePosBoxes);
        putMeta("diag_cache:" + target, diagOut.toString());
        putMeta("diag_rev:" + target, curRev);
        return diagOut;
    }

    public synchronized JSONArray loadFilterPresets(String databaseId) throws JSONException {
        requireReady();
        String target = databaseId == null || databaseId.isEmpty() ? activeId : databaseId;
        if (target.isEmpty()) return new JSONArray();
        try { return new JSONArray(meta("filterPresets:" + target, "[]")); }
        catch (JSONException ignored) { return new JSONArray(); }
    }

    public synchronized JSONArray saveFilterPresets(String databaseId, String presetsJson) throws JSONException {
        requireReady();
        String target = databaseId == null || databaseId.isEmpty() ? activeId : databaseId;
        getDatabaseName(target);
        if (presetsJson == null || presetsJson.length() > 65536) throw new IllegalArgumentException("筛选方案数据过大。");
        JSONArray arr = new JSONArray(presetsJson);
        JSONArray bounded = new JSONArray();
        for (int i = 0; i < arr.length() && i < 20; i++) bounded.put(arr.get(i));
        putMeta("filterPresets:" + target, bounded.toString());
        return bounded;
    }

    public synchronized void recordHistory(String query, String requestedMode, long recordId) throws JSONException {
        requireReady();
        if (activeId.isEmpty()) return;
        String q = query == null ? "" : query.trim(), mode = normalizeMode(requestedMode);
        JSONObject record = recordId > 0 ? detail(recordId) : null;
        if (recordId > 0 && record == null) return;
        if (q.isEmpty() && record == null) return;
        if (q.isEmpty()) {
            if (!record.optString("account").isEmpty()) { q = record.optString("account"); mode = "account"; }
            else if (!record.optString("asset").isEmpty()) { q = record.optString("asset"); mode = "asset"; }
            else { q = record.optString("name"); mode = "name"; }
        }
        String name;
        if (record == null) {
            JSONObject found = searchIn(activeId, q, mode, 1, 0, null);
            boolean box = "box".equals(found.optString("matchType")) && found.optLong("total") > 0;
            if (!box && (found.optLong("exactCount") == 1 || found.optLong("total") == 1)) record = found.getJSONArray("items").getJSONObject(0);
            name = box ? "表箱 · " + found.optLong("total") + "块电表" : found.optLong("total") == 0 ? "未找到用户" : "多位用户（" + found.optLong("total") + "）";
        } else name = "";
        if (record != null) name = record.optString("name").isEmpty() ? "未填写户名" : record.optString("name");
        long resolvedId = record == null ? 0 : record.optLong("id");
        ContentValues values = new ContentValues();
        values.put("dataset_id", activeId); values.put("query", q); values.put("mode", mode); values.put("recordId", resolvedId);
        values.put("name", name); values.put("account", record == null ? "" : record.optString("account"));
        values.put("area", record == null ? "" : record.optString("area")); values.put("time", System.currentTimeMillis());
        db.beginTransaction();
        try {
            if (resolvedId > 0) db.delete("history", "dataset_id=? AND recordId=?", new String[]{activeId, String.valueOf(resolvedId)});
            else db.delete("history", "dataset_id=? AND recordId=0 AND query=? AND mode=?", new String[]{activeId, q, mode});
            db.insertOrThrow("history", null, values);
            db.execSQL("DELETE FROM history WHERE dataset_id=? AND id NOT IN (SELECT id FROM history WHERE dataset_id=? ORDER BY time DESC,id DESC LIMIT 50)", new Object[]{activeId, activeId});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    public synchronized JSONArray history() throws JSONException {
        requireReady();
        JSONArray result = new JSONArray();
        try (Cursor cursor = db.rawQuery("SELECT query,mode,recordId,name,account,area,time FROM history WHERE dataset_id=? ORDER BY time DESC,id DESC LIMIT 50", new String[]{activeId})) {
            while (cursor.moveToNext()) result.put(new JSONObject().put("databaseId", activeId).put("query", cursor.getString(0)).put("mode", cursor.getString(1))
                    .put("recordId", cursor.getLong(2)).put("name", cursor.getString(3)).put("account", cursor.getString(4))
                    .put("area", cursor.getString(5)).put("time", cursor.getLong(6)));
        }
        return result;
    }

    public synchronized void clearHistory() { requireReady(); db.delete("history", "dataset_id=?", new String[]{activeId}); }

    public synchronized void saveUiState(String json) throws JSONException {
        requireReady();
        if (json == null || json.length() > 65536) throw new IllegalArgumentException("界面状态格式不正确。");
        putMeta("uiState", new JSONObject(json).toString());
    }

    public synchronized JSONObject loadUiState() throws JSONException { requireReady(); return new JSONObject(meta("uiState", "{}")); }

    public synchronized void close() { closeDatabase(); ready = false; }

    private void closeDatabase() {
        clearAdvancedCache();
        try { if (db != null) db.close(); }
        finally { db = null; cachedScanProfile = null; scanProfileDatabaseId = null; }
    }

    private void migrateLegacy() throws IOException, JSONException {
        File legacyFile = context.getDatabasePath("tongshi.db");
        String migratedId = meta("legacyDataset", "");
        if (!legacyFile.exists() && migratedId.isEmpty()) return;
        if (migratedId.isEmpty()) {
            android.database.sqlite.SQLiteDatabase old = android.database.sqlite.SQLiteDatabase.openDatabase(
                    legacyFile.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                    database -> { throw new android.database.sqlite.SQLiteDatabaseCorruptException("旧数据库校验失败；文件已保留。"); });
            try {
                String id = UUID.randomUUID().toString();
                String source = oldMeta(old, "source", "原有数据库");
                String headersJson = oldMeta(old, "headers", "[]");
                List<String> labels = new ArrayList<>();
                JSONArray labelsJson = new JSONArray(headersJson);
                for (int i = 0; i < labelsJson.length(); i++) labels.add(labelsJson.optString(i));
                int phoneColumn = CsvParser.findPhoneColumn(labels);
                int boxAssetColumn = CsvParser.findBoxAssetColumn(labels);
                int boxRowColumn = CsvParser.findBoxRowColumn(labels);
                int boxColumnColumn = CsvParser.findBoxColumnColumn(labels);
                int areaCodeColumn = CsvParser.findAreaCodeColumn(labels);
                int standardAreaColumn = CsvParser.findStandardAreaColumn(labels);
                int addressColumn = CsvParser.findAddressColumn(labels);
                boolean hasPhone = false;
                try (Cursor columns = old.rawQuery("PRAGMA table_info(records)", null)) {
                    while (columns.moveToNext()) if ("phone".equals(columns.getString(1))) hasPhone = true;
                }
                long recordCount = oldCount(old, "records"), historyCount = oldCount(old, "history");
                long idOffset = count("SELECT COALESCE(MAX(id),0) FROM records", null);
                long updatedAt;
                try { updatedAt = Long.parseLong(oldMeta(old, "updatedAt", "0")); }
                catch (NumberFormatException invalidDate) { updatedAt = 0; }
                db.beginTransaction();
                try {
                    insertDataset(id, availableName(source.replaceFirst("(?i)\\.csv$", "")), source, headersJson, oldMeta(old, "encoding", ""), updatedAt, false);
                    try (Cursor cursor = old.rawQuery("SELECT id,account,name,asset,area," + (hasPhone ? "phone" : "''") + ",raw FROM records ORDER BY id", null);
                         SQLiteStatement statement = db.compileStatement("INSERT INTO records(id,dataset_id,account,name,asset,area,phone,boxAsset,boxRow,boxColumn,areaCode,standardArea,address,namePinyin,areaPinyin,raw) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                        while (cursor.moveToNext()) {
                            String phone = cursor.getString(5);
                            if (!hasPhone && phoneColumn >= 0) {
                                try { phone = PhoneNumbers.normalize(new JSONArray(cursor.getString(6)).optString(phoneColumn, "")); }
                                catch (JSONException badRow) { phone = ""; }
                            }
                            String recName = cursor.getString(2);
                            String recArea = cursor.getString(4);
                            String recStdArea = recoverLocation(cursor.getString(6), standardAreaColumn, false);
                            statement.clearBindings(); statement.bindLong(1, cursor.getLong(0) + idOffset); statement.bindString(2, id);
                            for (int i = 1; i <= 4; i++) statement.bindString(i + 2, cursor.getString(i));
                            statement.bindString(7, phone == null ? "" : phone); statement.bindString(8, recoverBoxAsset(cursor.getString(6), boxAssetColumn));
                            statement.bindString(9, recoverPosition(cursor.getString(6), boxRowColumn));
                            statement.bindString(10, recoverPosition(cursor.getString(6), boxColumnColumn));
                            statement.bindString(11, recoverLocation(cursor.getString(6), areaCodeColumn, true));
                            statement.bindString(12, recStdArea);
                            statement.bindString(13, recoverLocation(cursor.getString(6), addressColumn, false));
                            statement.bindString(14, PinyinHelper.initials(recName));
                            statement.bindString(15, PinyinHelper.initials(recArea.trim().isEmpty() ? recStdArea : recArea));
                            statement.bindString(16, cursor.getString(6)); statement.executeInsert();
                        }
                    }
                    try (Cursor cursor = old.rawQuery("SELECT query,mode,recordId,name,account,area,time FROM history ORDER BY time,id", null)) {
                        while (cursor.moveToNext()) {
                            String query = cursor.getString(0), mode = cursor.getString(1), name = cursor.getString(3);
                            String account = cursor.getString(4), area = cursor.getString(5);
                            long recordId = cursor.getLong(2) > 0 ? cursor.getLong(2) + idOffset : 0;
                            if (recordId > 0 && count("SELECT COUNT(*) FROM records WHERE dataset_id=? AND id=?", new String[]{id, String.valueOf(recordId)}) == 0) recordId = 0;
                            if (name == null || name.isEmpty()) {
                                JSONObject found = searchIn(id, query, mode, 1, 0, null);
                                if (found.optLong("exactCount") == 1 || found.optLong("total") == 1) {
                                    JSONObject record = found.getJSONArray("items").getJSONObject(0);
                                    name = record.optString("name", "未填写户名"); recordId = record.optLong("id");
                                    account = record.optString("account"); area = record.optString("area");
                                } else name = found.optLong("total") == 0 ? "未找到用户" : "多位用户（" + found.optLong("total") + "）";
                            }
                            ContentValues values = new ContentValues();
                            values.put("dataset_id", id); values.put("query", query); values.put("mode", mode); values.put("recordId", recordId);
                            values.put("name", name.isEmpty() ? "未填写户名" : name); values.put("account", account); values.put("area", area); values.put("time", cursor.getLong(6));
                            db.insertOrThrow("history", null, values);
                        }
                    }
                    if (count("SELECT COUNT(*) FROM records WHERE dataset_id=?", new String[]{id}) != recordCount ||
                            count("SELECT COUNT(*) FROM history WHERE dataset_id=?", new String[]{id}) != historyCount)
                        throw new IOException("旧数据迁移数量校验失败，原数据库已保留。");
                    putMeta("activeDataset", id); putMeta("legacyDataset", id);
                    putMeta("legacyRecords", String.valueOf(recordCount)); putMeta("legacyHistory", String.valueOf(historyCount));
                    putMeta("legacyDigest", datasetDigest(id));
                    db.setTransactionSuccessful();
                } finally { db.endTransaction(); }
                migratedId = id;
            } finally { old.close(); }
            closeDatabase(); openDatabase();
        }
        if (!"1".equals(meta("legacyCleaned", ""))) {
            if (count("SELECT COUNT(*) FROM records WHERE dataset_id=?", new String[]{migratedId}) != Long.parseLong(meta("legacyRecords", "-1")) ||
                    count("SELECT COUNT(*) FROM history WHERE dataset_id=?", new String[]{migratedId}) != Long.parseLong(meta("legacyHistory", "-1")) ||
                    !datasetDigest(migratedId).equals(meta("legacyDigest", "")))
                throw new IOException("迁移后校验失败，原数据库已保留。请勿卸载应用。");
            try (Cursor check = db.rawQuery("PRAGMA integrity_check", null)) {
                if (!check.moveToFirst() || !"ok".equalsIgnoreCase(check.getString(0))) throw new IOException("新数据库完整性校验失败，原数据库已保留。");
            }
            for (String suffix : new String[]{"-wal", "-shm", "-journal", ""}) {
                File file = new File(legacyFile.getPath() + suffix);
                if (file.exists() && !file.delete()) throw new IOException("数据已迁移，但旧文件清理失败。请重新打开应用完成清理。");
            }
            putMeta("legacyCleaned", "1");
        }
    }

    private String datasetDigest(String datasetId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String query : new String[]{"SELECT id,dataset_id,account,name,asset,area,phone,raw FROM records WHERE dataset_id=? ORDER BY id",
                    "SELECT id,dataset_id,query,mode,recordId,name,account,area,time FROM history WHERE dataset_id=? ORDER BY id"}) {
                try (Cursor cursor = db.rawQuery(query, new String[]{datasetId})) {
                    while (cursor.moveToNext()) for (int i = 0; i < cursor.getColumnCount(); i++) {
                        byte[] bytes = cursor.getString(i).getBytes(StandardCharsets.UTF_8);
                        digest.update(new byte[]{(byte)(bytes.length >>> 24), (byte)(bytes.length >>> 16), (byte)(bytes.length >>> 8), (byte) bytes.length});
                        digest.update(bytes);
                    }
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 255));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static long oldCount(android.database.sqlite.SQLiteDatabase old, String table) {
        try (Cursor cursor = old.rawQuery("SELECT COUNT(*) FROM " + table, null)) { return cursor.moveToFirst() ? cursor.getLong(0) : 0; }
    }
    private static String oldMeta(android.database.sqlite.SQLiteDatabase old, String key, String fallback) {
        try (Cursor cursor = old.rawQuery("SELECT value FROM meta WHERE key=?", new String[]{key})) { return cursor.moveToFirst() ? cursor.getString(0) : fallback; }
    }
    private long count(String sql, String[] args) {
        try (Cursor cursor = db.rawQuery(sql, args)) { return cursor.moveToFirst() ? cursor.getLong(0) : 0; }
    }
    private String meta(String key, String fallback) {
        try (Cursor cursor = db.rawQuery("SELECT value FROM meta WHERE key=?", new String[]{key})) { return cursor.moveToFirst() ? cursor.getString(0) : fallback; }
    }
    private void putMeta(String key, String value) {
        ContentValues values = new ContentValues(); values.put("key", key); values.put("value", value);
        db.insertWithOnConflict("meta", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }
    static String displayLabel(String label) {
        if ("custNo".equalsIgnoreCase(label)) return "户号";
        if ("custName".equalsIgnoreCase(label)) return "户名";
        if ("custClsName".equalsIgnoreCase(label)) return "用电类别";
        if ("ecAddr".equalsIgnoreCase(label)) return "用电地址";
        if ("suplTypeName".equalsIgnoreCase(label)) return "供电类型";
        return label;
    }
    private static String[] array(List<String> values) { return values.toArray(new String[0]); }
    private static String normalizeMode(String mode) { return "account".equals(mode) || "name".equals(mode) || "asset".equals(mode) || "box".equals(mode) || "boxExact".equals(mode) || "scan".equals(mode) || "tail".equals(mode) ? mode : "all"; }

    // --- v3.5.0 Field Overrides, Shared Box Profiles, Box Environment Photos, Scan Footprints & Custom Tags ---

    private JSONObject queryActiveFieldOverrides(String datasetId, long recordId) throws JSONException {
        JSONObject map = new JSONObject();
        try (Cursor c = db.rawQuery(
                "SELECT col_key,col_index,orig_value,new_value,updatedAt,COALESCE(author,'') "
                        + "FROM field_overrides WHERE dataset_id=? AND record_id=? AND reverted=0",
                new String[]{datasetId, String.valueOf(recordId)})) {
            while (c.moveToNext()) {
                map.put(c.getString(0), new JSONObject()
                        .put("colIndex", c.getInt(1))
                        .put("origValue", c.getString(2))
                        .put("newValue", c.getString(3))
                        .put("updatedAt", c.getLong(4))
                        .put("author", c.getString(5)));
            }
        }
        return map;
    }

    private String[] ensureRecordAnchor(String datasetId, long recordId, String curAcc, String curAss) {
        try (Cursor c = db.rawQuery("SELECT orig_account,orig_asset FROM record_anchors WHERE dataset_id=? AND record_id=?",
                new String[]{datasetId, String.valueOf(recordId)})) {
            if (c.moveToFirst()) {
                return new String[]{c.getString(0), c.getString(1)};
            }
        }
        String oa = curAcc == null ? "" : curAcc.trim();
        String os = curAss == null ? "" : curAss.trim();
        try (SQLiteStatement st = db.compileStatement(
                "INSERT OR IGNORE INTO record_anchors(dataset_id,record_id,orig_account,orig_asset) VALUES(?,?,?,?)")) {
            st.bindString(1, datasetId);
            st.bindLong(2, recordId);
            st.bindString(3, oa);
            st.bindString(4, os);
            st.executeInsert();
        }
        return new String[]{oa, os};
    }

    /** Updates a single semantic field or arbitrary raw column (colKey="raw:N") and syncs FastSearchIndex in O(log N). */
    public synchronized JSONObject updateRecordField(long recordId, String colKey, String newValue, String author)
            throws JSONException {
        requireReady();
        if (colKey == null || colKey.trim().isEmpty()) throw new IllegalArgumentException("字段标识无效");
        String key = colKey.trim();
        String cleanVal = newValue == null ? "" : newValue.trim();
        if (cleanVal.length() > 500) cleanVal = cleanVal.substring(0, 500);
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);

        if ("account".equals(key) || "asset".equals(key) || "boxAsset".equals(key)) {
            cleanVal = CsvParser.normalizeIdentifier(cleanVal);
        }

        applyRecordMutationLocked(activeId, recordId, key, cleanVal, cleanAuthor, System.currentTimeMillis(), false, null);
        return detail(recordId);
    }

    /** Updates both boxRow and boxColumn atomically in one transaction. */
    public synchronized JSONObject updateRecordBoxPosition(long recordId, String rowVal, String colVal, String author)
            throws JSONException {
        requireReady();
        long now = System.currentTimeMillis();
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);
        applyRecordMutationLocked(activeId, recordId, "boxRow", rowVal == null ? "" : rowVal.trim(), cleanAuthor, now, false, null);
        applyRecordMutationLocked(activeId, recordId, "boxColumn", colVal == null ? "" : colVal.trim(), cleanAuthor, now, false, null);
        return detail(recordId);
    }

    /** Restores a previously overridden field back to its original imported value (and marks reverted=1 for cloud sync). */
    public synchronized JSONObject revertRecordField(long recordId, String colKey, String author) throws JSONException {
        requireReady();
        if (colKey == null || colKey.trim().isEmpty()) throw new IllegalArgumentException("字段标识无效");
        String key = colKey.trim();
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);
        if ("boxPos".equals(key)) {
            revertSingleKeyLocked(activeId, recordId, "boxRow", cleanAuthor);
            revertSingleKeyLocked(activeId, recordId, "boxColumn", cleanAuthor);
        } else {
            revertSingleKeyLocked(activeId, recordId, key, cleanAuthor);
        }
        return detail(recordId);
    }

    private void revertSingleKeyLocked(String datasetId, long recordId, String key, String author) throws JSONException {
        String orig = null;
        try (Cursor c = db.rawQuery(
                "SELECT orig_value FROM field_overrides WHERE dataset_id=? AND record_id=? AND col_key=?",
                new String[]{datasetId, String.valueOf(recordId), key})) {
            if (c.moveToFirst()) orig = c.getString(0);
        }
        if (orig == null) return;
        applyRecordMutationLocked(datasetId, recordId, key, orig, author, System.currentTimeMillis(), true, orig);
    }

    void applyRecordMutationLocked(String datasetId, long recordId, String key, String cleanVal,
                                   String cleanAuthor, long ts, boolean isRevert, String forcedOrig) throws JSONException {
        String acc, nm, ass, ar, ph, bx, br, bc, ac, sa, ad, rawStr;
        try (Cursor c = db.rawQuery(
                "SELECT account,name,asset,area,phone,boxAsset,boxRow,boxColumn,areaCode,standardArea,address,raw "
                        + "FROM records WHERE dataset_id=? AND id=?",
                new String[]{datasetId, String.valueOf(recordId)})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException("当前数据库中未找到该用户记录。");
            acc = c.getString(0); nm = c.getString(1); ass = c.getString(2); ar = c.getString(3);
            ph = c.getString(4); bx = c.getString(5); br = c.getString(6); bc = c.getString(7);
            ac = c.getString(8); sa = c.getString(9); ad = c.getString(10); rawStr = c.getString(11);
        }

        List<String> headerLabels = new ArrayList<>();
        try (Cursor hc = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{datasetId})) {
            if (hc.moveToFirst()) {
                JSONArray hArr = new JSONArray(hc.getString(0));
                for (int i = 0; i < hArr.length(); i++) headerLabels.add(hArr.optString(i, ""));
            }
        }
        JSONArray rawArr = new JSONArray(rawStr);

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
            if (looksLikePhoneHeader(headerLabels.get(i))) { phoneCol = i; break; }
        }

        String[] anchor = ensureRecordAnchor(datasetId, recordId, acc, ass);
        int targetRawCol = -1;
        String currentVal;

        if (key.startsWith("raw:")) {
            try { targetRawCol = Integer.parseInt(key.substring(4)); } catch (NumberFormatException ignored) {}
            if (targetRawCol < 0 || targetRawCol >= headerLabels.size()) {
                throw new IllegalArgumentException("列序号超出范围");
            }
            while (rawArr.length() <= targetRawCol) rawArr.put("");
            currentVal = rawArr.optString(targetRawCol, "");
            rawArr.put(targetRawCol, cleanVal);
            // Also keep indexed summary columns consistent if this raw column maps to a summary column!
            if (targetRawCol == accCol) acc = CsvParser.normalizeIdentifier(cleanVal);
            if (targetRawCol == nameCol) nm = cleanVal;
            if (targetRawCol == assetCol) ass = CsvParser.normalizeIdentifier(cleanVal);
            if (targetRawCol == areaCol) ar = cleanVal;
            if (targetRawCol == stdCol) { sa = cleanVal; if (areaCol < 0) ar = cleanVal; }
            if (targetRawCol == addrCol) ad = cleanVal;
            if (targetRawCol == areaCodeCol) ac = CsvParser.normalizeIdentifier(cleanVal);
            if (targetRawCol == boxCol) bx = CsvParser.normalizeIdentifier(cleanVal);
            if (targetRawCol == rowCol) br = cleanVal;
            if (targetRawCol == colCol) bc = cleanVal;
            if (targetRawCol == phoneCol) {
                List<String> extracted = PhoneNumbers.extractAll(cleanVal);
                ph = extracted.isEmpty() ? cleanVal.replaceAll("[^0-9+]", "") : extracted.get(0);
            }
        } else {
            switch (key) {
                case "account": currentVal = acc; acc = cleanVal; targetRawCol = accCol; break;
                case "name": currentVal = nm; nm = cleanVal; targetRawCol = nameCol; break;
                case "asset": currentVal = ass; ass = cleanVal; targetRawCol = assetCol; break;
                case "area":
                    currentVal = ar; ar = cleanVal;
                    targetRawCol = areaCol >= 0 ? areaCol : stdCol;
                    if (areaCol < 0 && stdCol >= 0) sa = cleanVal;
                    break;
                case "phone":
                    currentVal = ph;
                    List<String> extracted = PhoneNumbers.extractAll(cleanVal);
                    ph = extracted.isEmpty() ? cleanVal.replaceAll("[^0-9+]", "") : extracted.get(0);
                    targetRawCol = phoneCol;
                    break;
                case "boxAsset": currentVal = bx; bx = cleanVal; targetRawCol = boxCol; break;
                case "boxRow": currentVal = br; br = cleanVal; targetRawCol = rowCol; break;
                case "boxColumn": currentVal = bc; bc = cleanVal; targetRawCol = colCol; break;
                case "address": currentVal = ad; ad = cleanVal; targetRawCol = addrCol; break;
                default: throw new IllegalArgumentException("不支持的字段标识：" + key);
            }
            if (targetRawCol >= 0 && targetRawCol < headerLabels.size()) {
                while (rawArr.length() <= targetRawCol) rawArr.put("");
                rawArr.put(targetRawCol, cleanVal);
            }
        }

        String origVal = forcedOrig;
        if (origVal == null) {
            try (Cursor oc = db.rawQuery(
                    "SELECT orig_value FROM field_overrides WHERE dataset_id=? AND record_id=? AND col_key=?",
                    new String[]{datasetId, String.valueOf(recordId), key})) {
                if (oc.moveToFirst()) origVal = oc.getString(0);
            }
            if (origVal == null) origVal = currentVal == null ? "" : currentVal;
        }
        boolean backToOrig = isRevert || origVal.equals(cleanVal);

        String namePy = PinyinHelper.initials(nm);
        String areaForPy = !ar.trim().isEmpty() ? ar.trim() : sa.trim();
        String areaPy = PinyinHelper.initials(areaForPy);
        String tail5 = computeAssetTail5(ass);

        db.beginTransaction();
        try {
            try (SQLiteStatement up = db.compileStatement(
                    "UPDATE records SET account=?,name=?,asset=?,area=?,phone=?,boxAsset=?,boxRow=?,boxColumn=?,"
                            + "areaCode=?,standardArea=?,address=?,namePinyin=?,areaPinyin=?,assetTail5=?,raw=? "
                            + "WHERE dataset_id=? AND id=?")) {
                up.bindString(1, acc); up.bindString(2, nm); up.bindString(3, ass); up.bindString(4, ar);
                up.bindString(5, ph); up.bindString(6, bx); up.bindString(7, br); up.bindString(8, bc);
                up.bindString(9, ac); up.bindString(10, sa); up.bindString(11, ad);
                up.bindString(12, namePy); up.bindString(13, areaPy); up.bindString(14, tail5);
                up.bindString(15, rawArr.toString());
                up.bindString(16, datasetId); up.bindLong(17, recordId);
                up.executeUpdateDelete();
            }
            try (SQLiteStatement ov = db.compileStatement(
                    "INSERT OR REPLACE INTO field_overrides(dataset_id,record_id,anchor_acc,anchor_ass,col_key,col_index,orig_value,new_value,reverted,updatedAt,author) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
                ov.bindString(1, datasetId);
                ov.bindLong(2, recordId);
                ov.bindString(3, anchor[0]);
                ov.bindString(4, anchor[1]);
                ov.bindString(5, key);
                ov.bindLong(6, targetRawCol);
                ov.bindString(7, origVal);
                ov.bindString(8, cleanVal);
                ov.bindLong(9, backToOrig ? 1 : 0);
                ov.bindLong(10, ts);
                ov.bindString(11, cleanAuthor);
                ov.executeInsert();
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }

        advancedCacheKey = "";
        advancedCacheIds.clear();
        suggestCache.clear();
        if ("asset".equals(key) || "boxAsset".equals(key)) cachedScanProfile = null;
        if (datasetId.equals(this.activeId)) {
            int newRev = bumpIndexRev(datasetId);
            FastSearchIndex idx = this.memIndex;
            if (idx != null && datasetId.equals(idx.datasetId)) {
                idx.updateRecordFields(recordId, acc, nm, ass, ar, ph, bx, br, bc, sa, ad, namePy, areaPy,
                        loadDatasetHeaders(datasetId), rawArr.toString());
                saveIndexAsync(idx, newRev);
            }
        }
    }

    // --- Shared Box Profiles (Tool warnings + Mounting orientation/mnemonic) ---

    public synchronized JSONObject saveBoxProfile(String boxKey, String tagsJson, String note, String author)
            throws JSONException {
        requireReady();
        String key = boxKey == null ? "" : boxKey.trim();
        if (key.isEmpty()) throw new IllegalArgumentException("表箱或电表标识不能为空");
        JSONArray cleanTags = new JSONArray();
        if (tagsJson != null && !tagsJson.trim().isEmpty()) {
            JSONArray raw = new JSONArray(tagsJson);
            Set<String> seen = new LinkedHashSet<>();
            for (int i = 0; i < raw.length() && cleanTags.length() < 20; i++) {
                String t = raw.optString(i, "").trim();
                if (!t.isEmpty() && t.length() <= 32 && seen.add(t)) cleanTags.put(t);
            }
        }
        String cleanNote = note == null ? "" : note.trim();
        if (cleanNote.length() > 300) cleanNote = cleanNote.substring(0, 300);
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);
        long now = System.currentTimeMillis();
        try (SQLiteStatement st = db.compileStatement(
                "INSERT OR REPLACE INTO box_profiles(boxAsset,tags,note,updatedAt,author) VALUES(?,?,?,?,?)")) {
            st.bindString(1, key);
            st.bindString(2, cleanTags.toString());
            st.bindString(3, cleanNote);
            st.bindLong(4, now);
            st.bindString(5, cleanAuthor);
            st.executeInsert();
        }
        JSONObject out = getBoxProfileJson(key);
        return out != null ? out : new JSONObject().put("boxAsset", key).put("tags", cleanTags).put("note", cleanNote)
                .put("updatedAt", now).put("author", cleanAuthor);
    }

    public synchronized JSONObject getBoxProfileJson(String boxKey) throws JSONException {
        requireReady();
        if (boxKey == null || boxKey.trim().isEmpty()) return null;
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset,tags,note,updatedAt,COALESCE(author,'') FROM box_profiles WHERE boxAsset=? COLLATE NOCASE",
                new String[]{boxKey.trim()})) {
            if (!c.moveToFirst()) return null;
            JSONArray tags;
            try { tags = new JSONArray(c.getString(1)); } catch (JSONException e) { tags = new JSONArray(); }
            String note = c.getString(2);
            if (tags.length() == 0 && note.isEmpty()) return null;
            return new JSONObject()
                    .put("boxAsset", c.getString(0))
                    .put("tags", tags)
                    .put("note", note)
                    .put("updatedAt", c.getLong(3))
                    .put("author", c.getString(4));
        }
    }

    // --- Shared Box Environment Photos (~50-70KB compressed JPEG, synced via WebDAV) ---

    public synchronized JSONObject saveBoxPhoto(String boxKey, byte[] jpegBytes, String author) throws JSONException {
        requireReady();
        String key = boxKey == null ? "" : boxKey.trim();
        if (key.isEmpty()) throw new IllegalArgumentException("表箱标识不能为空");
        if (jpegBytes == null || jpegBytes.length == 0) throw new IllegalArgumentException("图片内容为空");
        String sha1 = sha1Hex(jpegBytes);
        String storedMarker;
        try {
            storedMarker = cn.tongshi.lookup.core.media.MediaStoreManager.saveBytes(context, sha1, jpegBytes);
        } catch (IOException ioe) {
            storedMarker = java.util.Base64.getEncoder().encodeToString(jpegBytes);
        }
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);
        long now = System.currentTimeMillis();
        try (SQLiteStatement st = db.compileStatement(
                "INSERT OR REPLACE INTO box_photos(boxAsset,sha1,jpeg_b64,updatedAt,author) VALUES(?,?,?,?,?)")) {
            st.bindString(1, key);
            st.bindString(2, sha1);
            st.bindString(3, storedMarker);
            st.bindLong(4, now);
            st.bindString(5, cleanAuthor);
            st.executeInsert();
        }
        return new JSONObject().put("boxAsset", key).put("sha1", sha1).put("bytes", jpegBytes.length)
                .put("updatedAt", now).put("author", cleanAuthor);
    }

    public synchronized JSONObject deleteBoxPhoto(String boxKey, String author) throws JSONException {
        requireReady();
        String key = boxKey == null ? "" : boxKey.trim();
        if (key.isEmpty()) throw new IllegalArgumentException("表箱标识不能为空");
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);
        long now = System.currentTimeMillis();
        try (SQLiteStatement st = db.compileStatement(
                "INSERT OR REPLACE INTO box_photos(boxAsset,sha1,jpeg_b64,updatedAt,author) VALUES(?,'','',?,?)")) {
            st.bindString(1, key);
            st.bindLong(2, now);
            st.bindString(3, cleanAuthor);
            st.executeInsert();
        }
        return new JSONObject().put("boxAsset", key).put("deleted", true).put("updatedAt", now);
    }

    public synchronized JSONObject getBoxPhotoMetaJson(String boxKey) throws JSONException {
        requireReady();
        if (boxKey == null || boxKey.trim().isEmpty()) return null;
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset,sha1,updatedAt,COALESCE(author,'') FROM box_photos WHERE boxAsset=? COLLATE NOCASE",
                new String[]{boxKey.trim()})) {
            if (!c.moveToFirst()) return null;
            String sha1 = c.getString(1);
            if (sha1 == null || sha1.isEmpty()) return null;
            return new JSONObject()
                    .put("boxAsset", c.getString(0))
                    .put("sha1", sha1)
                    .put("updatedAt", c.getLong(2))
                    .put("author", c.getString(3));
        }
    }

    public synchronized byte[] getBoxPhotoBytes(String boxKey) {
        requireReady();
        if (boxKey == null || boxKey.trim().isEmpty()) return null;
        try (Cursor c = db.rawQuery(
                "SELECT jpeg_b64 FROM box_photos WHERE boxAsset=? COLLATE NOCASE",
                new String[]{boxKey.trim()})) {
            if (!c.moveToFirst()) return null;
            return cn.tongshi.lookup.core.media.MediaStoreManager.readPayload(context, c.getString(0));
        }
    }

    public synchronized JSONObject getBoxSharedSummary(String boxAsset) throws JSONException {
        requireReady();
        String key = boxAsset == null ? "" : boxAsset.trim();
        JSONObject out = new JSONObject().put("boxAsset", key);
        if (key.isEmpty()) return out;
        JSONObject bp = getBoxProfileJson(key);
        if (bp != null) out.put("boxProfile", bp);
        JSONObject bph = getBoxPhotoMetaJson(key);
        if (bph != null) out.put("boxPhotoMeta", bph);
        JSONObject sph = getBoxPhotoMetaJson(key + ":street");
        if (sph != null) out.put("streetPhotoMeta", sph);
        JSONObject loc = getBoxLocation(key);
        if (loc != null) out.put("boxLocation", loc);
        JSONObject fp = queryScanFootprintJson("", key);
        if (fp != null) out.put("scanFootprint", fp);
        return out;
    }

    // --- Live Scan Footprints ("who verified this meter/box on-site and when") ---

    public synchronized JSONObject recordScanFootprint(String asset, String boxAsset, String author)
            throws JSONException {
        requireReady();
        long now = System.currentTimeMillis();
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);
        String ass = asset == null ? "" : asset.trim().toLowerCase(Locale.ROOT);
        String bx = boxAsset == null ? "" : boxAsset.trim().toLowerCase(Locale.ROOT);
        try (SQLiteStatement st = db.compileStatement(
                "INSERT OR REPLACE INTO scan_footprints(target_key,scannedAt,author) VALUES(?,?,?)")) {
            if (!ass.isEmpty()) {
                st.clearBindings();
                st.bindString(1, "meter:" + ass);
                st.bindLong(2, now);
                st.bindString(3, cleanAuthor);
                st.executeInsert();
            }
            if (!bx.isEmpty()) {
                st.clearBindings();
                st.bindString(1, "box:" + bx);
                st.bindLong(2, now);
                st.bindString(3, cleanAuthor);
                st.executeInsert();
            }
        }
        return new JSONObject().put("scannedAt", now).put("author", cleanAuthor);
    }

    private JSONObject queryScanFootprintJson(String asset, String boxAsset) throws JSONException {
        String ass = asset == null ? "" : asset.trim().toLowerCase(Locale.ROOT);
        String bx = boxAsset == null ? "" : boxAsset.trim().toLowerCase(Locale.ROOT);
        long meterAt = 0, boxAt = 0;
        String meterAuthor = "", boxAuthor = "";
        if (!ass.isEmpty()) {
            try (Cursor c = db.rawQuery("SELECT scannedAt,COALESCE(author,'') FROM scan_footprints WHERE target_key=?",
                    new String[]{"meter:" + ass})) {
                if (c.moveToFirst()) { meterAt = c.getLong(0); meterAuthor = c.getString(1); }
            }
        }
        if (!bx.isEmpty()) {
            try (Cursor c = db.rawQuery("SELECT scannedAt,COALESCE(author,'') FROM scan_footprints WHERE target_key=?",
                    new String[]{"box:" + bx})) {
                if (c.moveToFirst()) { boxAt = c.getLong(0); boxAuthor = c.getString(1); }
            }
        }
        if (meterAt <= 0 && boxAt <= 0) return null;
        return new JSONObject()
                .put("meterScannedAt", meterAt)
                .put("meterAuthor", meterAuthor)
                .put("boxScannedAt", boxAt)
                .put("boxAuthor", boxAuthor);
    }

    // --- Custom Field Tags (synced across team via meta 'customTagsSync') ---

    public synchronized void saveCustomTagsSync(String tagsJson) throws JSONException {
        requireReady();
        JSONObject parsed = new JSONObject(tagsJson == null || tagsJson.trim().isEmpty() ? "{}" : tagsJson);
        JSONObject wrap = new JSONObject()
                .put("tags", parsed)
                .put("updatedAt", System.currentTimeMillis());
        putMeta("customTagsSync", wrap.toString());
    }

    public synchronized JSONObject loadCustomTagsSync() {
        requireReady();
        try {
            JSONObject wrap = new JSONObject(meta("customTagsSync", "{}"));
            return wrap.optJSONObject("tags");
        } catch (JSONException e) {
            return null;
        }
    }

    private String[] loadDatasetHeaders(String datasetId) {
        try (Cursor hc = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{datasetId})) {
            if (!hc.moveToFirst()) return new String[0];
            JSONArray hArr = new JSONArray(hc.getString(0));
            String[] out = new String[hArr.length()];
            for (int i = 0; i < hArr.length(); i++) out[i] = hArr.optString(i, "");
            return out;
        } catch (Exception e) {
            return new String[0];
        }
    }

    private String[] parseRawValues(String rawJson) {
        return FastSearchIndex.parseRawFast(rawJson);
    }

    private void attachTagsToDetail(String datasetId, long recordId, JSONObject out) {
        try {
            String[] headers = loadDatasetHeaders(datasetId);
            String rawJson = "";
            try (Cursor c = db.rawQuery("SELECT raw FROM records WHERE dataset_id=? AND id=?",
                    new String[]{datasetId, String.valueOf(recordId)})) {
                if (c.moveToFirst()) rawJson = c.getString(0);
            }
            String[] vals = parseRawValues(rawJson);
            String voltage = cn.tongshi.lookup.core.repo.MeterCategoryRules.extractVoltageLevel(headers, vals);
            String autoCsv = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(headers, vals);
            String manualCsv = "";
            try (Cursor c = db.rawQuery("SELECT COALESCE(tags,'') FROM record_tags WHERE dataset_id=? AND record_id=?",
                    new String[]{datasetId, String.valueOf(recordId)})) {
                if (c.moveToFirst()) manualCsv = c.getString(0);
            }
            String merged = cn.tongshi.lookup.core.repo.MeterCategoryRules.mergeTagsCsv(autoCsv, manualCsv);
            if (!voltage.isEmpty()) out.put("voltage", voltage);
            out.put("autoTags", new JSONArray(cn.tongshi.lookup.core.repo.MeterCategoryRules.toList(autoCsv)));
            out.put("manualTags", new JSONArray(cn.tongshi.lookup.core.repo.MeterCategoryRules.toList(manualCsv)));
            out.put("tags", new JSONArray(cn.tongshi.lookup.core.repo.MeterCategoryRules.toList(merged)));
        } catch (Exception ignored) {}
    }

    public synchronized JSONObject setHomeCardColumns(String colsCsv) throws JSONException {
        requireReady();
        String clean = colsCsv == null ? "" : colsCsv.trim();
        if (clean.length() > 2000) clean = clean.substring(0, 2000);
        putMeta("homeCardCols", clean);
        activeHomeCardColsCsv = clean;
        return new JSONObject().put("colsCsv", clean);
    }

    public synchronized JSONObject getHomeCardColumns() throws JSONException {
        requireReady();
        return new JSONObject().put("colsCsv", meta("homeCardCols", ""));
    }

    /** Ultra-fast page-scoped enrichment (<=60 visible rows, <1 ms, ZERO startup full-table scan!). */
    private void enrichSearchResultSafe(String datasetId, JSONObject res) {
        if (res == null || datasetId == null || datasetId.isEmpty()) return;
        try {
            JSONArray items = res.optJSONArray("items");
            if (items == null || items.length() == 0) return;
            StringBuilder inIds = new StringBuilder();
            Map<Long, JSONObject> byId = new HashMap<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                long rid = it.optLong("id", -1L);
                if (rid < 0) continue;
                if (inIds.length() > 0) inIds.append(',');
                inIds.append(rid);
                byId.put(rid, it);
            }
            if (inIds.length() == 0) return;
            String[] headers = loadDatasetHeaders(datasetId);
            String colsCsv = meta("homeCardCols", "");
            List<String> wantedCols = new ArrayList<>();
            Map<String, Integer> wantedIdx = new LinkedHashMap<>();
            if (colsCsv != null && !colsCsv.isEmpty() && headers != null) {
                for (String part : colsCsv.split(",")) {
                    String cn = part == null ? "" : part.trim();
                    if (cn.isEmpty()) continue;
                    wantedCols.add(cn);
                    for (int h = 0; h < headers.length; h++) {
                        if (cn.equals(headers[h] == null ? "" : headers[h].trim())) {
                            wantedIdx.put(cn, h);
                            break;
                        }
                    }
                }
            }
            Map<Long, String> rawMap = new HashMap<>();
            Map<Long, String> manualMap = new HashMap<>();
            Map<Long, String[]> taskMap = new HashMap<>();
            try (Cursor c = db.rawQuery("SELECT id,raw FROM records WHERE id IN (" + inIds + ")", null)) {
                while (c.moveToNext()) rawMap.put(c.getLong(0), c.getString(1));
            } catch (Exception ignored) {}
            try (Cursor c = db.rawQuery("SELECT record_id,COALESCE(tags,'') FROM record_tags WHERE dataset_id=? AND record_id IN (" + inIds + ")",
                    new String[]{datasetId})) {
                while (c.moveToNext()) manualMap.put(c.getLong(0), c.getString(1));
            } catch (Exception ignored) {}
            try (Cursor c = db.rawQuery("SELECT record_id,COALESCE(tags,''),COALESCE(note,'') FROM task_items WHERE dataset_id=? AND record_id IN (" + inIds + ")",
                    new String[]{datasetId})) {
                while (c.moveToNext()) taskMap.put(c.getLong(0), new String[]{c.getString(1), c.getString(2)});
            } catch (Exception ignored) {}
            Set<String> located = new HashSet<>();
            try (Cursor c = db.rawQuery("SELECT boxAsset FROM box_locations", null)) {
                while (c.moveToNext()) {
                    String b = c.getString(0);
                    if (b == null) continue;
                    int alt = b.indexOf("#alt");
                    located.add((alt > 0 ? b.substring(0, alt) : b).trim().toLowerCase(Locale.ROOT));
                }
            } catch (Exception ignored) {}
            for (Map.Entry<Long, JSONObject> e : byId.entrySet()) {
                JSONObject it = e.getValue();
                String[] vals = parseRawValues(rawMap.get(e.getKey()));
                String voltage = cn.tongshi.lookup.core.repo.MeterCategoryRules.extractVoltageLevel(headers, vals);
                String autoCsv = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(headers, vals);
                String merged = cn.tongshi.lookup.core.repo.MeterCategoryRules.mergeTagsCsv(autoCsv, manualMap.get(e.getKey()));
                if (!voltage.isEmpty()) it.put("voltage", voltage);
                if (!merged.isEmpty()) {
                    it.put("tags", new JSONArray(cn.tongshi.lookup.core.repo.MeterCategoryRules.toList(merged)));
                }
                String[] taskInfo = taskMap.get(e.getKey());
                if (taskInfo != null) {
                    it.put("inTask", true);
                    it.put("taskTags", taskInfo[0] == null ? "" : taskInfo[0]);
                    it.put("taskNote", taskInfo[1] == null ? "" : taskInfo[1]);
                }
                if (!wantedIdx.isEmpty() && vals != null) {
                    JSONObject cf = new JSONObject();
                    for (Map.Entry<String, Integer> ce : wantedIdx.entrySet()) {
                        int idxCol = ce.getValue();
                        if (idxCol >= 0 && idxCol < vals.length) {
                            String v = vals[idxCol] == null ? "" : vals[idxCol].trim();
                            if (!v.isEmpty() && !cn.tongshi.lookup.core.repo.BoxAssetSanitizer.isPlaceholder(v)) {
                                cf.put(ce.getKey(), v);
                            }
                        }
                    }
                    if (cf.length() > 0) it.put("cardFields", cf);
                }
                String box = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(it.optString("boxAsset", ""));
                String accKey = acctLocKey(it.optString("account", "")).toLowerCase(Locale.ROOT);
                String mKey = meterLocKey(it.optString("asset", "")).toLowerCase(Locale.ROOT);
                boolean hasGps = (!accKey.isEmpty() && located.contains(accKey))
                        || (!box.isEmpty() && located.contains(box.toLowerCase(Locale.ROOT)))
                        || (!mKey.isEmpty() && located.contains(mKey));
                if (hasGps) it.put("hasGps", true);
            }
        } catch (Exception ignored) {}
    }

    /** One-time idempotent background backfill of `records.autoTags` for pre-v4.1 datasets. */
    private void backfillAutoTagsIfNeeded(String datasetId) {
        if (datasetId == null || datasetId.isEmpty()) return;
        String metaKey = "autotags_v410_" + datasetId;
        try (Cursor mc = db.rawQuery("SELECT value FROM meta WHERE key=?", new String[]{metaKey})) {
            if (mc.moveToFirst() && "1".equals(mc.getString(0))) return;
        } catch (Exception ignored) {}
        String[] headers;
        try (Cursor hc = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{datasetId})) {
            if (!hc.moveToFirst()) return;
            JSONArray hArr = new JSONArray(hc.getString(0));
            headers = new String[hArr.length()];
            for (int i = 0; i < hArr.length(); i++) headers[i] = hArr.optString(i, "");
        } catch (Exception e) {
            return;
        }
        List<String> pvAliases = new ArrayList<>();
        List<String> evAliases = new ArrayList<>();
        try {
            String rawAlias = AppSettings.remoteHeaderAliases(context);
            if (rawAlias != null && !rawAlias.isEmpty()) {
                JSONObject ao = new JSONObject(rawAlias);
                JSONArray pa = ao.optJSONArray("pv");
                if (pa != null) for (int i = 0; i < pa.length(); i++) pvAliases.add(pa.optString(i, ""));
                JSONArray ea = ao.optJSONArray("ev");
                if (ea != null) for (int i = 0; i < ea.length(); i++) evAliases.add(ea.optString(i, ""));
            }
        } catch (Exception ignored) {}

        db.beginTransaction();
        try (SQLiteStatement up = db.compileStatement("UPDATE records SET autoTags=? WHERE id=?");
             Cursor c = db.rawQuery("SELECT id,raw FROM records WHERE dataset_id=?", new String[]{datasetId})) {
            while (c.moveToNext()) {
                long rid = c.getLong(0);
                String rawJson = c.getString(1);
                if (rawJson == null || rawJson.isEmpty()) continue;
                try {
                    JSONArray rowArr = new JSONArray(rawJson);
                    String[] vals = new String[rowArr.length()];
                    for (int i = 0; i < rowArr.length(); i++) vals[i] = rowArr.optString(i, "");
                    String csv = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(
                            headers, vals, pvAliases, evAliases);
                    if (!csv.isEmpty()) {
                        up.clearBindings();
                        up.bindString(1, csv);
                        up.bindLong(2, rid);
                        up.executeUpdateDelete();
                    }
                } catch (Exception ignored) {}
            }
            putMeta(metaKey, "1");
            db.setTransactionSuccessful();
        } catch (Exception ignored) {
        } finally {
            db.endTransaction();
        }
        advancedCacheKey = "";
    }

    public synchronized JSONObject setRecordManualTags(String databaseId, long recordId, String tagsCsv) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        String clean = cn.tongshi.lookup.core.repo.MeterCategoryRules.mergeTagsCsv("", tagsCsv);
        long now = System.currentTimeMillis();
        try (SQLiteStatement st = db.compileStatement(
                "INSERT OR REPLACE INTO record_tags(dataset_id,record_id,tags,updatedAt) VALUES(?,?,?,?)")) {
            st.bindString(1, target);
            st.bindLong(2, recordId);
            st.bindString(3, clean);
            st.bindLong(4, now);
            st.executeInsert();
        }
        if (target.equals(activeId)) {
            if (clean.isEmpty()) activeManualTagsCache.remove(recordId);
            else activeManualTagsCache.put(recordId, clean);
        }
        advancedCacheKey = "";
        JSONObject out = new JSONObject().put("recordId", recordId).put("updatedAt", now);
        attachTagsToDetail(target, recordId, out);
        return out;
    }

    /** Returns live summary of located points ready to push to Ovital Map (奥维互动地图). */
    public synchronized JSONObject getOvitalSummary(String databaseId) throws JSONException {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        JSONObject out = new JSONObject();
        if (target.isEmpty()) return out;

        Map<String, double[]> locMap = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT boxAsset,lat,lng FROM box_locations", null)) {
            while (c.moveToNext()) {
                String k = c.getString(0);
                if (k == null || k.contains("#alt")) continue;
                try {
                    double lat = Double.parseDouble(c.getString(1));
                    double lng = Double.parseDouble(c.getString(2));
                    if (Math.abs(lat) <= 90 && Math.abs(lng) <= 180) {
                        locMap.put(k.trim().toLowerCase(Locale.ROOT), new double[]{lat, lng});
                    }
                } catch (Exception ignored) {}
            }
        }
        Map<Long, String> manualMap = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT record_id,COALESCE(tags,'') FROM record_tags WHERE dataset_id=?", new String[]{target})) {
            while (c.moveToNext()) manualMap.put(c.getLong(0), c.getString(1));
        } catch (Exception ignored) {}

        int totalRows = 0, locatedMeters = 0;
        Set<String> locatedKeys = new HashSet<>();
        Set<String> areasSet = new LinkedHashSet<>();
        int pvPts = 0, evPts = 0, issuePts = 0, replacePts = 0, threePts = 0, normalPts = 0;
        String[] ovHeaders = loadDatasetHeaders(target);
        try (Cursor c = db.rawQuery(
                "SELECT r.id,r.asset,r.boxAsset,CASE WHEN TRIM(r.area)<>'' THEN TRIM(r.area) ELSE TRIM(r.standardArea) END,"
                        + "COALESCE(n.status,''),TRIM(r.account) "
                        + "FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id "
                        + "WHERE r.dataset_id=?", new String[]{target})) {
            while (c.moveToNext()) {
                totalRows++;
                String area = c.getString(3);
                if (!cn.tongshi.lookup.core.repo.BoxAssetSanitizer.isPlaceholder(area)) areasSet.add(area.trim());
                String box = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(c.getString(2));
                String asset = c.getString(1) == null ? "" : c.getString(1).trim();
                String accKey = acctLocKey(c.getString(5)).toLowerCase(Locale.ROOT);
                String mKey = meterLocKey(asset).toLowerCase(Locale.ROOT);
                String locKey = !accKey.isEmpty() && locMap.containsKey(accKey) ? accKey
                        : (!box.isEmpty() && locMap.containsKey(box.toLowerCase(Locale.ROOT)) ? box.toLowerCase(Locale.ROOT)
                        : (!mKey.isEmpty() && locMap.containsKey(mKey) ? mKey : ""));
                if (locKey.isEmpty()) continue;
                locatedMeters++;
                locatedKeys.add(locKey);
                String st = c.getString(4) == null ? "" : c.getString(4);
                long rid = c.getLong(0);
                String rawStr = "";
                try (Cursor rc = db.rawQuery("SELECT raw FROM records WHERE id=?", new String[]{String.valueOf(rid)})) {
                    if (rc.moveToFirst()) rawStr = rc.getString(0);
                }
                String autoCsv = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(ovHeaders, parseRawValues(rawStr));
                String merged = cn.tongshi.lookup.core.repo.MeterCategoryRules.mergeTagsCsv(
                        autoCsv, manualMap.get(rid));
                String cat = cn.tongshi.lookup.core.export.KmlExporter.primaryCategory(merged, st);
                if ("pv".equals(cat)) pvPts++;
                else if ("ev".equals(cat)) evPts++;
                else if ("issue".equals(cat)) issuePts++;
                else if ("replace".equals(cat)) replacePts++;
                else if ("three".equals(cat)) threePts++;
                else normalPts++;
            }
        }
        return out.put("totalRecords", totalRows)
                .put("locatedBoxes", locatedKeys.size())
                .put("locatedMeters", locatedMeters)
                .put("unlocatedMeters", Math.max(0, totalRows - locatedMeters))
                .put("pvMeters", pvPts)
                .put("evMeters", evPts)
                .put("issueMeters", issuePts)
                .put("replaceMeters", replacePts)
                .put("threeMeters", threePts)
                .put("normalMeters", normalPts)
                .put("areas", new JSONArray(areasSet));
    }

    /** Generates standard KML 2.2 (or compressed KMZ when >500 points) for Ovital Map. */
    public synchronized JSONObject buildOvitalKmlExport(String databaseId, String areaFilter,
                                                        String categoriesCsv, boolean byBox,
                                                        boolean useGcj02, boolean groupByDistrict,
                                                        boolean maskPhone) throws Exception {
        return buildOvitalKmlExport(databaseId, areaFilter, categoriesCsv, byBox, useGcj02, groupByDistrict, maskPhone, true);
    }

    public synchronized JSONObject buildOvitalKmlExport(String databaseId, String areaFilter,
                                                        String categoriesCsv, boolean byBox,
                                                        boolean useGcj02, boolean groupByDistrict,
                                                        boolean maskPhone, boolean includePhotos) throws Exception {
        requireReady();
        String target = (databaseId == null || databaseId.isEmpty()) ? activeId : databaseId;
        String wantedArea = areaFilter == null ? "" : areaFilter.trim();
        Set<String> allowedCats = new HashSet<>();
        if (categoriesCsv != null && !categoriesCsv.trim().isEmpty()) {
            for (String p : categoriesCsv.split(",")) {
                String k = p.trim();
                if (!k.isEmpty()) allowedCats.add(k);
            }
        }

        Map<String, double[]> locMap = new HashMap<>();
        Map<String, String> locLabelMap = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT boxAsset,lat,lng,label FROM box_locations", null)) {
            while (c.moveToNext()) {
                String k = c.getString(0);
                if (k == null || k.contains("#alt")) continue;
                try {
                    double lat = Double.parseDouble(c.getString(1));
                    double lng = Double.parseDouble(c.getString(2));
                    String key = k.trim().toLowerCase(Locale.ROOT);
                    locMap.put(key, new double[]{lat, lng});
                    locLabelMap.put(key, c.getString(3) == null ? "" : c.getString(3));
                } catch (Exception ignored) {}
            }
        }
        Map<Long, String> manualMap = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT record_id,COALESCE(tags,'') FROM record_tags WHERE dataset_id=?", new String[]{target})) {
            while (c.moveToNext()) manualMap.put(c.getLong(0), c.getString(1));
        } catch (Exception ignored) {}

        Map<String, cn.tongshi.lookup.core.export.KmlExporter.PointItem> byBoxMap = new LinkedHashMap<>();
        Map<String, StringBuilder> descMap = new LinkedHashMap<>();
        List<cn.tongshi.lookup.core.export.KmlExporter.PointItem> flatItems = new ArrayList<>();
        int meterMatched = 0;

        String[] kmlHeaders = loadDatasetHeaders(target);
        try (Cursor c = db.rawQuery(
                "SELECT r.id,r.account,r.name,r.asset,r.phone,r.boxAsset,r.boxRow,r.boxColumn,"
                        + "CASE WHEN TRIM(r.area)<>'' THEN TRIM(r.area) ELSE TRIM(r.standardArea) END,"
                        + "r.address,r.raw,COALESCE(n.status,''),COALESCE(n.remark,'') "
                        + "FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id "
                        + "WHERE r.dataset_id=? ORDER BY r.boxAsset,r.boxRow,r.boxColumn,r.id",
                new String[]{target})) {
            while (c.moveToNext()) {
                String area = c.getString(8) == null ? "" : c.getString(8).trim();
                if (cn.tongshi.lookup.core.repo.BoxAssetSanitizer.isPlaceholder(area)) area = "未填台区";
                if (!wantedArea.isEmpty() && !wantedArea.equals(area)) continue;
                String box = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(c.getString(5));
                String asset = c.getString(3) == null ? "" : c.getString(3).trim();
                String accForLoc = c.getString(1) == null ? "" : c.getString(1).trim();
                String accKey = acctLocKey(accForLoc).toLowerCase(Locale.ROOT);
                String mKey = meterLocKey(asset).toLowerCase(Locale.ROOT);
                String locKey = !box.isEmpty() && locMap.containsKey(box.toLowerCase(Locale.ROOT)) ? box.toLowerCase(Locale.ROOT)
                        : (!accKey.isEmpty() && locMap.containsKey(accKey) ? accKey
                        : (!mKey.isEmpty() && locMap.containsKey(mKey) ? mKey : ""));
                if (locKey.isEmpty()) continue;

                String autoCsv = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(kmlHeaders, parseRawValues(c.getString(10)));
                String merged = cn.tongshi.lookup.core.repo.MeterCategoryRules.mergeTagsCsv(
                        autoCsv, manualMap.get(c.getLong(0)));
                String status = NoteBackup.normalizeStatus(c.getString(11));
                String cat = cn.tongshi.lookup.core.export.KmlExporter.primaryCategory(merged, status);
                if (!allowedCats.isEmpty() && !allowedCats.contains(cat)) continue;

                double[] ll = locMap.get(locKey);
                String name = c.getString(2) == null ? "" : c.getString(2).trim();
                String acc = c.getString(1) == null ? "" : c.getString(1).trim();
                String phone = c.getString(4) == null ? "" : c.getString(4).trim();
                if (maskPhone) phone = cn.tongshi.lookup.core.export.KmlExporter.maskPhoneText(phone);
                String pos = (c.getString(6).isEmpty() || c.getString(7).isEmpty()) ? "" : (c.getString(6) + "行" + c.getString(7) + "列");
                String remark = c.getString(12) == null ? "" : c.getString(12).trim();
                if (maskPhone) remark = cn.tongshi.lookup.core.export.KmlExporter.maskPhoneText(remark);

                StringBuilder line = new StringBuilder();
                line.append("<b>").append(name.isEmpty() ? "未填户名" : name).append("</b>");
                if (!pos.isEmpty()) line.append(" [").append(pos).append("]");
                if (!merged.isEmpty()) line.append(" · ");
                for (String tk : cn.tongshi.lookup.core.repo.MeterCategoryRules.toList(merged)) {
                    line.append(cn.tongshi.lookup.core.repo.MeterCategoryRules.labelOf(tk)).append(' ');
                }
                line.append("<br/>户号: ").append(acc).append(" | 资产号: ").append(asset);
                if (!phone.isEmpty()) line.append("<br/>电话: ").append(phone);
                if (!remark.isEmpty()) line.append("<br/>备注: ").append(remark);
                meterMatched++;

                if (byBox) {
                    cn.tongshi.lookup.core.export.KmlExporter.PointItem pi = byBoxMap.get(locKey);
                    if (pi == null) {
                        pi = new cn.tongshi.lookup.core.export.KmlExporter.PointItem();
                        pi.wgsLat = ll[0];
                        pi.wgsLng = ll[1];
                        pi.area = area;
                        pi.boxAsset = box;
                        pi.accountsCsv = acc;
                        pi.assetsCsv = asset;
                        pi.category = cat;
                        pi.meterCount = 1;
                        String shortBox = box.length() > 6 ? ("表箱-" + box.substring(box.length() - 6)) : (name.isEmpty() ? "电表" : name);
                        pi.name = ("pv".equals(cat) ? "☀ " : "ev".equals(cat) ? "🔌 " : "issue".equals(cat) ? "⚠ " : "") + shortBox;
                        byBoxMap.put(locKey, pi);
                        StringBuilder d = new StringBuilder("台区: ").append(area);
                        String locLbl = locLabelMap.get(locKey);
                        if (locLbl != null && !locLbl.isEmpty()) d.append("<br/>位置: ").append(locLbl);
                        if (!box.isEmpty()) d.append("<br/>表箱资产号: ").append(box);
                        d.append("<hr/>").append(line);
                        descMap.put(locKey, d);
                    } else {
                        pi.meterCount++;
                        if (!acc.isEmpty() && !pi.accountsCsv.contains(acc)) pi.accountsCsv = pi.accountsCsv.isEmpty() ? acc : (pi.accountsCsv + "," + acc);
                        if (!asset.isEmpty() && !pi.assetsCsv.contains(asset)) pi.assetsCsv = pi.assetsCsv.isEmpty() ? asset : (pi.assetsCsv + "," + asset);
                        if (catPriority(cat) > catPriority(pi.category)) {
                            pi.category = cat;
                            if ("pv".equals(cat) && !pi.name.startsWith("☀")) pi.name = "☀ " + pi.name;
                            else if ("ev".equals(cat) && !pi.name.startsWith("🔌")) pi.name = "🔌 " + pi.name;
                            else if ("issue".equals(cat) && !pi.name.startsWith("⚠")) pi.name = "⚠ " + pi.name;
                        }
                        descMap.get(locKey).append("<hr/>").append(line);
                    }
                } else {
                    cn.tongshi.lookup.core.export.KmlExporter.PointItem pi = new cn.tongshi.lookup.core.export.KmlExporter.PointItem();
                    pi.wgsLat = ll[0];
                    pi.wgsLng = ll[1];
                    pi.area = area;
                    pi.boxAsset = box;
                    pi.accountsCsv = acc;
                    pi.assetsCsv = asset;
                    pi.category = cat;
                    pi.name = ("pv".equals(cat) ? "☀ " : "ev".equals(cat) ? "🔌 " : "issue".equals(cat) ? "⚠ " : "")
                            + (name.isEmpty() ? asset : name);
                    pi.description = "台区: " + area + "<br/>" + line;
                    flatItems.add(pi);
                }
            }
        }

        List<cn.tongshi.lookup.core.export.KmlExporter.PointItem> finalItems = new ArrayList<>();
        if (byBox) {
            for (Map.Entry<String, cn.tongshi.lookup.core.export.KmlExporter.PointItem> e : byBoxMap.entrySet()) {
                cn.tongshi.lookup.core.export.KmlExporter.PointItem pi = e.getValue();
                if (pi.meterCount > 1) pi.name += " (" + pi.meterCount + "户)";
                pi.description = descMap.get(e.getKey()).toString();
                finalItems.add(pi);
            }
        } else {
            finalItems.addAll(flatItems);
        }

        if (includePhotos && !finalItems.isEmpty()) {
            Map<String, String[]> cachedPhotoRefs = new HashMap<>(); // photoKeyLow -> [boxPath, streetPath]
            Map<String, byte[]> cachedPhotoBytes = new HashMap<>();
            int photoSeq = 0;
            for (cn.tongshi.lookup.core.export.KmlExporter.PointItem pi : finalItems) {
                String pKey = !pi.boxAsset.isEmpty() ? pi.boxAsset
                        : (!pi.assetsCsv.isEmpty() ? ("meter:" + pi.assetsCsv.split(",")[0].trim()) : "");
                if (pKey.isEmpty()) continue;
                String pKeyLow = pKey.toLowerCase(Locale.ROOT);
                String[] refs = cachedPhotoRefs.get(pKeyLow);
                if (refs == null) {
                    photoSeq++;
                    String bRef = "", sRef = "";
                    byte[] bBytes = getBoxPhotoBytes(pKey);
                    if (bBytes != null && bBytes.length > 64) {
                        bRef = "files/p_" + photoSeq + "_box.jpg";
                        cachedPhotoBytes.put(bRef, bBytes);
                    }
                    byte[] sBytes = getBoxPhotoBytes(pKey + ":street");
                    if (sBytes != null && sBytes.length > 64) {
                        sRef = "files/p_" + photoSeq + "_street.jpg";
                        cachedPhotoBytes.put(sRef, sBytes);
                    }
                    refs = new String[]{bRef, sRef};
                    cachedPhotoRefs.put(pKeyLow, refs);
                }
                if (!refs[0].isEmpty()) {
                    pi.boxPhotoRef = refs[0];
                    pi.attachments.put(refs[0], cachedPhotoBytes.get(refs[0]));
                }
                if (!refs[1].isEmpty()) {
                    pi.streetPhotoRef = refs[1];
                    pi.attachments.put(refs[1], cachedPhotoBytes.get(refs[1]));
                }
            }
        }

        cn.tongshi.lookup.core.export.KmlExporter.Options opts = new cn.tongshi.lookup.core.export.KmlExporter.Options();
        opts.docName = "电能表速查" + (wantedArea.isEmpty() ? "_全库" : ("_" + wantedArea)) + "_" + new java.text.SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(new java.util.Date());
        opts.useGcj02 = useGcj02;
        opts.groupByDistrict = groupByDistrict;
        opts.maskPhone = maskPhone;

        Map<String, byte[]> allMedia = cn.tongshi.lookup.core.export.KmlExporter.collectAttachments(finalItems);
        String kml = cn.tongshi.lookup.core.export.KmlExporter.buildKml(finalItems, opts);
        boolean useKmz = finalItems.size() > 500 || !allMedia.isEmpty();
        byte[] payload = useKmz
                ? cn.tongshi.lookup.core.export.KmlExporter.buildKmz(kml, allMedia)
                : kml.getBytes(StandardCharsets.UTF_8);
        String fileName = opts.docName.replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]", "_") + (useKmz ? ".kmz" : ".kml");
        return new JSONObject()
                .put("fileName", fileName)
                .put("bytesB64", java.util.Base64.getEncoder().encodeToString(payload))
                .put("isKmz", useKmz)
                .put("pointCount", finalItems.size())
                .put("meterCount", meterMatched)
                .put("photoCount", allMedia.size())
                .put("coordSystem", useGcj02 ? "GCJ-02" : "WGS-84");
    }

    private static int catPriority(String cat) {
        if ("issue".equals(cat)) return 5;
        if ("replace".equals(cat)) return 4;
        if ("pv".equals(cat)) return 3;
        if ("ev".equals(cat)) return 2;
        if ("three".equals(cat)) return 1;
        return 0;
    }

    // --- KML / KMZ Bidirectional Import (Account-first / Account-only / Asset-only) ---
    public synchronized JSONObject previewKmlImport(String databaseId, InputStream in, String fileName,
                                                    String matchMode, String sourceCoordSys,
                                                    boolean linkSameBox, boolean protectManual) throws Exception {
        requireReady();
        cn.tongshi.lookup.core.export.KmlImporter.ParseResult parsed =
                cn.tongshi.lookup.core.export.KmlImporter.parseStream(in, fileName);
        return matchKmlPoints(databaseId, parsed, fileName, matchMode, sourceCoordSys, linkSameBox, protectManual, false, "");
    }

    public synchronized JSONObject commitKmlImport(String databaseId, InputStream in, String fileName,
                                                   String matchMode, String sourceCoordSys,
                                                   boolean linkSameBox, boolean protectManual, String author) throws Exception {
        requireReady();
        cn.tongshi.lookup.core.export.KmlImporter.ParseResult parsed =
                cn.tongshi.lookup.core.export.KmlImporter.parseStream(in, fileName);
        return matchKmlPoints(databaseId, parsed, fileName, matchMode, sourceCoordSys, linkSameBox, protectManual, true, author);
    }

    private JSONObject matchKmlPoints(String databaseId,
                                      cn.tongshi.lookup.core.export.KmlImporter.ParseResult parsed,
                                      String fileName, String matchMode, String sourceCoordSys,
                                      boolean linkSameBox, boolean protectManual,
                                      boolean commit, String author) throws JSONException {
        String target = (databaseId == null || databaseId.trim().isEmpty()) ? activeId : databaseId.trim();
        String mode = matchMode == null || matchMode.trim().isEmpty() ? "account_then_asset" : matchMode.trim();
        boolean useGcj = "gcj02".equalsIgnoreCase(sourceCoordSys)
                || (("auto".equalsIgnoreCase(sourceCoordSys) || sourceCoordSys == null || sourceCoordSys.isEmpty())
                && "gcj02".equalsIgnoreCase(parsed.detectedCoordSys));

        final class RecLite {
            String account, asset, boxAsset, name;
            RecLite(String ac, String as, String bx, String nm) {
                this.account = ac; this.asset = as; this.boxAsset = bx; this.name = nm;
            }
        }
        Map<String, List<RecLite>> byAccount = new HashMap<>();
        Map<String, List<RecLite>> byAsset = new HashMap<>();
        Map<String, List<RecLite>> byBox = new HashMap<>();
        if (!target.isEmpty()) {
            try (Cursor c = db.rawQuery(
                    "SELECT account,asset,boxAsset,name FROM records WHERE dataset_id=?",
                    new String[]{target})) {
                while (c.moveToNext()) {
                    String ac = c.getString(0) == null ? "" : c.getString(0).trim();
                    String as = c.getString(1) == null ? "" : c.getString(1).trim();
                    String bx = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(c.getString(2));
                    String nm = c.getString(3) == null ? "" : c.getString(3).trim();
                    RecLite rl = new RecLite(ac, as, bx, nm);
                    if (!ac.isEmpty()) byAccount.computeIfAbsent(ac.toLowerCase(Locale.ROOT), k -> new ArrayList<>(1)).add(rl);
                    if (!as.isEmpty()) byAsset.computeIfAbsent(as.toLowerCase(Locale.ROOT), k -> new ArrayList<>(1)).add(rl);
                    if (!bx.isEmpty()) byBox.computeIfAbsent(bx.toLowerCase(Locale.ROOT), k -> new ArrayList<>(2)).add(rl);
                }
            }
        }

        Set<String> manualKeys = new HashSet<>();
        if (protectManual) {
            try (Cursor c = db.rawQuery("SELECT boxAsset,accuracy,COALESCE(source,'') FROM box_locations", null)) {
                while (c.moveToNext()) {
                    double acc = 0;
                    try { acc = Double.parseDouble(c.getString(1)); } catch (Exception ignored) {}
                    if (isManualCalibrated(c.getString(2), acc)) {
                        manualKeys.add(c.getString(0).trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
        }

        int matchedPts = 0, unmatchedPts = 0, protectedSkip = 0, photosImported = 0;
        Set<String> matchedAccts = new LinkedHashSet<>();
        Set<String> matchedBoxes = new LinkedHashSet<>();
        Set<String> importedPhotoKeys = new HashSet<>();
        JSONArray samples = new JSONArray();
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);
        long now = System.currentTimeMillis();

        if (commit) db.beginTransaction();
        try {
            SQLiteStatement locSt = commit ? db.compileStatement(
                    "INSERT OR REPLACE INTO box_locations(boxAsset,lat,lng,accuracy,label,updatedAt,author,source) VALUES(?,?,?,?,?,?,?,?)") : null;
            for (cn.tongshi.lookup.core.export.KmlImporter.ImportedPoint pt : parsed.points) {
                double wLat = pt.lat, wLng = pt.lng;
                if (useGcj) {
                    double[] wgs = CoordTransform.gcj02ToWgs84(pt.lat, pt.lng);
                    wLat = wgs[0];
                    wLng = wgs[1];
                }
                List<RecLite> hits = new ArrayList<>();
                String hitVia = "";
                Set<String> seenRec = new HashSet<>();

                if ("account_only".equals(mode) || "account_then_asset".equals(mode)) {
                    for (String tok : pt.accountTokens()) {
                        List<RecLite> m = byAccount.get(tok.toLowerCase(Locale.ROOT));
                        if (m != null) {
                            for (RecLite r : m) {
                                if (seenRec.add(r.account + "|" + r.asset)) hits.add(r);
                            }
                            if (hitVia.isEmpty()) hitVia = "户号";
                        }
                    }
                }
                if (hits.isEmpty() && ("asset_only".equals(mode) || "account_then_asset".equals(mode))) {
                    for (String tok : pt.assetTokens()) {
                        String lk = tok.toLowerCase(Locale.ROOT);
                        List<RecLite> m = byAsset.get(lk);
                        if (m != null) {
                            for (RecLite r : m) {
                                if (seenRec.add(r.account + "|" + r.asset)) hits.add(r);
                            }
                            if (hitVia.isEmpty()) hitVia = "资产号";
                        }
                        List<RecLite> mb = byBox.get(lk);
                        if (mb != null) {
                            for (RecLite r : mb) {
                                if (seenRec.add(r.account + "|" + r.asset)) hits.add(r);
                            }
                            if (hitVia.isEmpty()) hitVia = "表箱号";
                        }
                    }
                }

                if (hits.isEmpty()) {
                    unmatchedPts++;
                    continue;
                }
                matchedPts++;
                String lbl = pt.name == null ? "" : pt.name.trim();
                if (lbl.length() > 80) lbl = lbl.substring(0, 80);

                for (RecLite r : hits) {
                    String accKey = acctLocKey(r.account);
                    String boxKey = linkSameBox ? r.boxAsset : "";
                    boolean protAcc = protectManual && !accKey.isEmpty() && manualKeys.contains(accKey.toLowerCase(Locale.ROOT));
                    boolean protBox = protectManual && !boxKey.isEmpty() && manualKeys.contains(boxKey.toLowerCase(Locale.ROOT));
                    if (protAcc && (boxKey.isEmpty() || protBox)) {
                        protectedSkip++;
                        continue;
                    }
                    if (!accKey.isEmpty() && !protAcc) {
                        matchedAccts.add(r.account);
                        if (commit) {
                            db.delete("location_deletions", "boxAsset=? COLLATE NOCASE", new String[]{accKey});
                            locSt.clearBindings();
                            locSt.bindString(1, accKey);
                            locSt.bindString(2, String.valueOf(wLat));
                            locSt.bindString(3, String.valueOf(wLng));
                            locSt.bindString(4, "3.0");
                            locSt.bindString(5, lbl);
                            locSt.bindLong(6, now);
                            locSt.bindString(7, cleanAuthor);
                            locSt.bindString(8, "kml");
                            locSt.executeInsert();
                        }
                    }
                    if (!boxKey.isEmpty() && !protBox) {
                        matchedBoxes.add(boxKey);
                        if (commit) {
                            db.delete("location_deletions", "boxAsset=? COLLATE NOCASE", new String[]{boxKey});
                            locSt.clearBindings();
                            locSt.bindString(1, boxKey);
                            locSt.bindString(2, String.valueOf(wLat));
                            locSt.bindString(3, String.valueOf(wLng));
                            locSt.bindString(4, "3.0");
                            locSt.bindString(5, lbl);
                            locSt.bindLong(6, now);
                            locSt.bindString(7, cleanAuthor);
                            locSt.bindString(8, "kml");
                            locSt.executeInsert();
                        }
                    }
                    if (!commit && samples.length() < 15) {
                        samples.put(new JSONObject()
                                .put("pointName", lbl)
                                .put("name", r.name)
                                .put("account", r.account)
                                .put("asset", r.asset)
                                .put("hitVia", hitVia));
                    }
                    // Also import attached KMZ photos into empty box_photos slots (near + street)
                    if (parsed.mediaFiles != null && !parsed.mediaFiles.isEmpty()) {
                        String pTarget = !r.boxAsset.isEmpty() ? r.boxAsset : (!r.asset.isEmpty() ? ("meter:" + r.asset) : "");
                        if (!pTarget.isEmpty()) {
                            String exBoxRef = pt.extVal("boxPhoto").trim().toLowerCase(Locale.ROOT);
                            String exStRef = pt.extVal("streetPhoto").trim().toLowerCase(Locale.ROOT);
                            byte[] nearImg = !exBoxRef.isEmpty() ? parsed.mediaFiles.get(exBoxRef) : null;
                            byte[] stImg = !exStRef.isEmpty() ? parsed.mediaFiles.get(exStRef) : null;
                            if (nearImg == null && stImg == null && !pt.imageRefs.isEmpty()) {
                                for (String ref : pt.imageRefs) {
                                    byte[] img = parsed.mediaFiles.get(ref.toLowerCase(Locale.ROOT));
                                    if (img == null) continue;
                                    if (nearImg == null) nearImg = img;
                                    else if (stImg == null) { stImg = img; break; }
                                }
                            }
                            if (nearImg != null && importedPhotoKeys.add(pTarget.toLowerCase(Locale.ROOT))) {
                                if (!commit || saveImportedPhotoIfEmptyLocked(pTarget, nearImg, cleanAuthor, now)) photosImported++;
                            }
                            if (stImg != null && importedPhotoKeys.add((pTarget + ":street").toLowerCase(Locale.ROOT))) {
                                if (!commit || saveImportedPhotoIfEmptyLocked(pTarget + ":street", stImg, cleanAuthor, now)) photosImported++;
                            }
                        }
                    }
                }
            }
            if (locSt != null) locSt.close();
            if (commit) {
                db.setTransactionSuccessful();
                refreshLocatedKeysCacheLocked();
            }
        } finally {
            if (commit) db.endTransaction();
        }

        return new JSONObject()
                .put("fileName", fileName == null ? "" : fileName)
                .put("matchMode", mode)
                .put("sourceCoordSys", useGcj ? "GCJ-02" : "WGS-84")
                .put("detectedCoordSys", parsed.detectedCoordSys)
                .put("totalRawPoints", parsed.totalRawPoints)
                .put("uniquePoints", parsed.points.size())
                .put("duplicatesRemoved", parsed.duplicatesRemoved)
                .put("matchedPoints", matchedPts)
                .put("matchedUsers", matchedAccts.size())
                .put("matchedBoxes", matchedBoxes.size())
                .put("unmatchedPoints", unmatchedPts)
                .put("protectedSkipped", protectedSkip)
                .put("photosImported", photosImported)
                .put("committed", commit)
                .put("samples", samples);
    }

    private boolean saveImportedPhotoIfEmptyLocked(String photoKey, byte[] jpegBytes, String author, long now) {
        if (photoKey == null || photoKey.isEmpty() || jpegBytes == null || jpegBytes.length < 64) return false;
        try (Cursor c = db.rawQuery("SELECT sha1 FROM box_photos WHERE boxAsset=? COLLATE NOCASE LIMIT 1", new String[]{photoKey})) {
            if (c.moveToFirst() && c.getString(0) != null && !c.getString(0).trim().isEmpty()) {
                return false;
            }
        } catch (Exception ignored) {}
        try {
            String sha1 = cn.tongshi.lookup.core.media.MediaStoreManager.sha1Hex(jpegBytes);
            String marker = cn.tongshi.lookup.core.media.MediaStoreManager.saveBytes(context, sha1, jpegBytes);
            try (SQLiteStatement st = db.compileStatement(
                    "INSERT OR REPLACE INTO box_photos(boxAsset,sha1,jpeg_b64,updatedAt,author) VALUES(?,?,?,?,?)")) {
                st.bindString(1, photoKey);
                st.bindString(2, sha1);
                st.bindString(3, marker);
                st.bindLong(4, now);
                st.bindString(5, author == null ? "" : author);
                st.executeInsert();
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Looks up a single meter asset (or account fallback) in active dataset for survey auto-match. */
    public synchronized JSONObject findMeterForSurvey(String assetOrCode) throws JSONException {
        requireReady();
        String code = assetOrCode == null ? "" : assetOrCode.trim();
        if (code.isEmpty() || activeId.isEmpty()) return null;
        String[] headers = loadDatasetHeaders(activeId);
        try (Cursor c = db.rawQuery(
                "SELECT id,account,name,asset,area,boxAsset,raw FROM records WHERE dataset_id=? AND (asset=? COLLATE NOCASE OR account=? COLLATE NOCASE) LIMIT 1",
                new String[]{activeId, code, code})) {
            if (!c.moveToFirst()) return null;
            String voltage = cn.tongshi.lookup.core.repo.MeterCategoryRules.extractVoltageLevel(headers, parseRawValues(c.getString(6)));
            return new JSONObject()
                    .put("recordId", c.getLong(0))
                    .put("account", c.getString(1))
                    .put("name", c.getString(2))
                    .put("asset", c.getString(3))
                    .put("area", c.getString(4))
                    .put("boxAsset", cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(c.getString(5)))
                    .put("voltage", voltage);
        }
    }

    public synchronized int[] findBoxRowColIndices(String datasetId) {
        requireReady();
        String[] h = loadDatasetHeaders(datasetId);
        List<String> list = java.util.Arrays.asList(h);
        return new int[]{
                CsvParser.findBoxAssetColumn(list),
                CsvParser.findBoxRowColumn(list),
                CsvParser.findBoxColumnColumn(list)
        };
    }

    /** Saves a location key while protecting any existing manual (±1m) calibration unless incoming is also manual. */
    public synchronized boolean saveBoxLocationRespectingManual(
            String key, double lat, double lng, double accuracy, String label, String author, String source)
            throws JSONException {
        requireReady();
        String k = key == null ? "" : key.trim();
        if (k.isEmpty()) return false;
        JSONObject ex = getBoxLocation(k);
        if (ex != null) {
            boolean exManual = isManualCalibrated(ex.optString("source", ""), ex.optDouble("accuracy", 0));
            boolean inManual = isManualCalibrated(source, accuracy);
            if (exManual && !inManual) return false;
        }
        saveBoxLocation(k, lat, lng, accuracy, label, author, source);
        return true;
    }

    public synchronized String getActiveDatasetIdSafe() {
        requireReady();
        return activeId == null ? "" : activeId;
    }

    public synchronized void bumpActiveIndexAfterSurveyWriteBack() {
        if (activeId == null || activeId.isEmpty()) return;
        bumpIndexRev(activeId);
        advancedCacheKey = "";
        refreshActiveOverlaysLocked(activeId);
        scheduleCopyOnWriteIndexRebuild(activeId);
    }

    /** Looks up all existing meters belonging to a boxAsset in active DB for 1-tap survey prefill. */
    public synchronized JSONArray findBoxMetersForSurvey(String boxAsset) throws JSONException {
        requireReady();
        JSONArray out = new JSONArray();
        String key = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(boxAsset);
        if (key.isEmpty() || activeId.isEmpty()) return out;
        String[] headers = loadDatasetHeaders(activeId);
        try (Cursor c = db.rawQuery(
                "SELECT id,account,name,asset,area,boxRow,boxColumn,raw FROM records "
                        + "WHERE dataset_id=? AND boxAsset=? COLLATE NOCASE ORDER BY CAST(boxRow AS INTEGER) ASC, CAST(boxColumn AS INTEGER) ASC, id ASC",
                new String[]{activeId, key})) {
            while (c.moveToNext()) {
                String volt = cn.tongshi.lookup.core.repo.MeterCategoryRules.extractVoltageLevel(headers, parseRawValues(c.getString(7)));
                out.put(new JSONObject()
                        .put("recordId", c.getLong(0))
                        .put("account", c.getString(1))
                        .put("name", c.getString(2))
                        .put("asset", c.getString(3))
                        .put("area", c.getString(4))
                        .put("boxRow", c.getString(5))
                        .put("boxColumn", c.getString(6))
                        .put("voltage", volt));
            }
        }
        return out;
    }

    /** Lists distinct areas in active DB (with meter counts) for binding a survey project to check missing meters. */
    public synchronized JSONArray listMainDbAreasForSurvey(String query) throws JSONException {
        requireReady();
        JSONArray out = new JSONArray();
        if (activeId.isEmpty()) return out;
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        Map<String, Integer> counts = new LinkedHashMap<>();
        try (Cursor c = db.rawQuery(
                "SELECT CASE WHEN TRIM(standardArea)<>'' THEN TRIM(standardArea) ELSE TRIM(area) END AS a, COUNT(*) "
                        + "FROM records WHERE dataset_id=? GROUP BY a ORDER BY COUNT(*) DESC",
                new String[]{activeId})) {
            while (c.moveToNext()) {
                String a = c.getString(0);
                if (a == null || a.trim().isEmpty() || cn.tongshi.lookup.core.repo.BoxAssetSanitizer.isPlaceholder(a)) continue;
                if (!q.isEmpty() && !a.toLowerCase(Locale.ROOT).contains(q)) continue;
                counts.put(a.trim(), c.getInt(1));
                if (counts.size() >= 150) break;
            }
        }
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            out.put(new JSONObject().put("area", e.getKey()).put("count", e.getValue()));
        }
        return out;
    }

    /** Queries all active-DB records belonging to the bound area for live missing-meter audit. */
    public synchronized JSONArray listAreaRecordsForSurvey(String areaName) throws JSONException {
        requireReady();
        JSONArray out = new JSONArray();
        String a = areaName == null ? "" : areaName.trim();
        if (a.isEmpty() || activeId.isEmpty()) return out;
        try (Cursor c = db.rawQuery(
                "SELECT id,account,name,asset,phone,boxAsset,address,area,standardArea FROM records "
                        + "WHERE dataset_id=? AND (TRIM(standardArea)=? COLLATE NOCASE OR TRIM(area)=? COLLATE NOCASE) "
                        + "ORDER BY boxAsset ASC, id ASC",
                new String[]{activeId, a, a})) {
            while (c.moveToNext()) {
                String ast = c.getString(3) == null ? "" : c.getString(3).trim();
                out.put(new JSONObject()
                        .put("id", c.getLong(0))
                        .put("account", c.getString(1) == null ? "" : c.getString(1).trim())
                        .put("name", c.getString(2) == null ? "" : c.getString(2).trim())
                        .put("asset", ast)
                        .put("assetTail", ast.length() > 5 ? ast.substring(ast.length() - 5) : ast)
                        .put("phone", c.getString(4) == null ? "" : c.getString(4).trim())
                        .put("boxAsset", cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(c.getString(5)))
                        .put("address", cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(c.getString(6))));
            }
        }
        return out;
    }

    /** Saves survey-imported photo bytes (used by .tssurvey.zip team merge) via unified disk MediaStoreManager. */
    public synchronized boolean saveSurveyPhotoBytesIfEmpty(String key, byte[] jpeg, String author) {
        requireReady();
        if (key == null || key.trim().isEmpty() || jpeg == null || jpeg.length < 64) return false;
        return saveImportedPhotoIfEmptyLocked(key.trim(), jpeg, author == null ? "" : author.trim(), System.currentTimeMillis());
    }

    SQLiteDatabase rawDbForSyncLocked() {
        requireReady();
        return db;
    }

    static String sha1Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(bytes);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b & 255));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
