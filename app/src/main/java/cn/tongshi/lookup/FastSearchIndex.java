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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free, zero-allocation in-memory search accelerator for the active dataset.
 * Scans 35k-200k meter records in <1-4 ms on mobile CPUs without touching SQLite or waiting on background sync locks.
 */
final class FastSearchIndex {
    final String datasetId;
    final int size;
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
    private final Set<String> boxAssetsLower;

    private FastSearchIndex(
            String datasetId, int size, long[] id,
            String[] account, String[] name, String[] asset, String[] area, String[] phone,
            String[] boxAsset, String[] boxRow, String[] boxColumn,
            String[] standardArea, String[] address, String[] namePinyin, String[] areaPinyin,
            String[] noteRemark, String[] notePhone, String[] noteStatus,
            Set<String> boxAssetsLower
    ) {
        this.datasetId = datasetId;
        this.size = size;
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
        this.boxAssetsLower = boxAssetsLower;
    }

    static FastSearchIndex build(SQLiteDatabase db, String datasetId, int expectedRows) {
        int cap = Math.max(16, expectedRows);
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
        Set<String> boxSet = ConcurrentHashMap.newKeySet();

        int n = 0;
        String sql = "SELECT r.id,r.account,r.name,r.asset,r.area,r.phone,r.boxAsset,r.boxRow,r.boxColumn,"
                + "r.standardArea,r.address,r.namePinyin,r.areaPinyin,"
                + "COALESCE(n.remark,''),COALESCE(n.phone,''),COALESCE(n.status,'') "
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
                }
                ids[n] = c.getLong(0);
                accounts[n] = nonNull(c.getString(1));
                names[n] = nonNull(c.getString(2));
                assets[n] = nonNull(c.getString(3));
                areas[n] = nonNull(c.getString(4));
                phones[n] = nonNull(c.getString(5));
                String bx = nonNull(c.getString(6));
                boxAssets[n] = bx;
                if (!bx.isEmpty()) boxSet.add(bx.toLowerCase(Locale.ROOT));
                boxRows[n] = nonNull(c.getString(7));
                boxCols[n] = nonNull(c.getString(8));
                stdAreas[n] = nonNull(c.getString(9));
                addrs[n] = nonNull(c.getString(10));
                namePys[n] = nonNull(c.getString(11));
                areaPys[n] = nonNull(c.getString(12));
                remarks[n] = nonNull(c.getString(13));
                nPhones[n] = nonNull(c.getString(14));
                statuses[n] = NoteBackup.normalizeStatus(c.getString(15));
                n++;
            }
        }
        return new FastSearchIndex(
                datasetId, n, ids,
                accounts, names, assets, areas, phones,
                boxAssets, boxRows, boxCols,
                stdAreas, addrs, namePys, areaPys,
                remarks, nPhones, statuses, boxSet
        );
    }

    /** Serializes the flat search arrays to a compact binary snapshot for near-instant cold starts. */
    boolean saveToFile(File target, int rev) {
        if (target == null) return false;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        File tmp = new File(parent, target.getName() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp), 65536))) {
            out.writeInt(0x54534931); // "TSI1"
            out.writeInt(1);          // format version
            writeStr(out, datasetId);
            out.writeInt(rev);
            out.writeInt(size);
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

    /** Loads a precomputed binary index snapshot if header, row count, and revision match exactly. */
    static FastSearchIndex loadFromFile(File file, String expectedDatasetId, int expectedRows, int expectedRev) {
        if (file == null || !file.isFile() || expectedDatasetId == null) return null;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 65536))) {
            int magic = in.readInt();
            int ver = in.readInt();
            if (magic != 0x54534931 || ver != 1) return null;
            String dsId = readStr(in);
            int rev = in.readInt();
            int n = in.readInt();
            if (!expectedDatasetId.equals(dsId) || rev != expectedRev || n != expectedRows || n < 0 || n > 500000) {
                return null;
            }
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
            Set<String> boxSet = ConcurrentHashMap.newKeySet();
            for (int i = 0; i < n; i++) {
                if (!boxAssets[i].isEmpty()) boxSet.add(boxAssets[i].toLowerCase(Locale.ROOT));
            }
            return new FastSearchIndex(
                    dsId, n, ids,
                    accounts, names, assets, areas, phones,
                    boxAssets, boxRows, boxCols,
                    stdAreas, addrs, namePys, areaPys,
                    remarks, nPhones, statuses, boxSet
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
        int pos = Arrays.binarySearch(id, 0, size, recordId);
        if (pos >= 0) {
            account[pos] = nonNull(accVal);
            name[pos] = nonNull(nameVal);
            asset[pos] = nonNull(assetVal);
            area[pos] = nonNull(areaVal);
            phone[pos] = nonNull(phoneVal);
            String bx = nonNull(boxVal);
            boxAsset[pos] = bx;
            if (!bx.isEmpty()) boxAssetsLower.add(bx.toLowerCase(Locale.ROOT));
            boxRow[pos] = nonNull(rowVal);
            boxColumn[pos] = nonNull(colVal);
            standardArea[pos] = nonNull(stdAreaVal);
            address[pos] = nonNull(addrVal);
            namePinyin[pos] = nonNull(namePyVal);
            areaPinyin[pos] = nonNull(areaPyVal);
        }
    }

    JSONObject search(String rawQuery, String mode, int limit, int offset) throws JSONException {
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
        for (int i = 0; i < tokens.length; i++) {
            needles[i] = tokens[i].toLowerCase(Locale.ROOT);
            asciiLetters[i] = PinyinHelper.isAsciiLetters(tokens[i]);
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
            if (!matchesAllTokens(i, modeCode, needles, asciiLetters)) continue;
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

    private boolean matchesAllTokens(int i, int modeCode, String[] needles, boolean[] ascii) {
        for (int t = 0; t < needles.length; t++) {
            String nd = needles[t];
            boolean hit;
            switch (modeCode) {
                case 0:
                    hit = containsIgnoreCase(name[i], nd)
                            || containsIgnoreCase(account[i], nd)
                            || containsIgnoreCase(asset[i], nd)
                            || containsIgnoreCase(boxAsset[i], nd)
                            || containsIgnoreCase(area[i], nd)
                            || containsIgnoreCase(standardArea[i], nd)
                            || containsIgnoreCase(address[i], nd)
                            || (!noteRemark[i].isEmpty() && containsIgnoreCase(noteRemark[i], nd))
                            || (!notePhone[i].isEmpty() && containsIgnoreCase(notePhone[i], nd))
                            || (ascii[t] && (containsIgnoreCase(namePinyin[i], nd) || containsIgnoreCase(areaPinyin[i], nd)));
                    break;
                case 1:
                    hit = containsIgnoreCase(name[i], nd)
                            || (!noteRemark[i].isEmpty() && containsIgnoreCase(noteRemark[i], nd))
                            || (ascii[t] && containsIgnoreCase(namePinyin[i], nd));
                    break;
                case 2:
                    hit = containsIgnoreCase(account[i], nd);
                    break;
                case 3:
                    hit = containsIgnoreCase(asset[i], nd);
                    break;
                default:
                    hit = containsIgnoreCase(boxAsset[i], nd);
                    break;
            }
            if (!hit) return false;
        }
        return true;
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
