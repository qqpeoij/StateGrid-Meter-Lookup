package cn.tongshi.lookup;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Dependency-free low-memory .xlsx reader using random-access ZipFile and streaming SAX parsing. */
public final class XlsxParser {
    private static final int MAX_FILE_BYTES = 64 * 1024 * 1024;
    private static final int MAX_METADATA_BYTES = 48 * 1024 * 1024;
    private static final int MAX_ROWS = 300000;

    public static final class SheetInfo {
        public final int index;
        public final String name;
        public final String path;
        public final boolean hidden;

        SheetInfo(int index, String name, String path, boolean hidden) {
            this.index = index;
            this.name = name;
            this.path = path;
            this.hidden = hidden;
        }
    }

    private static final class WorkbookMeta {
        final List<SheetInfo> sheets;
        final boolean date1904;

        WorkbookMeta(List<SheetInfo> sheets, boolean date1904) {
            this.sheets = sheets;
            this.date1904 = date1904;
        }
    }

    private XlsxParser() {}

    /** Copies an input stream to a bounded temp file inside cacheDir so multi-sheet inspect & single-sheet streaming stay low-memory. */
    public static File copyToTempFile(InputStream input, File cacheDir) throws IOException {
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) {
            throw new IOException("无法创建临时目录，请检查手机存储空间。");
        }
        File temp = File.createTempFile("tongshi-xlsx-", ".tmp", cacheDir);
        boolean keep = false;
        try (OutputStream out = new FileOutputStream(temp)) {
            byte[] buf = new byte[32768];
            long total = 0;
            int n;
            while ((n = input.read(buf)) != -1) {
                total += n;
                if (total > MAX_FILE_BYTES) {
                    throw new IOException("Excel 文件超过 64MB 限制，请分批或导出 CSV 后重试。原数据未变更。");
                }
                out.write(buf, 0, n);
            }
            out.flush();
            keep = true;
            return temp;
        } finally {
            if (!keep && temp.exists()) temp.delete();
        }
    }

    public static List<SheetInfo> inspectSheets(File xlsxFile) throws IOException {
        try (ZipFile zip = openZipFile(xlsxFile)) {
            WorkbookMeta meta = readWorkbookMeta(zip);
            return meta.sheets;
        }
    }

    public static void stream(InputStream input, CsvParser.StreamConsumer consumer) throws IOException {
        stream(input, null, null, consumer);
    }

    public static void stream(InputStream input, File cacheDir, String preferredSheetPath,
                              CsvParser.StreamConsumer consumer) throws IOException {
        File dir = cacheDir != null ? cacheDir : new File(System.getProperty("java.io.tmpdir", "."));
        File temp = copyToTempFile(input, dir);
        try {
            streamFile(temp, preferredSheetPath, consumer);
        } finally {
            if (temp.exists()) temp.delete();
        }
    }

    public static void streamFile(File xlsxFile, String preferredSheetPath,
                                  CsvParser.StreamConsumer consumer) throws IOException {
        try (ZipFile zip = openZipFile(xlsxFile)) {
            WorkbookMeta wbMeta = readWorkbookMeta(zip);
            String targetPath = chooseSheetPath(zip, wbMeta, preferredSheetPath);
            ZipEntry sheetEntry = findEntryIgnoreCase(zip, targetPath);
            if (sheetEntry == null) {
                throw new IOException("Excel 文件中未找到可读取的工作表。原数据未变更。");
            }

            List<String> sharedStrings = parseSharedStrings(zip);
            Set<Integer> dateStyles = parseDateStyleIndices(zip);
            Map<Integer, Integer> zeroPadStyles = parseZeroPadStyleWidths(zip);

            final List<String> headers = new ArrayList<>();
            final int[] rowNumber = {0};
            final int[] emittedDataRows = {0};
            final CsvParser.TableMeta[] meta = {null};
            final boolean date1904 = wbMeta.date1904;

            try (InputStream sheetStream = new BufferedInputStream(zip.getInputStream(sheetEntry), 65536)) {
                SAXParser parser = newSaxParser();
                parser.parse(new InputSource(sheetStream), new DefaultHandler() {
                    private List<String> currentRow;
                    private boolean inCell, inValue, inInline, inText, ignorePhonetic;
                    private int currentCol = -1;
                    private int physicalRow = 0;
                    private String cellType = "";
                    private int styleIndex = -1;
                    private final StringBuilder textBuf = new StringBuilder();

                    @Override public void startElement(String uri, String localName, String qName, Attributes attrs) {
                        String tag = tagName(localName, qName);
                        if ("row".equals(tag)) {
                            currentRow = new ArrayList<>();
                            currentCol = -1;
                            int rNum = parseIntSafe(attr(attrs, "r"), 0);
                            physicalRow = rNum > 0 ? rNum : physicalRow + 1;
                        } else if ("c".equals(tag) && currentRow != null) {
                            inCell = true;
                            cellType = attr(attrs, "t");
                            styleIndex = parseIntSafe(attr(attrs, "s"), -1);
                            int parsedCol = colIndexFromRef(attr(attrs, "r"));
                            currentCol = parsedCol >= 0 ? parsedCol : currentCol + 1;
                            textBuf.setLength(0);
                        } else if (inCell && "v".equals(tag)) {
                            inValue = true;
                            textBuf.setLength(0);
                        } else if (inCell && "is".equals(tag)) {
                            inInline = true;
                            textBuf.setLength(0);
                        } else if (inInline && "rPh".equals(tag)) {
                            ignorePhonetic = true;
                        } else if (inInline && !ignorePhonetic && "t".equals(tag)) {
                            inText = true;
                        }
                    }

                    @Override public void characters(char[] ch, int start, int length) {
                        if (inValue || (inInline && inText && !ignorePhonetic)) {
                            textBuf.append(ch, start, length);
                        }
                    }

                    @Override public void endElement(String uri, String localName, String qName) throws SAXException {
                        String tag = tagName(localName, qName);
                        if ("t".equals(tag)) {
                            inText = false;
                        } else if ("rPh".equals(tag)) {
                            ignorePhonetic = false;
                        } else if ("is".equals(tag)) {
                            inInline = false;
                        } else if ("v".equals(tag)) {
                            inValue = false;
                        } else if ("c".equals(tag) && inCell) {
                            String val = resolveCellValue(cellType, styleIndex, textBuf.toString(),
                                    sharedStrings, dateStyles, zeroPadStyles, date1904);
                            if (currentCol >= 0 && currentCol < 1024) {
                                while (currentRow.size() <= currentCol) currentRow.add("");
                                currentRow.set(currentCol, val);
                            }
                            inCell = false;
                            inValue = false;
                            inInline = false;
                            inText = false;
                            ignorePhonetic = false;
                        } else if ("row".equals(tag) && currentRow != null) {
                            boolean nonEmpty = false;
                            for (String cell : currentRow) {
                                if (!cell.trim().isEmpty()) { nonEmpty = true; break; }
                            }
                            if (nonEmpty) {
                                if (rowNumber[0] == 0) {
                                    while (!currentRow.isEmpty() && currentRow.get(currentRow.size() - 1).trim().isEmpty()) {
                                        currentRow.remove(currentRow.size() - 1);
                                    }
                                    for (String h : currentRow) headers.add(h.trim());
                                    try {
                                        meta[0] = new CsvParser.TableMeta(headers, "XLSX");
                                        consumer.onMeta(meta[0]);
                                    } catch (IOException e) {
                                        throw new WrappedIOException(e);
                                    }
                                    rowNumber[0] = 1;
                                } else {
                                    if (emittedDataRows[0] >= MAX_ROWS) {
                                        throw new WrappedIOException(new IOException("Excel 超过 30 万条记录，请分批整理后重试。原数据未变更。"));
                                    }
                                    while (currentRow.size() > headers.size() && currentRow.get(currentRow.size() - 1).trim().isEmpty()) {
                                        currentRow.remove(currentRow.size() - 1);
                                    }
                                    try {
                                        int displayRow = physicalRow > 0 ? physicalRow : emittedDataRows[0] + 2;
                                        CsvParser.validateAndNormalizeRow(currentRow, meta[0], displayRow);
                                        consumer.onRow(currentRow);
                                        emittedDataRows[0]++;
                                    } catch (IOException e) {
                                        throw new WrappedIOException(e);
                                    }
                                    rowNumber[0]++;
                                }
                            }
                            currentRow = null;
                        }
                    }
                });
            } catch (WrappedIOException wrapped) {
                throw wrapped.cause;
            } catch (ParserConfigurationException | SAXException e) {
                throw new IOException("无法解析 Excel 表格内容，请确认是有效的 .xlsx 文件。原数据未变更。", e);
            }

            if (meta[0] == null || emittedDataRows[0] == 0) {
                throw new IOException("所选工作表中没有可导入的数据。原数据未变更。");
            }
        }
    }

    public static CsvParser.Table read(InputStream input) throws IOException {
        final CsvParser.TableMeta[] meta = {null};
        final List<List<String>> rows = new ArrayList<>();
        stream(input, new CsvParser.StreamConsumer() {
            @Override public void onMeta(CsvParser.TableMeta m) { meta[0] = m; }
            @Override public void onRow(List<String> row) { rows.add(row); }
        });
        return new CsvParser.Table(meta[0], rows);
    }

    private static ZipFile openZipFile(File file) throws IOException {
        try {
            ZipFile zip = new ZipFile(file);
            if (findEntryIgnoreCase(zip, "xl/workbook.xml") == null && findAnySheetEntry(zip) == null) {
                zip.close();
                throw new IOException("所选文件不是有效的 .xlsx 表格，请检查或另存为 CSV 重试。原数据未变更。");
            }
            return zip;
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("不是有效的 .xlsx")) throw e;
            throw new IOException("无法读取 Excel 文件，请确认格式为 .xlsx。原数据未变更。", e);
        }
    }

    private static ZipEntry findEntryIgnoreCase(ZipFile zip, String target) {
        if (target == null || target.isEmpty()) return null;
        String normalized = normalizeZipName(target);
        ZipEntry exact = zip.getEntry(normalized);
        if (exact != null) return exact;
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (!entry.isDirectory() && normalizeZipName(entry.getName()).equalsIgnoreCase(normalized)) {
                return entry;
            }
        }
        return null;
    }

    private static String findAnySheetEntry(ZipFile zip) {
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = normalizeZipName(entry.getName());
            if (!entry.isDirectory() && name.toLowerCase(Locale.ROOT).startsWith("xl/worksheets/sheet")) {
                return name;
            }
        }
        return null;
    }

    private static byte[] readBoundedEntry(ZipFile zip, ZipEntry entry) throws IOException {
        if (entry == null) return null;
        try (InputStream in = zip.getInputStream(entry);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > MAX_METADATA_BYTES) {
                    throw new IOException("Excel 元数据或共享文本体积过大，请导出 CSV 后重试。原数据未变更。");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static WorkbookMeta readWorkbookMeta(ZipFile zip) throws IOException {
        List<SheetInfo> result = new ArrayList<>();
        boolean[] date1904 = {false};
        byte[] wbBytes = readBoundedEntry(zip, findEntryIgnoreCase(zip, "xl/workbook.xml"));
        byte[] relsBytes = readBoundedEntry(zip, findEntryIgnoreCase(zip, "xl/_rels/workbook.xml.rels"));

        Map<String, String> relTargets = new HashMap<>();
        if (relsBytes != null) {
            try {
                newSaxParser().parse(new InputSource(new ByteArrayInputStream(relsBytes)), new DefaultHandler() {
                    @Override public void startElement(String uri, String localName, String qName, Attributes attrs) {
                        if ("Relationship".equals(tagName(localName, qName))) {
                            String id = attr(attrs, "Id");
                            String target = attr(attrs, "Target");
                            String type = attr(attrs, "Type");
                            if (!id.isEmpty() && !target.isEmpty()
                                    && (type.isEmpty() || type.toLowerCase(Locale.ROOT).contains("worksheet"))) {
                                String path = normalizeZipName(target);
                                if (!path.startsWith("xl/")) path = "xl/" + path;
                                relTargets.put(id, path);
                            }
                        }
                    }
                });
            } catch (Exception ignored) {}
        }

        if (wbBytes != null) {
            try {
                newSaxParser().parse(new InputSource(new ByteArrayInputStream(wbBytes)), new DefaultHandler() {
                    @Override public void startElement(String uri, String localName, String qName, Attributes attrs) {
                        String tag = tagName(localName, qName);
                        if ("workbookPr".equals(tag)) {
                            String d1904 = attr(attrs, "date1904");
                            date1904[0] = "1".equals(d1904) || "true".equalsIgnoreCase(d1904);
                        } else if ("sheet".equals(tag)) {
                            String name = attr(attrs, "name");
                            String state = attr(attrs, "state");
                            String rid = attr(attrs, "r:id");
                            if (rid.isEmpty()) rid = attr(attrs, "id");
                            String path = relTargets.get(rid);
                            if (path == null) {
                                int num = result.size() + 1;
                                path = "xl/worksheets/sheet" + num + ".xml";
                            }
                            if (findEntryIgnoreCase(zip, path) != null) {
                                boolean hidden = "hidden".equalsIgnoreCase(state) || "veryHidden".equalsIgnoreCase(state);
                                result.add(new SheetInfo(result.size(), name.isEmpty() ? ("工作表 " + (result.size() + 1)) : name, path, hidden));
                            }
                        }
                    }
                });
            } catch (Exception ignored) {}
        }

        if (result.isEmpty()) {
            String fallback = findAnySheetEntry(zip);
            if (fallback != null) result.add(new SheetInfo(0, "工作表 1", fallback, false));
        }
        return new WorkbookMeta(result, date1904[0]);
    }

    private static String chooseSheetPath(ZipFile zip, WorkbookMeta meta, String preferredPath) {
        if (preferredPath != null && !preferredPath.trim().isEmpty()) {
            if (findEntryIgnoreCase(zip, preferredPath) != null) return preferredPath;
        }
        for (SheetInfo info : meta.sheets) {
            if (!info.hidden) return info.path;
        }
        return meta.sheets.isEmpty() ? "xl/worksheets/sheet1.xml" : meta.sheets.get(0).path;
    }

    private static String normalizeZipName(String name) {
        String s = name == null ? "" : name.replace('\\', '/');
        while (s.startsWith("/")) s = s.substring(1);
        return s;
    }

    private static List<String> parseSharedStrings(ZipFile zip) throws IOException {
        List<String> list = new ArrayList<>();
        ZipEntry entry = findEntryIgnoreCase(zip, "xl/sharedStrings.xml");
        if (entry == null) return list;
        try (InputStream in = new BufferedInputStream(zip.getInputStream(entry), 32768)) {
            newSaxParser().parse(new InputSource(in), new DefaultHandler() {
                private boolean inSi, inT, ignorePhonetic;
                private final StringBuilder sb = new StringBuilder();

                @Override public void startElement(String uri, String localName, String qName, Attributes attrs) {
                    String tag = tagName(localName, qName);
                    if ("si".equals(tag)) { inSi = true; sb.setLength(0); }
                    else if (inSi && "rPh".equals(tag)) ignorePhonetic = true;
                    else if (inSi && !ignorePhonetic && "t".equals(tag)) inT = true;
                }

                @Override public void characters(char[] ch, int start, int length) {
                    if (inSi && inT && !ignorePhonetic) sb.append(ch, start, length);
                }

                @Override public void endElement(String uri, String localName, String qName) {
                    String tag = tagName(localName, qName);
                    if ("t".equals(tag)) inT = false;
                    else if ("rPh".equals(tag)) ignorePhonetic = false;
                    else if ("si".equals(tag) && inSi) { list.add(sb.toString()); inSi = false; }
                }
            });
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("无法读取 Excel 共享文本内容。", e);
        }
        return list;
    }

    private static Set<Integer> parseDateStyleIndices(ZipFile zip) {
        Set<Integer> dateStyles = new HashSet<>();
        ZipEntry entry = findEntryIgnoreCase(zip, "xl/styles.xml");
        if (entry == null) return dateStyles;
        final Map<Integer, String> customFormats = new HashMap<>();
        try (InputStream in = new BufferedInputStream(zip.getInputStream(entry), 16384)) {
            newSaxParser().parse(new InputSource(in), new DefaultHandler() {
                private boolean inCellXfs;
                private int xfIdx;

                @Override public void startElement(String uri, String localName, String qName, Attributes attrs) {
                    String tag = tagName(localName, qName);
                    if ("numFmt".equals(tag)) {
                        int id = parseIntSafe(attr(attrs, "numFmtId"), -1);
                        String code = attr(attrs, "formatCode");
                        if (id >= 0 && !code.isEmpty()) customFormats.put(id, code);
                    } else if ("cellXfs".equals(tag)) {
                        inCellXfs = true;
                        xfIdx = 0;
                    } else if (inCellXfs && "xf".equals(tag)) {
                        int numFmtId = parseIntSafe(attr(attrs, "numFmtId"), -1);
                        boolean apply = !"0".equals(attr(attrs, "applyNumberFormat"));
                        if (apply && isDateFormat(numFmtId, customFormats.get(numFmtId))) {
                            dateStyles.add(xfIdx);
                        }
                        xfIdx++;
                    }
                }

                @Override public void endElement(String uri, String localName, String qName) {
                    if ("cellXfs".equals(tagName(localName, qName))) inCellXfs = false;
                }
            });
        } catch (Exception ignored) {}
        return dateStyles;
    }

    private static Map<Integer, Integer> parseZeroPadStyleWidths(ZipFile zip) {
        Map<Integer, Integer> padStyles = new HashMap<>();
        ZipEntry entry = findEntryIgnoreCase(zip, "xl/styles.xml");
        if (entry == null) return padStyles;
        final Map<Integer, String> customFormats = new HashMap<>();
        try (InputStream in = new BufferedInputStream(zip.getInputStream(entry), 16384)) {
            newSaxParser().parse(new InputSource(in), new DefaultHandler() {
                private boolean inCellXfs;
                private int xfIdx;

                @Override public void startElement(String uri, String localName, String qName, Attributes attrs) {
                    String tag = tagName(localName, qName);
                    if ("numFmt".equals(tag)) {
                        int id = parseIntSafe(attr(attrs, "numFmtId"), -1);
                        String code = attr(attrs, "formatCode");
                        if (id >= 0 && !code.isEmpty()) customFormats.put(id, code);
                    } else if ("cellXfs".equals(tag)) {
                        inCellXfs = true;
                        xfIdx = 0;
                    } else if (inCellXfs && "xf".equals(tag)) {
                        int numFmtId = parseIntSafe(attr(attrs, "numFmtId"), -1);
                        boolean apply = !"0".equals(attr(attrs, "applyNumberFormat"));
                        if (apply) {
                            int width = zeroPadWidth(customFormats.get(numFmtId));
                            if (width > 0) padStyles.put(xfIdx, width);
                        }
                        xfIdx++;
                    }
                }

                @Override public void endElement(String uri, String localName, String qName) {
                    if ("cellXfs".equals(tagName(localName, qName))) inCellXfs = false;
                }
            });
        } catch (Exception ignored) {}
        return padStyles;
    }

    private static int zeroPadWidth(String code) {
        if (code == null) return 0;
        String clean = code.replaceAll("\"[^\"]*\"", "").replaceAll("\\[[^\\]]*\\]", "").trim();
        if (clean.length() < 2 || clean.length() > 30) return 0;
        for (int i = 0; i < clean.length(); i++) {
            if (clean.charAt(i) != '0') return 0;
        }
        return clean.length();
    }

    private static boolean isDateFormat(int numFmtId, String code) {
        if (numFmtId >= 14 && numFmtId <= 17) return true;
        if (numFmtId == 22) return true;
        if (code == null || code.isEmpty()) return false;
        String clean = code.replaceAll("\"[^\"]*\"", "").replaceAll("\\[[^\\]]*\\]", "").toLowerCase(Locale.ROOT);
        return clean.contains("yy") && (clean.contains("mm") || clean.contains("dd") || clean.contains("m/") || clean.contains("d/"));
    }

    private static String resolveCellValue(String type, int styleIdx, String rawValue,
                                           List<String> sharedStrings, Set<Integer> dateStyles,
                                           Map<Integer, Integer> zeroPadStyles, boolean date1904) {
        if ("s".equals(type)) {
            int idx = parseIntSafe(rawValue.trim(), -1);
            return idx >= 0 && idx < sharedStrings.size() ? sharedStrings.get(idx) : "";
        }
        if ("b".equals(type)) return "1".equals(rawValue.trim()) ? "是" : "否";
        if ("inlineStr".equals(type) || "str".equals(type) || "e".equals(type)) return rawValue;
        String trimmed = rawValue.trim();
        if (trimmed.isEmpty()) return "";
        if (styleIdx >= 0 && dateStyles.contains(styleIdx)) {
            try {
                double serial = Double.parseDouble(trimmed);
                if (serial >= (date1904 ? 0 : 1) && serial <= 2958465) {
                    int days = (int) Math.floor(serial);
                    if (date1904) {
                        return LocalDate.of(1904, 1, 1).plusDays(days).toString();
                    }
                    // Excel 1900 system mistakenly treats 1900 as leap year (serial 60)
                    LocalDate base = LocalDate.of(1899, 12, 30);
                    return base.plusDays(days > 60 ? days : days + 1).toString();
                }
            } catch (NumberFormatException ignored) {}
        }
        if (trimmed.endsWith(".0") && trimmed.indexOf('E') < 0 && trimmed.indexOf('e') < 0) {
            boolean allDigits = true;
            for (int i = 0; i < trimmed.length() - 2; i++) {
                char ch = trimmed.charAt(i);
                if (ch < '0' || ch > '9') { allDigits = false; break; }
            }
            if (allDigits && trimmed.length() > 2) trimmed = trimmed.substring(0, trimmed.length() - 2);
        }
        if (styleIdx >= 0 && zeroPadStyles != null) {
            Integer padWidth = zeroPadStyles.get(styleIdx);
            if (padWidth != null && trimmed.length() < padWidth && isAllAsciiDigits(trimmed)) {
                StringBuilder sb = new StringBuilder(padWidth);
                for (int i = trimmed.length(); i < padWidth; i++) sb.append('0');
                sb.append(trimmed);
                return sb.toString();
            }
        }
        return trimmed;
    }

    private static boolean isAllAsciiDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    private static int colIndexFromRef(String ref) {
        if (ref == null || ref.isEmpty()) return -1;
        int col = 0;
        boolean seen = false;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= 'A' && ch <= 'Z') { col = col * 26 + (ch - 'A' + 1); seen = true; }
            else if (ch >= 'a' && ch <= 'z') { col = col * 26 + (ch - 'a' + 1); seen = true; }
            else break;
        }
        return seen ? col - 1 : -1;
    }

    private static SAXParser newSaxParser() throws ParserConfigurationException, SAXException {
        SAXParserFactory factory = SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        for (String feat : new String[]{
                "http://xml.org/sax/features/external-general-entities",
                "http://xml.org/sax/features/external-parameter-entities",
                "http://apache.org/xml/features/nonvalidating/load-external-dtd"
        }) {
            try { factory.setFeature(feat, false); } catch (Exception ignored) {}
        }
        return factory.newSAXParser();
    }

    private static String tagName(String localName, String qName) {
        if (localName != null && !localName.isEmpty()) return localName;
        int colon = qName == null ? -1 : qName.indexOf(':');
        return colon >= 0 ? qName.substring(colon + 1) : (qName == null ? "" : qName);
    }

    private static String attr(Attributes attrs, String name) {
        String v = attrs.getValue(name);
        return v == null ? "" : v;
    }

    private static int parseIntSafe(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { return fallback; }
    }

    private static final class WrappedIOException extends SAXException {
        final IOException cause;
        WrappedIOException(IOException cause) { super(cause); this.cause = cause; }
    }
}
