package cn.tongshi.lookup.metercheck;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Dependency-free pure-Java .xlsx reader (multi-sheet inspection + raw matrix reading + OLE2 .xls check)
 * and multi-sheet writer using inline strings (`t="inlineStr"`) to guarantee 22-digit IDs never degrade.
 */
public final class SimpleXlsxIO {
    private static final int MAX_FILE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_ROWS = 100000;

    private SimpleXlsxIO() {}

    public static final class SheetInfo {
        public final int index;
        public final String name;
        public final String path;

        public SheetInfo(int index, String name, String path) {
            this.index = index;
            this.name = name;
            this.path = path;
        }
    }

    public static final class SheetData {
        public final String name;
        public final List<List<String>> rows;

        public SheetData(String name, List<List<String>> rows) {
            this.name = name;
            this.rows = rows == null ? new ArrayList<List<String>>() : rows;
        }
    }

    // ====================== MULTI-SHEET INSPECTION & READING ======================

    public static File copyToTempFile(InputStream input, File cacheDir) throws IOException {
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) {
            throw new IOException("无法创建临时目录");
        }
        File tmp = File.createTempFile("mc-tbl-", ".tmp", cacheDir);
        try (OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while ((n = input.read(buf)) != -1) {
                total += n;
                if (total > MAX_FILE_BYTES) throw new IOException("文件超过 32MB 限制");
                out.write(buf, 0, n);
            }
        }
        return tmp;
    }

    public static boolean isLegacyXlsFile(File file) {
        if (file == null || !file.isFile()) return false;
        byte[] head = new byte[8];
        try (FileInputStream fis = new FileInputStream(file)) {
            return fis.read(head) >= 8 && SimpleCsvReader.isLegacyXlsMagic(head);
        } catch (IOException e) {
            return false;
        }
    }

    public static List<SheetInfo> listSheets(File file) throws IOException {
        if (isLegacyXlsFile(file)) {
            throw new IOException("检测到老式 .xls（Excel 97-2003）格式，请在电脑 Excel/WPS 中「另存为 .xlsx 或 UTF-8 CSV」后再导入，以免 22 位数字丢失精度");
        }
        try (ZipFile zip = new ZipFile(file)) {
            return readWorkbookSheets(zip);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("读取工作表列表失败：" + e.getMessage(), e);
        }
    }

    public static List<List<String>> readSheetMatrix(File file, int sheetIndex, int maxRows) throws IOException {
        if (isLegacyXlsFile(file)) {
            throw new IOException("检测到老式 .xls（Excel 97-2003）格式，请在电脑 Excel/WPS 中「另存为 .xlsx 或 UTF-8 CSV」后再导入");
        }
        try (ZipFile zip = new ZipFile(file)) {
            List<SheetInfo> sheets = readWorkbookSheets(zip);
            if (sheets.isEmpty()) throw new IOException("Excel 文件中没有找到工作表");
            int idx = Math.max(0, Math.min(sheetIndex, sheets.size() - 1));
            ZipEntry se = zip.getEntry(sheets.get(idx).path);
            if (se == null) throw new IOException("Excel 工作表内容缺失");
            List<String> shared = readSharedStrings(zip);
            return readSheetRows(zip.getInputStream(se), shared, maxRows > 0 ? maxRows : MAX_ROWS);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("解析工作表失败：" + e.getMessage(), e);
        }
    }

    public static SimpleCsvReader.ParseResult readStream(InputStream input, File cacheDir) throws IOException {
        File tmp = copyToTempFile(input, cacheDir);
        try {
            return readFile(tmp);
        } finally {
            tmp.delete();
        }
    }

    public static SimpleCsvReader.ParseResult readFile(File file) throws IOException {
        List<List<String>> rows = readSheetMatrix(file, 0, MAX_ROWS);
        return SimpleCsvReader.parseMatrix(rows, "XLSX");
    }

    private static List<SheetInfo> readWorkbookSheets(ZipFile zip) throws Exception {
        final List<SheetInfo> out = new ArrayList<>();
        ZipEntry wb = zip.getEntry("xl/workbook.xml");
        ZipEntry rels = zip.getEntry("xl/_rels/workbook.xml.rels");
        if (wb != null && rels != null) {
            final Map<String, String> relMap = new HashMap<>();
            SAXParser p1 = safeSaxParser();
            try (InputStream is = zip.getInputStream(rels)) {
                p1.parse(new InputSource(is), new DefaultHandler() {
                    @Override public void startElement(String uri, String local, String q, Attributes attr) {
                        if ("Relationship".equals(stripNs(q))) {
                            String id = attr.getValue("Id");
                            String target = attr.getValue("Target");
                            if (id != null && target != null) relMap.put(id, target);
                        }
                    }
                });
            }
            SAXParser p2 = safeSaxParser();
            try (InputStream is = zip.getInputStream(wb)) {
                p2.parse(new InputSource(is), new DefaultHandler() {
                    @Override public void startElement(String uri, String local, String q, Attributes attr) {
                        if ("sheet".equals(stripNs(q))) {
                            String name = attr.getValue("name");
                            String rid = attr.getValue("r:id");
                            if (rid == null) rid = attr.getValue("id");
                            if (rid != null && relMap.containsKey(rid)) {
                                String t = relMap.get(rid).replace('\\', '/');
                                if (t.startsWith("/")) t = t.substring(1);
                                else if (!t.startsWith("xl/")) t = "xl/" + t;
                                out.add(new SheetInfo(out.size(), name == null ? ("Sheet" + (out.size() + 1)) : name, t));
                            }
                        }
                    }
                });
            }
        }
        if (out.isEmpty() && zip.getEntry("xl/worksheets/sheet1.xml") != null) {
            out.add(new SheetInfo(0, "Sheet1", "xl/worksheets/sheet1.xml"));
        }
        return out;
    }

    private static List<String> readSharedStrings(ZipFile zip) throws Exception {
        final List<String> list = new ArrayList<>();
        ZipEntry e = zip.getEntry("xl/sharedStrings.xml");
        if (e == null) return list;
        SAXParser parser = safeSaxParser();
        try (InputStream is = zip.getInputStream(e)) {
            parser.parse(new InputSource(is), new DefaultHandler() {
                private final StringBuilder cur = new StringBuilder();
                private boolean inT = false;
                private boolean inRPh = false;
                @Override public void startElement(String uri, String local, String q, Attributes attr) {
                    String tag = stripNs(q);
                    if ("si".equals(tag)) cur.setLength(0);
                    else if ("rPh".equals(tag)) inRPh = true;
                    else if ("t".equals(tag) && !inRPh) inT = true;
                }
                @Override public void characters(char[] ch, int start, int length) {
                    if (inT) cur.append(ch, start, length);
                }
                @Override public void endElement(String uri, String local, String q) {
                    String tag = stripNs(q);
                    if ("t".equals(tag)) inT = false;
                    else if ("rPh".equals(tag)) inRPh = false;
                    else if ("si".equals(tag)) list.add(cur.toString());
                }
            });
        }
        return list;
    }

    private static List<List<String>> readSheetRows(InputStream is, final List<String> shared, final int rowLimit) throws Exception {
        final List<List<String>> rows = new ArrayList<>();
        SAXParser parser = safeSaxParser();
        try {
            parser.parse(new InputSource(is), new DefaultHandler() {
                private List<String> curRow;
                private int curCol = -1;
                private String cellType = "";
                private boolean inVal = false;
                private boolean inInlineT = false;
                private final StringBuilder buf = new StringBuilder();

                @Override public void startElement(String uri, String local, String q, Attributes attr) {
                    String tag = stripNs(q);
                    if ("row".equals(tag)) {
                        curRow = new ArrayList<>();
                        curCol = -1;
                    } else if ("c".equals(tag) && curRow != null) {
                        String ref = attr.getValue("r");
                        curCol = ref != null ? colIndex(ref) : curRow.size();
                        String t = attr.getValue("t");
                        cellType = t == null ? "" : t;
                        buf.setLength(0);
                    } else if ("v".equals(tag)) inVal = true;
                    else if ("t".equals(tag) && "inlineStr".equals(cellType)) inInlineT = true;
                }

                @Override public void characters(char[] ch, int start, int length) {
                    if (inVal || inInlineT) buf.append(ch, start, length);
                }

                @Override public void endElement(String uri, String local, String q) {
                    String tag = stripNs(q);
                    if ("v".equals(tag)) inVal = false;
                    else if ("t".equals(tag)) inInlineT = false;
                    else if ("c".equals(tag) && curRow != null) {
                        String raw = buf.toString();
                        String val = raw;
                        if ("s".equals(cellType)) {
                            try {
                                int idx = Integer.parseInt(raw.trim());
                                val = idx >= 0 && idx < shared.size() ? shared.get(idx) : "";
                            } catch (NumberFormatException ignored) {}
                        }
                        while (curRow.size() <= curCol) curRow.add("");
                        if (curCol >= 0) curRow.set(curCol, val);
                    } else if ("row".equals(tag) && curRow != null) {
                        boolean nonBlank = false;
                        for (String s : curRow) if (s != null && !s.trim().isEmpty()) { nonBlank = true; break; }
                        if (nonBlank) rows.add(curRow);
                        curRow = null;
                        if (rows.size() >= rowLimit) {
                            throw new RuntimeException("ROW_LIMIT_REACHED");
                        }
                    }
                }
            });
        } catch (RuntimeException stop) {
            if (!"ROW_LIMIT_REACHED".equals(stop.getMessage())) throw stop;
        }
        return rows;
    }

    private static int colIndex(String ref) {
        int col = 0;
        for (int i = 0; i < ref.length(); i++) {
            char c = ref.charAt(i);
            if (c >= 'A' && c <= 'Z') col = col * 26 + (c - 'A' + 1);
            else if (c >= 'a' && c <= 'z') col = col * 26 + (c - 'a' + 1);
            else break;
        }
        return col > 0 ? col - 1 : 0;
    }

    private static String stripNs(String qName) {
        int idx = qName.indexOf(':');
        return idx >= 0 ? qName.substring(idx + 1) : qName;
    }

    private static SAXParser safeSaxParser() throws Exception {
        SAXParserFactory f = SAXParserFactory.newInstance();
        f.setNamespaceAware(false);
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); } catch (Exception ignored) {}
        try { f.setFeature("http://xml.org/sax/features/external-general-entities", false); } catch (Exception ignored) {}
        try { f.setFeature("http://xml.org/sax/features/external-parameter-entities", false); } catch (Exception ignored) {}
        return f.newSAXParser();
    }

    // ====================== WRITER ======================

    public static void writeWorkbook(File dest, List<SheetData> sheets) throws IOException {
        if (sheets == null || sheets.isEmpty()) throw new IOException("没有可导出的工作表");
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (OutputStream fos = new FileOutputStream(dest)) {
            writeWorkbook(fos, sheets);
        }
    }

    public static void writeWorkbook(OutputStream out, List<SheetData> sheets) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            putXml(zip, "[Content_Types].xml", buildContentTypes(sheets.size()));
            putXml(zip, "_rels/.rels",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
                            + "</Relationships>");
            putXml(zip, "xl/workbook.xml", buildWorkbookXml(sheets));
            putXml(zip, "xl/_rels/workbook.xml.rels", buildWorkbookRels(sheets.size()));
            putXml(zip, "xl/styles.xml", buildStylesXml());
            for (int i = 0; i < sheets.size(); i++) {
                putXml(zip, "xl/worksheets/sheet" + (i + 1) + ".xml", buildSheetXml(sheets.get(i)));
            }
        }
    }

    private static void putXml(ZipOutputStream zip, String name, String xml) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String buildContentTypes(int sheetCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">");
        sb.append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>");
        sb.append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>");
        sb.append("<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>");
        sb.append("<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>");
        for (int i = 1; i <= sheetCount; i++) {
            sb.append("<Override PartName=\"/xl/worksheets/sheet").append(i)
                    .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
        }
        sb.append("</Types>");
        return sb.toString();
    }

    private static String buildWorkbookXml(List<SheetData> sheets) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">");
        sb.append("<sheets>");
        for (int i = 0; i < sheets.size(); i++) {
            sb.append("<sheet name=\"").append(xmlEsc(sanitizeSheetName(sheets.get(i).name, i + 1)))
                    .append("\" sheetId=\"").append(i + 1)
                    .append("\" r:id=\"rId").append(i + 1).append("\"/>");
        }
        sb.append("</sheets></workbook>");
        return sb.toString();
    }

    private static String buildWorkbookRels(int sheetCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
        for (int i = 1; i <= sheetCount; i++) {
            sb.append("<Relationship Id=\"rId").append(i)
                    .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet")
                    .append(i).append(".xml\"/>");
        }
        sb.append("<Relationship Id=\"rId").append(sheetCount + 1)
                .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>");
        sb.append("</Relationships>");
        return sb.toString();
    }

    private static String buildStylesXml() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<fonts count=\"2\">"
                + "<font><sz val=\"11\"/><name val=\"Microsoft YaHei\"/></font>"
                + "<font><b/><sz val=\"11\"/><color rgb=\"FFFFFFFF\"/><name val=\"Microsoft YaHei\"/></font>"
                + "</fonts>"
                + "<fills count=\"3\">"
                + "<fill><patternFill patternType=\"none\"/></fill>"
                + "<fill><patternFill patternType=\"gray125\"/></fill>"
                + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF0F6A5B\"/><bgColor indexed=\"64\"/></patternFill></fill>"
                + "</fills>"
                + "<borders count=\"2\">"
                + "<border><left/><right/><top/><bottom/><diagonal/></border>"
                + "<border><left style=\"thin\"><color rgb=\"FFD4DDDA\"/></left><right style=\"thin\"><color rgb=\"FFD4DDDA\"/></right><top style=\"thin\"><color rgb=\"FFD4DDDA\"/></top><bottom style=\"thin\"><color rgb=\"FFD4DDDA\"/></bottom><diagonal/></border>"
                + "</borders>"
                + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
                + "<cellXfs count=\"3\">"
                + "<xf numFmtId=\"49\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>"
                + "<xf numFmtId=\"49\" fontId=\"1\" fillId=\"2\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyNumberFormat=\"1\" applyAlignment=\"1\"><alignment vertical=\"center\" horizontal=\"center\"/></xf>"
                + "<xf numFmtId=\"49\" fontId=\"0\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyBorder=\"1\" applyNumberFormat=\"1\" applyAlignment=\"1\"><alignment vertical=\"center\" wrapText=\"1\"/></xf>"
                + "</cellXfs>"
                + "</styleSheet>";
    }

    private static String buildSheetXml(SheetData sheet) {
        int maxCols = 1;
        for (List<String> r : sheet.rows) if (r.size() > maxCols) maxCols = r.size();
        int[] widths = new int[maxCols];
        for (List<String> r : sheet.rows) {
            for (int c = 0; c < r.size(); c++) {
                int len = visualWidth(r.get(c));
                if (len > widths[c]) widths[c] = len;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><cols>");
        for (int c = 0; c < maxCols; c++) {
            sb.append("<col min=\"").append(c + 1).append("\" max=\"").append(c + 1)
                    .append("\" width=\"").append(Math.max(10, Math.min(44, widths[c] + 3)))
                    .append("\" customWidth=\"1\"/>");
        }
        sb.append("</cols><sheetData>");
        for (int r = 0; r < sheet.rows.size(); r++) {
            List<String> row = sheet.rows.get(r);
            int rowNum = r + 1;
            int style = r == 0 ? 1 : 2;
            sb.append("<row r=\"").append(rowNum).append(r == 0 ? "\" ht=\"24\" customHeight=\"1\">" : "\">");
            for (int c = 0; c < row.size(); c++) {
                sb.append("<c r=\"").append(colLetter(c)).append(rowNum)
                        .append("\" t=\"inlineStr\" s=\"").append(style).append("\"><is><t xml:space=\"preserve\">")
                        .append(xmlEsc(row.get(c) == null ? "" : row.get(c))).append("</t></is></c>");
            }
            sb.append("</row>");
        }
        sb.append("</sheetData></worksheet>");
        return sb.toString();
    }

    private static int visualWidth(String s) {
        if (s == null) return 0;
        int w = 0;
        for (int i = 0; i < s.length(); i++) w += s.charAt(i) > 127 ? 2 : 1;
        return w;
    }

    private static String colLetter(int index) {
        StringBuilder sb = new StringBuilder();
        int n = index + 1;
        while (n > 0) {
            sb.insert(0, (char) ('A' + (n - 1) % 26));
            n = (n - 1) / 26;
        }
        return sb.toString();
    }

    private static String sanitizeSheetName(String name, int idx) {
        String s = name == null ? "" : name.replaceAll("[\\\\/?*\\[\\]:]", " ").trim();
        if (s.isEmpty()) s = "Sheet" + idx;
        return s.length() > 30 ? s.substring(0, 30) : s;
    }

    private static String xmlEsc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '&') sb.append("&amp;");
            else if (c == '<') sb.append("&lt;");
            else if (c == '>') sb.append("&gt;");
            else if (c == '"') sb.append("&quot;");
            else if (c == '\'') sb.append("&apos;");
            else if (c == '\t' || c == '\n' || c == '\r' || c >= 0x20) sb.append(c);
        }
        return sb.toString();
    }
}
