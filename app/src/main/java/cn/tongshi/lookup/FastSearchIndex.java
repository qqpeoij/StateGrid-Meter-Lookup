package cn.tongshi.lookup;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free, pure-RAM full-field search & card-enrichment accelerator for the active dataset (v3).
 * Scans 35k-200k meter records in <1-4 ms on mobile CPUs without touching SQLite or waiting on background sync locks.
 */
final class FastSearchIndex {
    final String datasetId;
    final int size;
    private final String[] rawHeaders;
    private final String[] displayLabels;
    private final long[] id;
    private final String[] account;
    private final String[] name;
    private final String[] asset;
    private final String[] area;
    private final String[] phone;
    private final String[] boxAsset;
    private final String[] boxRow;
    private final String[] boxColumn;
    private final String[] standardArea;
    private final String[] address;
    private final String[] namePinyin;
    private final String[] areaPinyin;
    private final String[] noteRemark;
    private final String[] notePhone;
    private final String[] noteStatus;
    private final String[] voltage;
    private final String[] packedRow;
    private final String[] autoTags;
    private final Set<String> boxAssetsLower;

    private FastSearchIndex(
            String datasetId, int size, String[] rawHeaders, String[] displayLabels, long[] id,
            String[] account, String[] name, String[] asset, String[] area, String[] phone,
            String[] boxAsset, String[] boxRow, String[] boxColumn,
            String[] standardArea, String[] address, String[] namePinyin, String[] areaPinyin,
            String[] noteRemark, String[] notePhone, String[] noteStatus,
            String[] voltage, String[] packedRow, String[] autoTags,
            Set<String> boxAssetsLower
    ) {
        this.datasetId = datasetId;
        this.size = size;
        this.rawHeaders = rawHeaders == null ? new String[0] : rawHeaders;
        this.displayLabels = displayLabels == null ? new String[0] : displayLabels;
        this.id = id;
        this.account = account;
        this.name = name;
        this.asset = asset;
        this.area = area;
        this.phone = phone;
        this.boxAsset = boxAsset;
        this.boxRow = boxRow;
        this.boxColumn = boxColumn;
        this.standardArea = standardArea;
        this.address = address;
        this.namePinyin = namePinyin;
        this.areaPinyin = areaPinyin;
        this.noteRemark = noteRemark;
        this.notePhone = notePhone;
        this.noteStatus = noteStatus;
        this.voltage = voltage;
        this.packedRow = packedRow;
        this.autoTags = autoTags;
        this.boxAssetsLower = boxAssetsLower;
    }

    /** Fast single-pass parser for JSON string arrays written by JSONArray(List<String>). */
    static String[] parseRawFast(String rawJson) {
        if (rawJson == null || rawJson.isEmpty()) return new String[0];
        if (rawJson.indexOf('\\') >= 0) {
            try {
                JSONArray arr = new JSONArray(rawJson);
                String[] vals = new String[arr.length()];
                for (int i = 0; i < arr.length(); i++) vals[i] = nonNull(arr.optString(i, ""));
                return vals;
            } catch (Exception ignored) {
                return new String[0];
            }
        }
        int len = rawJson.length();
        int i = 0;
        while (i < len && rawJson.charAt(i) <= ' ') i++;
        if (i >= len || rawJson.charAt(i) != '[') return new String[0];
        i++;
        List<String> out = new ArrayList<>(24);
        while (i < len) {
            while (i < len && rawJson.charAt(i) <= ' ') i++;
            if (i >= len || rawJson.charAt(i) == ']') break;
            if (rawJson.charAt(i) == '"') {
                i++;
                int start = i;
                while (i < len && rawJson.charAt(i) != '"') i++;
                out.add(rawJson.substring(start, i));
                if (i < len) i++;
            } else {
                int start = i;
                while (i < len && rawJson.charAt(i) != ',' && rawJson.charAt(i) != ']') i++;
                String tok = rawJson.substring(start, i).trim();
                out.add("null".equals(tok) ? "" : tok);
            }
            while (i < len && rawJson.charAt(i) <= ' ') i++;
            if (i < len && rawJson.charAt(i) == ',') i++;
        }
        return out.toArray(new String[0]);
    }

    private static String packCols(String[] vals) {
        if (vals == null || vals.length == 0) return "";
        int totalLen = vals.length;
        for (String v : vals) if (v != null) totalLen += v.length();
        StringBuilder sb = new StringBuilder(totalLen);
        for (int i = 0; i < vals.length; i++) {
            if (i > 0) sb.append('\u0001');
            String raw = vals[i];
            if (raw != null && !raw.isEmpty()) {
                if (raw.indexOf('\u0001') >= 0) sb.append(raw.replace('\u0001', ' '));
                else sb.append(raw);
            }
        }
        return sb.toString();
    }

