package cn.tongshi.lookup.metercheck;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java CSV / TSV / pasted-text parser supporting:
 * - auto & manual column mapping (assetNo, accountNo, customerName, address, districtName, boxAssetNo)
 * - scientific-notation truncation detection (e.g. 3.30102E+21)
 * - OLE2 legacy `.xls` magic-byte detection
 */
public final class SimpleCsvReader {
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final Pattern ANY_22 = Pattern.compile("(?<!\\d)(\\d{22})(?!\\d)");

    private SimpleCsvReader() {}

    public static final class ColumnMapping {
        public int headerRow = 0; // -1 if headerless
        public int assetCol = -1;
        public int accountCol = -1;
        public int nameCol = -1;
        public int addressCol = -1;
        public int districtCol = -1;
        public int boxCol = -1;
        public int phaseCol = -1;
        public int pvCol = -1;

        public ColumnMapping() {}

        public ColumnMapping(int headerRow, int assetCol, int accountCol, int nameCol,
                             int addressCol, int districtCol, int boxCol) {
            this(headerRow, assetCol, accountCol, nameCol, addressCol, districtCol, boxCol, -1, -1);
        }

        public ColumnMapping(int headerRow, int assetCol, int accountCol, int nameCol,
                             int addressCol, int districtCol, int boxCol, int phaseCol, int pvCol) {
            this.headerRow = headerRow;
            this.assetCol = assetCol;
            this.accountCol = accountCol;
            this.nameCol = nameCol;
            this.addressCol = addressCol;
            this.districtCol = districtCol;
            this.boxCol = boxCol;
            this.phaseCol = phaseCol;
            this.pvCol = pvCol;
        }
    }

    public static final class ImportRow {
        public final String assetNo;
        public final String accountNo;
        public final String customerName;
        public final String address;
        public final String districtName;
        public final String boxAssetNo;
        public final String meterPhase;
        public final boolean isPv;
        public final boolean validLength;
        public final boolean scientificError;
        public final String warning;
        public final Map<String, String> extraFields;

        public ImportRow(String assetNo, String accountNo, String address, boolean validLength, String warning) {
            this(assetNo, accountNo, "", address, "", "", "", false, validLength, false, warning, null);
        }

        public ImportRow(String assetNo, String accountNo, String customerName, String address,
                         String districtName, String boxAssetNo, boolean validLength,
                         boolean scientificError, String warning) {
            this(assetNo, accountNo, customerName, address, districtName, boxAssetNo, "", false,
                    validLength, scientificError, warning, null);
        }

        public ImportRow(String assetNo, String accountNo, String customerName, String address,
                         String districtName, String boxAssetNo, String meterPhase, boolean isPv,
                         boolean validLength, boolean scientificError, String warning) {
            this(assetNo, accountNo, customerName, address, districtName, boxAssetNo, meterPhase, isPv,
                    validLength, scientificError, warning, null);
        }

        public ImportRow(String assetNo, String accountNo, String customerName, String address,
                         String districtName, String boxAssetNo, String meterPhase, boolean isPv,
                         boolean validLength, boolean scientificError, String warning,
                         Map<String, String> extraFields) {
            this.assetNo = assetNo == null ? "" : assetNo;
            this.accountNo = accountNo == null ? "" : accountNo;
            this.customerName = customerName == null ? "" : customerName;
            this.address = address == null ? "" : address;
            this.districtName = districtName == null ? "" : districtName;
            this.boxAssetNo = boxAssetNo == null ? "" : boxAssetNo;
            this.meterPhase = meterPhase == null ? "" : meterPhase;
            this.isPv = isPv;
            this.validLength = validLength;
            this.scientificError = scientificError;
            this.warning = warning == null ? "" : warning;
            this.extraFields = extraFields == null ? new LinkedHashMap<String, String>() : extraFields;
        }
    }

    public static final class ParseResult {
        public final List<ImportRow> rows;
        public final String encoding;
        public final int skippedRows;
        public final int scientificCount;
        public final List<String> scientificSamples;
        public final Map<String, Integer> districtCounts;

