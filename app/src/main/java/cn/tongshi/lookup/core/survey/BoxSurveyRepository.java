package cn.tongshi.lookup.core.survey;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;

import cn.tongshi.lookup.DataStore;
import cn.tongshi.lookup.core.export.KmlExporter;
import cn.tongshi.lookup.core.repo.BoxAssetSanitizer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Repository for the New District Meter Box Ledger Collection tool ("新台区表箱建档").
 * Supports:
 * - Zero-database blind barcode scanning (save raw 22-digit meter assets first)
 * - Preset specs (1/2/4/6/8/9/12 single-phase, 1/2/4 three-phase, or custom R×C)
 * - Automatic vacancy calculation (total - installed - disabled = vacant)
 * - Visual R×C slot grid (tap slot to scan, swap 2 slots, mark disabled/fault slot)
 * - Post-import batch rematch against active database (`survey.rematchDb`)
 * - 3 outputs: Excel UTF-8 BOM CSV, vacancy-colored Ovital KML/KMZ, and 1-click write-back to main DB.
 */
public final class BoxSurveyRepository {
    private final DataStore store;

    public BoxSurveyRepository(DataStore store) {
        this.store = store;
    }

    private SQLiteDatabase db() {
        try {
            java.lang.reflect.Method m = DataStore.class.getDeclaredMethod("rawDbForSyncLocked");
            m.setAccessible(true);
            return (SQLiteDatabase) m.invoke(store);
        } catch (Exception e) {
            throw new IllegalStateException("无法访问建档数据库", e);
        }
    }

    private static final long TRASH_TTL_MS = 7L * 24L * 3600L * 1000L;

    private void purgeExpiredTrashedProjectsLocked(SQLiteDatabase d) {
        long cutoff = System.currentTimeMillis() - TRASH_TTL_MS;
        List<String> expired = new ArrayList<>();
        try (Cursor c = d.rawQuery("SELECT id FROM survey_projects WHERE COALESCE(deletedAt,0)>0 AND deletedAt<?",
                new String[]{String.valueOf(cutoff)})) {
            while (c.moveToNext()) expired.add(c.getString(0));
        } catch (Exception ignored) {}
        for (String pid : expired) {
            try { deleteProject(pid); } catch (Exception ignored) {}
        }
    }

    public synchronized JSONArray listProjects() throws JSONException {
        SQLiteDatabase d = db();
        purgeExpiredTrashedProjectsLocked(d);
        JSONArray out = new JSONArray();
        try (Cursor c = d.rawQuery(
                "SELECT id,name,areaName,note,createdAt,updatedAt FROM survey_projects WHERE COALESCE(deletedAt,0)=0 ORDER BY updatedAt DESC", null)) {
            while (c.moveToNext()) {
                String pid = c.getString(0);
                int boxCount = 0, totalSlots = 0, installed = 0, disabled = 0, unmatched = 0;
                try (Cursor bc = d.rawQuery("SELECT SUM(totalSlots),COUNT(*) FROM survey_boxes WHERE project_id=?", new String[]{pid})) {
                    if (bc.moveToFirst()) {
                        totalSlots = bc.getInt(0);
                        boxCount = bc.getInt(1);
                    }
                }
                try (Cursor sc = d.rawQuery(
                        "SELECT state,matchedDb,COUNT(*) FROM survey_slots WHERE project_id=? GROUP BY state,matchedDb",
                        new String[]{pid})) {
                    while (sc.moveToNext()) {
                        String st = sc.getString(0);
                        int matched = sc.getInt(1);
                        int cnt = sc.getInt(2);
                        if ("meter".equals(st)) {
                            installed += cnt;
                            if (matched == 0) unmatched += cnt;
                        } else if ("disabled".equals(st)) {
                            disabled += cnt;
                        }
                    }
                }
                out.put(new JSONObject()
                        .put("id", pid)
                        .put("name", c.getString(1))
                        .put("areaName", c.getString(2))
                        .put("note", c.getString(3))
                        .put("createdAt", c.getLong(4))
                        .put("updatedAt", c.getLong(5))
                        .put("boxCount", boxCount)
                        .put("totalSlots", totalSlots)
                        .put("meterCount", installed)
                        .put("disabledCount", disabled)
                        .put("vacantCount", Math.max(0, totalSlots - installed - disabled))
                        .put("unmatchedCount", unmatched));
            }
        }
        return out;
    }

    public synchronized JSONObject saveProject(JSONObject params) throws JSONException {
        SQLiteDatabase d = db();
        String id = params.optString("id", "").trim();
        String name = params.optString("name", "").trim();
        if (name.isEmpty()) throw new IllegalArgumentException("请输入新台区名称");
        String areaName = params.optString("areaName", name).trim();
        String note = params.optString("note", "").trim();
        long now = System.currentTimeMillis();
        if (id.isEmpty()) {
            id = "sv-" + UUID.randomUUID().toString().substring(0, 8);
            try (SQLiteStatement st = d.compileStatement(
                    "INSERT INTO survey_projects(id,name,areaName,note,createdAt,updatedAt) VALUES(?,?,?,?,?,?)")) {
                st.bindString(1, id);
                st.bindString(2, name);
                st.bindString(3, areaName);
                st.bindString(4, note);
                st.bindLong(5, now);
                st.bindLong(6, now);
                st.executeInsert();
            }
        } else {
            try (SQLiteStatement st = d.compileStatement(
                    "UPDATE survey_projects SET name=?,areaName=?,note=?,updatedAt=? WHERE id=?")) {
                st.bindString(1, name);
                st.bindString(2, areaName);
                st.bindString(3, note);
                st.bindLong(4, now);
                st.bindString(5, id);
                st.executeUpdateDelete();
            }
        }
        return getProject(id);
    }

    public synchronized JSONArray listTrashedProjects() throws JSONException {
        SQLiteDatabase d = db();
        purgeExpiredTrashedProjectsLocked(d);
        JSONArray out = new JSONArray();
        long now = System.currentTimeMillis();
        try (Cursor c = d.rawQuery(
                "SELECT id,name,areaName,deletedAt FROM survey_projects WHERE COALESCE(deletedAt,0)>0 ORDER BY deletedAt DESC", null)) {
            while (c.moveToNext()) {
                String pid = c.getString(0);
                long delAt = c.getLong(3);
                int boxCount = 0, meterCount = 0;
                try (Cursor bc = d.rawQuery("SELECT COUNT(*) FROM survey_boxes WHERE project_id=?", new String[]{pid})) {
                    if (bc.moveToFirst()) boxCount = bc.getInt(0);
                }
                try (Cursor sc = d.rawQuery("SELECT COUNT(*) FROM survey_slots WHERE project_id=? AND state='meter'", new String[]{pid})) {
                    if (sc.moveToFirst()) meterCount = sc.getInt(0);
                }
                long remMs = Math.max(0L, (delAt + TRASH_TTL_MS) - now);
                int daysLeft = Math.max(1, (int) Math.ceil(remMs / (24.0 * 3600.0 * 1000.0)));
                out.put(new JSONObject()
                        .put("id", pid)
                        .put("name", c.getString(1))
                        .put("areaName", c.getString(2))
                        .put("deletedAt", delAt)
                        .put("daysLeft", daysLeft)
                        .put("boxCount", boxCount)
                        .put("meterCount", meterCount));
            }
        }
        return out;
    }