    private static String[] splitPackedRow(String packed, int minCols) {
        if (packed == null || packed.isEmpty()) return new String[0];
        int cap = Math.max(8, minCols);
        String[] out = new String[cap];
        int count = 0;
        int start = 0;
        int len = packed.length();
        for (int i = 0; i < len; i++) {
            if (packed.charAt(i) == '\u0001') {
                if (count == out.length) out = Arrays.copyOf(out, out.length << 1);
                out[count++] = packed.substring(start, i);
                start = i + 1;
            }
        }
        if (count == out.length) out = Arrays.copyOf(out, out.length + 1);
        out[count++] = packed.substring(start, len);
        return count == out.length ? out : Arrays.copyOf(out, count);
    }

    static FastSearchIndex build(SQLiteDatabase db, String datasetId, int expectedRows) {
        int cap = Math.max(16, expectedRows);
        String[] rawHeaders = new String[0];
        try (Cursor hc = db.rawQuery("SELECT headers FROM datasets WHERE id=?", new String[]{datasetId})) {
            if (hc.moveToFirst()) {
                rawHeaders = parseRawFast(hc.getString(0));
            }
        } catch (Exception ignored) {}
        String[] trimmedHeaders = new String[rawHeaders.length];
        String[] displayLabels = new String[rawHeaders.length];
        for (int i = 0; i < rawHeaders.length; i++) {
            String h = rawHeaders[i] == null ? "" : rawHeaders[i].trim();
            trimmedHeaders[i] = h;
            displayLabels[i] = DataStore.displayLabel(h);
        }

        long[] ids = new long[cap];
        String[] accounts = new String[cap];
        String[] names = new String[cap];
        String[] assets = new String[cap];
        String[] areas = new String[cap];
        String[] phones = new String[cap];
        String[] boxAssets = new String[cap];
        String[] boxRows = new String[cap];
        String[] boxCols = new String[cap];
        String[] stdAreas = new String[cap];
        String[] addrs = new String[cap];
        String[] namePys = new String[cap];
        String[] areaPys = new String[cap];
        String[] remarks = new String[cap];
        String[] nPhones = new String[cap];
        String[] statuses = new String[cap];
        String[] voltages = new String[cap];
        String[] packedRows = new String[cap];
        String[] aTags = new String[cap];
        Set<String> boxSet = ConcurrentHashMap.newKeySet();

        int n = 0;
        String sql = "SELECT r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,"
                + "r.standardArea,r.address,r.namePinyin,r.areaPinyin,"
                + "COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,''),r.raw "
                + "FROM records r LEFT JOIN notes n ON n.dataset_id=r.dataset_id AND n.record_id=r.id "
                + "WHERE r.dataset_id=? ORDER BY r.id";
        try (Cursor c = db.rawQuery(sql, new String[]{datasetId})) {
            while (c.moveToNext()) {
                if (n == ids.length) {
                    int next = ids.length + (ids.length >> 1) + 16;
                    ids = Arrays.copyOf(ids, next);
                    accounts = Arrays.copyOf(accounts, next);
                    names = Arrays.copyOf(names, next);
                    assets = Arrays.copyOf(assets, next);
                    areas = Arrays.copyOf(areas, next);
                    phones = Arrays.copyOf(phones, next);
                    boxAssets = Arrays.copyOf(boxAssets, next);
                    boxRows = Arrays.copyOf(boxRows, next);
                    boxCols = Arrays.copyOf(boxCols, next);
                    stdAreas = Arrays.copyOf(stdAreas, next);
                    addrs = Arrays.copyOf(addrs, next);
                    namePys = Arrays.copyOf(namePys, next);
                    areaPys = Arrays.copyOf(areaPys, next);
                    remarks = Arrays.copyOf(remarks, next);
                    nPhones = Arrays.copyOf(nPhones, next);
                    statuses = Arrays.copyOf(statuses, next);
                    voltages = Arrays.copyOf(voltages, next);
                    packedRows = Arrays.copyOf(packedRows, next);
                    aTags = Arrays.copyOf(aTags, next);
                }
                ids[n] = c.getLong(0);
                accounts[n] = nonNull(c.getString(1));
                names[n] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(c.getString(2));
                assets[n] = nonNull(c.getString(3));
                areas[n] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(c.getString(4));
                phones[n] = nonNull(c.getString(5));
                String bx = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(c.getString(6));
                boxAssets[n] = bx;
                if (!bx.isEmpty()) boxSet.add(bx.toLowerCase(Locale.ROOT));
                boxRows[n] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(c.getString(7));
                boxCols[n] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(c.getString(8));
                stdAreas[n] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(c.getString(9));
                addrs[n] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(c.getString(10));
                namePys[n] = nonNull(c.getString(11));
                areaPys[n] = nonNull(c.getString(12));
                remarks[n] = nonNull(c.getString(13));
                nPhones[n] = nonNull(c.getString(14));
                statuses[n] = NoteBackup.normalizeStatus(c.getString(15));
                String[] vals = parseRawFast(c.getString(16));
                voltages[n] = cn.tongshi.lookup.core.repo.MeterCategoryRules.extractVoltageLevel(trimmedHeaders, vals);
                packedRows[n] = packCols(vals);
                aTags[n] = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(trimmedHeaders, vals);
                n++;
            }
        }
        return new FastSearchIndex(
                datasetId, n, trimmedHeaders, displayLabels, ids,
                accounts, names, assets, areas, phones,
                boxAssets, boxRows, boxCols,
                stdAreas, addrs, namePys, areaPys,
                remarks, nPhones, statuses, voltages, packedRows, aTags, boxSet
        );
    }