        public ParseResult(List<ImportRow> rows, String encoding, int skippedRows) {
            this(rows, encoding, skippedRows, 0, new ArrayList<String>(), new LinkedHashMap<String, Integer>());
        }

        public ParseResult(List<ImportRow> rows, String encoding, int skippedRows,
                           int scientificCount, List<String> scientificSamples,
                           Map<String, Integer> districtCounts) {
            this.rows = rows;
            this.encoding = encoding;
            this.skippedRows = skippedRows;
            this.scientificCount = scientificCount;
            this.scientificSamples = scientificSamples;
            this.districtCounts = districtCounts;
        }
    }

    /** Returns true if the leading bytes match OLE2 Compound Document (.xls Excel 97-2003). */
    public static boolean isLegacyXlsMagic(byte[] header) {
        if (header == null || header.length < 8) return false;
        return (header[0] & 255) == 0xD0 && (header[1] & 255) == 0xCF
                && (header[2] & 255) == 0x11 && (header[3] & 255) == 0xE0
                && (header[4] & 255) == 0xA1 && (header[5] & 255) == 0xB1
                && (header[6] & 255) == 0x1A && (header[7] & 255) == 0xE1;
    }

    public static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int total = 0, n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > MAX_BYTES) throw new IOException("文件超过 32MB 限制，请拆分后导入");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    public static ParseResult parseStream(InputStream in) throws IOException {
        byte[] data = readAllBytes(in);
        if (isLegacyXlsMagic(data)) {
            throw new IOException("检测到老式 .xls（Excel 97-2003）格式，请在电脑 Excel/WPS 中「另存为 .xlsx 或 UTF-8 CSV」后再导入，以免 22 位数字丢失精度");
        }
        return parseBytes(data);
    }

    public static List<List<String>> readMatrixFromBytes(byte[] data, String[] outEncoding) throws IOException {
        if (isLegacyXlsMagic(data)) {
            throw new IOException("检测到老式 .xls（Excel 97-2003）格式，请在电脑 Excel/WPS 中「另存为 .xlsx 或 UTF-8 CSV」后再导入");
        }
        String enc = "UTF-8";
        String text;
        if (data.length >= 3 && (data[0] & 255) == 0xEF && (data[1] & 255) == 0xBB && (data[2] & 255) == 0xBF) {
            text = new String(data, 3, data.length - 3, StandardCharsets.UTF_8);
        } else if (data.length >= 2 && (data[0] & 255) == 0xFF && (data[1] & 255) == 0xFE) {
            enc = "UTF-16LE";
            text = new String(data, 2, data.length - 2, StandardCharsets.UTF_16LE);
        } else {
            text = tryStrictDecode(data, StandardCharsets.UTF_8);
            if (text == null) {
                enc = "GB18030";
                try { text = new String(data, Charset.forName("GB18030")); }
                catch (Exception e) { text = new String(data, StandardCharsets.UTF_8); enc = "UTF-8"; }
            }
        }
        if (outEncoding != null && outEncoding.length > 0) outEncoding[0] = enc;
        String norm = text.replace("\r\n", "\n").replace('\r', '\n');
        return splitDelimited(norm, detectDelimiter(norm));
    }

    public static ParseResult parseBytes(byte[] data) {
        String[] enc = new String[]{"UTF-8"};
        try {
            List<List<String>> table = readMatrixFromBytes(data, enc);
            return parseMatrix(table, enc[0]);
        } catch (IOException e) {
            return new ParseResult(new ArrayList<ImportRow>(), enc[0], 0);
        }
    }

    public static ParseResult parseText(String rawText) {
        return parseText(rawText, "TEXT");
    }

    public static ParseResult parseText(String rawText, String encoding) {
        if (rawText == null || rawText.trim().isEmpty()) {
            return new ParseResult(new ArrayList<ImportRow>(), encoding, 0);
        }
        String text = rawText.replace("\r\n", "\n").replace('\r', '\n');
        List<List<String>> table = splitDelimited(text, detectDelimiter(text));
        return parseMatrix(table, encoding);
    }

    /** Auto-detects header row and semantic columns from a raw table matrix. */
    public static ColumnMapping detectMapping(List<List<String>> table) {
        ColumnMapping m = new ColumnMapping(-1, -1, -1, -1, -1, -1, -1, -1, -1);
        if (table == null || table.isEmpty()) return m;
        for (int r = 0; r < Math.min(5, table.size()); r++) {
            List<String> row = table.get(r);
            int a = findCol(row, "电表资产号", "电能表资产号", "表计资产号", "资产编号", "资产编码", "资产号", "assetno", "asset", "表号");
            int u = findCol(row, "电力户号", "用户编号", "客户编号", "客户号", "用户号", "户号", "account", "custno");
            int n = findCol(row, "用户名称", "客户名称", "客户姓名", "用户姓名", "户名", "简称", "custname", "name");
            int d = findCol(row, "用电地址", "装表地址", "表箱位置", "安装位置", "地址", "address");
            int tg = findCol(row, "台区名称", "供电台区", "台区名", "台区", "tgname", "area");
            int box = findCol(row, "电表箱资产号", "电表箱编号", "表箱资产号", "表箱编号", "表箱号", "箱号", "计量箱号", "计量箱资产号");
            int phase = findCol(row, "单三相", "相别", "表计类型", "电能表类型", "表类型", "接线方式", "表型", "型号", "规格型号", "相数");
            int pv = findCol(row, "光伏标识", "是否光伏", "光伏户", "光伏", "分布式电源", "发电户", "电源类型", "用电类别", "用户类别", "用户类型", "备注");
            // Avoid matching "电表箱资产号" as the meter asset column!
            if (a >= 0 && box >= 0 && a == box) {
                a = findColExcluding(row, box, "资产编号", "资产编码", "资产号", "assetno", "asset", "表号");
            }
            if (a >= 0 || u >= 0) {
                m.headerRow = r;
                m.assetCol = a;
                m.accountCol = u;
                m.nameCol = n;
                m.addressCol = d;
                m.districtCol = tg;
                m.boxCol = box;
                m.phaseCol = phase;
                m.pvCol = pv;
                return m;
            }
        }
        return m;
    }

    public static ParseResult parseMatrix(List<List<String>> table, String encoding) {
        if (table == null || table.isEmpty()) {
            return new ParseResult(new ArrayList<ImportRow>(), encoding, 0);
        }
        ColumnMapping map = detectMapping(table);
        if (map.headerRow >= 0 && map.assetCol >= 0) {
            return parseTableRows(table, map, encoding);
        }
        // Headerless pasted text fallback: extract 22-digit asset numbers line by line + detect scientific truncation!
        List<ImportRow> rows = new ArrayList<>();
        List<String> sciSamples = new ArrayList<>();
        int skipped = 0, sciCount = 0;
        for (List<String> row : table) {
            if (row.isEmpty()) { skipped++; continue; }
            String first = row.get(0) == null ? "" : row.get(0).trim();
            if (AssetNoRules.isScientificNotation(first)) {
                sciCount++;
                if (sciSamples.size() < 5) sciSamples.add(first);
                rows.add(new ImportRow(first, col(row, 1).trim(), "", col(row, 2).trim(), "", "",
                        false, true, "疑似被 Excel 转为科学计数法截断，请重新导出"));
                continue;
            }
            String joined = joinRow(row);
            Matcher m = ANY_22.matcher(joined);
            if (!m.find()) {
                String cleaned = AssetNoRules.stripWhitespaceAndFullWidth(first);
                if (cleaned.length() >= 12 && AssetNoRules.isAsciiDigits(cleaned)) {
                    boolean valid = cleaned.length() == 22;
                    String acc = row.size() >= 2 ? AssetNoRules.normalizeAccountNo(row.get(1)) : "";
                    String addr = row.size() >= 3 ? row.get(2).trim() : "";
                    rows.add(new ImportRow(cleaned, acc, addr, valid,
                            valid ? "" : "长度 " + cleaned.length() + " 位（标准 22 位）"));
                } else {
                    skipped++;
                }
                continue;
            }
            String asset = m.group(1);
            String acc = "", addr = "";
            for (String cell : row) {
                String c = cell == null ? "" : cell.trim();
                if (c.isEmpty() || c.contains(asset)) continue;
                String normAcc = AssetNoRules.normalizeAccountNo(c);
                if (acc.isEmpty() && normAcc.length() >= 8 && normAcc.length() <= 16 && AssetNoRules.isAsciiDigits(normAcc)) {
                    acc = normAcc;
                } else if (addr.isEmpty() && c.length() >= 3) {
                    addr = c;
                }
            }
            rows.add(new ImportRow(asset, acc, addr, true, ""));
        }
        return new ParseResult(rows, encoding, skipped, sciCount, sciSamples, new LinkedHashMap<String, Integer>());
    }

    public static ParseResult parseTableRows(List<List<String>> table, int startRow,
                                             int assetCol, int accountCol, int addressCol, String encoding) {
        ColumnMapping map = new ColumnMapping(startRow - 1, assetCol, accountCol, -1, addressCol, -1, -1);
        return parseTableRows(table, map, encoding);
    }

    public static ParseResult parseTableRows(List<List<String>> table, ColumnMapping map, String encoding) {
        List<ImportRow> rows = new ArrayList<>();
        List<String> sciSamples = new ArrayList<>();
        Map<String, Integer> distCounts = new LinkedHashMap<>();
        int skipped = 0, sciCount = 0;
        int start = Math.max(0, map.headerRow + 1);
        boolean dedicatedPvHeader = false;
        if (map.headerRow >= 0 && map.headerRow < table.size() && map.pvCol >= 0) {
            String h = col(table.get(map.headerRow), map.pvCol);
            dedicatedPvHeader = h.contains("光伏") || h.contains("发电");
        }
        for (int r = start; r < table.size(); r++) {
            List<String> row = table.get(r);
            String rawAsset = col(row, map.assetCol).trim();
            if (rawAsset.isEmpty()) { skipped++; continue; }

            String rawAcc = col(row, map.accountCol).trim();
            String custName = col(row, map.nameCol).trim();
            String addr = col(row, map.addressCol).trim();
            String dist = col(row, map.districtCol).trim();
            String boxNo = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.cleanBoxAsset(col(row, map.boxCol));
            String phaseRaw = col(row, map.phaseCol).trim();
            String pvRaw = col(row, map.pvCol).trim();

            String meterPhase = AssetNoRules.parseMeterPhase(phaseRaw);
            if (meterPhase.isEmpty()) meterPhase = AssetNoRules.parseMeterPhase(pvRaw);
            if (meterPhase.isEmpty()) meterPhase = AssetNoRules.parseMeterPhase(addr);
            if (meterPhase.isEmpty()) {
                for (int ci = 0; ci < row.size(); ci++) {
                    String p = cn.tongshi.lookup.core.repo.BoxAssetSanitizer.inferPhaseFromVoltage(row.get(ci));
                    if (!p.isEmpty()) { meterPhase = p; break; }
                }
            }
            boolean isPv = AssetNoRules.parseIsPv(pvRaw, dedicatedPvHeader, phaseRaw, custName, addr);

            boolean isSci = AssetNoRules.isScientificNotation(rawAsset) || AssetNoRules.isScientificNotation(rawAcc);
            if (AssetNoRules.isScientificNotation(rawAsset)) {
                sciCount++;
                if (sciSamples.size() < 5) sciSamples.add(rawAsset);
                rows.add(new ImportRow(rawAsset, rawAcc, custName, addr, dist, boxNo, meterPhase, isPv,
                        false, true, "资产号疑似被 Excel 科学计数法截断：" + rawAsset));
                continue;
            }
            if (AssetNoRules.isScientificNotation(rawAcc)) {
                sciCount++;
                if (sciSamples.size() < 5) sciSamples.add(rawAcc);
            }

            AssetNoRules.NormalizedAsset na = AssetNoRules.normalizeOcrAsset(rawAsset, null, 0f);
            if (na.value.isEmpty()) { skipped++; continue; }
            String warn = AssetNoRules.buildWarning(na, "");
            if (isSci) warn = (warn.isEmpty() ? "" : warn + "；") + "户号疑似被科学计数法截断";
            if (!dist.isEmpty()) {
                Integer c = distCounts.get(dist);
                distCounts.put(dist, c == null ? 1 : c + 1);
            }
            Map<String, String> extras = new LinkedHashMap<>();
            if (map.headerRow >= 0 && map.headerRow < table.size()) {
                List<String> hdr = table.get(map.headerRow);
                int maxC = Math.max(hdr.size(), row.size());
                for (int ci = 0; ci < maxC; ci++) {
                    String h = col(hdr, ci).trim();
                    String v = col(row, ci).trim();
                    if (h.isEmpty() || v.isEmpty()) continue;
                    if (ci == map.assetCol) continue;
                    extras.put(h, v);
                }
            }
            rows.add(new ImportRow(na.value, AssetNoRules.normalizeAccountNo(rawAcc),
                    custName, addr, dist, AssetNoRules.stripWhitespaceAndFullWidth(boxNo),
                    meterPhase, isPv, na.validLength, isSci, warn, extras));
        }
        return new ParseResult(rows, encoding, skipped, sciCount, sciSamples, distCounts);
    }

    public static String escapeCsv(String value) {
        String s = value == null ? "" : value;
        boolean needsQuote = s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0;
        if (!needsQuote) return s;
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    public static String excelTextCsv(String digits) {
        if (digits == null || digits.isEmpty()) return "";
        if (digits.length() >= 12 && AssetNoRules.isAsciiDigits(digits)) {
            return "\"\t" + digits + "\"";
        }
        return escapeCsv(digits);
    }

    private static String col(List<String> row, int idx) {
        return idx < 0 || idx >= row.size() ? "" : (row.get(idx) == null ? "" : row.get(idx));
    }

    private static int findCol(List<String> header, String... aliases) {
        return findColExcluding(header, -1, aliases);
    }

    private static int findColExcluding(List<String> header, int excludeIdx, String... aliases) {
        for (String a : aliases) {
            for (int i = 0; i < header.size(); i++) {
                if (i == excludeIdx) continue;
                String h = header.get(i).replace("\uFEFF", "").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
                if (h.equals(a) || h.contains(a)) return i;
            }
        }
        return -1;
    }

    private static char detectDelimiter(String text) {
        int end = text.indexOf('\n');
        String first = end >= 0 ? text.substring(0, end) : text;
        int tabs = count(first, '\t');
        int commas = count(first, ',');
        int semis = count(first, ';');
        if (tabs > commas && tabs > semis) return '\t';
        if (semis > commas && semis > 0) return ';';
        return ',';
    }

    private static int count(String s, char ch) {
        int c = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == ch) c++;
        return c;
    }

    private static List<List<String>> splitDelimited(String text, char delim) {
        List<List<String>> rows = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') { field.append('"'); i++; }
                    else inQuotes = false;
                } else field.append(c);
            } else {
                if (c == '"' && field.length() == 0) inQuotes = true;
                else if (c == delim) { cur.add(field.toString()); field.setLength(0); }
                else if (c == '\n') {
                    cur.add(field.toString()); field.setLength(0);
                    if (!isBlankRow(cur)) rows.add(cur);
                    cur = new ArrayList<>();
                } else field.append(c);
            }
        }
        cur.add(field.toString());
        if (!isBlankRow(cur)) rows.add(cur);
        return rows;
    }

    private static boolean isBlankRow(List<String> row) {
        for (String s : row) if (s != null && !s.trim().isEmpty()) return false;
        return true;
    }

    private static String joinRow(List<String> row) {
        StringBuilder sb = new StringBuilder();
        for (String s : row) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(s == null ? "" : s);
        }
        return sb.toString();
    }

    private static String tryStrictDecode(byte[] data, Charset cs) {
        try {
            CharsetDecoder dec = cs.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            CharBuffer cb = dec.decode(ByteBuffer.wrap(data));
            return cb.toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
