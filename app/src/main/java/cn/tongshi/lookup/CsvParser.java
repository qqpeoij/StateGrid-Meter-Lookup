package cn.tongshi.lookup;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** CSV text stays text: in particular, identifiers are never parsed as numbers. */
public final class CsvParser {
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ROWS = 300000;
    private static final Pattern SCIENTIFIC = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)[eE][+-]?[0-9]+");

    public interface StreamConsumer {
        void onMeta(TableMeta meta) throws IOException;
        void onRow(List<String> row) throws IOException;
    }

    public static final class TableMeta {
        public final List<String> headers;
        public final List<String> labels;
        public final int accountColumn, nameColumn, standardNameColumn, assetColumn, areaColumn, phoneColumn, boxAssetColumn;
        public final int boxRowColumn, boxColumnColumn;
        public final int areaCodeColumn, standardAreaColumn, addressColumn;
        public final String encoding;

        public TableMeta(List<String> headers, String encoding) throws IOException {
            this.headers = headers;
            this.encoding = encoding;
            accountColumn = findColumn(headers, mergeAliases("account", "custno", "户号", "用户编号", "客户编号", "客户号", "用户号", "电力户号"));
            nameColumn = findColumn(headers, mergeAliases("name", "户名", "custname", "用户名称", "客户名称", "用户名", "客户姓名", "用户姓名"));
            standardNameColumn = findColumn(headers, mergeAliases("标准户名", "标准用户名称", "标准客户名称", "standardname"));
            assetColumn = findColumn(headers, mergeAliases("asset", "资产号", "资产编号", "电表资产号", "表计资产号", "电能表资产号", "assetno", "assetnumber", "资产编码"));
            areaColumn = findColumn(headers, mergeAliases("area", "台区", "台区名称", "tgname", "台区名", "供电台区"));
            areaCodeColumn = findAreaCodeColumn(headers);
            standardAreaColumn = findStandardAreaColumn(headers);
            addressColumn = findAddressColumn(headers);
            phoneColumn = findPhoneColumn(headers);
            boxAssetColumn = findBoxAssetColumn(headers);
            boxRowColumn = findBoxRowColumn(headers);
            boxColumnColumn = findBoxColumnColumn(headers);
            if (accountColumn < 0 || nameColumn < 0 || assetColumn < 0) {
                throw new IOException("CSV 缺少必要列：户号（或 custNo）、户名、资产号。请检查表头后重试，原数据未变更。");
            }
            labels = uniqueLabels(headers);
        }

        public String value(List<String> row, int column) {
            return column < 0 || column >= row.size() ? "" : row.get(column);
        }
    }

    public static final class Table {
        public final List<String> headers;
        public final List<String> labels;
        public final List<List<String>> rows;
        public final int accountColumn, nameColumn, standardNameColumn, assetColumn, areaColumn, phoneColumn, boxAssetColumn;
        public final int boxRowColumn, boxColumnColumn;
        public final int areaCodeColumn, standardAreaColumn, addressColumn;
        public final String encoding;

        public Table(TableMeta meta, List<List<String>> rows) {
            this.headers = meta.headers;
            this.labels = meta.labels;
            this.rows = rows;
            this.accountColumn = meta.accountColumn;
            this.nameColumn = meta.nameColumn;
            this.standardNameColumn = meta.standardNameColumn;
            this.assetColumn = meta.assetColumn;
            this.areaColumn = meta.areaColumn;
            this.phoneColumn = meta.phoneColumn;
            this.boxAssetColumn = meta.boxAssetColumn;
            this.boxRowColumn = meta.boxRowColumn;
            this.boxColumnColumn = meta.boxColumnColumn;
            this.areaCodeColumn = meta.areaCodeColumn;
            this.standardAreaColumn = meta.standardAreaColumn;
            this.addressColumn = meta.addressColumn;
            this.encoding = meta.encoding;
        }

        public String value(List<String> row, int column) {
            return column < 0 ? "" : row.get(column);
        }
    }

    private CsvParser() {}

    public static Table read(InputStream input) throws IOException {
        final TableMeta[] holder = {null};
        final List<List<String>> rows = new ArrayList<>();
        stream(input, null, new StreamConsumer() {
            @Override public void onMeta(TableMeta meta) { holder[0] = meta; }
            @Override public void onRow(List<String> row) { rows.add(row); }
        });
        return new Table(holder[0], rows);
    }

    /** Streams CSV without holding large files or all rows in RAM. */
    public static void stream(InputStream input, File cacheDir, StreamConsumer consumer) throws IOException {
        final int SPILL_THRESHOLD = 65536;
        ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
        byte[] buffer = new byte[32768];
        int n;
        while (headBuf.size() < SPILL_THRESHOLD && (n = input.read(buffer)) != -1) {
            if (headBuf.size() + n > MAX_BYTES) throw new IOException("CSV 超过 64 MB，请缩小文件后重试。原数据未变更。");
            headBuf.write(buffer, 0, n);
        }
        if (headBuf.size() < SPILL_THRESHOLD || cacheDir == null || (!cacheDir.isDirectory() && !cacheDir.mkdirs())) {
            while ((n = input.read(buffer)) != -1) {
                if (headBuf.size() + n > MAX_BYTES) throw new IOException("CSV 超过 64 MB，请缩小文件后重试。原数据未变更。");
                headBuf.write(buffer, 0, n);
            }
            streamMemory(headBuf.toByteArray(), consumer);
            return;
        }
        File temp = null;
        try {
            temp = File.createTempFile("csv-import-", ".tmp", cacheDir);
            long total = headBuf.size();
            try (FileOutputStream out = new FileOutputStream(temp)) {
                headBuf.writeTo(out);
                headBuf = null;
                while ((n = input.read(buffer)) != -1) {
                    total += n;
                    if (total > MAX_BYTES) throw new IOException("CSV 超过 64 MB，请缩小文件后重试。原数据未变更。");
                    out.write(buffer, 0, n);
                }
            }
            streamFile(temp, consumer);
        } finally {
            if (temp != null && temp.exists()) temp.delete();
        }
    }

    private static void streamFile(File file, StreamConsumer consumer) throws IOException {
        byte[] head = new byte[4096];
        int headLen;
        try (InputStream in = new FileInputStream(file)) {
            headLen = readAtMost(in, head);
        }
        EncodingProbe probe = detectEncodingFromHead(head, headLen);
        if (probe == null) {
            if (validateStreamEncoding(file, 0, StandardCharsets.UTF_8)) {
                probe = new EncodingProbe("UTF-8", StandardCharsets.UTF_8, 0);
            } else if (validateStreamEncoding(file, 0, Charset.forName("GB18030"))) {
                probe = new EncodingProbe("GB18030", Charset.forName("GB18030"), 0);
            } else {
                throw new IOException("无法读取文件编码，请导出为 CSV UTF-8 后重试。原数据未变更。");
            }
        } else {
            if (!validateStreamEncoding(file, probe.skip, probe.charset)) {
                throw new IOException("无法读取文件编码，请导出为 CSV UTF-8 后重试。原数据未变更。");
            }
        }
        try (InputStream rawIn = new BufferedInputStream(new FileInputStream(file), 65536)) {
            skipFully(rawIn, probe.skip);
            try (Reader reader = new BufferedReader(new InputStreamReader(rawIn, probe.charset), 65536)) {
                parseStream(reader, probe.name, consumer);
            }
        }
    }

    private static void streamMemory(byte[] bytes, StreamConsumer consumer) throws IOException {
        EncodingProbe probe = detectEncodingFromHead(bytes, Math.min(bytes.length, 4096));
        if (probe == null) {
            if (validateMemoryEncoding(bytes, 0, StandardCharsets.UTF_8)) {
                probe = new EncodingProbe("UTF-8", StandardCharsets.UTF_8, 0);
            } else if (validateMemoryEncoding(bytes, 0, Charset.forName("GB18030"))) {
                probe = new EncodingProbe("GB18030", Charset.forName("GB18030"), 0);
            } else {
                throw new IOException("无法读取文件编码，请导出为 CSV UTF-8 后重试。原数据未变更。");
            }
        } else {
            if (!validateMemoryEncoding(bytes, probe.skip, probe.charset)) {
                throw new IOException("无法读取文件编码，请导出为 CSV UTF-8 后重试。原数据未变更。");
            }
        }
        try (Reader reader = new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(bytes, probe.skip, bytes.length - probe.skip), probe.charset), 32768)) {
            parseStream(reader, probe.name, consumer);
        }
    }

    private static int readAtMost(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) break;
            off += n;
        }
        return off;
    }

    private static void skipFully(InputStream in, int skip) throws IOException {
        int rem = skip;
        while (rem > 0) {
            long n = in.skip(rem);
            if (n <= 0) {
                if (in.read() < 0) break;
                rem--;
            } else rem -= (int) n;
        }
    }

    private static EncodingProbe detectEncodingFromHead(byte[] bytes, int len) {
        if (len >= 3 && (bytes[0] & 255) == 0xEF && (bytes[1] & 255) == 0xBB && (bytes[2] & 255) == 0xBF) {
            return new EncodingProbe("UTF-8", StandardCharsets.UTF_8, 3);
        }
        if (len >= 2 && (bytes[0] & 255) == 0xFF && (bytes[1] & 255) == 0xFE) {
            return new EncodingProbe("UTF-16LE", StandardCharsets.UTF_16LE, 2);
        }
        if (len >= 2 && (bytes[0] & 255) == 0xFE && (bytes[1] & 255) == 0xFF) {
            return new EncodingProbe("UTF-16BE", StandardCharsets.UTF_16BE, 2);
        }
        if (looksUtf16(bytes, len, true)) return new EncodingProbe("UTF-16LE", StandardCharsets.UTF_16LE, 0);
        if (looksUtf16(bytes, len, false)) return new EncodingProbe("UTF-16BE", StandardCharsets.UTF_16BE, 0);
        return null;
    }

    private static boolean validateMemoryEncoding(byte[] bytes, int skip, Charset charset) {
        try {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, skip, bytes.length - skip));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static boolean validateStreamEncoding(File file, int skip, Charset charset) throws IOException {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        byte[] buf = new byte[32768];
        ByteBuffer inBuf = ByteBuffer.allocate(buf.length + 16);
        CharBuffer outBuf = CharBuffer.allocate(buf.length + 16);
        try (InputStream in = new FileInputStream(file)) {
            skipFully(in, skip);
            int n;
            while ((n = in.read(buf)) != -1) {
                inBuf.put(buf, 0, n);
                inBuf.flip();
                outBuf.clear();
                if (decoder.decode(inBuf, outBuf, false).isError()) return false;
                inBuf.compact();
            }
            inBuf.flip();
            outBuf.clear();
            if (decoder.decode(inBuf, outBuf, true).isError()) return false;
            outBuf.clear();
            if (decoder.flush(outBuf).isError()) return false;
            return true;
        }
    }

    private static boolean looksUtf16(byte[] bytes, int len, boolean little) {
        int sampled = Math.min(len / 2, 200);
        if (sampled < 4) return false;
        int zeros = 0;
        for (int i = 0; i < sampled; i++) if (bytes[i * 2 + (little ? 1 : 0)] == 0) zeros++;
        return zeros >= Math.max(4, sampled / 3);
    }

    public static Table parse(String text, String encoding) throws IOException {
        final TableMeta[] holder = {null};
        final List<List<String>> rows = new ArrayList<>();
        parseStream(new StringReader(text), encoding, new StreamConsumer() {
            @Override public void onMeta(TableMeta meta) { holder[0] = meta; }
            @Override public void onRow(List<String> row) { rows.add(row); }
        });
        return new Table(holder[0], rows);
    }

    private static void parseStream(Reader reader, String encoding, StreamConsumer consumer) throws IOException {
        StringBuilder preamble = new StringBuilder();
        int firstChar = reader.read();
        if (firstChar == -1) throw new IOException("CSV 没有可导入的数据。原数据未变更。");
        if (firstChar == '\0') throw new IOException("CSV 中含有无效字符，请导出为 CSV UTF-8 后重试。");
        if (firstChar != '\uFEFF') preamble.append((char) firstChar);

        // Read first logical header line to inspect optional "sep=" directive and detect delimiter.
        boolean inQuotes = false;
        while (preamble.length() < 1024 * 1024) {
            int c = reader.read();
            if (c == -1) break;
            char ch = (char) c;
            if (ch == '\0') throw new IOException("CSV 中含有无效字符，请导出为 CSV UTF-8 后重试。");
            preamble.append(ch);
            if (ch == '"') inQuotes = !inQuotes;
            if (!inQuotes && (ch == '\n' || ch == '\r')) {
                if (ch == '\r') {
                    reader.mark(1);
                    int next = reader.read();
                    if (next == '\n') preamble.append('\n');
                    else if (next != -1 && reader.markSupported()) reader.reset();
                    else if (next != -1) {
                        // StringReader always supports mark/reset; BufferedReader also supports mark/reset.
                        preamble.append((char) next);
                    }
                }
                break;
            }
        }

        String headStr = preamble.toString();
        char delimiter;
        int startOffset = 0;
        if (headStr.length() >= 5 && headStr.substring(0, 4).equalsIgnoreCase("sep=")) {
            int end = headStr.indexOf('\n');
            if (end < 0) end = headStr.indexOf('\r');
            if (end >= 0) {
                delimiter = headStr.charAt(4);
                startOffset = end + 1;
                if (headStr.charAt(end) == '\r' && startOffset < headStr.length() && headStr.charAt(startOffset) == '\n') {
                    startOffset++;
                }
            } else {
                delimiter = detectDelimiter(headStr);
            }
        } else {
            delimiter = detectDelimiter(headStr);
        }

        String remainderHead = headStr.substring(startOffset);
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false, quoteEnded = false, fieldStarted = false, pendingCr = false;
        TableMeta meta = null;
        int dataRowCount = 0;

        for (int phase = 0; phase < 2; phase++) {
            int idx = 0;
            int len = phase == 0 ? remainderHead.length() : 0;
            while (true) {
                int c;
                if (phase == 0) {
                    if (idx >= len) break;
                    c = remainderHead.charAt(idx++);
                } else {
                    c = reader.read();
                    if (c == -1) break;
                }
                char ch = (char) c;
                if (pendingCr) {
                    pendingCr = false;
                    if (ch == '\n') continue;
                }
                if (ch == '\0') throw new IOException("CSV 中含有无效字符，请导出为 CSV UTF-8 后重试。");
                if (quoted) {
                    if (ch == '"') {
                        int nextChar;
                        if (phase == 0) {
                            nextChar = idx < len ? remainderHead.charAt(idx) : peekReader(reader);
                        } else {
                            nextChar = peekReader(reader);
                        }
                        if (nextChar == '"') {
                            field.append('"');
                            if (phase == 0 && idx < len) idx++;
                            else reader.read();
                        } else {
                            quoted = false;
                            quoteEnded = true;
                        }
                    } else {
                        field.append(ch);
                    }
                } else if (ch == delimiter || ch == '\r' || ch == '\n') {
                    row.add(field.toString());
                    field.setLength(0);
                    fieldStarted = false;
                    quoteEnded = false;
                    if (ch != delimiter) {
                        if (ch == '\r') pendingCr = true;
                        if (!isRowEmpty(row)) {
                            if (meta == null) {
                                for (int i = 0; i < row.size(); i++) row.set(i, row.get(i).trim());
                                meta = new TableMeta(row, encoding);
                                consumer.onMeta(meta);
                            } else {
                                if (dataRowCount >= MAX_ROWS) {
                                    throw new IOException("CSV 超过 30 万条记录，请分批整理后重试。原数据未变更。");
                                }
                                validateAndNormalizeRow(row, meta, dataRowCount + 2);
                                consumer.onRow(row);
                                dataRowCount++;
                            }
                        }
                        row = new ArrayList<>();
                    }
                } else if (ch == '"' && !fieldStarted) {
                    quoted = true;
                    fieldStarted = true;
                } else if (quoteEnded) {
                    if (ch != ' ' && ch != '\t') throw new IOException("CSV 引号格式不正确，请重新导出文件。原数据未变更。");
                } else {
                    field.append(ch);
                    fieldStarted = true;
                }
            }
        }
        if (quoted) throw new IOException("CSV 中有未闭合的引号，请检查文件是否完整。原数据未变更。");
        if (fieldStarted || field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            if (!isRowEmpty(row)) {
                if (meta == null) {
                    for (int i = 0; i < row.size(); i++) row.set(i, row.get(i).trim());
                    meta = new TableMeta(row, encoding);
                    consumer.onMeta(meta);
                } else {
                    if (dataRowCount >= MAX_ROWS) {
                        throw new IOException("CSV 超过 30 万条记录，请分批整理后重试。原数据未变更。");
                    }
                    validateAndNormalizeRow(row, meta, dataRowCount + 2);
                    consumer.onRow(row);
                    dataRowCount++;
                }
            }
        }
        if (meta == null || dataRowCount == 0) throw new IOException("CSV 没有可导入的数据。原数据未变更。");
    }

    private static int peekReader(Reader reader) throws IOException {
        reader.mark(1);
        int c = reader.read();
        reader.reset();
        return c;
    }

    private static boolean isRowEmpty(List<String> row) {
        for (String value : row) if (!value.trim().isEmpty()) return false;
        return true;
    }

    public static void validateAndNormalizeRow(List<String> row, TableMeta meta, int sourceRow) throws IOException {
        if (row.size() > meta.headers.size()) {
            throw new IOException("第 " + sourceRow + " 条数据的列数多于表头，请检查逗号或引号。原数据未变更。");
        }
        while (row.size() < meta.headers.size()) row.add("");
        row.set(meta.accountColumn, normalizeIdentifier(row.get(meta.accountColumn)));
        row.set(meta.assetColumn, normalizeIdentifier(row.get(meta.assetColumn)));
        if (meta.boxAssetColumn >= 0) row.set(meta.boxAssetColumn, normalizeIdentifier(row.get(meta.boxAssetColumn)));
        row.set(meta.nameColumn, row.get(meta.nameColumn).trim());
        if (isScientificIdentifier(row.get(meta.accountColumn)) || isScientificIdentifier(row.get(meta.assetColumn)) ||
                (meta.boxAssetColumn >= 0 && isScientificIdentifier(row.get(meta.boxAssetColumn)))) {
            throw new IOException("第 " + sourceRow + " 条数据的户号、资产号或表箱资产号使用了科学计数法，可能已丢失末尾数字。请在 Excel 中将原始编号设为文本后重新导出，不能直接还原缩写数字。原数据未变更。");
        }
    }

    private static char detectDelimiter(String text) {
        boolean inQuotes = false;
        int comma = 0, tab = 0, semi = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '"') inQuotes = !inQuotes;
            if (!inQuotes) {
                if (ch == '\r' || ch == '\n') break;
                if (ch == ',') comma++;
                if (ch == '\t') tab++;
                if (ch == ';') semi++;
            }
        }
        return tab > comma && tab >= semi ? '\t' : semi > comma ? ';' : ',';
    }

    private static volatile Map<String, String[]> remoteAliases = new HashMap<>();

    /** Apply optional column header aliases pushed via update.json (zero APK update needed). */
    public static void applyRemoteAliases(String jsonText) {
        if (jsonText == null || jsonText.trim().isEmpty()) {
            remoteAliases = new HashMap<>();
            return;
        }
        try {
            org.json.JSONObject obj = new org.json.JSONObject(jsonText);
            Map<String, String[]> next = new HashMap<>();
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                org.json.JSONArray arr = obj.optJSONArray(k);
                if (arr == null || arr.length() == 0) continue;
                List<String> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    String v = normalizeHeaderToken(arr.optString(i, ""));
                    if (!v.isEmpty()) list.add(v);
                }
                if (!list.isEmpty()) next.put(k, list.toArray(new String[0]));
            }
            remoteAliases = next;
        } catch (Throwable ignored) {
            // Keep existing aliases if remote JSON is malformed
        }
    }

    public static void clearRemoteAliases() {
        remoteAliases = new HashMap<>();
    }

    private static String[] mergeAliases(String field, String... builtIn) {
        String[] extra = remoteAliases.get(field);
        if (extra == null || extra.length == 0) return builtIn;
        String[] out = new String[builtIn.length + extra.length];
        System.arraycopy(builtIn, 0, out, 0, builtIn.length);
        System.arraycopy(extra, 0, out, builtIn.length, extra.length);
        return out;
    }

    private static String normalizeHeaderToken(String raw) {
        if (raw == null) return "";
        return raw.replace("\uFEFF", "").replace(" ", "").replace("\u3000", "").replace("_", "").trim().toLowerCase(Locale.ROOT);
    }

    static int findAreaCodeColumn(List<String> headers) {
        return findColumn(headers, mergeAliases("areaCode", "台区编号", "台区号", "台区代码", "台区编码", "tgno", "tgid", "areacode", "areano"));
    }

    static int findStandardAreaColumn(List<String> headers) {
        return findColumn(headers, mergeAliases("standardArea", "标准台区名称", "标准台区", "台区全称"));
    }

    static int findAddressColumn(List<String> headers) {
        return findColumn(headers, mergeAliases("address", "地址", "用电地址", "用户地址", "供电地址", "安装地址", "详细地址", "addr", "address", "ecaddr"));
    }

    static int findPhoneColumn(List<String> headers) {
        return findColumn(headers, mergeAliases("phone", "手机号码", "手机号", "联系电话", "电话号码", "手机", "电话", "联系方式", "mobile", "phone", "tel"));
    }

    static int findBoxAssetColumn(List<String> headers) {
        return findColumn(headers, mergeAliases("boxAsset", "表箱资产号", "电表箱资产号", "表箱资产编号", "电表箱资产编号", "表箱编号", "电表箱编号", "表箱号", "boxasset", "boxassetno", "boxassetnumber", "meterboxassetno"));
    }

    static int findBoxRowColumn(List<String> headers) {
        return findColumn(headers, mergeAliases("boxRow", "行", "行号", "箱内行", "箱内行号", "表箱行", "表箱行号", "boxrow", "boxrowno"));
    }

    static int findBoxColumnColumn(List<String> headers) {
        return findColumn(headers, mergeAliases("boxColumn", "列", "列号", "箱内列", "箱内列号", "表箱列", "表箱列号", "boxcolumn", "boxcolumnno"));
    }

    static boolean isScientificIdentifier(String value) { return SCIENTIFIC.matcher(value).matches(); }

    static int findColumn(List<String> headers, String... aliases) {
        for (int i = 0; i < headers.size(); i++) {
            String normalized = normalizeHeaderToken(headers.get(i));
            for (String alias : aliases) if (normalized.equals(alias)) return i;
        }
        return -1;
    }

    private static List<String> uniqueLabels(List<String> headers) {
        List<String> labels = new ArrayList<>();
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            String label = headers.get(i).isEmpty() ? "未命名列 " + (i + 1) : headers.get(i);
            int count = counts.containsKey(label) ? counts.get(label) + 1 : 1;
            counts.put(label, count);
            labels.add(count == 1 ? label : label + "（" + count + "）");
        }
        return labels;
    }

    public static String normalizeWidthAndSpaces(String value) {
        if (value == null || value.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\u200B' || ch == '\uFEFF') continue;
            if (ch == '\u3000' || ch == '\u00A0' || ch == '\u202F') {
                sb.append(' ');
            } else if (ch >= '\uFF10' && ch <= '\uFF19') {
                sb.append((char) ('0' + (ch - '\uFF10')));
            } else if (ch >= '\uFF21' && ch <= '\uFF3A') {
                sb.append((char) ('A' + (ch - '\uFF21')));
            } else if (ch >= '\uFF41' && ch <= '\uFF5A') {
                sb.append((char) ('a' + (ch - '\uFF41')));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    public static String normalizeIdentifier(String value) {
        String trimmed = value.trim();
        if (trimmed.startsWith("=\"") && trimmed.endsWith("\"") && trimmed.length() >= 3) {
            String inside = trimmed.substring(2, trimmed.length() - 1);
            if (inside.indexOf('"') < 0) return inside;
        }
        if (trimmed.startsWith("'") && trimmed.length() >= 2) {
            String rest = trimmed.substring(1).trim();
            boolean idLike = !rest.isEmpty();
            for (int i = 0; i < rest.length(); i++) {
                char c = rest.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '-' || c == '_')) {
                    idLike = false;
                    break;
                }
            }
            if (idLike) return rest;
        }
        return trimmed;
    }

    private static final class EncodingProbe {
        final String name;
        final Charset charset;
        final int skip;
        EncodingProbe(String name, Charset charset, int skip) {
            this.name = name; this.charset = charset; this.skip = skip;
        }
    }
}