    /** Serializes the flat search arrays to a compact binary snapshot (v3) for near-instant cold starts. */
    boolean saveToFile(File target, int rev) {
        if (target == null) return false;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        File tmp = new File(parent, target.getName() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp), 65536))) {
            out.writeInt(0x54534931); // "TSI1"
            out.writeInt(3);          // format version v3 (full packedRow + headers + voltage + autoTags)
            writeStr(out, datasetId);
            out.writeInt(rev);
            out.writeInt(size);
            out.writeInt(rawHeaders.length);
            writeStrArray(out, rawHeaders, rawHeaders.length);
            out.writeInt(displayLabels.length);
            writeStrArray(out, displayLabels, displayLabels.length);
            for (int i = 0; i < size; i++) out.writeLong(id[i]);
            writeStrArray(out, account, size);
            writeStrArray(out, name, size);
            writeStrArray(out, asset, size);
            writeStrArray(out, area, size);
            writeStrArray(out, phone, size);
            writeStrArray(out, boxAsset, size);
            writeStrArray(out, boxRow, size);
            writeStrArray(out, boxColumn, size);
            writeStrArray(out, standardArea, size);
            writeStrArray(out, address, size);
            writeStrArray(out, namePinyin, size);
            writeStrArray(out, areaPinyin, size);
            writeStrArray(out, noteRemark, size);
            writeStrArray(out, notePhone, size);
            writeStrArray(out, noteStatus, size);
            writeStrArray(out, voltage, size);
            writeStrArray(out, packedRow, size);
            writeStrArray(out, autoTags, size);
            out.flush();
        } catch (Throwable ignored) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        if (target.exists() && !target.delete()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        return tmp.renameTo(target);
    }

    /** Loads a precomputed binary index snapshot (v3) if header, row count, and revision match exactly. */
    static FastSearchIndex loadFromFile(File file, String expectedDatasetId, int expectedRows, int expectedRev) {
        if (file == null || !file.isFile() || expectedDatasetId == null) return null;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 65536))) {
            int magic = in.readInt();
            int ver = in.readInt();
            if (magic != 0x54534931 || ver != 3) return null;
            String dsId = readStr(in);
            int rev = in.readInt();
            int n = in.readInt();
            if (!expectedDatasetId.equals(dsId) || rev != expectedRev || n != expectedRows || n < 0 || n > 500000) {
                return null;
            }
            int rhLen = in.readInt();
            if (rhLen < 0 || rhLen > 2000) return null;
            String[] rawHeaders = readStrArray(in, rhLen);
            int dlLen = in.readInt();
            if (dlLen < 0 || dlLen > 2000) return null;
            String[] displayLabels = readStrArray(in, dlLen);
            long[] ids = new long[n];
            for (int i = 0; i < n; i++) ids[i] = in.readLong();
            String[] accounts = readStrArray(in, n);
            String[] names = readStrArray(in, n);
            String[] assets = readStrArray(in, n);
            String[] areas = readStrArray(in, n);
            String[] phones = readStrArray(in, n);
            String[] boxAssets = readStrArray(in, n);
            String[] boxRows = readStrArray(in, n);
            String[] boxCols = readStrArray(in, n);
            String[] stdAreas = readStrArray(in, n);
            String[] addrs = readStrArray(in, n);
            String[] namePys = readStrArray(in, n);
            String[] areaPys = readStrArray(in, n);
            String[] remarks = readStrArray(in, n);
            String[] nPhones = readStrArray(in, n);
            String[] statuses = readStrArray(in, n);
            String[] voltages = readStrArray(in, n);
            String[] packedRows = readStrArray(in, n);
            String[] aTags = readStrArray(in, n);
            Set<String> boxSet = ConcurrentHashMap.newKeySet();
            for (int i = 0; i < n; i++) {
                if (!boxAssets[i].isEmpty()) boxSet.add(boxAssets[i].toLowerCase(Locale.ROOT));
            }
            return new FastSearchIndex(
                    dsId, n, rawHeaders, displayLabels, ids,
                    accounts, names, assets, areas, phones,
                    boxAssets, boxRows, boxCols,
                    stdAreas, addrs, namePys, areaPys,
                    remarks, nPhones, statuses, voltages, packedRows, aTags, boxSet
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeStr(DataOutputStream out, String s) throws IOException {
        if (s == null || s.isEmpty()) { out.writeInt(0); return; }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String readStr(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len <= 0) return "";
        if (len > 4 * 1024 * 1024) throw new IOException("string too large");
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeStrArray(DataOutputStream out, String[] arr, int n) throws IOException {
        for (int i = 0; i < n; i++) writeStr(out, arr[i]);
    }

    private static String[] readStrArray(DataInputStream in, int n) throws IOException {
        String[] arr = new String[n];
        for (int i = 0; i < n; i++) arr[i] = readStr(in);
        return arr;
    }

    /** O(log N) in-place note update so editing a note never forces a 35k-row index rebuild. */
    void updateNote(long recordId, String remark, String phoneVal, String statusVal) {
        int pos = Arrays.binarySearch(id, 0, size, recordId);
        if (pos >= 0) {
            noteRemark[pos] = nonNull(remark);
            notePhone[pos] = nonNull(phoneVal);
            noteStatus[pos] = NoteBackup.normalizeStatus(statusVal);
        }
    }

    /** O(log N) in-place record update so field edits reflect in search immediately with 0 rebuild lag. */
    void updateRecordFields(long recordId, String accVal, String nameVal, String assetVal,
                            String areaVal, String phoneVal, String boxVal, String rowVal, String colVal,
                            String stdAreaVal, String addrVal, String namePyVal, String areaPyVal) {
        updateRecordFields(recordId, accVal, nameVal, assetVal, areaVal, phoneVal, boxVal, rowVal, colVal,
                stdAreaVal, addrVal, namePyVal, areaPyVal, null, null);
    }

    void updateRecordFields(long recordId, String accVal, String nameVal, String assetVal,
                            String areaVal, String phoneVal, String boxVal, String rowVal, String colVal,
                            String stdAreaVal, String addrVal, String namePyVal, String areaPyVal,
                            String[] headers, String rawJson) {
        int pos = Arrays.binarySearch(id, 0, size, recordId);
        if (pos >= 0) {
            account[pos] = nonNull(accVal);
            name[pos] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(nameVal);
            asset[pos] = nonNull(assetVal);
            area[pos] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(areaVal);
            phone[pos] = nonNull(phoneVal);
            String bx = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(boxVal);
            boxAsset[pos] = bx;
            if (!bx.isEmpty()) boxAssetsLower.add(bx.toLowerCase(Locale.ROOT));
            boxRow[pos] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(rowVal);
            boxColumn[pos] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(colVal);
            standardArea[pos] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(stdAreaVal);
            address[pos] = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanCell(addrVal);
            namePinyin[pos] = nonNull(namePyVal);
            areaPinyin[pos] = nonNull(areaPyVal);
            if (rawJson != null) {
                String[] vals = parseRawFast(rawJson);
                packedRow[pos] = packCols(vals);
                String[] hdr = (headers != null && headers.length > 0) ? headers : rawHeaders;
                voltage[pos] = cn.tongshi.lookup.core.repo.MeterCategoryRules.extractVoltageLevel(hdr, vals);
                autoTags[pos] = cn.tongshi.lookup.core.repo.MeterCategoryRules.detectTagsCsv(hdr, vals);
            }
        }
    }

    /** Returns record IDs matching a strict auto-tag or manual tag key without querying SQLite autoTags. */
    List<Long> matchTagIds(String tagKey, Set<Long> manualIds) {
        List<Long> out = new ArrayList<>();
        String tk = cn.tongshi.lookup.core.repo.MeterCategoryRules.normalizeTagKey(tagKey);
        if (tk.isEmpty()) return out;
        for (int i = 0; i < size; i++) {
            long rid = id[i];
            if ((manualIds != null && manualIds.contains(rid))
                    || (!autoTags[i].isEmpty() && cn.tongshi.lookup.core.repo.MeterCategoryRules.hasTag(autoTags[i], tk))) {
                out.add(rid);
            }
        }
        return out;
    }

    JSONObject search(String rawQuery, String mode, int limit, int offset) throws JSONException {
        return search(rawQuery, mode, limit, offset, false);
    }

    /**
     * Lock-free, pure-RAM full-field search + card enrichment (0 SQLite queries, 0 locks).
     * Populates voltage, tags, task info, custom homeCardCols, hasGps, and all-field matchedFields hints.
     */
    JSONObject searchEnriched(
            String rawQuery, String mode, int limit, int offset, boolean allFields,
            String homeCardColsCsv,
            Set<String> locatedKeys,
            Map<Long, String> manualTagsMap,
            Map<Long, String[]> taskItemsMap) throws JSONException {
        JSONObject res = search(rawQuery, mode, limit, offset, allFields);
        JSONArray items = res.optJSONArray("items");
        if (items == null || items.length() == 0) return res;

        Map<String, Integer> wantedIdx = null;
        if (homeCardColsCsv != null && !homeCardColsCsv.isEmpty() && rawHeaders.length > 0) {
            wantedIdx = new LinkedHashMap<>();
            for (String part : homeCardColsCsv.split(",")) {
                String cn = part == null ? "" : part.trim();
                if (cn.isEmpty()) continue;
                for (int h = 0; h < rawHeaders.length; h++) {
                    if (cn.equals(rawHeaders[h])) {
                        wantedIdx.put(cn, h);
                        break;
                    }
                }
            }
            if (wantedIdx.isEmpty()) wantedIdx = null;
        }

        String q = CsvParser.normalizeWidthAndSpaces(rawQuery).trim();
        String[] tokens = (allFields && !q.isEmpty()) ? splitTokens(q) : null;
        String[] needles = null;
        if (tokens != null && tokens.length > 0) {
            needles = new String[tokens.length];
            for (int t = 0; t < tokens.length; t++) needles[t] = tokens[t].toLowerCase(Locale.ROOT);
        }

        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            long rid = it.optLong("id", -1L);
            if (rid < 0) continue;
            int rowIdx = Arrays.binarySearch(id, 0, size, rid);
            if (rowIdx < 0) continue;

            // 1. Voltage level
            String volt = voltage[rowIdx];
            if (volt != null && !volt.isEmpty()) it.put("voltage", volt);

            // 2. Merged auto + manual tags
            String manualCsv = manualTagsMap != null ? manualTagsMap.get(rid) : null;
            String merged = cn.tongshi.lookup.core.repo.MeterCategoryRules.mergeTagsCsv(autoTags[rowIdx], manualCsv);
            if (!merged.isEmpty()) {
                it.put("tags", new JSONArray(cn.tongshi.lookup.core.repo.MeterCategoryRules.toList(merged)));
            }

            // 3. Today's task badge
            if (taskItemsMap != null) {
                String[] taskInfo = taskItemsMap.get(rid);
                if (taskInfo != null) {
                    it.put("inTask", true);
                    it.put("taskTags", taskInfo[0] == null ? "" : taskInfo[0]);
                    it.put("taskNote", taskInfo[1] == null ? "" : taskInfo[1]);
                }
            }

            // 4. Custom home card columns & all-field match hints (split packedRow at most once)
            String[] cols = null;
            if (wantedIdx != null && !packedRow[rowIdx].isEmpty()) {
                cols = splitPackedRow(packedRow[rowIdx], rawHeaders.length);
                JSONObject cf = new JSONObject();
                for (Map.Entry<String, Integer> ce : wantedIdx.entrySet()) {
                    int idxCol = ce.getValue();
                    if (idxCol >= 0 && idxCol < cols.length) {
                        String v = cols[idxCol] == null ? "" : cols[idxCol].trim();
                        if (!v.isEmpty() && !cn.tongshi.lookup.core.repo.BoxAssetSanitizer.isPlaceholder(v)) {
                            cf.put(ce.getKey(), v);
                        }
                    }
                }
                if (cf.length() > 0) it.put("cardFields", cf);
            }

            if (needles != null && needles.length > 0) {
                if (cols == null && !packedRow[rowIdx].isEmpty()) {
                    cols = splitPackedRow(packedRow[rowIdx], rawHeaders.length);
                }
                JSONArray hints = it.optJSONArray("matchedFields");
                if (hints == null) hints = new JSONArray();
                String rem = noteRemark[rowIdx];
                String np = notePhone[rowIdx];
                for (String nd : needles) {
                    if (!rem.isEmpty() && containsIgnoreCase(rem, nd)) {
                        addUniqueHint(hints, "本地备注", rem);
                    }
                    if (!np.isEmpty() && containsIgnoreCase(np, nd)) {
                        addUniqueHint(hints, "备用电话", np);
                    }
                    if (cols != null) {
                        for (int c = 0; c < cols.length && c < displayLabels.length; c++) {
                            String val = cols[c];
                            if (val == null || val.isEmpty() || !containsIgnoreCase(val, nd)) continue;
                            String label = displayLabels[c];
                            if (label.isEmpty() || "户名".equals(label) || "户号".equals(label)
                                    || "电表资产号".equals(label) || "电能表资产号".equals(label)
                                    || "资产号".equals(label) || "表箱资产号".equals(label)
                                    || "电表箱资产号".equals(label)) continue;
                            addUniqueHint(hints, label, val.trim());
                            break;
                        }
                    }
                }
                if (hints.length() > 0) it.put("matchedFields", hints);
            }

            // 5. GPS badge (account / box / meter keys)
            if (locatedKeys != null && !locatedKeys.isEmpty()) {
                String bx = boxAsset[rowIdx];
                String accKey = DataStore.acctLocKey(account[rowIdx]).toLowerCase(Locale.ROOT);
                String mKey = DataStore.meterLocKey(asset[rowIdx]).toLowerCase(Locale.ROOT);
                boolean hasGps = (!accKey.isEmpty() && locatedKeys.contains(accKey))
                        || (!bx.isEmpty() && locatedKeys.contains(bx.toLowerCase(Locale.ROOT)))
                        || (!mKey.isEmpty() && locatedKeys.contains(mKey));
                if (hasGps) it.put("hasGps", true);
            }
        }
        return res;
    }

    JSONObject search(String rawQuery, String mode, int limit, int offset, boolean allFields) throws JSONException {
        String q = CsvParser.normalizeWidthAndSpaces(rawQuery).trim();
        if ("tail".equals(mode)) return tailSearch(q, limit, offset);
        if ("boxExact".equals(mode)) return exactBoxSearch(q, limit, offset);
        if (!q.isEmpty() && ("all".equals(mode) || "box".equals(mode))
                && boxAssetsLower.contains(q.toLowerCase(Locale.ROOT))) {
            return exactBoxSearch(q, limit, offset);
        }

        JSONArray items = new JSONArray();
        if (q.isEmpty()) {
            int end = Math.min(size, offset + limit);
            for (int i = offset; i < end; i++) {
                items.put(rowToJson(i));
            }
            return makeResult(items, size, offset, 0);
        }

        String[] tokens = splitTokens(q);
        String[] needles = new String[tokens.length];
        boolean[] asciiLetters = new boolean[tokens.length];
        boolean[] hasAsciiLetter = new boolean[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            needles[i] = tokens[i].toLowerCase(Locale.ROOT);
            asciiLetters[i] = PinyinHelper.isAsciiLetters(tokens[i]);
            hasAsciiLetter[i] = containsAsciiAlpha(needles[i]);
        }
        String qLow = q.toLowerCase(Locale.ROOT);

        final int modeCode = "all".equals(mode) ? 0
                : "name".equals(mode) ? 1
                : "account".equals(mode) ? 2
                : "asset".equals(mode) ? 3
                : 4; // box

        // Collect exact indices and partial indices separately -> already ordered by (isExact DESC, id ASC)!
        int[] exactIdx = new int[Math.min(size, 64)];
        int exactCount = 0;
        int[] partialIdx = new int[Math.min(size, 256)];
        int partialCount = 0;

        for (int i = 0; i < size; i++) {
            if (!matchesAllTokens(i, modeCode, needles, asciiLetters, hasAsciiLetter, allFields)) continue;
            if (isExactMatch(i, modeCode, qLow)) {
                if (exactCount == exactIdx.length) exactIdx = Arrays.copyOf(exactIdx, exactIdx.length << 1);
                exactIdx[exactCount++] = i;
            } else {
                if (partialCount == partialIdx.length) partialIdx = Arrays.copyOf(partialIdx, partialIdx.length << 1);
                partialIdx[partialCount++] = i;
            }
        }

        long total = (long) exactCount + partialCount;
        int end = (int) Math.min(total, (long) offset + limit);
        for (int rank = offset; rank < end; rank++) {
            int rowIdx = rank < exactCount ? exactIdx[rank] : partialIdx[rank - exactCount];
            JSONObject item = rowToJson(rowIdx);
            if (modeCode == 0) {
                attachAllModeHints(item, rowIdx, needles);
            } else if (!noteRemark[rowIdx].isEmpty() || !notePhone[rowIdx].isEmpty()) {
                attachNoteModeHints(item, rowIdx, needles);
            }
            if (modeCode == 0 || modeCode == 1) {
                attachPinyinHints(item, rowIdx, modeCode == 0, tokens, needles, asciiLetters);
            }
            items.put(item);
        }

        JSONObject res = makeResult(items, total, offset, exactCount);
        if (modeCode == 4 && exactCount > 0 && exactCount == total) {
            res.put("matchType", "box").put("boxAsset", q);
        }
        return res;
    }

    private JSONObject exactBoxSearch(String q, int limit, int offset) throws JSONException {
        JSONArray items = new JSONArray();
        if (q.isEmpty()) return makeResult(items, 0, offset, 0).put("matchType", "box").put("boxAsset", q);
        String qLow = q.toLowerCase(Locale.ROOT);
        int matched = 0;
        for (int i = 0; i < size; i++) {
            if (equalsIgnoreCaseFast(boxAsset[i], qLow)) {
                if (matched >= offset && items.length() < limit) {
                    items.put(rowToJson(i));
                }
                matched++;
            }
        }
        return makeResult(items, matched, offset, matched).put("matchType", "box").put("boxAsset", q);
    }

    private JSONObject tailSearch(String q, int limit, int offset) throws JSONException {
        JSONArray items = new JSONArray();
        if (q.isEmpty()) return makeResult(items, 0, offset, 0).put("matchType", "tail");
        String qLow = q.toLowerCase(Locale.ROOT);
        int matched = 0;
        for (int i = 0; i < size; i++) {
            if (endsWithIgnoreCaseFast(asset[i], qLow)) {
                if (matched >= offset && items.length() < limit) {
                    items.put(rowToJson(i));
                }
                matched++;
            }
        }
        if (matched > 0) {
            return makeResult(items, matched, offset, matched).put("matchType", "tail");
        }
        for (int i = 0; i < size; i++) {
            if (endsWithIgnoreCaseFast(boxAsset[i], qLow)) {
                if (matched >= offset && items.length() < limit) {
                    items.put(rowToJson(i));
                }
                matched++;
            }
        }
        return makeResult(items, matched, offset, matched).put("matchType", "tail");
    }

    private boolean isExactMatch(int i, int modeCode, String qLow) {
        switch (modeCode) {
            case 0:
                return equalsIgnoreCaseFast(account[i], qLow)
                        || equalsIgnoreCaseFast(name[i], qLow)
                        || equalsIgnoreCaseFast(asset[i], qLow)
                        || equalsIgnoreCaseFast(boxAsset[i], qLow);
            case 1: return equalsIgnoreCaseFast(name[i], qLow);
            case 2: return equalsIgnoreCaseFast(account[i], qLow);
            case 3: return equalsIgnoreCaseFast(asset[i], qLow);
            default: return equalsIgnoreCaseFast(boxAsset[i], qLow);
        }
    }

    private boolean matchesAllTokens(int i, int modeCode, String[] needles, boolean[] ascii, boolean[] hasAlpha, boolean allFields) {
        for (int t = 0; t < needles.length; t++) {
            String nd = needles[t];
            boolean alpha = hasAlpha[t];
            boolean hit;
            switch (modeCode) {
                case 0:
                    if (allFields) {
                        // packedRow already holds all CSV columns (name/account/asset/box/area/address/phone/etc.)
                        hit = (ascii[t] && (namePinyin[i].indexOf(nd) >= 0 || areaPinyin[i].indexOf(nd) >= 0))
                                || (!packedRow[i].isEmpty() && containsFast(packedRow[i], nd, alpha))
                                || (!noteRemark[i].isEmpty() && containsFast(noteRemark[i], nd, alpha))
                                || (!notePhone[i].isEmpty() && containsFast(notePhone[i], nd, alpha))
                                || containsFast(name[i], nd, alpha);
                    } else {
                        hit = containsFast(name[i], nd, alpha)
                                || containsFast(account[i], nd, alpha)
                                || containsFast(asset[i], nd, alpha)
                                || containsFast(boxAsset[i], nd, alpha)
                                || containsFast(area[i], nd, alpha)
                                || containsFast(standardArea[i], nd, alpha)
                                || containsFast(address[i], nd, alpha)
                                || (!noteRemark[i].isEmpty() && containsFast(noteRemark[i], nd, alpha))
                                || (!notePhone[i].isEmpty() && containsFast(notePhone[i], nd, alpha))
                                || (ascii[t] && (namePinyin[i].indexOf(nd) >= 0 || areaPinyin[i].indexOf(nd) >= 0));
                    }
                    break;
                case 1:
                    hit = containsFast(name[i], nd, alpha)
                            || (!noteRemark[i].isEmpty() && containsFast(noteRemark[i], nd, alpha))
                            || (ascii[t] && namePinyin[i].indexOf(nd) >= 0);
                    break;
                case 2:
                    hit = containsFast(account[i], nd, alpha);
                    break;
                case 3:
                    hit = containsFast(asset[i], nd, alpha);
                    break;
                default:
                    hit = containsFast(boxAsset[i], nd, alpha);
                    break;
            }
            if (!hit) return false;
        }
        return true;
    }

    private static boolean containsAsciiAlpha(String s) {
        if (s == null) return false;
        for (int i = 0, len = s.length(); i < len; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) return true;
        }
        return false;
    }

    /** Uses ART ARM64 SIMD String.indexOf for Chinese/digit queries; falls back to ASCII case-fold only when needed. */
    private static boolean containsFast(String s, String needleLower, boolean hasAlpha) {
        if (s == null || s.isEmpty()) return false;
        if (!hasAlpha) return s.indexOf(needleLower) >= 0;
        return containsIgnoreCase(s, needleLower);
    }

    private JSONObject rowToJson(int i) throws JSONException {
        JSONObject obj = new JSONObject()
                .put("databaseId", datasetId)
                .put("id", id[i])
                .put("account", account[i])
                .put("name", name[i])
                .put("asset", asset[i])
                .put("area", area[i])
                .put("phone", phone[i])
                .put("boxAsset", boxAsset[i])
                .put("boxRow", boxRow[i])
                .put("boxColumn", boxColumn[i]);
        if (!noteRemark[i].isEmpty()) obj.put("noteRemark", noteRemark[i]);
        if (!notePhone[i].isEmpty()) obj.put("notePhone", notePhone[i]);
        if (!noteStatus[i].isEmpty()) obj.put("noteStatus", noteStatus[i]);
        return obj;
    }

    private void attachAllModeHints(JSONObject item, int i, String[] needles) throws JSONException {
        String rem = noteRemark[i], np = notePhone[i], addr = address[i], ar = area[i];
        if (rem.isEmpty() && np.isEmpty() && addr.isEmpty()) return;
        JSONArray hints = new JSONArray();
        for (String low : needles) {
            if (!rem.isEmpty() && containsIgnoreCase(rem, low)) {
                addUniqueHint(hints, "本地备注", rem);
            } else if (!np.isEmpty() && containsIgnoreCase(np, low)) {
                addUniqueHint(hints, "备用电话", np);
            } else if (!addr.isEmpty() && containsIgnoreCase(addr, low) && !containsIgnoreCase(ar, low)) {
                addUniqueHint(hints, "地址", addr);
            }
        }
        if (hints.length() > 0) item.put("matchedFields", hints);
    }

    private void attachNoteModeHints(JSONObject item, int i, String[] needles) throws JSONException {
        String rem = noteRemark[i], np = notePhone[i];
        JSONArray hints = new JSONArray();
        for (String low : needles) {
            if (!rem.isEmpty() && containsIgnoreCase(rem, low) && !containsIgnoreCase(name[i], low)) {
                addUniqueHint(hints, "本地备注", rem);
            }
            if (!np.isEmpty() && containsIgnoreCase(np, low)) {
                addUniqueHint(hints, "备用电话", np);
            }
        }
        if (hints.length() > 0) item.put("matchedFields", hints);
    }

    private void attachPinyinHints(JSONObject item, int i, boolean isAllMode,
                                   String[] tokens, String[] needles, boolean[] ascii) throws JSONException {
        String nPy = namePinyin[i], aPy = areaPinyin[i];
        if (nPy.isEmpty() && aPy.isEmpty()) return;
        JSONArray hints = item.optJSONArray("matchedFields");
        if (hints == null) hints = new JSONArray();
        for (int t = 0; t < tokens.length; t++) {
            if (!ascii[t]) continue;
            String low = needles[t];
            boolean direct = containsIgnoreCase(account[i], low)
                    || containsIgnoreCase(name[i], low)
                    || containsIgnoreCase(asset[i], low)
                    || containsIgnoreCase(boxAsset[i], low)
                    || containsIgnoreCase(area[i], low);
            if (direct) continue;
            if (!nPy.isEmpty() && containsIgnoreCase(nPy, low)) {
                addUniqueHint(hints, "拼音匹配", name[i]);
            } else if (isAllMode && !aPy.isEmpty() && containsIgnoreCase(aPy, low)) {
                addUniqueHint(hints, "台区拼音", area[i]);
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

    private JSONObject makeResult(JSONArray items, long total, int offset, long exactCount) throws JSONException {
        return new JSONObject()
                .put("databaseId", datasetId)
                .put("items", items)
                .put("total", total)
                .put("hasMore", offset + items.length() < total)
                .put("exactCount", exactCount);
    }

    private static String[] splitTokens(String q) {
        if (q == null || q.isEmpty()) return new String[0];
        String[] parts = q.split("\\s+");
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) if (!p.isEmpty()) out.add(p);
        return out.toArray(new String[0]);
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    static boolean equalsIgnoreCaseFast(String s, String needleLower) {
        if (s == null || s.length() != needleLower.length()) return false;
        return s.regionMatches(true, 0, needleLower, 0, needleLower.length());
    }

    static boolean endsWithIgnoreCaseFast(String s, String needleLower) {
        if (s == null) return false;
        int nLen = needleLower.length();
        int sLen = s.length();
        if (nLen == 0) return true;
        if (sLen < nLen) return false;
        return s.regionMatches(true, sLen - nLen, needleLower, 0, nLen);
    }

    static boolean containsIgnoreCase(String s, String needleLower) {
        if (s == null) return false;
        int nLen = needleLower.length();
        if (nLen == 0) return true;
        int max = s.length() - nLen;
        if (max < 0) return false;
        char firstLow = needleLower.charAt(0);
        char firstUp = (firstLow >= 'a' && firstLow <= 'z') ? (char) (firstLow - 32) : firstLow;
        for (int i = 0; i <= max; i++) {
            char c = s.charAt(i);
            if (c != firstLow && c != firstUp) {
                // Handle non-ASCII uppercase characters conservatively only if c > 127 and could fold.
                if (c <= 127 || Character.toLowerCase(c) != firstLow) continue;
            }
            if (nLen == 1 || s.regionMatches(true, i, needleLower, 0, nLen)) return true;
        }
        return false;
    }
}
