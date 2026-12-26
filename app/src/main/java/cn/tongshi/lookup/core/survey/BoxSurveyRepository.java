package cn.tongshi.lookup.core.survey;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;

import cn.tongshi.lookup.DataStore;
import cn.tongshi.lookup.core.export.KmlExporter;
import cn.tongshi.lookup.core.repo.BoxAssetSanitizer;
import cn.tongshi.lookup.core.repo.MeterCategoryRules;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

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

    private static final long TRASH_TTL_MS = 30L * 24L * 3600L * 1000L;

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
        List<String> expiredBoxes = new ArrayList<>();
        try (Cursor c = d.rawQuery("SELECT id FROM survey_boxes WHERE COALESCE(deletedAt,0)>0 AND deletedAt<?",
                new String[]{String.valueOf(cutoff)})) {
            while (c.moveToNext()) expiredBoxes.add(c.getString(0));
        } catch (Exception ignored) {}
        for (String bid : expiredBoxes) {
            try { deleteBox(bid); } catch (Exception ignored) {}
        }
    }

    public synchronized JSONArray listProjects() throws JSONException {
        SQLiteDatabase d = db();
        purgeExpiredTrashedProjectsLocked(d);
        JSONArray out = new JSONArray();
        try (Cursor c = d.rawQuery(
                "SELECT id,name,areaName,note,createdAt,updatedAt,COALESCE(boundArea,'') FROM survey_projects WHERE COALESCE(deletedAt,0)=0 ORDER BY updatedAt DESC", null)) {
            while (c.moveToNext()) {
                String pid = c.getString(0);
                int boxCount = 0, totalSlots = 0, installed = 0, disabled = 0, unmatched = 0;
                try (Cursor bc = d.rawQuery("SELECT SUM(totalSlots),COUNT(*) FROM survey_boxes WHERE project_id=? AND COALESCE(deletedAt,0)=0", new String[]{pid})) {
                    if (bc.moveToFirst()) {
                        totalSlots = bc.getInt(0);
                        boxCount = bc.getInt(1);
                    }
                }
                try (Cursor sc = d.rawQuery(
                        "SELECT s.state,s.matchedDb,COUNT(*) FROM survey_slots s JOIN survey_boxes b ON b.id=s.box_id WHERE s.project_id=? AND COALESCE(b.deletedAt,0)=0 GROUP BY s.state,s.matchedDb",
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
                        .put("boundArea", c.getString(6))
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
        String boundArea = params.has("boundArea") ? params.optString("boundArea", "").trim() : null;
        long now = System.currentTimeMillis();
        if (id.isEmpty()) {
            id = "sv-" + UUID.randomUUID().toString().substring(0, 8);
            try (SQLiteStatement st = d.compileStatement(
                    "INSERT INTO survey_projects(id,name,areaName,note,boundArea,createdAt,updatedAt) VALUES(?,?,?,?,?,?,?)")) {
                st.bindString(1, id);
                st.bindString(2, name);
                st.bindString(3, areaName);
                st.bindString(4, note);
                st.bindString(5, boundArea == null ? "" : boundArea);
                st.bindLong(6, now);
                st.bindLong(7, now);
                st.executeInsert();
            }
        } else {
            if (boundArea != null) {
                try (SQLiteStatement st = d.compileStatement(
                        "UPDATE survey_projects SET name=?,areaName=?,note=?,boundArea=?,updatedAt=? WHERE id=?")) {
                    st.bindString(1, name);
                    st.bindString(2, areaName);
                    st.bindString(3, note);
                    st.bindString(4, boundArea);
                    st.bindLong(5, now);
                    st.bindString(6, id);
                    st.executeUpdateDelete();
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
        }
        return getProject(id);
    }

    public synchronized JSONObject bindProjectArea(String projectId, String boundArea) throws JSONException {
        SQLiteDatabase d = db();
        long now = System.currentTimeMillis();
        try (SQLiteStatement st = d.compileStatement("UPDATE survey_projects SET boundArea=?,updatedAt=? WHERE id=?")) {
            st.bindString(1, boundArea == null ? "" : boundArea.trim());
            st.bindLong(2, now);
            st.bindString(3, projectId == null ? "" : projectId.trim());
            st.executeUpdateDelete();
        }
        return getProject(projectId);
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

    public synchronized JSONArray listTrashedBoxes() throws JSONException {
        SQLiteDatabase d = db();
        purgeExpiredTrashedProjectsLocked(d);
        JSONArray out = new JSONArray();
        long now = System.currentTimeMillis();
        try (Cursor c = d.rawQuery(
                "SELECT b.id,b.project_id,b.boxNo,b.specLabel,b.deletedAt,COALESCE(p.name,'已删台区') "
                        + "FROM survey_boxes b LEFT JOIN survey_projects p ON p.id=b.project_id "
                        + "WHERE COALESCE(b.deletedAt,0)>0 AND COALESCE(p.deletedAt,0)=0 ORDER BY b.deletedAt DESC", null)) {
            while (c.moveToNext()) {
                String bid = c.getString(0);
                long delAt = c.getLong(4);
                int meterCount = 0;
                try (Cursor sc = d.rawQuery("SELECT COUNT(*) FROM survey_slots WHERE box_id=? AND state='meter'", new String[]{bid})) {
                    if (sc.moveToFirst()) meterCount = sc.getInt(0);
                }
                long remMs = Math.max(0L, (delAt + TRASH_TTL_MS) - now);
                int daysLeft = Math.max(1, (int) Math.ceil(remMs / (24.0 * 3600.0 * 1000.0)));
                out.put(new JSONObject()
                        .put("id", bid)
                        .put("projectId", c.getString(1))
                        .put("boxNo", c.getString(2))
                        .put("specLabel", c.getString(3))
                        .put("projectName", c.getString(5))
                        .put("deletedAt", delAt)
                        .put("daysLeft", daysLeft)
                        .put("meterCount", meterCount));
            }
        }
        return out;
    }

    public synchronized JSONObject trashBox(String boxId) throws JSONException {
        SQLiteDatabase d = db();
        if (boxId == null || boxId.trim().isEmpty()) return new JSONObject().put("ok", false);
        String bid = boxId.trim();
        String pid = "";
        try (Cursor c = d.rawQuery("SELECT project_id FROM survey_boxes WHERE id=?", new String[]{bid})) {
            if (c.moveToFirst()) pid = c.getString(0);
        }
        long now = System.currentTimeMillis();
        try (SQLiteStatement st = d.compileStatement("UPDATE survey_boxes SET deletedAt=?,updatedAt=? WHERE id=?")) {
            st.bindLong(1, now);
            st.bindLong(2, now);
            st.bindString(3, bid);
            st.executeUpdateDelete();
        }
        if (!pid.isEmpty()) touchProject(d, pid, now);
        return new JSONObject().put("ok", true).put("deletedAt", now);
    }

    public synchronized JSONObject restoreBox(String boxId) throws JSONException {
        SQLiteDatabase d = db();
        if (boxId == null || boxId.trim().isEmpty()) return new JSONObject().put("ok", false);
        String bid = boxId.trim();
        String pid = "";
        try (Cursor c = d.rawQuery("SELECT project_id FROM survey_boxes WHERE id=?", new String[]{bid})) {
            if (c.moveToFirst()) pid = c.getString(0);
        }
        long now = System.currentTimeMillis();
        try (SQLiteStatement st = d.compileStatement("UPDATE survey_boxes SET deletedAt=0,updatedAt=? WHERE id=?")) {
            st.bindLong(1, now);
            st.bindString(2, bid);
            st.executeUpdateDelete();
        }
        if (!pid.isEmpty()) {
            try (SQLiteStatement sp = d.compileStatement("UPDATE survey_projects SET deletedAt=0,updatedAt=? WHERE id=?")) {
                sp.bindLong(1, now);
                sp.bindString(2, pid);
                sp.executeUpdateDelete();
            }
        }
        return new JSONObject().put("ok", true).put("projectId", pid);
    }

    public synchronized JSONObject emptyTrash() throws JSONException {
        SQLiteDatabase d = db();
        List<String> trashedProjects = new ArrayList<>();
        try (Cursor c = d.rawQuery("SELECT id FROM survey_projects WHERE COALESCE(deletedAt,0)>0", null)) {
            while (c.moveToNext()) trashedProjects.add(c.getString(0));
        }
        for (String pid : trashedProjects) {
            deleteProject(pid);
        }
        List<String> trashedBoxes = new ArrayList<>();
        try (Cursor c = d.rawQuery("SELECT id FROM survey_boxes WHERE COALESCE(deletedAt,0)>0", null)) {
            while (c.moveToNext()) trashedBoxes.add(c.getString(0));
        }
        for (String bid : trashedBoxes) {
            deleteBox(bid);
        }
        return new JSONObject()
                .put("ok", true)
                .put("purgedProjects", trashedProjects.size())
                .put("purgedBoxes", trashedBoxes.size());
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

    private static final Pattern BOX_SEQ_PATTERN = Pattern.compile("^箱-(\\d+)$");

    private static String nextBoxNoLocked(SQLiteDatabase d, String projectId) {
        int maxNum = 0;
        try (Cursor c = d.rawQuery("SELECT boxNo FROM survey_boxes WHERE project_id=?", new String[]{projectId})) {
            while (c.moveToNext()) {
                String bn = c.getString(0);
                if (bn == null) continue;
                Matcher m = BOX_SEQ_PATTERN.matcher(bn.trim());
                if (m.matches()) {
                    try {
                        int n = Integer.parseInt(m.group(1));
                        if (n > maxNum) maxNum = n;
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return String.format(Locale.ROOT, "箱-%02d", maxNum + 1);
    }

    private static JSONArray parseTagsArray(String raw) {
        JSONArray out = new JSONArray();
        if (raw == null || raw.trim().isEmpty()) return out;
        String s = raw.trim();
        Set<String> seen = new LinkedHashSet<>();
        if (s.startsWith("[")) {
            try {
                JSONArray arr = new JSONArray(s);
                for (int i = 0; i < arr.length(); i++) {
                    String t = arr.optString(i, "").trim();
                    if (!t.isEmpty() && seen.add(t)) out.put(t);
                }
                return out;
            } catch (Exception ignored) {}
        }
        for (String p : s.split("[,，、]")) {
            String t = p.trim();
            if (!t.isEmpty() && seen.add(t)) out.put(t);
        }
        return out;
    }

    private static String normalizeTagsJson(JSONObject params, String fallback) {
        if (params == null || !params.has("tags")) return fallback == null ? "[]" : fallback;
        Object raw = params.opt("tags");
        if (raw instanceof JSONArray) {
            return parseTagsArray(raw.toString()).toString();
        }
        return parseTagsArray(String.valueOf(raw == null ? "" : raw)).toString();
    }

    private static boolean isHazardTag(String t) {
        if (t == null) return false;
        return t.contains("⚠") || t.contains("破损") || t.contains("坏") || t.contains("无锁")
                || t.contains("缺空开") || t.contains("老化") || t.contains("锈") || t.contains("扩容")
                || t.contains("满载") || t.contains("更换") || t.contains("换表箱") || t.contains("隐患")
                || t.contains("故障") || t.contains("凌乱");
    }

    public synchronized JSONObject getProject(String projectId) throws JSONException {
        SQLiteDatabase d = db();
        JSONObject proj = new JSONObject();
        String boundArea = "";
        try (Cursor c = d.rawQuery(
                "SELECT id,name,areaName,note,createdAt,updatedAt,COALESCE(boundArea,'') FROM survey_projects WHERE id=?",
                new String[]{projectId})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException("未找到该建档台区");
            boundArea = c.getString(6) == null ? "" : c.getString(6).trim();
            proj.put("id", c.getString(0))
                    .put("name", c.getString(1))
                    .put("areaName", c.getString(2))
                    .put("note", c.getString(3))
                    .put("createdAt", c.getLong(4))
                    .put("updatedAt", c.getLong(5))
                    .put("boundArea", boundArea);
        }

        Map<String, String> photoShaMap = new HashMap<>();
        try (Cursor pc = d.rawQuery("SELECT boxAsset,sha1 FROM box_photos WHERE boxAsset LIKE 'survey:%' AND sha1<>''", null)) {
            while (pc.moveToNext()) photoShaMap.put(pc.getString(0), pc.getString(1));
        } catch (Exception ignored) {}

        JSONArray boxes = new JSONArray();
        int totalBoxes = 0, vacancyBoxes = 0, fullBoxes = 0, incompleteBoxes = 0, hazardBoxes = 0;
        int totalSlots = 0, installedMeters = 0, disabledSlots = 0, matchedMeters = 0, unmatchedMeters = 0;
        Set<String> scannedAssets = new HashSet<>();
        Set<String> scannedAccounts = new HashSet<>();

        try (Cursor c = d.rawQuery(
                "SELECT id,boxNo,specLabel,totalSlots,gridRows,gridCols,lat,lng,accuracy,locSource,locLabel,remark,updatedAt,COALESCE(tags,'') "
                        + "FROM survey_boxes WHERE project_id=? AND COALESCE(deletedAt,0)=0 ORDER BY updatedAt DESC",
                new String[]{projectId})) {
            while (c.moveToNext()) {
                totalBoxes++;
                String bid = c.getString(0);
                int tSlots = Math.max(1, c.getInt(3));
                int maxSlotIdx = tSlots;
                int inst = 0, dis = 0, mtd = 0, unm = 0;
                boolean hasSlotIssue = false;
                List<String> previewNames = new ArrayList<>();
                try (Cursor sc = d.rawQuery(
                        "SELECT state,asset,account,custName,matchedDb,slotIndex,COALESCE(slotNote,''),COALESCE(slotStatus,'') FROM survey_slots WHERE box_id=? ORDER BY slotIndex ASC",
                        new String[]{bid})) {
                    while (sc.moveToNext()) {
                        int sIdx = sc.getInt(5);
                        if (sIdx > maxSlotIdx) maxSlotIdx = sIdx;
                        String st = sc.getString(0);
                        String as = sc.getString(1) == null ? "" : sc.getString(1).trim();
                        String ac = sc.getString(2) == null ? "" : sc.getString(2).trim();
                        String sn = sc.getString(6) == null ? "" : sc.getString(6).trim();
                        String sst = sc.getString(7) == null ? "" : sc.getString(7).trim();
                        if ("meter".equals(st)) {
                            inst++;
                            if (!as.isEmpty()) scannedAssets.add(as.toLowerCase(Locale.ROOT));
                            if (!ac.isEmpty()) scannedAccounts.add(ac.toLowerCase(Locale.ROOT));
                            if (sc.getInt(4) > 0) mtd++; else unm++;
                            if ("replace".equals(sst) || "issue".equals(sst) || "fault".equals(sst) || isHazardTag(sn)) {
                                hasSlotIssue = true;
                            }
                            if (previewNames.size() < 4) {
                                String cn = sc.getString(3);
                                String tail = as.length() > 4 ? as.substring(as.length() - 4) : as;
                                previewNames.add((cn == null || cn.isEmpty()) ? ("尾" + tail) : cn);
                            }
                        } else if ("disabled".equals(st)) {
                            dis++;
                            hasSlotIssue = true;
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
                boolean hasGps = Math.abs(lat) > 0.0001 || Math.abs(lng) > 0.0001;
                String boxSha = photoShaMap.getOrDefault("survey:" + bid, "");
                String streetSha = photoShaMap.getOrDefault("survey:" + bid + ":street", "");
                boolean hasPhoto = !boxSha.isEmpty();
                boolean hasStreet = !streetSha.isEmpty();
                boolean isIncomplete = (!hasGps || !hasPhoto || !hasStreet || inst == 0);
                if (isIncomplete) incompleteBoxes++;
                JSONArray tagsArr = parseTagsArray(c.getString(13));
                boolean hasBoxHazard = hasSlotIssue;
                for (int ti = 0; ti < tagsArr.length(); ti++) {
                    if (isHazardTag(tagsArr.optString(ti, ""))) { hasBoxHazard = true; break; }
                }
                if (hasBoxHazard) hazardBoxes++;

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
                        .put("hasGps", hasGps)
                        .put("hasPhoto", hasPhoto)
                        .put("photoSha1", boxSha)
                        .put("hasStreetPhoto", hasStreet)
                        .put("streetPhotoSha1", streetSha)
                        .put("incomplete", isIncomplete)
                        .put("hasHazard", hasBoxHazard)
                        .put("tags", tagsArr)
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

        int dbAreaTotal = 0, areaScanned = 0, areaMissing = 0;
        if (!boundArea.isEmpty()) {
            try {
                JSONArray areaRecs = store.listAreaRecordsForSurvey(boundArea);
                dbAreaTotal = areaRecs.length();
                for (int i = 0; i < dbAreaTotal; i++) {
                    JSONObject r = areaRecs.getJSONObject(i);
                    String ac = r.optString("account", "").toLowerCase(Locale.ROOT);
                    String as = r.optString("asset", "").toLowerCase(Locale.ROOT);
                    if ((!ac.isEmpty() && scannedAccounts.contains(ac)) || (!as.isEmpty() && scannedAssets.contains(as))) {
                        areaScanned++;
                    }
                }
                areaMissing = Math.max(0, dbAreaTotal - areaScanned);
            } catch (Exception ignored) {}
        }

        proj.put("totalBoxes", totalBoxes)
                .put("vacancyBoxes", vacancyBoxes)
                .put("fullBoxes", fullBoxes)
                .put("incompleteBoxes", incompleteBoxes)
                .put("hazardBoxes", hazardBoxes)
                .put("totalSlots", totalSlots)
                .put("installedMeters", installedMeters)
                .put("disabledSlots", disabledSlots)
                .put("vacantSlots", Math.max(0, totalSlots - installedMeters - disabledSlots))
                .put("matchedMeters", matchedMeters)
                .put("unmatchedMeters", unmatchedMeters)
                .put("dbAreaTotal", dbAreaTotal)
                .put("areaScanned", areaScanned)
                .put("areaMissing", areaMissing)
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
                boxNo = nextBoxNoLocked(d, projectId);
            }
            String tagsJson = normalizeTagsJson(params, "[]");
            id = "bx-" + UUID.randomUUID().toString().substring(0, 8);
            try (SQLiteStatement st = d.compileStatement(
                    "INSERT INTO survey_boxes(id,project_id,boxNo,specLabel,totalSlots,gridRows,gridCols,lat,lng,accuracy,locSource,locLabel,remark,tags,createdAt,updatedAt) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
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
                st.bindString(14, tagsJson);
                st.bindLong(15, now);
                st.bindLong(16, now);
                st.executeInsert();
            }
        } else {
            if (boxNo.isEmpty()) boxNo = "未命名表箱";
            String existingTags = "[]";
            try (Cursor tc = d.rawQuery("SELECT COALESCE(tags,'[]') FROM survey_boxes WHERE id=?", new String[]{id})) {
                if (tc.moveToFirst()) existingTags = tc.getString(0);
            }
            String tagsJson = normalizeTagsJson(params, existingTags);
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
                        "UPDATE survey_boxes SET boxNo=?,specLabel=?,totalSlots=?,gridRows=?,gridCols=?,lat=?,lng=?,accuracy=?,locSource=?,locLabel=?,remark=?,tags=?,updatedAt=? WHERE id=?")) {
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
                    st.bindString(12, tagsJson);
                    st.bindLong(13, now);
                    st.bindString(14, id);
                    st.executeUpdateDelete();
                }
            } else {
                try (SQLiteStatement st = d.compileStatement(
                        "UPDATE survey_boxes SET boxNo=?,specLabel=?,totalSlots=?,gridRows=?,gridCols=?,remark=?,tags=?,updatedAt=? WHERE id=?")) {
                    st.bindString(1, boxNo);
                    st.bindString(2, specLabel);
                    st.bindLong(3, totalSlots);
                    st.bindLong(4, gridRows);
                    st.bindLong(5, gridCols);
                    st.bindString(6, remark);
                    st.bindString(7, tagsJson);
                    st.bindLong(8, now);
                    st.bindString(9, id);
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
                "SELECT id,project_id,boxNo,specLabel,totalSlots,gridRows,gridCols,lat,lng,accuracy,locSource,locLabel,remark,updatedAt,COALESCE(tags,'[]') "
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
                    .put("updatedAt", c.getLong(13))
                    .put("tags", parseTagsArray(c.getString(14)));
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
                "SELECT slotIndex,rowNo,colNo,state,asset,account,custName,voltage,matchedDb,slotNote,COALESCE(slotStatus,'') "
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
                        .put("slotNote", sc.getString(9))
                        .put("slotStatus", sc.getString(10)));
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
                    .put("slotNote", "")
                    .put("slotStatus", ""));
        }
        box.put("installedCount", installed)
                .put("disabledCount", disabled)
                .put("vacantCount", Math.max(0, maxIdx - installed - disabled))
                .put("unmatchedCount", unmatched)
                .put("slots", slots);
        return box;
    }

    private static boolean isPlausibleMeterCode(String code, String requiredPrefix) {
        if (code == null) return false;
        String s = code.trim();
        if (s.length() < 6 || s.length() > 32) return false;
        String low = s.toLowerCase(Locale.ROOT);
        if (low.startsWith("http://") || low.startsWith("https://") || low.contains("://") || s.contains(" ") || s.contains("\n")) {
            return false;
        }
        if (requiredPrefix != null && !requiredPrefix.trim().isEmpty()) {
            String pref = requiredPrefix.trim();
            if (s.matches("^\\d+$") && !s.startsWith(pref)) return false;
        }
        return true;
    }

    public synchronized JSONObject scanOrAddMeters(JSONObject params) throws JSONException {
        SQLiteDatabase d = db();
        String projectId = params.optString("projectId", "").trim();
        String boxId = params.optString("boxId", "").trim();
        int targetSlot = params.optInt("targetSlotIndex", 0);
        boolean forceMoveDup = params.optBoolean("forceMoveDup", false);
        boolean filterGarbage = params.optBoolean("filterGarbage", true);
        String requiredPrefix = params.optString("requiredPrefix", "").trim();
        JSONArray codes = params.optJSONArray("barcodes");
        if (codes == null || codes.length() == 0) {
            return new JSONObject().put("added", 0).put("box", getBox(boxId));
        }

        int totalSlots = 6, gridRows = 3, gridCols = 2;
        String curBoxNo = "";
        try (Cursor bc = d.rawQuery("SELECT totalSlots,gridRows,gridCols,boxNo FROM survey_boxes WHERE id=?", new String[]{boxId})) {
            if (!bc.moveToFirst()) throw new IllegalArgumentException("未找到该表箱");
            totalSlots = Math.max(1, bc.getInt(0));
            gridRows = Math.max(1, bc.getInt(1));
            gridCols = Math.max(1, bc.getInt(2));
            curBoxNo = bc.getString(3) == null ? "" : bc.getString(3).trim();
        }
        boolean boxNoIsPlaceholder = curBoxNo.isEmpty() || curBoxNo.matches("^箱-\\d+$") || "未命名表箱".equals(curBoxNo);
        String autoFilledBoxNo = "";
        String suggestedArea = "";

        Set<Integer> occupied = new HashSet<>();
        try (Cursor sc = d.rawQuery("SELECT slotIndex FROM survey_slots WHERE box_id=? AND state IN ('meter','disabled')", new String[]{boxId})) {
            while (sc.moveToNext()) occupied.add(sc.getInt(0));
        }

        int added = 0, matched = 0, dupSkipped = 0, movedFromOther = 0;
        JSONArray dupInOtherBox = new JSONArray();
        List<String> rejectedCodes = new ArrayList<>();
        long now = System.currentTimeMillis();

        d.beginTransaction();
        try (SQLiteStatement ins = d.compileStatement(
                "INSERT OR REPLACE INTO survey_slots(box_id,project_id,slotIndex,rowNo,colNo,state,asset,account,custName,voltage,matchedDb,slotNote,slotStatus,updatedAt) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            for (int i = 0; i < codes.length(); i++) {
                String code = codes.optString(i, "").trim();
                if (code.isEmpty()) continue;
                if (filterGarbage && !isPlausibleMeterCode(code, requiredPrefix)) {
                    rejectedCodes.add(code);
                    continue;
                }

                // Duplicate check within project — block cross-box duplicate unless user confirms forceMoveDup!
                String dupBoxNo = "", dupBoxId = "";
                int dupRow = 0, dupCol = 0;
                try (Cursor dc = d.rawQuery(
                        "SELECT b.boxNo,s.box_id,s.rowNo,s.colNo FROM survey_slots s JOIN survey_boxes b ON b.id=s.box_id "
                                + "WHERE s.project_id=? AND COALESCE(b.deletedAt,0)=0 AND s.state='meter' AND s.asset=? COLLATE NOCASE LIMIT 1",
                        new String[]{projectId, code})) {
                    if (dc.moveToFirst()) {
                        if (boxId.equals(dc.getString(1))) { dupSkipped++; continue; }
                        dupBoxNo = dc.getString(0);
                        dupBoxId = dc.getString(1);
                        dupRow = dc.getInt(2);
                        dupCol = dc.getInt(3);
                    }
                }
                if (!dupBoxId.isEmpty()) {
                    if (!forceMoveDup) {
                        dupInOtherBox.put(new JSONObject()
                                .put("code", code)
                                .put("otherBoxId", dupBoxId)
                                .put("otherBoxNo", dupBoxNo)
                                .put("otherPos", dupRow + "-" + dupCol));
                        continue;
                    } else {
                        d.delete("survey_slots", "box_id=? AND asset=? COLLATE NOCASE", new String[]{dupBoxId, code});
                        movedFromOther++;
                    }
                }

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
                    // Auto-fill real 22-digit boxAsset onto placeholder "箱-01" with zero typing!
                    String dbBox = BoxAssetSanitizer.cleanBoxAsset(hit.optString("boxAsset", ""));
                    if (boxNoIsPlaceholder && !dbBox.isEmpty() && autoFilledBoxNo.isEmpty()) {
                        autoFilledBoxNo = dbBox;
                        boxNoIsPlaceholder = false;
                        try (SQLiteStatement ub = d.compileStatement("UPDATE survey_boxes SET boxNo=?,updatedAt=? WHERE id=?")) {
                            ub.bindString(1, dbBox);
                            ub.bindLong(2, now);
                            ub.bindString(3, boxId);
                            ub.executeUpdateDelete();
                        }
                    }
                    String hitArea = BoxAssetSanitizer.cleanCell(hit.optString("area", ""));
                    if (suggestedArea.isEmpty() && !hitArea.isEmpty()) suggestedArea = hitArea;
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
                ins.bindString(13, "");
                ins.bindLong(14, now);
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
                .put("movedFromOther", movedFromOther)
                .put("dupInOtherBox", dupInOtherBox)
                .put("rejectedCodes", new JSONArray(rejectedCodes))
                .put("autoFilledBoxNo", autoFilledBoxNo)
                .put("suggestedArea", suggestedArea)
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
        String slotStatus = params.optString("slotStatus", "").trim();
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
                "INSERT OR REPLACE INTO survey_slots(box_id,project_id,slotIndex,rowNo,colNo,state,asset,account,custName,voltage,matchedDb,slotNote,slotStatus,updatedAt) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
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
            ins.bindString(13, slotStatus);
            ins.bindLong(14, now);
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
                     "SELECT s.id,s.asset,s.account,s.custName,s.matchedDb FROM survey_slots s JOIN survey_boxes b ON b.id=s.box_id "
                             + "WHERE s.project_id=? AND COALESCE(b.deletedAt,0)=0 AND s.state='meter'",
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
        sb.append("台区项目,表箱编号,表箱规格,总表位,已装数,故障位,剩余空位,纬度(WGS84),经度(WGS84),定位精度(m),表箱标签(进场/隐患),表箱备注,表位序号,表位名称,行号(自下而上),列号(自左向右),表位状态,电表资产号,户号,户名,电压等级,是否已匹配台账,表位标记,表位备注\r\n");
        JSONArray boxes = proj.optJSONArray("boxes");
        if (boxes != null) {
            for (int i = 0; i < boxes.length(); i++) {
                JSONObject bx = getBox(boxes.getJSONObject(i).getString("id"));
                JSONArray tagsArr = bx.optJSONArray("tags");
                String tagsStr = joinJsonStrings(tagsArr, "、");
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
                            .append(csv(tagsStr)).append(',')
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
                            .append(csv(slotStatusLabel(s.optString("slotStatus")))).append(',')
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
                String tagsStr = joinJsonStrings(bx.optJSONArray("tags"), "、");
                if (!tagsStr.isEmpty()) desc.append("<br/>🏷 标签: ").append(tagsStr);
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
                        String sLbl = slotStatusLabel(s.optString("slotStatus"));
                        String sNt = s.optString("slotNote", "").trim();
                        if (!sLbl.isEmpty() || !sNt.isEmpty()) {
                            desc.append(" (").append(sLbl).append(!sLbl.isEmpty() && !sNt.isEmpty() ? "·" : "").append(sNt).append(")");
                        }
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
                        // Also write slotNote & slotStatus back to main DB `notes` & `record_tags` (no more silent loss!)
                        String sNote = s.optString("slotNote", "").trim();
                        String sStat = s.optString("slotStatus", "").trim();
                        if (!sNote.isEmpty() || !sStat.isEmpty()) {
                            String mappedNoteStatus = mapSlotStatusToNoteStatus(sStat);
                            if (!sNote.isEmpty() || !mappedNoteStatus.isEmpty()) {
                                String curPhone = "", curRemark = "", curStatus = "";
                                try (Cursor nc = d.rawQuery(
                                        "SELECT COALESCE(phone,''),COALESCE(remark,''),COALESCE(status,'') FROM notes WHERE dataset_id=? AND record_id=?",
                                        new String[]{activeDb, String.valueOf(recId)})) {
                                    if (nc.moveToFirst()) {
                                        curPhone = nc.getString(0);
                                        curRemark = nc.getString(1);
                                        curStatus = nc.getString(2);
                                    }
                                }
                                String nextRemark = curRemark;
                                if (!sNote.isEmpty() && !curRemark.contains(sNote)) {
                                    nextRemark = curRemark.isEmpty() ? sNote : (curRemark + "；" + sNote);
                                }
                                String nextStatus = !mappedNoteStatus.isEmpty() ? mappedNoteStatus : curStatus;
                                try (SQLiteStatement nSt = d.compileStatement(
                                        "INSERT OR REPLACE INTO notes(dataset_id,record_id,phone,remark,status,updatedAt,author) VALUES(?,?,?,?,?,?,?)")) {
                                    nSt.bindString(1, activeDb);
                                    nSt.bindLong(2, recId);
                                    nSt.bindString(3, curPhone);
                                    nSt.bindString(4, nextRemark);
                                    nSt.bindString(5, nextStatus);
                                    nSt.bindLong(6, now);
                                    nSt.bindString(7, cleanAuthor);
                                    nSt.executeInsert();
                                }
                            }
                            if ("pv".equals(sStat) || "ev".equals(sStat)) {
                                String curTags = "";
                                try (Cursor tc = d.rawQuery("SELECT COALESCE(tags,'') FROM record_tags WHERE dataset_id=? AND record_id=?",
                                        new String[]{activeDb, String.valueOf(recId)})) {
                                    if (tc.moveToFirst()) curTags = tc.getString(0);
                                }
                                String mergedTags = MeterCategoryRules.mergeTagsCsv(curTags, sStat);
                                try (SQLiteStatement tSt = d.compileStatement(
                                        "INSERT OR REPLACE INTO record_tags(dataset_id,record_id,tags,updatedAt) VALUES(?,?,?,?)")) {
                                    tSt.bindString(1, activeDb);
                                    tSt.bindLong(2, recId);
                                    tSt.bindString(3, mergedTags);
                                    tSt.bindLong(4, now);
                                    tSt.executeInsert();
                                }
                            }
                        }
                        updatedRecords++;
                    }
                }

                if (syncedBoxKeys.isEmpty() && !boxNo.isEmpty()) syncedBoxKeys.add(boxNo);
                JSONArray boxTagsArr = bx.optJSONArray("tags");
                boolean hasBoxTags = boxTagsArr != null && boxTagsArr.length() > 0;
                boolean boxGpsWritten = false;
                for (String targetKey : syncedBoxKeys) {
                    if (hasGps) {
                        if (store.saveBoxLocationRespectingManual(targetKey, lat, lng, acc, locLbl, cleanAuthor, locSrc)) {
                            boxGpsWritten = true;
                        }
                    }
                    if (!remark.isEmpty() || hasBoxTags) {
                        String existingTagsJson = "[]", existingNote = "";
                        try (Cursor pc = d.rawQuery("SELECT COALESCE(tags,'[]'),COALESCE(note,'') FROM box_profiles WHERE boxAsset=? COLLATE NOCASE LIMIT 1",
                                new String[]{targetKey})) {
                            if (pc.moveToFirst()) {
                                existingTagsJson = pc.getString(0);
                                existingNote = pc.getString(1);
                            }
                        }
                        JSONArray mergedTags = parseTagsArray(existingTagsJson);
                        Set<String> tagSet = new LinkedHashSet<>();
                        for (int ti = 0; ti < mergedTags.length(); ti++) tagSet.add(mergedTags.optString(ti, ""));
                        if (boxTagsArr != null) {
                            for (int ti = 0; ti < boxTagsArr.length(); ti++) {
                                String tv = boxTagsArr.optString(ti, "").trim();
                                if (!tv.isEmpty() && tagSet.add(tv)) mergedTags.put(tv);
                            }
                        }
                        String mergedNote = existingNote;
                        if (!remark.isEmpty() && !existingNote.contains(remark)) {
                            mergedNote = existingNote.isEmpty() ? remark : (existingNote + "；" + remark);
                        }
                        try (SQLiteStatement pr = d.compileStatement(
                                "INSERT OR REPLACE INTO box_profiles(boxAsset,tags,note,updatedAt,author) VALUES(?,?,?,?,?)")) {
                            pr.bindString(1, targetKey);
                            pr.bindString(2, mergedTags.toString());
                            pr.bindString(3, mergedNote);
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

    /** Looks up existing meters in main DB for a scanned boxAsset so user can 1-tap prefill legacy boxes. */
    public synchronized JSONObject lookupBoxInMainDb(String boxNo) throws JSONException {
        JSONArray meters = store.findBoxMetersForSurvey(boxNo);
        return new JSONObject()
                .put("boxNo", boxNo == null ? "" : boxNo.trim())
                .put("count", meters.length())
                .put("meters", meters);
    }

    /** Prefills a survey box with known main-DB meters for that boxAsset (preserving valid R×C positions). */
    public synchronized JSONObject prefillBoxFromMainDb(String projectId, String boxId, String boxNo) throws JSONException {
        SQLiteDatabase d = db();
        JSONArray meters = store.findBoxMetersForSurvey(boxNo);
        if (meters.length() == 0) return new JSONObject().put("added", 0).put("box", getBox(boxId));
        int totalSlots = 6, gridRows = 3, gridCols = 2;
        try (Cursor bc = d.rawQuery("SELECT totalSlots,gridRows,gridCols FROM survey_boxes WHERE id=?", new String[]{boxId})) {
            if (!bc.moveToFirst()) throw new IllegalArgumentException("未找到该表箱");
            totalSlots = Math.max(1, bc.getInt(0));
            gridRows = Math.max(1, bc.getInt(1));
            gridCols = Math.max(1, bc.getInt(2));
        }
        Set<Integer> occupied = new HashSet<>();
        Set<String> existingAssets = new HashSet<>();
        try (Cursor sc = d.rawQuery("SELECT slotIndex,asset FROM survey_slots WHERE box_id=? AND state IN ('meter','disabled')", new String[]{boxId})) {
            while (sc.moveToNext()) {
                occupied.add(sc.getInt(0));
                String a = sc.getString(1);
                if (a != null && !a.trim().isEmpty()) existingAssets.add(a.trim().toLowerCase(Locale.ROOT));
            }
        }
        int added = 0;
        String suggestedArea = "";
        long now = System.currentTimeMillis();
        d.beginTransaction();
        try (SQLiteStatement ins = d.compileStatement(
                "INSERT OR REPLACE INTO survey_slots(box_id,project_id,slotIndex,rowNo,colNo,state,asset,account,custName,voltage,matchedDb,slotNote,slotStatus,updatedAt) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            for (int i = 0; i < meters.length(); i++) {
                JSONObject m = meters.getJSONObject(i);
                String asset = m.optString("asset", "").trim();
                if (asset.isEmpty() || existingAssets.contains(asset.toLowerCase(Locale.ROOT))) continue;
                existingAssets.add(asset.toLowerCase(Locale.ROOT));
                if (suggestedArea.isEmpty()) suggestedArea = BoxAssetSanitizer.cleanCell(m.optString("area", ""));

                int slotIdx = 0;
                try {
                    int r = Integer.parseInt(m.optString("boxRow", "").replaceAll("[^0-9]", ""));
                    int c = Integer.parseInt(m.optString("boxColumn", "").replaceAll("[^0-9]", ""));
                    if (r >= 1 && c >= 1 && c <= gridCols) {
                        int candidate = (r - 1) * gridCols + c;
                        if (candidate >= 1 && candidate <= 48 && !occupied.contains(candidate)) slotIdx = candidate;
                    }
                } catch (Exception ignored) {}
                if (slotIdx <= 0) {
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
                ins.clearBindings();
                ins.bindString(1, boxId);
                ins.bindString(2, projectId);
                ins.bindLong(3, slotIdx);
                ins.bindLong(4, ((slotIdx - 1) / gridCols) + 1);
                ins.bindLong(5, ((slotIdx - 1) % gridCols) + 1);
                ins.bindString(6, "meter");
                ins.bindString(7, asset);
                ins.bindString(8, m.optString("account", ""));
                ins.bindString(9, m.optString("name", ""));
                ins.bindString(10, m.optString("voltage", ""));
                ins.bindLong(11, 1);
                ins.bindString(12, "");
                ins.bindString(13, "");
                ins.bindLong(14, now);
                ins.executeInsert();
                added++;
            }
            touchProject(d, projectId, now);
            d.setTransactionSuccessful();
        } finally {
            d.endTransaction();
        }
        return new JSONObject().put("added", added).put("suggestedArea", suggestedArea).put("box", getBox(boxId));
    }

    public synchronized JSONArray listMainDbAreas(String query) throws JSONException {
        return store.listMainDbAreasForSurvey(query);
    }

    /** Returns live missing-meter checklist comparing boundArea in main DB vs all scanned meters in project. */
    public synchronized JSONObject getMissingMeters(String projectId) throws JSONException {
        SQLiteDatabase d = db();
        String boundArea = "";
        try (Cursor c = d.rawQuery("SELECT COALESCE(boundArea,'') FROM survey_projects WHERE id=?", new String[]{projectId})) {
            if (c.moveToFirst()) boundArea = c.getString(0) == null ? "" : c.getString(0).trim();
        }
        if (boundArea.isEmpty()) {
            return new JSONObject().put("boundArea", "").put("dbTotal", 0).put("scannedCount", 0).put("missingCount", 0).put("items", new JSONArray());
        }
        Set<String> scannedAssets = new HashSet<>();
        Set<String> scannedAccounts = new HashSet<>();
        try (Cursor c = d.rawQuery(
                "SELECT s.asset,s.account FROM survey_slots s JOIN survey_boxes b ON b.id=s.box_id WHERE s.project_id=? AND COALESCE(b.deletedAt,0)=0 AND s.state='meter'",
                new String[]{projectId})) {
            while (c.moveToNext()) {
                String as = c.getString(0), ac = c.getString(1);
                if (as != null && !as.trim().isEmpty()) scannedAssets.add(as.trim().toLowerCase(Locale.ROOT));
                if (ac != null && !ac.trim().isEmpty()) scannedAccounts.add(ac.trim().toLowerCase(Locale.ROOT));
            }
        }
        JSONArray areaRecs = store.listAreaRecordsForSurvey(boundArea);
        JSONArray missing = new JSONArray();
        int scanned = 0;
        for (int i = 0; i < areaRecs.length(); i++) {
            JSONObject r = areaRecs.getJSONObject(i);
            String ac = r.optString("account", "").toLowerCase(Locale.ROOT);
            String as = r.optString("asset", "").toLowerCase(Locale.ROOT);
            if ((!ac.isEmpty() && scannedAccounts.contains(ac)) || (!as.isEmpty() && scannedAssets.contains(as))) {
                scanned++;
            } else {
                missing.put(r);
            }
        }
        return new JSONObject()
                .put("boundArea", boundArea)
                .put("dbTotal", areaRecs.length())
                .put("scannedCount", scanned)
                .put("missingCount", missing.length())
                .put("items", missing);
    }

    /** Generates a concise WeChat-ready handover / defect / vacancy report for the district. */
    public synchronized JSONObject buildProjectSummaryText(String projectId) throws JSONException {
        JSONObject proj = getProject(projectId);
        StringBuilder sb = new StringBuilder();
        sb.append("【新台区表箱建档汇总】\n");
        sb.append("台区：").append(proj.optString("name", "")).append('\n');
        sb.append("统计：共 ").append(proj.optInt("totalBoxes")).append(" 箱 · ")
                .append(proj.optInt("totalSlots")).append(" 表位 · 已装 ")
                .append(proj.optInt("installedMeters")).append(" 块 · 可用空位 ")
                .append(proj.optInt("vacantSlots")).append(" 个");
        if (proj.optInt("disabledSlots") > 0) sb.append(" · 故障位 ").append(proj.optInt("disabledSlots")).append(" 个");
        sb.append('\n');
        if (!proj.optString("boundArea", "").isEmpty() && proj.optInt("dbAreaTotal") > 0) {
            sb.append("台区覆盖：已扫 ").append(proj.optInt("areaScanned")).append("/")
                    .append(proj.optInt("dbAreaTotal")).append(" 户")
                    .append(proj.optInt("areaMissing") > 0 ? ("（漏扫 " + proj.optInt("areaMissing") + " 户）") : "（已全部清零✓）")
                    .append('\n');
        }
        if (proj.optInt("incompleteBoxes") > 0) {
            sb.append("待补资料：").append(proj.optInt("incompleteBoxes")).append(" 个表箱缺定位或照片\n");
        }
        JSONArray boxes = proj.optJSONArray("boxes");
        List<String> hazards = new ArrayList<>();
        List<String> vacants = new ArrayList<>();
        if (boxes != null) {
            for (int i = 0; i < boxes.length(); i++) {
                JSONObject b = boxes.getJSONObject(i);
                String bn = b.optString("boxNo", "");
                if (b.optInt("vacantCount") > 0) {
                    vacants.add(bn + "(剩" + b.optInt("vacantCount") + "位)");
                }
                List<String> hItems = new ArrayList<>();
                JSONArray tg = b.optJSONArray("tags");
                if (tg != null) {
                    for (int t = 0; t < tg.length(); t++) hItems.add(tg.optString(t));
                }
                if (b.optInt("disabledCount") > 0) hItems.add("故障位×" + b.optInt("disabledCount"));
                if (!b.optString("remark", "").isEmpty()) hItems.add(b.optString("remark"));
                // Also inspect slot notes/status if box flagged hazard
                if (b.optBoolean("hasHazard", false)) {
                    JSONObject fullBox = getBox(b.getString("id"));
                    JSONArray slots = fullBox.optJSONArray("slots");
                    if (slots != null) {
                        for (int j = 0; j < slots.length(); j++) {
                            JSONObject s = slots.getJSONObject(j);
                            String sLbl = slotStatusLabel(s.optString("slotStatus"));
                            String sNt = s.optString("slotNote", "").trim();
                            if (!sLbl.isEmpty() || !sNt.isEmpty()) {
                                hItems.add(s.optInt("rowNo") + "-" + s.optInt("colNo") + " " + sLbl + (!sLbl.isEmpty() && !sNt.isEmpty() ? ":" : "") + sNt);
                            }
                        }
                    }
                }
                if (!hItems.isEmpty()) {
                    hazards.add("· " + bn + "：" + String.join(" / ", hItems));
                }
            }
        }
        if (!hazards.isEmpty()) {
            sb.append("\n【现场标注与隐患（").append(hazards.size()).append(" 箱）】\n");
            for (String h : hazards) sb.append(h).append('\n');
        }
        if (!vacants.isEmpty()) {
            sb.append("\n【有空位表箱（").append(vacants.size()).append(" 箱）】\n");
            sb.append(String.join("、", vacants)).append('\n');
        }
        return new JSONObject().put("text", sb.toString().trim());
    }

    /** Exports a portable multi-colleague collaboration package (.tssurvey.zip) with survey JSON + box/street photos. */
    public synchronized JSONObject exportBundleZip(String projectId) throws Exception {
        JSONObject proj = getProject(projectId);
        JSONArray boxes = proj.optJSONArray("boxes");
        JSONArray fullBoxes = new JSONArray();
        Map<String, byte[]> photoEntries = new LinkedHashMap<>();
        if (boxes != null) {
            for (int i = 0; i < boxes.length(); i++) {
                String bid = boxes.getJSONObject(i).getString("id");
                JSONObject bx = getBox(bid);
                byte[] near = store.getBoxPhotoBytes("survey:" + bid);
                if (near != null && near.length > 64) {
                    String path = "photos/" + bid + "_near.jpg";
                    photoEntries.put(path, near);
                    bx.put("nearPhotoEntry", path);
                }
                byte[] street = store.getBoxPhotoBytes("survey:" + bid + ":street");
                if (street != null && street.length > 64) {
                    String path = "photos/" + bid + "_street.jpg";
                    photoEntries.put(path, street);
                    bx.put("streetPhotoEntry", path);
                }
                fullBoxes.put(bx);
            }
        }
        JSONObject manifest = new JSONObject()
                .put("schema", "tongshi.survey.bundle.v1")
                .put("exportedAt", System.currentTimeMillis())
                .put("projectName", proj.optString("name", "新台区建档"))
                .put("boundArea", proj.optString("boundArea", ""))
                .put("note", proj.optString("note", ""))
                .put("boxes", fullBoxes);

        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(8192, photoEntries.size() * 48000));
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            zos.putNextEntry(new ZipEntry("survey.json"));
            zos.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            for (Map.Entry<String, byte[]> e : photoEntries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        String fileName = (proj.optString("name", "新台区") + "_建档协作包_"
                + new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(new Date()))
                .replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]", "_") + ".tssurvey.zip";
        byte[] zipBytes = bos.toByteArray();
        return new JSONObject()
                .put("fileName", fileName)
                .put("boxCount", fullBoxes.length())
                .put("photoCount", photoEntries.size())
                .put("bytesB64", Base64.getEncoder().encodeToString(zipBytes));
    }

    /** Merges a colleague's .tssurvey.zip into targetProjectId (or creates a new project if empty), deduplicating boxes/meters & importing dual photos. */
    public synchronized JSONObject mergeBundleZip(String targetProjectId, byte[] zipBytes, String author) throws Exception {
        if (zipBytes == null || zipBytes.length < 32) throw new IOException("建档包文件为空或已损坏");
        String manifestJson = null;
        Map<String, byte[]> media = new HashMap<>();
        long totalMediaBytes = 0L;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry ze;
            while ((ze = zis.getNextEntry()) != null) {
                String name = ze.getName().replace('\\', '/');
                if (ze.isDirectory() || name.contains("..")) continue;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = zis.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 8 * 1024 * 1024) break;
                }
                if ("survey.json".equalsIgnoreCase(name)) {
                    manifestJson = new String(out.toByteArray(), StandardCharsets.UTF_8);
                } else if (name.toLowerCase(Locale.ROOT).startsWith("photos/") && totalMediaBytes < 64L * 1024L * 1024L) {
                    byte[] img = out.toByteArray();
                    if (img.length >= 64) {
                        media.put(name, img);
                        totalMediaBytes += img.length;
                    }
                }
            }
        }
        if (manifestJson == null || manifestJson.trim().isEmpty()) {
            throw new IOException("不是有效的电能表速查建档包（缺少 survey.json）");
        }
        JSONObject manifest = new JSONObject(manifestJson);
        if (!manifest.optString("schema", "").startsWith("tongshi.survey.bundle")) {
            throw new IOException("不支持的建档包格式");
        }

        String pid = targetProjectId == null ? "" : targetProjectId.trim();
        if (pid.isEmpty()) {
            JSONObject created = saveProject(new JSONObject()
                    .put("name", manifest.optString("projectName", "导入建档台区"))
                    .put("boundArea", manifest.optString("boundArea", ""))
                    .put("note", manifest.optString("note", "")));
            pid = created.getString("id");
        }

        SQLiteDatabase d = db();
        // Index existing boxes in target project by real boxNo and by meter asset
        Map<String, String> boxByRealNo = new HashMap<>();
        Map<String, String> boxByMeterAsset = new HashMap<>();
        try (Cursor c = d.rawQuery("SELECT id,boxNo FROM survey_boxes WHERE project_id=? AND COALESCE(deletedAt,0)=0", new String[]{pid})) {
            while (c.moveToNext()) {
                String bid = c.getString(0);
                String bn = c.getString(1) == null ? "" : c.getString(1).trim();
                if (!bn.isEmpty() && !bn.matches("^箱-\\d+$") && !"未命名表箱".equals(bn)) {
                    boxByRealNo.put(bn.toLowerCase(Locale.ROOT), bid);
                }
            }
        }
        try (Cursor c = d.rawQuery("SELECT s.box_id,s.asset FROM survey_slots s JOIN survey_boxes b ON b.id=s.box_id WHERE s.project_id=? AND COALESCE(b.deletedAt,0)=0 AND s.state='meter' AND s.asset<>''", new String[]{pid})) {
            while (c.moveToNext()) {
                boxByMeterAsset.put(c.getString(1).trim().toLowerCase(Locale.ROOT), c.getString(0));
            }
        }

        int boxesAdded = 0, boxesMerged = 0, metersAdded = 0, photosMerged = 0;
        JSONArray inBoxes = manifest.optJSONArray("boxes");
        if (inBoxes != null) {
            for (int i = 0; i < inBoxes.length(); i++) {
                JSONObject ib = inBoxes.getJSONObject(i);
                String inBoxNo = ib.optString("boxNo", "").trim();
                boolean inPlaceholder = inBoxNo.isEmpty() || inBoxNo.matches("^箱-\\d+$") || "未命名表箱".equals(inBoxNo);
                String matchedBid = !inPlaceholder ? boxByRealNo.get(inBoxNo.toLowerCase(Locale.ROOT)) : null;
                JSONArray inSlots = ib.optJSONArray("slots");
                if (matchedBid == null && inSlots != null) {
                    for (int j = 0; j < inSlots.length(); j++) {
                        JSONObject s = inSlots.getJSONObject(j);
                        String a = s.optString("asset", "").trim().toLowerCase(Locale.ROOT);
                        if (!a.isEmpty() && boxByMeterAsset.containsKey(a)) {
                            matchedBid = boxByMeterAsset.get(a);
                            break;
                        }
                    }
                }
                String targetBid;
                if (matchedBid == null) {
                    JSONObject nb = saveBox(new JSONObject()
                            .put("projectId", pid)
                            .put("boxNo", inPlaceholder ? "" : inBoxNo)
                            .put("specLabel", ib.optString("specLabel", "6位(3×2)"))
                            .put("totalSlots", ib.optInt("totalSlots", 6))
                            .put("gridRows", ib.optInt("gridRows", 3))
                            .put("gridCols", ib.optInt("gridCols", 2))
                            .put("lat", ib.optDouble("lat", 0))
                            .put("lng", ib.optDouble("lng", 0))
                            .put("accuracy", ib.optDouble("accuracy", 0))
                            .put("locSource", ib.optString("locSource", ""))
                            .put("locLabel", ib.optString("locLabel", ""))
                            .put("remark", ib.optString("remark", ""))
                            .put("tags", ib.optJSONArray("tags") != null ? ib.optJSONArray("tags") : new JSONArray()));
                    targetBid = nb.getString("id");
                    if (!inPlaceholder) boxByRealNo.put(inBoxNo.toLowerCase(Locale.ROOT), targetBid);
                    boxesAdded++;
                } else {
                    targetBid = matchedBid;
                    JSONObject cur = getBox(targetBid);
                    JSONObject patch = new JSONObject()
                            .put("projectId", pid)
                            .put("id", targetBid)
                            .put("boxNo", cur.optString("boxNo"))
                            .put("specLabel", cur.optString("specLabel"))
                            .put("totalSlots", Math.max(cur.optInt("totalSlots"), ib.optInt("totalSlots")))
                            .put("gridRows", cur.optInt("gridRows"))
                            .put("gridCols", cur.optInt("gridCols"));
                    // Merge tags
                    JSONArray mergedTags = parseTagsArray(cur.optJSONArray("tags") != null ? cur.optJSONArray("tags").toString() : "[]");
                    Set<String> seenT = new LinkedHashSet<>();
                    for (int t = 0; t < mergedTags.length(); t++) seenT.add(mergedTags.optString(t));
                    JSONArray itags = ib.optJSONArray("tags");
                    if (itags != null) {
                        for (int t = 0; t < itags.length(); t++) {
                            String v = itags.optString(t, "").trim();
                            if (!v.isEmpty() && seenT.add(v)) mergedTags.put(v);
                        }
                    }
                    patch.put("tags", mergedTags);
                    String curR = cur.optString("remark", "").trim();
                    String inR = ib.optString("remark", "").trim();
                    patch.put("remark", (!inR.isEmpty() && !curR.contains(inR)) ? (curR.isEmpty() ? inR : curR + "；" + inR) : curR);
                    // Upgrade GPS if target lacks GPS or incoming is manual/more accurate
                    boolean curHasGps = cur.optBoolean("hasGps", false);
                    boolean inHasGps = Math.abs(ib.optDouble("lat", 0)) > 0.0001 || Math.abs(ib.optDouble("lng", 0)) > 0.0001;
                    boolean curManual = "manual".equals(cur.optString("locSource"));
                    boolean inBetter = inHasGps && (!curHasGps || (!curManual && ("manual".equals(ib.optString("locSource")) || ib.optDouble("accuracy", 999) < cur.optDouble("accuracy", 999))));
                    if (inBetter) {
                        patch.put("lat", ib.optDouble("lat")).put("lng", ib.optDouble("lng"))
                                .put("accuracy", ib.optDouble("accuracy", 0))
                                .put("locSource", ib.optString("locSource", ""))
                                .put("locLabel", ib.optString("locLabel", ""));
                    }
                    saveBox(patch);
                    boxesMerged++;
                }

                // Merge slots (skip already-recorded meter assets)
                if (inSlots != null) {
                    JSONObject curBox = getBox(targetBid);
                    Set<Integer> occ = new HashSet<>();
                    JSONArray curSlots = curBox.optJSONArray("slots");
                    if (curSlots != null) {
                        for (int j = 0; j < curSlots.length(); j++) {
                            JSONObject cs = curSlots.getJSONObject(j);
                            if (!"empty".equals(cs.optString("state"))) occ.add(cs.optInt("slotIndex"));
                        }
                    }
                    for (int j = 0; j < inSlots.length(); j++) {
                        JSONObject s = inSlots.getJSONObject(j);
                        String st = s.optString("state", "empty");
                        if ("empty".equals(st)) continue;
                        String asset = s.optString("asset", "").trim();
                        if ("meter".equals(st) && !asset.isEmpty() && boxByMeterAsset.containsKey(asset.toLowerCase(Locale.ROOT))) {
                            continue;
                        }
                        int slotIdx = s.optInt("slotIndex", 0);
                        if (slotIdx <= 0 || occ.contains(slotIdx)) {
                            slotIdx = 1;
                            while (occ.contains(slotIdx)) slotIdx++;
                        }
                        occ.add(slotIdx);
                        updateSlot(new JSONObject()
                                .put("boxId", targetBid)
                                .put("slotIndex", slotIdx)
                                .put("state", st)
                                .put("asset", asset)
                                .put("account", s.optString("account", ""))
                                .put("custName", s.optString("custName", ""))
                                .put("voltage", s.optString("voltage", ""))
                                .put("matchedDb", s.optBoolean("matchedDb", false))
                                .put("slotNote", s.optString("slotNote", ""))
                                .put("slotStatus", s.optString("slotStatus", "")));
                        if ("meter".equals(st)) {
                            metersAdded++;
                            if (!asset.isEmpty()) boxByMeterAsset.put(asset.toLowerCase(Locale.ROOT), targetBid);
                        }
                    }
                }

                // Backfill near & street photos if target box doesn't have them yet
                String nearEntry = ib.optString("nearPhotoEntry", "");
                if (!nearEntry.isEmpty() && media.containsKey(nearEntry)) {
                    if (store.saveSurveyPhotoBytesIfEmpty("survey:" + targetBid, media.get(nearEntry), author)) photosMerged++;
                }
                String streetEntry = ib.optString("streetPhotoEntry", "");
                if (!streetEntry.isEmpty() && media.containsKey(streetEntry)) {
                    if (store.saveSurveyPhotoBytesIfEmpty("survey:" + targetBid + ":street", media.get(streetEntry), author)) photosMerged++;
                }
            }
        }
        return new JSONObject()
                .put("projectId", pid)
                .put("boxesAdded", boxesAdded)
                .put("boxesMerged", boxesMerged)
                .put("metersAdded", metersAdded)
                .put("photosMerged", photosMerged);
    }

    private static String joinJsonStrings(JSONArray arr, String sep) {
        if (arr == null || arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim();
            if (s.isEmpty()) continue;
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }
        return sb.toString();
    }

    private static String slotStatusLabel(String st) {
        if ("replace".equals(st)) return "待换表";
        if ("issue".equals(st)) return "异常";
        if ("fault".equals(st)) return "故障";
        if ("pv".equals(st)) return "光伏表";
        if ("ev".equals(st)) return "充电桩";
        if ("vacant_home".equals(st)) return "空房停电";
        return "";
    }

    private static String mapSlotStatusToNoteStatus(String st) {
        if ("replace".equals(st)) return "replace";
        if ("issue".equals(st)) return "issue";
        if ("fault".equals(st)) return "fault";
        return "";
    }

    private JSONObject readRawSlot(SQLiteDatabase d, String boxId, int slotIdx) throws JSONException {
        try (Cursor c = d.rawQuery(
                "SELECT project_id,state,asset,account,custName,voltage,matchedDb,slotNote,COALESCE(slotStatus,'') FROM survey_slots WHERE box_id=? AND slotIndex=?",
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
                    .put("slotNote", c.getString(7))
                    .put("slotStatus", c.getString(8));
        }
    }

    private void writeRawSlot(SQLiteDatabase d, String boxId, int slotIdx, int gridCols, JSONObject r, long now) {
        try (SQLiteStatement ins = d.compileStatement(
                "INSERT INTO survey_slots(box_id,project_id,slotIndex,rowNo,colNo,state,asset,account,custName,voltage,matchedDb,slotNote,slotStatus,updatedAt) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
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
            ins.bindString(13, r.optString("slotStatus", ""));
            ins.bindLong(14, now);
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