    public synchronized JSONObject trashProject(String projectId) throws JSONException {
        SQLiteDatabase d = db();
        if (projectId == null || projectId.trim().isEmpty()) return new JSONObject().put("ok", false);
        long now = System.currentTimeMillis();
        try (SQLiteStatement st = d.compileStatement("UPDATE survey_projects SET deletedAt=?,updatedAt=? WHERE id=?")) {
            st.bindLong(1, now);
            st.bindLong(2, now);
            st.bindString(3, projectId.trim());
            st.executeUpdateDelete();
        }
        return new JSONObject().put("ok", true).put("deletedAt", now);
    }

    public synchronized JSONObject restoreProject(String projectId) throws JSONException {
        SQLiteDatabase d = db();
        if (projectId == null || projectId.trim().isEmpty()) return new JSONObject().put("ok", false);
        long now = System.currentTimeMillis();
        try (SQLiteStatement st = d.compileStatement("UPDATE survey_projects SET deletedAt=0,updatedAt=? WHERE id=?")) {
            st.bindLong(1, now);
            st.bindString(2, projectId.trim());
            st.executeUpdateDelete();
        }
        return new JSONObject().put("ok", true);
    }

    public synchronized JSONObject clearBoxSlots(String boxId) throws JSONException {
        SQLiteDatabase d = db();
        String pid = "";
        try (Cursor c = d.rawQuery("SELECT project_id FROM survey_boxes WHERE id=?", new String[]{boxId})) {
            if (c.moveToFirst()) pid = c.getString(0);
        }
        long now = System.currentTimeMillis();
        d.beginTransaction();
        try {
            d.delete("survey_slots", "box_id=?", new String[]{boxId});
            try (SQLiteStatement tb = d.compileStatement("UPDATE survey_boxes SET updatedAt=? WHERE id=?")) {
                tb.bindLong(1, now);
                tb.bindString(2, boxId);
                tb.executeUpdateDelete();
            }
            if (!pid.isEmpty()) touchProject(d, pid, now);
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        return getBox(boxId);
    }

    public synchronized JSONObject deleteProject(String projectId) throws JSONException {
        SQLiteDatabase d = db();
        if (projectId == null || projectId.trim().isEmpty()) return new JSONObject().put("ok", false);
        String pid = projectId.trim();
        List<String> boxIds = new ArrayList<>();
        try (Cursor c = d.rawQuery("SELECT id FROM survey_boxes WHERE project_id=?", new String[]{pid})) {
            while (c.moveToNext()) boxIds.add(c.getString(0));
        }
        d.beginTransaction();
        try {
            d.delete("survey_slots", "project_id=?", new String[]{pid});
            d.delete("survey_boxes", "project_id=?", new String[]{pid});
            d.delete("survey_projects", "id=?", new String[]{pid});
            for (String bid : boxIds) {
                d.delete("box_photos", "boxAsset=? COLLATE NOCASE OR boxAsset=? COLLATE NOCASE",
                        new String[]{"survey:" + bid, "survey:" + bid + ":street"});
            }
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        return new JSONObject().put("ok", true);
    }

    public synchronized JSONObject getProject(String projectId) throws JSONException {
        SQLiteDatabase d = db();
        JSONObject proj = new JSONObject();
        try (Cursor c = d.rawQuery(
                "SELECT id,name,areaName,note,createdAt,updatedAt FROM survey_projects WHERE id=?",
                new String[]{projectId})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException("未找到该建档台区");
            proj.put("id", c.getString(0))
                    .put("name", c.getString(1))
                    .put("areaName", c.getString(2))
                    .put("note", c.getString(3))
                    .put("createdAt", c.getLong(4))
                    .put("updatedAt", c.getLong(5));
        }

        Map<String, String> photoShaMap = new java.util.HashMap<>();
        try (Cursor pc = d.rawQuery("SELECT boxAsset,sha1 FROM box_photos WHERE boxAsset LIKE 'survey:%' AND sha1<>''", null)) {
            while (pc.moveToNext()) photoShaMap.put(pc.getString(0), pc.getString(1));
        } catch (Exception ignored) {}

        JSONArray boxes = new JSONArray();
        int totalBoxes = 0, vacancyBoxes = 0, fullBoxes = 0;
        int totalSlots = 0, installedMeters = 0, disabledSlots = 0, matchedMeters = 0, unmatchedMeters = 0;

        try (Cursor c = d.rawQuery(
                "SELECT id,boxNo,specLabel,totalSlots,gridRows,gridCols,lat,lng,accuracy,locSource,locLabel,remark,updatedAt "
                        + "FROM survey_boxes WHERE project_id=? ORDER BY updatedAt DESC",
                new String[]{projectId})) {
            while (c.moveToNext()) {
                totalBoxes++;
                String bid = c.getString(0);
                int tSlots = Math.max(1, c.getInt(3));
                int maxSlotIdx = tSlots;
                int inst = 0, dis = 0, mtd = 0, unm = 0;
                List<String> previewNames = new ArrayList<>();
                try (Cursor sc = d.rawQuery(
                        "SELECT state,asset,custName,matchedDb,slotIndex FROM survey_slots WHERE box_id=? ORDER BY slotIndex ASC",
                        new String[]{bid})) {
                    while (sc.moveToNext()) {
                        int sIdx = sc.getInt(4);
                        if (sIdx > maxSlotIdx) maxSlotIdx = sIdx;
                        String st = sc.getString(0);
                        if ("meter".equals(st)) {
                            inst++;
                            if (sc.getInt(3) > 0) mtd++; else unm++;
                            if (previewNames.size() < 4) {
                                String cn = sc.getString(2);
                                String as = sc.getString(1);
                                String tail = as.length() > 4 ? as.substring(as.length() - 4) : as;
                                previewNames.add((cn == null || cn.isEmpty()) ? ("尾" + tail) : cn);
                            }
                        } else if ("disabled".equals(st)) {
                            dis++;
                        }
                    }
                }
                tSlots = Math.max(tSlots, maxSlotIdx);
                int vac = Math.max(0, tSlots - inst - dis);
                totalSlots += tSlots;
                installedMeters += inst;
                disabledSlots += dis;
                matchedMeters += mtd;
                unmatchedMeters += unm;
                if (vac > 0) vacancyBoxes++; else fullBoxes++;
                double lat = c.getDouble(6), lng = c.getDouble(7);
                String boxSha = photoShaMap.getOrDefault("survey:" + bid, "");
                String streetSha = photoShaMap.getOrDefault("survey:" + bid + ":street", "");
                boxes.put(new JSONObject()
                        .put("id", bid)
                        .put("projectId", projectId)
                        .put("boxNo", c.getString(1))
                        .put("specLabel", c.getString(2))
                        .put("totalSlots", tSlots)
                        .put("gridRows", Math.max(1, c.getInt(4)))
                        .put("gridCols", Math.max(1, c.getInt(5)))
                        .put("lat", lat)
                        .put("lng", lng)
                        .put("accuracy", c.getDouble(8))
                        .put("locSource", c.getString(9))
                        .put("locLabel", c.getString(10))
                        .put("hasGps", Math.abs(lat) > 0.0001 || Math.abs(lng) > 0.0001)
                        .put("hasPhoto", !boxSha.isEmpty())
                        .put("photoSha1", boxSha)
                        .put("hasStreetPhoto", !streetSha.isEmpty())
                        .put("streetPhotoSha1", streetSha)
                        .put("remark", c.getString(11))
                        .put("updatedAt", c.getLong(12))
                        .put("installedCount", inst)
                        .put("disabledCount", dis)
                        .put("vacantCount", vac)
                        .put("matchedCount", mtd)
                        .put("unmatchedCount", unm)
                        .put("preview", String.join("、", previewNames)));
            }
        }
        proj.put("totalBoxes", totalBoxes)
                .put("vacancyBoxes", vacancyBoxes)
                .put("fullBoxes", fullBoxes)
                .put("totalSlots", totalSlots)
                .put("installedMeters", installedMeters)
                .put("disabledSlots", disabledSlots)
                .put("vacantSlots", Math.max(0, totalSlots - installedMeters - disabledSlots))
                .put("matchedMeters", matchedMeters)
                .put("unmatchedMeters", unmatchedMeters)
                .put("boxes", boxes);
        return proj;
    }

    public synchronized JSONObject saveBox(JSONObject params) throws JSONException {
        SQLiteDatabase d = db();
        String projectId = params.optString("projectId", "").trim();
        if (projectId.isEmpty()) throw new IllegalArgumentException("缺少台区项目 ID");
        String id = params.optString("id", "").trim();
        String boxNo = params.optString("boxNo", "").trim();
        int totalSlots = Math.max(1, params.optInt("totalSlots", 6));
        int gridRows = Math.max(1, params.optInt("gridRows", 3));
        int gridCols = Math.max(1, params.optInt("gridCols", 2));
        if (gridRows * gridCols < totalSlots) {
            gridRows = (totalSlots + gridCols - 1) / gridCols;
        }
        String specLabel = params.optString("specLabel", totalSlots + "位(" + gridRows + "×" + gridCols + ")").trim();
        double lat = params.optDouble("lat", 0);
        double lng = params.optDouble("lng", 0);
        double acc = params.optDouble("accuracy", 0);
        String locSource = params.optString("locSource", "").trim();
        String locLabel = params.optString("locLabel", "").trim();
        String remark = params.optString("remark", "").trim();
        long now = System.currentTimeMillis();

        if (id.isEmpty()) {
            if (boxNo.isEmpty()) {
                int cnt = 0;
                try (Cursor c = d.rawQuery("SELECT COUNT(*) FROM survey_boxes WHERE project_id=?", new String[]{projectId})) {
                    if (c.moveToFirst()) cnt = c.getInt(0);
                }
                boxNo = String.format(Locale.ROOT, "箱-%02d", cnt + 1);
            }
            id = "bx-" + UUID.randomUUID().toString().substring(0, 8);
            try (SQLiteStatement st = d.compileStatement(
                    "INSERT INTO survey_boxes(id,project_id,boxNo,specLabel,totalSlots,gridRows,gridCols,lat,lng,accuracy,locSource,locLabel,remark,createdAt,updatedAt) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                st.bindString(1, id);
                st.bindString(2, projectId);
                st.bindString(3, boxNo);
                st.bindString(4, specLabel);
                st.bindLong(5, totalSlots);
                st.bindLong(6, gridRows);
                st.bindLong(7, gridCols);
                st.bindDouble(8, lat);
                st.bindDouble(9, lng);
                st.bindDouble(10, acc);
                st.bindString(11, locSource);
                st.bindString(12, locLabel);
                st.bindString(13, remark);
                st.bindLong(14, now);
                st.bindLong(15, now);
                st.executeInsert();
            }
        } else {
            if (boxNo.isEmpty()) boxNo = "未命名表箱";
            // Never shrink totalSlots below highest occupied slot index
            int maxOccupied = 0;
            try (Cursor mc = d.rawQuery("SELECT MAX(slotIndex) FROM survey_slots WHERE box_id=? AND state IN ('meter','disabled')", new String[]{id})) {
                if (mc.moveToFirst()) maxOccupied = mc.getInt(0);
            }
            if (maxOccupied > totalSlots) {
                totalSlots = maxOccupied;
                gridRows = Math.max(gridRows, (totalSlots + gridCols - 1) / gridCols);
                specLabel = totalSlots + "位(" + gridRows + "×" + gridCols + ")";
            }
            // Only overwrite GPS if provided (non-zero) or explicitly flagged clearGps
            boolean hasIncomingGps = params.has("lat") && params.has("lng")
                    && (Math.abs(lat) > 0.0001 || Math.abs(lng) > 0.0001 || params.optBoolean("clearGps", false));
            if (hasIncomingGps) {
                try (SQLiteStatement st = d.compileStatement(
                        "UPDATE survey_boxes SET boxNo=?,specLabel=?,totalSlots=?,gridRows=?,gridCols=?,lat=?,lng=?,accuracy=?,locSource=?,locLabel=?,remark=?,updatedAt=? WHERE id=?")) {
                    st.bindString(1, boxNo);
                    st.bindString(2, specLabel);
                    st.bindLong(3, totalSlots);
                    st.bindLong(4, gridRows);
                    st.bindLong(5, gridCols);
                    st.bindDouble(6, lat);
                    st.bindDouble(7, lng);
                    st.bindDouble(8, acc);
                    st.bindString(9, locSource);
                    st.bindString(10, locLabel);
                    st.bindString(11, remark);
                    st.bindLong(12, now);
                    st.bindString(13, id);
                    st.executeUpdateDelete();
                }
            } else {
                try (SQLiteStatement st = d.compileStatement(
                        "UPDATE survey_boxes SET boxNo=?,specLabel=?,totalSlots=?,gridRows=?,gridCols=?,remark=?,updatedAt=? WHERE id=?")) {
                    st.bindString(1, boxNo);
                    st.bindString(2, specLabel);
                    st.bindLong(3, totalSlots);
                    st.bindLong(4, gridRows);
                    st.bindLong(5, gridCols);
                    st.bindString(6, remark);
                    st.bindLong(7, now);
                    st.bindString(8, id);
                    st.executeUpdateDelete();
                }
            }
            // Recompute rowNo/colNo for existing slots if gridCols changed
            recomputeSlotRowCols(d, id, gridCols);
        }
        touchProject(d, projectId, now);
        return getBox(id);
    }

    public synchronized JSONObject deleteBox(String boxId) throws JSONException {
        SQLiteDatabase d = db();
        String pid = "";
        try (Cursor c = d.rawQuery("SELECT project_id FROM survey_boxes WHERE id=?", new String[]{boxId})) {
            if (c.moveToFirst()) pid = c.getString(0);
        }
        d.beginTransaction();
        try {
            d.delete("survey_slots", "box_id=?", new String[]{boxId});
            d.delete("survey_boxes", "id=?", new String[]{boxId});
            d.delete("box_photos", "boxAsset=? COLLATE NOCASE OR boxAsset=? COLLATE NOCASE",
                    new String[]{"survey:" + boxId, "survey:" + boxId + ":street"});
            if (!pid.isEmpty()) touchProject(d, pid, System.currentTimeMillis());
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        return new JSONObject().put("ok", true);
    }

    public synchronized JSONObject getBox(String boxId) throws JSONException {
        SQLiteDatabase d = db();
        JSONObject box = new JSONObject();
        int totalSlots, gridRows, gridCols;
        String projectId;
        try (Cursor c = d.rawQuery(
                "SELECT id,project_id,boxNo,specLabel,totalSlots,gridRows,gridCols,lat,lng,accuracy,locSource,locLabel,remark,updatedAt "
                        + "FROM survey_boxes WHERE id=?", new String[]{boxId})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException("未找到该表箱");
            projectId = c.getString(1);
            totalSlots = Math.max(1, c.getInt(4));
            gridRows = Math.max(1, c.getInt(5));
            gridCols = Math.max(1, c.getInt(6));
            double lat = c.getDouble(7), lng = c.getDouble(8);
            box.put("id", c.getString(0))
                    .put("projectId", projectId)
                    .put("boxNo", c.getString(2))
                    .put("specLabel", c.getString(3))
                    .put("totalSlots", totalSlots)
                    .put("gridRows", gridRows)
                    .put("gridCols", gridCols)
                    .put("lat", lat)
                    .put("lng", lng)
                    .put("accuracy", c.getDouble(9))
                    .put("locSource", c.getString(10))
                    .put("locLabel", c.getString(11))
                    .put("hasGps", Math.abs(lat) > 0.0001 || Math.abs(lng) > 0.0001)
                    .put("remark", c.getString(12))
                    .put("updatedAt", c.getLong(13));
        }
        String photoSha = "", streetSha = "";
        try (Cursor pc = d.rawQuery("SELECT boxAsset,sha1 FROM box_photos WHERE (boxAsset=? COLLATE NOCASE OR boxAsset=? COLLATE NOCASE) AND sha1<>''",
                new String[]{"survey:" + boxId, "survey:" + boxId + ":street"})) {
            while (pc.moveToNext()) {
                String k = pc.getString(0);
                if (k != null && k.toLowerCase(Locale.ROOT).endsWith(":street")) streetSha = pc.getString(1);
                else photoSha = pc.getString(1);
            }
        } catch (Exception ignored) {}
        box.put("hasPhoto", !photoSha.isEmpty())
                .put("photoSha1", photoSha)
                .put("hasStreetPhoto", !streetSha.isEmpty())
                .put("streetPhotoSha1", streetSha);

        Map<Integer, JSONObject> slotMap = new LinkedHashMap<>();
        int maxIdx = totalSlots;
        int installed = 0, disabled = 0, unmatched = 0;
        try (Cursor sc = d.rawQuery(
                "SELECT slotIndex,rowNo,colNo,state,asset,account,custName,voltage,matchedDb,slotNote "
                        + "FROM survey_slots WHERE box_id=? ORDER BY slotIndex ASC", new String[]{boxId})) {
            while (sc.moveToNext()) {
                int idx = sc.getInt(0);
                if (idx > maxIdx) maxIdx = idx;
                String st = sc.getString(3);
                int mtd = sc.getInt(8);
                if ("meter".equals(st)) {
                    installed++;
                    if (mtd == 0) unmatched++;
                } else if ("disabled".equals(st)) {
                    disabled++;
                }
                slotMap.put(idx, new JSONObject()
                        .put("slotIndex", idx)
                        .put("rowNo", ((idx - 1) / gridCols) + 1)
                        .put("colNo", ((idx - 1) % gridCols) + 1)
                        .put("state", st)
                        .put("asset", sc.getString(4))
                        .put("account", sc.getString(5))
                        .put("custName", sc.getString(6))
                        .put("voltage", sc.getString(7))
                        .put("matchedDb", mtd > 0)
                        .put("slotNote", sc.getString(9)));
            }
        }
        JSONArray slots = new JSONArray();
        for (int i = 1; i <= maxIdx; i++) {
            JSONObject existing = slotMap.get(i);
            if (existing != null) slots.put(existing);
            else slots.put(new JSONObject()
                    .put("slotIndex", i)
                    .put("rowNo", ((i - 1) / gridCols) + 1)
                    .put("colNo", ((i - 1) % gridCols) + 1)
                    .put("state", "empty")
                    .put("asset", "")
                    .put("account", "")
                    .put("custName", "")
                    .put("voltage", "")
                    .put("matchedDb", false)
                    .put("slotNote", ""));
        }
        box.put("installedCount", installed)
                .put("disabledCount", disabled)
                .put("vacantCount", Math.max(0, maxIdx - installed - disabled))
                .put("unmatchedCount", unmatched)
                .put("slots", slots);
        return box;
    }

    public synchronized JSONObject scanOrAddMeters(JSONObject params) throws JSONException {
        SQLiteDatabase d = db();
        String projectId = params.optString("projectId", "").trim();
        String boxId = params.optString("boxId", "").trim();
        int targetSlot = params.optInt("targetSlotIndex", 0);
        JSONArray codes = params.optJSONArray("barcodes");
        if (codes == null || codes.length() == 0) {
            return new JSONObject().put("added", 0).put("box", getBox(boxId));
        }

        int totalSlots = 6, gridRows = 2, gridCols = 3;
        try (Cursor bc = d.rawQuery("SELECT totalSlots,gridRows,gridCols FROM survey_boxes WHERE id=?", new String[]{boxId})) {
            if (!bc.moveToFirst()) throw new IllegalArgumentException("未找到该表箱");
            totalSlots = Math.max(1, bc.getInt(0));
            gridRows = Math.max(1, bc.getInt(1));
            gridCols = Math.max(1, bc.getInt(2));
        }

        Set<Integer> occupied = new HashSet<>();
        try (Cursor sc = d.rawQuery("SELECT slotIndex FROM survey_slots WHERE box_id=? AND state IN ('meter','disabled')", new String[]{boxId})) {
            while (sc.moveToNext()) occupied.add(sc.getInt(0));
        }

        int added = 0, matched = 0, dupSkipped = 0;
        List<String> dupInOtherBox = new ArrayList<>();
        long now = System.currentTimeMillis();

        d.beginTransaction();
        try (SQLiteStatement ins = d.compileStatement(
                "INSERT OR REPLACE INTO survey_slots(box_id,project_id,slotIndex,rowNo,colNo,state,asset,account,custName,voltage,matchedDb,slotNote,updatedAt) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            for (int i = 0; i < codes.length(); i++) {
                String code = codes.optString(i, "").trim();
                if (code.isEmpty()) continue;

                // Duplicate check within project
                String dupBoxNo = "";
                try (Cursor dc = d.rawQuery(
                        "SELECT b.boxNo,s.box_id FROM survey_slots s JOIN survey_boxes b ON b.id=s.box_id "
                                + "WHERE s.project_id=? AND s.state='meter' AND s.asset=? COLLATE NOCASE LIMIT 1",
                        new String[]{projectId, code})) {
                    if (dc.moveToFirst()) {
                        if (boxId.equals(dc.getString(1))) { dupSkipped++; continue; }
                        dupBoxNo = dc.getString(0);
                    }
                }
                if (!dupBoxNo.isEmpty()) dupInOtherBox.add(code + "（已在 " + dupBoxNo + "）");

                int slotIdx;
                if (targetSlot > 0 && i == 0) {
                    slotIdx = targetSlot;
                } else {
                    slotIdx = 1;
                    while (occupied.contains(slotIdx)) slotIdx++;
                }
                occupied.add(slotIdx);
                if (slotIdx > totalSlots) {
                    totalSlots = slotIdx;
                    gridRows = (totalSlots + gridCols - 1) / gridCols;
                    try (SQLiteStatement up = d.compileStatement(
                            "UPDATE survey_boxes SET totalSlots=?,gridRows=?,specLabel=?,updatedAt=? WHERE id=?")) {
                        up.bindLong(1, totalSlots);
                        up.bindLong(2, gridRows);
                        up.bindString(3, totalSlots + "位(" + gridRows + "×" + gridCols + ")");
                        up.bindLong(4, now);
                        up.bindString(5, boxId);
                        up.executeUpdateDelete();
                    }
                }
                int rowNo = ((slotIdx - 1) / gridCols) + 1;
                int colNo = ((slotIdx - 1) % gridCols) + 1;

                JSONObject hit = store.findMeterForSurvey(code);
                String acc = "", cname = "", volt = "";
                int isMatch = 0;
                if (hit != null) {
                    acc = hit.optString("account", "");
                    cname = hit.optString("name", "");
                    volt = hit.optString("voltage", "");
                    isMatch = 1;
                    matched++;
                }
                ins.clearBindings();
                ins.bindString(1, boxId);
                ins.bindString(2, projectId);
                ins.bindLong(3, slotIdx);
                ins.bindLong(4, rowNo);
                ins.bindLong(5, colNo);
                ins.bindString(6, "meter");
                ins.bindString(7, code);
                ins.bindString(8, acc);
                ins.bindString(9, cname);
                ins.bindString(10, volt);
                ins.bindLong(11, isMatch);
                ins.bindString(12, "");
                ins.bindLong(13, now);
                ins.executeInsert();
                added++;
            }
            touchProject(d, projectId, now);
            try (SQLiteStatement tb = d.compileStatement("UPDATE survey_boxes SET updatedAt=? WHERE id=?")) {
                tb.bindLong(1, now);
                tb.bindString(2, boxId);
                tb.executeUpdateDelete();
            }
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        return new JSONObject()
                .put("added", added)
                .put("matched", matched)
                .put("dupSkipped", dupSkipped)
                .put("dupInOtherBox", new JSONArray(dupInOtherBox))
                .put("box", getBox(boxId));
    }

    public synchronized JSONObject updateSlot(JSONObject params) throws JSONException {
        SQLiteDatabase d = db();
        String boxId = params.optString("boxId", "").trim();
        int slotIdx = Math.max(1, params.optInt("slotIndex", 1));
        String state = params.optString("state", "empty").trim();
        if ("empty".equals(state)) {
            long nowEmpty = System.currentTimeMillis();
            String pidEmpty = "";
            try (Cursor pc = d.rawQuery("SELECT project_id FROM survey_boxes WHERE id=?", new String[]{boxId})) {
                if (pc.moveToFirst()) pidEmpty = pc.getString(0);
            }
            d.delete("survey_slots", "box_id=? AND slotIndex=?", new String[]{boxId, String.valueOf(slotIdx)});
            try (SQLiteStatement tb = d.compileStatement("UPDATE survey_boxes SET updatedAt=? WHERE id=?")) {
                tb.bindLong(1, nowEmpty);
                tb.bindString(2, boxId);
                tb.executeUpdateDelete();
            }
            if (!pidEmpty.isEmpty()) touchProject(d, pidEmpty, nowEmpty);
            return getBox(boxId);
        }
        String projectId = "";
        int gridCols = 3;
        try (Cursor c = d.rawQuery("SELECT project_id,gridCols FROM survey_boxes WHERE id=?", new String[]{boxId})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException("未找到该表箱");
            projectId = c.getString(0);
            gridCols = Math.max(1, c.getInt(1));
        }
        String asset = params.optString("asset", "").trim();
        String account = params.optString("account", "").trim();
        String custName = params.optString("custName", "").trim();
        String voltage = params.optString("voltage", "").trim();
        String slotNote = params.optString("slotNote", "").trim();
        int matchedDb = params.optBoolean("matchedDb", false) ? 1 : 0;
        if ("meter".equals(state) && !asset.isEmpty() && matchedDb == 0 && account.isEmpty()) {
            JSONObject hit = store.findMeterForSurvey(asset);
            if (hit != null) {
                account = hit.optString("account", "");
                if (custName.isEmpty()) custName = hit.optString("name", "");
                voltage = hit.optString("voltage", "");
                matchedDb = 1;
            }
        }
        int rowNo = ((slotIdx - 1) / gridCols) + 1;
        int colNo = ((slotIdx - 1) % gridCols) + 1;
        long now = System.currentTimeMillis();
        try (SQLiteStatement ins = d.compileStatement(
                "INSERT OR REPLACE INTO survey_slots(box_id,project_id,slotIndex,rowNo,colNo,state,asset,account,custName,voltage,matchedDb,slotNote,updatedAt) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ins.bindString(1, boxId);
            ins.bindString(2, projectId);
            ins.bindLong(3, slotIdx);
            ins.bindLong(4, rowNo);
            ins.bindLong(5, colNo);
            ins.bindString(6, "disabled".equals(state) ? "disabled" : "meter");
            ins.bindString(7, asset);
            ins.bindString(8, account);
            ins.bindString(9, custName);
            ins.bindString(10, voltage);
            ins.bindLong(11, matchedDb);
            ins.bindString(12, slotNote);
            ins.bindLong(13, now);
            ins.executeInsert();
        }
        try (SQLiteStatement tb = d.compileStatement("UPDATE survey_boxes SET updatedAt=? WHERE id=?")) {
            tb.bindLong(1, now);
            tb.bindString(2, boxId);
            tb.executeUpdateDelete();
        }
        touchProject(d, projectId, now);
        return getBox(boxId);
    }

    public synchronized JSONObject swapSlots(String boxId, int slotA, int slotB) throws JSONException {
        SQLiteDatabase d = db();
        if (slotA == slotB || slotA < 1 || slotB < 1) return getBox(boxId);
        int gridCols = 3;
        String projectId = "";
        try (Cursor c = d.rawQuery("SELECT gridCols,project_id FROM survey_boxes WHERE id=?", new String[]{boxId})) {
            if (c.moveToFirst()) {
                gridCols = Math.max(1, c.getInt(0));
                projectId = c.getString(1);
            }
        }
        JSONObject rowA = readRawSlot(d, boxId, slotA);
        JSONObject rowB = readRawSlot(d, boxId, slotB);
        long now = System.currentTimeMillis();
        d.beginTransaction();
        try {
            d.delete("survey_slots", "box_id=? AND slotIndex IN (?,?)", new String[]{boxId, String.valueOf(slotA), String.valueOf(slotB)});
            if (rowA != null) writeRawSlot(d, boxId, slotB, gridCols, rowA, now);
            if (rowB != null) writeRawSlot(d, boxId, slotA, gridCols, rowB, now);
            try (SQLiteStatement tb = d.compileStatement("UPDATE survey_boxes SET updatedAt=? WHERE id=?")) {
                tb.bindLong(1, now);
                tb.bindString(2, boxId);
                tb.executeUpdateDelete();
            }
            if (!projectId.isEmpty()) touchProject(d, projectId, now);
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        return getBox(boxId);
    }

    /** Batch matches all blind-scanned meter assets in a project against the currently active database. */
    public synchronized JSONObject rematchDb(String projectId) throws JSONException {
        SQLiteDatabase d = db();
        int totalMeters = 0, matchedNow = 0, newlyMatched = 0;
        long now = System.currentTimeMillis();
        d.beginTransaction();
        try (SQLiteStatement up = d.compileStatement(
                "UPDATE survey_slots SET account=?,custName=?,voltage=?,matchedDb=1,updatedAt=? WHERE id=?");
             Cursor c = d.rawQuery(
                     "SELECT id,asset,account,custName,matchedDb FROM survey_slots WHERE project_id=? AND state='meter'",
                     new String[]{projectId})) {
            while (c.moveToNext()) {
                totalMeters++;
                long rowId = c.getLong(0);
                String asset = c.getString(1);
                String acc = c.getString(2);
                int prevMatched = c.getInt(4);
                JSONObject hit = store.findMeterForSurvey(!asset.isEmpty() ? asset : acc);
                if (hit != null) {
                    matchedNow++;
                    if (prevMatched == 0) newlyMatched++;
                    up.clearBindings();
                    up.bindString(1, hit.optString("account", acc));
                    up.bindString(2, hit.optString("name", c.getString(3)));
                    up.bindString(3, hit.optString("voltage", ""));
                    up.bindLong(4, now);
                    up.bindLong(5, rowId);
                    up.executeUpdateDelete();
                } else if (prevMatched > 0) {
                    matchedNow++;
                }
            }
            touchProject(d, projectId, now);
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        return new JSONObject()
                .put("totalMeters", totalMeters)
                .put("matchedNow", matchedNow)
                .put("newlyMatched", newlyMatched)
                .put("unmatchedCount", Math.max(0, totalMeters - matchedNow));
    }

    /** Exports Excel-ready UTF-8 BOM CSV ledger including vacant slots for direct filtering. */
    public synchronized JSONObject exportCsvData(String projectId) throws JSONException {
        JSONObject proj = getProject(projectId);
        String pName = proj.optString("name", "新台区建档");
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');
        sb.append("台区项目,表箱编号,表箱规格,总表位,已装数,故障位,剩余空位,纬度(WGS84),经度(WGS84),定位精度(m),表箱备注,表位序号,表位名称,行号(自下而上),列号(自左向右),表位状态,电表资产号,户号,户名,电压等级,是否已匹配台账,表位备注\r\n");
        JSONArray boxes = proj.optJSONArray("boxes");
        if (boxes != null) {
            for (int i = 0; i < boxes.length(); i++) {
                JSONObject bx = getBox(boxes.getJSONObject(i).getString("id"));
                JSONArray slots = bx.optJSONArray("slots");
                if (slots == null) continue;
                for (int j = 0; j < slots.length(); j++) {
                    JSONObject s = slots.getJSONObject(j);
                    String st = s.optString("state", "empty");
                    String stTxt = "meter".equals(st) ? "已装表" : ("disabled".equals(st) ? "故障不可用" : "空表位");
                    sb.append(csv(pName)).append(',')
                            .append(csv(bx.optString("boxNo"))).append(',')
                            .append(csv(bx.optString("specLabel"))).append(',')
                            .append(bx.optInt("totalSlots")).append(',')
                            .append(bx.optInt("installedCount")).append(',')
                            .append(bx.optInt("disabledCount")).append(',')
                            .append(bx.optInt("vacantCount")).append(',')
                            .append(bx.optBoolean("hasGps") ? String.format(Locale.ROOT, "%.6f", bx.optDouble("lat")) : "").append(',')
                            .append(bx.optBoolean("hasGps") ? String.format(Locale.ROOT, "%.6f", bx.optDouble("lng")) : "").append(',')
                            .append(bx.optBoolean("hasGps") ? String.format(Locale.ROOT, "%.1f", bx.optDouble("accuracy")) : "").append(',')
                            .append(csv(bx.optString("remark"))).append(',')
                            .append(s.optInt("slotIndex")).append(',')
                            .append(csv(s.optInt("rowNo") + "-" + s.optInt("colNo"))).append(',')
                            .append(s.optInt("rowNo")).append(',')
                            .append(s.optInt("colNo")).append(',')
                            .append(stTxt).append(',')
                            .append(csv(s.optString("asset"))).append(',')
                            .append(csv(s.optString("account"))).append(',')
                            .append(csv(s.optString("custName"))).append(',')
                            .append(csv(s.optString("voltage"))).append(',')
                            .append("meter".equals(st) ? (s.optBoolean("matchedDb") ? "已匹配" : "待匹配") : "").append(',')
                            .append(csv(s.optString("slotNote"))).append("\r\n");
                }
            }
        }
        String fileName = (pName + "_表箱空位台账_" + new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(new Date()))
                .replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]", "_") + ".csv";
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        return new JSONObject()
                .put("fileName", fileName)
                .put("bytesB64", Base64.getEncoder().encodeToString(bytes));
    }

    /** Exports vacancy-colored KML/KMZ for Ovital Map ("🟢 有空位箱" vs "🔵 已满箱"). */
    public synchronized JSONObject exportKmlData(String projectId, boolean useGcj02) throws Exception {
        JSONObject proj = getProject(projectId);
        String pName = proj.optString("name", "新台区建档");
        List<KmlExporter.PointItem> items = new ArrayList<>();
        JSONArray boxes = proj.optJSONArray("boxes");
        if (boxes != null) {
            for (int i = 0; i < boxes.length(); i++) {
                JSONObject bx = getBox(boxes.getJSONObject(i).getString("id"));
                if (!bx.optBoolean("hasGps", false)) continue;
                int vac = bx.optInt("vacantCount", 0);
                int inst = bx.optInt("installedCount", 0);
                int tot = bx.optInt("totalSlots", 0);
                KmlExporter.PointItem pi = new KmlExporter.PointItem();
                pi.wgsLat = bx.optDouble("lat");
                pi.wgsLng = bx.optDouble("lng");
                pi.boxAsset = bx.optString("boxNo");
                pi.area = vac > 0 ? "🟢 有空位表箱" : "🔵 已满表箱";
                pi.category = vac > 0 ? "normal" : "three";
                pi.name = bx.optString("boxNo") + (vac > 0 ? (" [剩" + vac + "位·" + inst + "/" + tot + "]") : (" [已满·" + inst + "/" + tot + "]"));
                StringBuilder desc = new StringBuilder();
                desc.append("规格: ").append(bx.optString("specLabel"))
                        .append(" | 已装: ").append(inst)
                        .append(" | 剩余空位: ").append(vac);
                if (!bx.optString("remark").isEmpty()) desc.append("<br/>备注: ").append(bx.optString("remark"));
                List<String> accs = new ArrayList<>(), asts = new ArrayList<>();
                JSONArray slots = bx.optJSONArray("slots");
                if (slots != null) {
                    for (int j = 0; j < slots.length(); j++) {
                        JSONObject s = slots.getJSONObject(j);
                        if (!"meter".equals(s.optString("state"))) continue;
                        desc.append("<br/>[").append(s.optInt("rowNo")).append("-").append(s.optInt("colNo")).append("] ");
                        if (!s.optString("custName").isEmpty()) desc.append(s.optString("custName")).append(" · ");
                        desc.append(s.optString("asset"));
                        if (!s.optString("account").isEmpty()) accs.add(s.optString("account"));
                        if (!s.optString("asset").isEmpty()) asts.add(s.optString("asset"));
                    }
                }
                pi.accountsCsv = String.join(",", accs);
                pi.assetsCsv = String.join(",", asts);
                pi.description = desc.toString();
                // Attach box near-photo and street far-photo into KMZ files/ for Ovital attachments!
                String bid = bx.getString("id");
                byte[] nearBytes = store.getBoxPhotoBytes("survey:" + bid);
                if (nearBytes != null && nearBytes.length > 64) {
                    pi.boxPhotoRef = "files/sv_" + (i + 1) + "_box.jpg";
                    pi.attachments.put(pi.boxPhotoRef, nearBytes);
                }
                byte[] streetBytes = store.getBoxPhotoBytes("survey:" + bid + ":street");
                if (streetBytes != null && streetBytes.length > 64) {
                    pi.streetPhotoRef = "files/sv_" + (i + 1) + "_street.jpg";
                    pi.attachments.put(pi.streetPhotoRef, streetBytes);
                }
                items.add(pi);
            }
        }
        if (items.isEmpty()) throw new IllegalStateException("该台区暂无已定位的表箱，请先为表箱获取 GPS 坐标");
        KmlExporter.Options opts = new KmlExporter.Options();
        opts.docName = pName + "_表箱空位地图";
        opts.useGcj02 = useGcj02;
        opts.groupByDistrict = true;
        Map<String, byte[]> allMedia = KmlExporter.collectAttachments(items);
        String kml = KmlExporter.buildKml(items, opts);
        boolean isKmz = items.size() > 500 || !allMedia.isEmpty();
        byte[] payload = isKmz ? KmlExporter.buildKmz(kml, allMedia) : kml.getBytes(StandardCharsets.UTF_8);
        String fileName = opts.docName.replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]", "_") + (isKmz ? ".kmz" : ".kml");
        return new JSONObject()
                .put("fileName", fileName)
                .put("bytesB64", Base64.getEncoder().encodeToString(payload))
                .put("isKmz", isKmz)
                .put("pointCount", items.size())
                .put("photoCount", allMedia.size());
    }

    /** Writes survey box numbers, R/C positions, 1-2m GPS (box + acct:<户号>), remarks & photos back into main DB. */
    public synchronized JSONObject writeBackToMainDb(String projectId, String author) throws JSONException {
        SQLiteDatabase d = db();
        String activeDb = store.getActiveDatasetIdSafe();
        if (activeDb.isEmpty()) throw new IllegalStateException("请先导入主数据库再执行回写");

        int updatedRecords = 0, gpsSyncedBoxes = 0, unmatched = 0;
        long now = System.currentTimeMillis();
        String cleanAuthor = author == null ? "" : author.trim();
        if (cleanAuthor.length() > 24) cleanAuthor = cleanAuthor.substring(0, 24);

        JSONObject proj = getProject(projectId);
        JSONArray boxes = proj.optJSONArray("boxes");
        if (boxes == null) return new JSONObject().put("updatedRecords", 0);

        int[] colIdx = store.findBoxRowColIndices(activeDb);
        int boxColIdx = colIdx[0], rowColIdx = colIdx[1], colColIdx = colIdx[2];

        d.beginTransaction();
        try (SQLiteStatement upRec = d.compileStatement(
                "UPDATE records SET boxAsset=?,boxRow=?,boxColumn=?,raw=? WHERE dataset_id=? AND id=?")) {
            for (int i = 0; i < boxes.length(); i++) {
                JSONObject bx = getBox(boxes.getJSONObject(i).getString("id"));
                String boxNo = bx.optString("boxNo", "").trim();
                boolean isPlaceholderBoxNo = boxNo.isEmpty() || boxNo.matches("^箱-\\d+$") || "未命名表箱".equals(boxNo);
                boolean hasGps = bx.optBoolean("hasGps", false);
                double lat = bx.optDouble("lat", 0), lng = bx.optDouble("lng", 0);
                double acc = bx.optDouble("accuracy", 0);
                String locSrc = bx.optString("locSource", "gnss");
                String locLbl = bx.optString("locLabel", boxNo);
                String remark = bx.optString("remark", "").trim();

                // Collect effective box keys synced for this survey box (real boxNo or existing DB boxAsset)
                Set<String> syncedBoxKeys = new HashSet<>();
                if (!isPlaceholderBoxNo && !boxNo.isEmpty()) {
                    syncedBoxKeys.add(boxNo);
                }

                JSONArray slots = bx.optJSONArray("slots");
                if (slots != null) {
                    for (int j = 0; j < slots.length(); j++) {
                        JSONObject s = slots.getJSONObject(j);
                        if (!"meter".equals(s.optString("state"))) continue;
                        String sAcc = s.optString("account", "").trim();
                        String sAsset = s.optString("asset", "").trim();
                        long recId = -1;
                        String existingBox = "", existingRaw = "[]";
                        // Strictly account first, then meter asset
                        if (!sAcc.isEmpty()) {
                            try (Cursor rc = d.rawQuery("SELECT id,boxAsset,raw FROM records WHERE dataset_id=? AND account=? COLLATE NOCASE LIMIT 1",
                                    new String[]{activeDb, sAcc})) {
                                if (rc.moveToFirst()) {
                                    recId = rc.getLong(0);
                                    existingBox = BoxAssetSanitizer.cleanBoxAsset(rc.getString(1));
                                    existingRaw = rc.getString(2);
                                }
                            }
                        }
                        if (recId < 0 && !sAsset.isEmpty()) {
                            try (Cursor rc = d.rawQuery("SELECT id,account,boxAsset,raw FROM records WHERE dataset_id=? AND asset=? COLLATE NOCASE LIMIT 1",
                                    new String[]{activeDb, sAsset})) {
                                if (rc.moveToFirst()) {
                                    recId = rc.getLong(0);
                                    if (sAcc.isEmpty()) sAcc = rc.getString(1);
                                    existingBox = BoxAssetSanitizer.cleanBoxAsset(rc.getString(2));
                                    existingRaw = rc.getString(3);
                                }
                            }
                        }
                        if (recId < 0) {
                            unmatched++;
                            continue;
                        }
                        // Never clobber a real existing DB boxAsset with a temporary "箱-01" placeholder name
                        String targetBoxNo = (isPlaceholderBoxNo && !existingBox.isEmpty()) ? existingBox : boxNo;
                        if (!targetBoxNo.isEmpty()) syncedBoxKeys.add(targetBoxNo);
                        String rowStr = String.valueOf(s.optInt("rowNo"));
                        String colStr = String.valueOf(s.optInt("colNo"));
                        String updatedRaw = updateRawBoxRowCol(existingRaw, boxColIdx, targetBoxNo, rowColIdx, rowStr, colColIdx, colStr);

                        upRec.clearBindings();
                        upRec.bindString(1, targetBoxNo);
                        upRec.bindString(2, rowStr);
                        upRec.bindString(3, colStr);
                        upRec.bindString(4, updatedRaw);
                        upRec.bindString(5, activeDb);
                        upRec.bindLong(6, recId);
                        upRec.executeUpdateDelete();
                        if (hasGps && !sAcc.isEmpty()) {
                            store.saveBoxLocationRespectingManual("acct:" + sAcc, lat, lng, acc, locLbl, cleanAuthor, locSrc);
                        }
                        updatedRecords++;
                    }
                }

                if (syncedBoxKeys.isEmpty() && !boxNo.isEmpty()) syncedBoxKeys.add(boxNo);
                boolean boxGpsWritten = false;
                for (String targetKey : syncedBoxKeys) {
                    if (hasGps) {
                        if (store.saveBoxLocationRespectingManual(targetKey, lat, lng, acc, locLbl, cleanAuthor, locSrc)) {
                            boxGpsWritten = true;
                        }
                    }
                    if (!remark.isEmpty()) {
                        try (SQLiteStatement pr = d.compileStatement(
                                "INSERT OR IGNORE INTO box_profiles(boxAsset,tags,note,updatedAt,author) VALUES(?,?,?,?,?)")) {
                            pr.bindString(1, targetKey);
                            pr.bindString(2, "[]");
                            pr.bindString(3, remark);
                            pr.bindLong(4, now);
                            pr.bindString(5, cleanAuthor);
                            pr.executeInsert();
                        }
                    }
                    // Copy BOTH survey box near-photo AND street far-photo to main box_photos if main box lacks them
                    String[][] photoPairs = {
                            {"survey:" + bx.getString("id"), targetKey, bx.optBoolean("hasPhoto", false) ? "1" : ""},
                            {"survey:" + bx.getString("id") + ":street", targetKey + ":street", bx.optBoolean("hasStreetPhoto", false) ? "1" : ""}
                    };
                    for (String[] pair : photoPairs) {
                        if (pair[2].isEmpty()) continue;
                        try (Cursor pc = d.rawQuery(
                                "SELECT sha1,jpeg_b64 FROM box_photos WHERE boxAsset=? COLLATE NOCASE AND sha1<>'' LIMIT 1",
                                new String[]{pair[0]})) {
                            if (pc.moveToFirst()) {
                                String targetSha = "";
                                try (Cursor tc = d.rawQuery("SELECT sha1 FROM box_photos WHERE boxAsset=? COLLATE NOCASE LIMIT 1",
                                        new String[]{pair[1]})) {
                                    if (tc.moveToFirst()) targetSha = tc.getString(0) == null ? "" : tc.getString(0);
                                }
                                if (targetSha.isEmpty()) {
                                    try (SQLiteStatement pi = d.compileStatement(
                                            "INSERT OR REPLACE INTO box_photos(boxAsset,sha1,jpeg_b64,updatedAt,author) VALUES(?,?,?,?,?)")) {
                                        pi.bindString(1, pair[1]);
                                        pi.bindString(2, pc.getString(0));
                                        pi.bindString(3, pc.getString(1));
                                        pi.bindLong(4, now);
                                        pi.bindString(5, cleanAuthor);
                                        pi.executeInsert();
                                    }
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                }
                if (boxGpsWritten) gpsSyncedBoxes++;
            }
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        if (updatedRecords > 0) {
            store.bumpActiveIndexAfterSurveyWriteBack();
        }
        return new JSONObject()
                .put("updatedRecords", updatedRecords)
                .put("gpsSyncedBoxes", gpsSyncedBoxes)
                .put("unmatchedMeters", unmatched);
    }

    private static String updateRawBoxRowCol(String rawJson, int boxCol, String boxVal, int rowCol, String rowVal, int colCol, String colVal) {
        if (rawJson == null || rawJson.isEmpty() || (boxCol < 0 && rowCol < 0 && colCol < 0)) {
            return rawJson == null ? "[]" : rawJson;
        }
        try {
            JSONArray arr = new JSONArray(rawJson);
            int maxIdx = Math.max(boxCol, Math.max(rowCol, colCol));
            while (arr.length() <= maxIdx) arr.put("");
            if (boxCol >= 0) arr.put(boxCol, boxVal == null ? "" : boxVal);
            if (rowCol >= 0) arr.put(rowCol, rowVal == null ? "" : rowVal);
            if (colCol >= 0) arr.put(colCol, colVal == null ? "" : colVal);
            return arr.toString();
        } catch (Exception e) {
            return rawJson;
        }
    }

    private void recomputeSlotRowCols(SQLiteDatabase d, String boxId, int gridCols) {
        try (SQLiteStatement up = d.compileStatement("UPDATE survey_slots SET rowNo=?,colNo=? WHERE id=?");
             Cursor c = d.rawQuery("SELECT id,slotIndex FROM survey_slots WHERE box_id=?", new String[]{boxId})) {
            while (c.moveToNext()) {
                int idx = c.getInt(1);
                up.clearBindings();
                up.bindLong(1, ((idx - 1) / gridCols) + 1);
                up.bindLong(2, ((idx - 1) % gridCols) + 1);
                up.bindLong(3, c.getLong(0));
                up.executeUpdateDelete();
            }
        }
    }

    private JSONObject readRawSlot(SQLiteDatabase d, String boxId, int slotIdx) throws JSONException {
        try (Cursor c = d.rawQuery(
                "SELECT project_id,state,asset,account,custName,voltage,matchedDb,slotNote FROM survey_slots WHERE box_id=? AND slotIndex=?",
                new String[]{boxId, String.valueOf(slotIdx)})) {
            if (!c.moveToFirst()) return null;
            return new JSONObject()
                    .put("projectId", c.getString(0))
                    .put("state", c.getString(1))
                    .put("asset", c.getString(2))
                    .put("account", c.getString(3))
                    .put("custName", c.getString(4))
                    .put("voltage", c.getString(5))
                    .put("matchedDb", c.getInt(6))
                    .put("slotNote", c.getString(7));
        }
    }

    private void writeRawSlot(SQLiteDatabase d, String boxId, int slotIdx, int gridCols, JSONObject r, long now) {
        try (SQLiteStatement ins = d.compileStatement(
                "INSERT INTO survey_slots(box_id,project_id,slotIndex,rowNo,colNo,state,asset,account,custName,voltage,matchedDb,slotNote,updatedAt) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ins.bindString(1, boxId);
            ins.bindString(2, r.optString("projectId", ""));
            ins.bindLong(3, slotIdx);
            ins.bindLong(4, ((slotIdx - 1) / gridCols) + 1);
            ins.bindLong(5, ((slotIdx - 1) % gridCols) + 1);
            ins.bindString(6, r.optString("state", "meter"));
            ins.bindString(7, r.optString("asset", ""));
            ins.bindString(8, r.optString("account", ""));
            ins.bindString(9, r.optString("custName", ""));
            ins.bindString(10, r.optString("voltage", ""));
            ins.bindLong(11, r.optInt("matchedDb", 0));
            ins.bindString(12, r.optString("slotNote", ""));
            ins.bindLong(13, now);
            ins.executeInsert();
        }
    }

    private void touchProject(SQLiteDatabase d, String projectId, long now) {
        try (SQLiteStatement st = d.compileStatement("UPDATE survey_projects SET updatedAt=? WHERE id=?")) {
            st.bindLong(1, now);
            st.bindString(2, projectId);
            st.executeUpdateDelete();
        }
    }

    private static String csv(String v) {
        String s = v == null ? "" : BoxAssetSanitizer.cleanCell(v);
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }
}
