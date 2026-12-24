import cn.tongshi.lookup.metercheck.AssetNoRules;
import cn.tongshi.lookup.metercheck.SimpleCsvReader;
import cn.tongshi.lookup.metercheck.SimpleXlsxIO;
import cn.tongshi.lookup.metercheck.TableOcrCluster;

import java.io.File;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Standalone JVM unit test suite for all pure-Java core logic (no Android runtime required). */
public final class V360MeterCheckTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void ok(boolean cond, String msg) {
        if (cond) { passed++; }
        else { failed++; System.err.println("FAIL: " + msg); }
    }

    private static void eq(Object a, Object b, String msg) {
        if ((a == null && b == null) || (a != null && a.equals(b))) passed++;
        else { failed++; System.err.println("FAIL: " + msg + " expected=" + b + " actual=" + a); }
    }

    public static void main(String[] args) throws Exception {
        testAssetNormalization();
        testBarcodeExtraction();
        testFuzzyMatching();
        testBatchPrefixConsensus();
        testTableOcrClusterAndMerge();
        testCsvReader();
        testXlsxRoundTrip();
        testBaiduTableV2Parser();
        testV120ExcelAndScientificFeatures();
        testV130PhaseAndPvParsing();

        System.out.println("CORE_TESTS passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }

    private static void testAssetNormalization() {
        String raw = "33O1 0188 24I0 l122 33S4 B8";
        float[] scores = new float[raw.length()];
        Arrays.fill(scores, 0.99f);
        scores[2] = 0.61f; // 'O'
        scores[23] = 0.72f; // 'B'
        AssetNoRules.NormalizedAsset na = AssetNoRules.normalizeOcrAsset(raw, scores, 0.85f);
        eq(na.value, "3301018824101122335488", "ambiguous OCR digit fix");
        ok(na.validLength, "valid 22 length after fix");
        ok(na.hadAmbiguousFix, "hadAmbiguousFix flag set");
        ok(na.needsReview(), "needsReview true when ambiguous fix + low conf");
        ok(na.lowConfIndices.length >= 2, "aligned lowConfIndices preserved");

        // Short 21-digit asset flagged invalid
        AssetNoRules.NormalizedAsset shortNa = AssetNoRules.normalizeOcrAsset("330101882400112233445", null, 0.85f);
        ok(!shortNa.validLength, "21-digit marked invalid");
        ok(shortNa.needsReview(), "21-digit needs review");

        // Full-width digits converted cleanly without bogus ambiguous warning
        AssetNoRules.NormalizedAsset fw = AssetNoRules.normalizeOcrAsset("３３０１０１８８２４００１１２２３３４４５５", null, 0.85f);
        eq(fw.value, "3301018824001122334455", "full-width digit conversion");
        ok(fw.validLength && !fw.hadAmbiguousFix, "full-width digits clean");

        // Format grouped 4-4-4-4-4-2
        eq(AssetNoRules.formatGrouped("3301018824001122334455"), "3301 0188 2400 1122 3344 55", "grouped format");
    }

    private static void testBarcodeExtraction() {
        eq(AssetNoRules.extractBarcodeAssetNo("3301018824001122334455"), "3301018824001122334455", "plain 22 barcode");
        eq(AssetNoRules.extractBarcodeAssetNo("https://sg.example/m?id=3301018824001122334455&t=1"),
                "3301018824001122334455", "extract 22 from QR URL");
        eq(AssetNoRules.extractBarcodeAssetNo("ASSET: 3301018824001122334455\r\n"),
                "3301018824001122334455", "extract 22 with prefix/newline");
    }

    private static void testFuzzyMatching() {
        eq(AssetNoRules.editDistance("3301018824001122334455", "3301018824001122334458", 2), 1, "dist 1");
        eq(AssetNoRules.editDistance("3301018824001122334455", "330101882400112233445", 2), 1, "missing digit dist 1");
        ok(AssetNoRules.editDistance("3301018824001122334455", "3301018824001122999955", 2) > 2, "dist > 2 pruned");

        List<AssetNoRules.MeterLite> pool = Arrays.asList(
                new AssetNoRules.MeterLite(1, "3301018824001122334458", "3300111", "A栋"),
                new AssetNoRules.MeterLite(2, "3301018824001122334499", "3300222", "B栋"),
                new AssetNoRules.MeterLite(3, "3301018824001122339999", "3300333", "C栋")
        );
        List<AssetNoRules.FuzzyCandidate> hits = AssetNoRules.findFuzzyCandidates("3301018824001122334455", pool, 2);
        eq(hits.size(), 2, "2 fuzzy hits within dist<=2");
        eq(hits.get(0).meterId, 1L, "closest candidate ranked first");
        eq(hits.get(0).distance, 1, "closest dist is 1");
        ok(Arrays.equals(hits.get(0).diffPositions, new int[]{21}), "exact diff index [21]");
    }

    private static void testBatchPrefixConsensus() {
        List<String> list = new ArrayList<>();
        for (int i = 0; i < 10; i++) list.add("330101882400112233440" + i);
        list.add("3801018824001122334499"); // OCR read 3 as 8 in prefix!
        AssetNoRules.BatchPrefixReport rep = AssetNoRules.analyzeBatchPrefixes(list);
        eq(rep.dominantPrefix, "330101882400", "dominant 12-digit prefix");
        eq(rep.outlierReasons.size(), 1, "single prefix outlier flagged");
        ok(rep.outlierReasons.containsKey(10), "outlier index 10 flagged");

        // Mixed 5-zero vs 6-zero series (>=8 valid rows) shares 12-digit consensus without false outliers
        List<String> sgList = Arrays.asList(
                "3730001000000856500039",
                "3730001000000905510224",
                "3730001000001123800082",
                "3730001000000678261132",
                "3730001000000927071307",
                "3730001000000811769102",
                "3730001000001125222208",
                "3730001000000954123456",
                "3723001000000636851252"
        );
        AssetNoRules.BatchPrefixReport sgRep = AssetNoRules.analyzeBatchPrefixes(sgList);
        eq(sgRep.dominantPrefix, "373000100000", "State Grid 12-digit consensus");
        eq(sgRep.outlierReasons.size(), 1, "only corrupted 372300100000 flagged");
        ok(sgRep.outlierReasons.containsKey(8), "outlier index 8 flagged");
    }

    private static void testTableOcrClusterAndMerge() {
        // Simulate 1000x800 monitor table photo with slight vertical tilt
        List<TableOcrCluster.OcrCell> cells = Arrays.asList(
                new TableOcrCluster.OcrCell(40, 40, 180, 68, "户号", 0.99f, null),
                new TableOcrCluster.OcrCell(210, 42, 480, 70, "资产编号", 0.99f, null),
                new TableOcrCluster.OcrCell(520, 44, 720, 72, "用电地址", 0.99f, null),

                new TableOcrCluster.OcrCell(40, 100, 190, 128, "3300123456", 0.99f, null),
                new TableOcrCluster.OcrCell(210, 104, 500, 132, "3301018824001122334455", 0.99f, null),
                new TableOcrCluster.OcrCell(525, 108, 760, 136, "东苑1栋1单元101", 0.96f, null),

                new TableOcrCluster.OcrCell(40, 160, 190, 188, "3300123457", 0.99f, null),
                new TableOcrCluster.OcrCell(210, 162, 500, 190, "3301018824001122334466", 0.99f, null),
                new TableOcrCluster.OcrCell(525, 166, 760, 194, "东苑1栋1单元102", 0.95f, null)
        );
        TableOcrCluster.PageParseResult p1 = TableOcrCluster.parsePage(cells, 1000, 800, null, 0.85f, 1);
        eq(p1.headerRowSkipped, 1, "header row skipped");
        eq(p1.rows.size(), 2, "2 data rows paired");
        eq(p1.rows.get(0).accountNo, "3300123456", "row 0 account paired");
        eq(p1.rows.get(0).assetNo, "3301018824001122334455", "row 0 asset paired");
        eq(p1.rows.get(0).address, "东苑1栋1单元101", "row 0 address paired");
        ok(p1.rows.get(0).cropRect != null && p1.rows.get(0).cropRect[0] >= 0 && p1.rows.get(0).cropRect[2] <= 1000,
                "crop rect within image bounds");

        // Second overlapping screenshot: row 1 exact duplicate (with empty addr filled), row 2 differs by 1 digit, row 3 new
        List<TableOcrCluster.ParsedRow> page2 = Arrays.asList(
                new TableOcrCluster.ParsedRow("3301018824001122334455", "3301018824001122334455", "3300123456", "", true, false, new int[0], 0.99f, "", null, 2),
                new TableOcrCluster.ParsedRow("3301018824001122334468", "3301018824001122334468", "3300123457", "东苑1栋1单元102", true, false, new int[0], 0.70f, "", null, 2),
                new TableOcrCluster.ParsedRow("3301018824001122334477", "3301018824001122334477", "3300123458", "东苑1栋1单元103", true, false, new int[0], 0.98f, "", null, 2)
        );
        TableOcrCluster.MergeResult mr = TableOcrCluster.mergeRows(p1.rows, page2);
        eq(mr.merged.size(), 3, "merged total 3 unique meters");
        eq(mr.addedCount, 1, "added 1 new");
        eq(mr.dedupedCount, 2, "deduped 2 overlapping");
        eq(mr.conflictCount, 1, "detected 1 cross-page conflict");
        ok(mr.merged.get(1).needsReview, "conflicted row flagged needsReview");
        eq(mr.merged.get(1).assetNo, "3301018824001122334466", "kept higher-confidence 22-digit value");
    }

    private static void testCsvReader() {
        String gbkCsv = "户号,电表资产号,用电地址\n3300112233,3301018824001122334455,\"东苑,1栋\"\n";
        SimpleCsvReader.ParseResult res = SimpleCsvReader.parseBytes(gbkCsv.getBytes(Charset.forName("GB18030")));
        eq(res.rows.size(), 1, "GBK CSV parsed");
        eq(res.rows.get(0).assetNo, "3301018824001122334455", "CSV asset exact");
        eq(res.rows.get(0).accountNo, "3300112233", "CSV account exact");
        eq(res.rows.get(0).address, "东苑,1栋", "CSV quoted comma preserved");

        String pasted = "3301018824001122334455\t3300111\t一栋\n3301018824001122334466\n说明文字跳过\n";
        SimpleCsvReader.ParseResult pRes = SimpleCsvReader.parseText(pasted);
        eq(pRes.rows.size(), 2, "headerless pasted extracted 2 valid meters");
        ok(SimpleCsvReader.excelTextCsv("3301018824001122334455").startsWith("\"\t"), "CSV Excel guard added");
    }

    private static void testXlsxRoundTrip() throws Exception {
        File tmp = File.createTempFile("mc-test-", ".xlsx");
        try {
            List<List<String>> rows = Arrays.asList(
                    Arrays.asList("资产号", "户号", "地址"),
                    Arrays.asList("0033018824001122334455", "0001234567", "东苑1栋&2栋 <表箱>"),
                    Arrays.asList("3301018824001122334466", "3300123457", "东苑2栋1单元")
            );
            SimpleXlsxIO.writeWorkbook(tmp, Collections.singletonList(new SimpleXlsxIO.SheetData("未核对盘亏", rows)));
            SimpleCsvReader.ParseResult read = SimpleXlsxIO.readFile(tmp);
            eq(read.rows.size(), 2, "xlsx roundtrip row count");
            eq(read.rows.get(0).assetNo, "0033018824001122334455", "xlsx preserved leading zeroes & 22 digits");
            eq(read.rows.get(0).accountNo, "0001234567", "xlsx preserved account leading zeroes");
            eq(read.rows.get(0).address, "东苑1栋&2栋 <表箱>", "xlsx XML escaping roundtrip");
        } finally {
            tmp.delete();
        }
    }

    private static void testV120ExcelAndScientificFeatures() throws Exception {
        // 1. Legacy .xls OLE2 magic detection
        byte[] xlsMagic = new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1, 0, 0};
        ok(SimpleCsvReader.isLegacyXlsMagic(xlsMagic), "OLE2 .xls magic detected");
        ok(!SimpleCsvReader.isLegacyXlsMagic(new byte[]{'P', 'K', 3, 4, 0, 0, 0, 0}), "xlsx ZIP not flagged as .xls");

        // 2. Scientific notation detection & interception
        ok(AssetNoRules.isScientificNotation("3.30102E+21"), "scientific asset detected");
        ok(!AssetNoRules.isScientificNotation("3301018824001122334455"), "normal 22-digit not flagged");
        String badCsv = "电表箱资产号,资产号,户号,户名,地址,台区名称\n"
                + "BOX-001,3.30102E+21,3300111,张三,后山,东苑1号\n"
                + "BOX-001,3301018824001122334455,3300222,王老五鱼塘,鱼塘边,东苑1号\n"
                + "BOX-002,3301018824001122334466,3300333,李四,果园,西苑2号\n";
        SimpleCsvReader.ParseResult badRes = SimpleCsvReader.parseText(badCsv);
        eq(badRes.scientificCount, 1, "detected 1 scientific truncated row");
        eq(badRes.rows.size(), 3, "parsed 3 rows including flagged row");
        ok(badRes.rows.get(0).scientificError, "row 0 flagged scientificError");
        eq(badRes.rows.get(1).assetNo, "3301018824001122334455", "box column did NOT shadow meter asset column");
        eq(badRes.rows.get(1).boxAssetNo, "BOX-001", "box asset captured");
        eq(badRes.rows.get(1).customerName, "王老五鱼塘", "customer name captured");
        eq(badRes.districtCounts.size(), 2, "2 districts detected for auto-split");

        // 3. Multi-sheet .xlsx listSheets & readSheetMatrix(1)
        File multi = File.createTempFile("mc-multi-", ".xlsx");
        try {
            SimpleXlsxIO.SheetData s1 = new SimpleXlsxIO.SheetData("汇总页",
                    Arrays.asList(Arrays.asList("台区汇总说明", "仅展示")));
            SimpleXlsxIO.SheetData s2 = new SimpleXlsxIO.SheetData("电表明细",
                    Arrays.asList(
                            Arrays.asList("表号", "户名", "表箱编号", "台区名"),
                            Arrays.asList("3301018824001122334499", "后山水泵", "BX-99", "山南台区")
                    ));
            SimpleXlsxIO.writeWorkbook(multi, Arrays.asList(s1, s2));
            List<SimpleXlsxIO.SheetInfo> infos = SimpleXlsxIO.listSheets(multi);
            eq(infos.size(), 2, "2 sheets listed");
            eq(infos.get(1).name, "电表明细", "sheet 2 name exact");
            List<List<String>> mat2 = SimpleXlsxIO.readSheetMatrix(multi, 1, 100);
            SimpleCsvReader.ParseResult p2 = SimpleCsvReader.parseMatrix(mat2, "XLSX");
            eq(p2.rows.size(), 1, "sheet 2 parsed 1 meter");
            eq(p2.rows.get(0).customerName, "后山水泵", "sheet 2 customerName parsed");
            eq(p2.rows.get(0).boxAssetNo, "BX-99", "sheet 2 boxAssetNo parsed");
            eq(p2.rows.get(0).districtName, "山南台区", "sheet 2 districtName parsed");
        } finally {
            multi.delete();
        }
    }

    private static void testV130PhaseAndPvParsing() {
        eq(AssetNoRules.parseMeterPhase("单相智能表"), "SINGLE", "single-phase keyword");
        eq(AssetNoRules.parseMeterPhase("三相四线多功能表"), "THREE", "three-phase keyword");
        eq(AssetNoRules.parseMeterPhase("DDSD1352"), "SINGLE", "DD model -> single-phase");
        eq(AssetNoRules.parseMeterPhase("DTZY876"), "THREE", "DT model -> three-phase");
        eq(AssetNoRules.parseMeterPhase("DSZD"), "THREE", "DS model -> three-phase");
        eq(AssetNoRules.parseMeterPhase("未知"), "", "unknown phase blank");

        ok(AssetNoRules.parseIsPv("是", true), "dedicated PV column '是' -> true");
        ok(!AssetNoRules.parseIsPv("是", false), "non-dedicated column '是' -> false (no false positive)");
        ok(AssetNoRules.parseIsPv("", false, "张三分布式光伏并网"), "fallback text PV keyword -> true");
        ok(!AssetNoRules.parseIsPv("居民生活用电", false, "东苑1栋101"), "normal user -> false");

        String csv = "资产号,户号,户名,表计类型,是否光伏,地址\n"
                + "3301018824001122334411,33001,张三,单相智能表,否,1栋101\n"
                + "3301018824001122334422,33002,李四工厂,DTZY876,否,工业区\n"
                + "3301018824001122334433,33003,王五屋顶,三相表,是,南山\n";
        SimpleCsvReader.ParseResult res = SimpleCsvReader.parseText(csv);
        eq(res.rows.size(), 3, "v1.3 csv rows");
        eq(res.rows.get(0).meterPhase, "SINGLE", "row 0 SINGLE");
        ok(!res.rows.get(0).isPv, "row 0 not PV");
        eq(res.rows.get(1).meterPhase, "THREE", "row 1 THREE from DTZY model");
        ok(!res.rows.get(1).isPv, "row 1 not PV");
        eq(res.rows.get(2).meterPhase, "THREE", "row 2 THREE");
        ok(res.rows.get(2).isPv, "row 2 is PV");
    }

    private static void testBaiduTableV2Parser() {
        // Simulate exact 6-col State Grid printed table: title row 0 + header row 1 + 2 rows
        List<TableOcrCluster.TableGridCell> p1 = Arrays.asList(
                new TableOcrCluster.TableGridCell(0, 0, 0, 5, "10kV铜石镇孙家峪东变1公变", 10, 10, 900, 40),
                new TableOcrCluster.TableGridCell(1, 1, 0, 0, "序号", 10, 45, 50, 75),
                new TableOcrCluster.TableGridCell(1, 1, 1, 1, "电能表资产编号", 55, 45, 320, 75),
                new TableOcrCluster.TableGridCell(1, 1, 2, 2, "后四位", 325, 45, 410, 75),
                new TableOcrCluster.TableGridCell(1, 1, 3, 3, "用户名称", 415, 45, 515, 75),
                new TableOcrCluster.TableGridCell(1, 1, 4, 4, "用户编号", 520, 45, 680, 75),
                new TableOcrCluster.TableGridCell(1, 1, 5, 5, "户名", 685, 45, 790, 75),
                new TableOcrCluster.TableGridCell(2, 2, 0, 0, "37", 10, 80, 50, 110),
                new TableOcrCluster.TableGridCell(2, 2, 1, 1, "3730001000000957481954", 55, 80, 320, 110),
                new TableOcrCluster.TableGridCell(2, 2, 2, 2, "√1954", 325, 80, 410, 110),
                new TableOcrCluster.TableGridCell(2, 2, 3, 3, "*西红", 415, 80, 515, 110),
                new TableOcrCluster.TableGridCell(2, 2, 4, 4, "3700700406661", 520, 80, 680, 110),
                new TableOcrCluster.TableGridCell(2, 2, 5, 5, "朱西红", 685, 80, 790, 110),
                new TableOcrCluster.TableGridCell(3, 3, 0, 0, "1", 10, 115, 50, 145),
                new TableOcrCluster.TableGridCell(3, 3, 1, 1, "3730001000000856500039", 55, 115, 320, 145),
                new TableOcrCluster.TableGridCell(3, 3, 2, 2, "0039", 325, 115, 410, 145),
                new TableOcrCluster.TableGridCell(3, 3, 3, 3, "*宗军", 415, 115, 515, 145),
                new TableOcrCluster.TableGridCell(3, 3, 4, 4, "3701117212238", 520, 115, 680, 145),
                new TableOcrCluster.TableGridCell(3, 3, 5, 5, "刘宗军", 685, 115, 790, 145)
        );
        TableOcrCluster.TableParseResult r1 = TableOcrCluster.parseBaiduTable(4, 6, p1, 1000, 800, null, 0.85f, 1);
        eq(r1.rows.size(), 2, "table v2 p1 rows");
        eq(r1.rows.get(0).assetNo, "3730001000000957481954", "table v2 row0 asset");
        eq(r1.rows.get(0).accountNo, "3700700406661", "table v2 row0 account");
        eq(r1.rows.get(0).customerName, "朱西红", "table v2 row0 full unmasked name");
        eq(r1.rows.get(0).address, "", "table v2 row0 address empty (no tail/masked leakage)");
        eq(r1.rows.get(0).cloudStatus, "TABLE_V2", "table v2 status badge");
        ok(r1.rows.get(0).cropRect != null && r1.rows.get(0).cropRect[2] > r1.rows.get(0).cropRect[0], "table v2 crop rect");

        // Headerless continuation page (page 2) reuses colMap cleanly
        List<TableOcrCluster.TableGridCell> p2 = Arrays.asList(
                new TableOcrCluster.TableGridCell(0, 0, 0, 0, "50", 10, 20, 50, 50),
                new TableOcrCluster.TableGridCell(0, 0, 1, 1, "373000100000112492686", 55, 20, 320, 50),
                new TableOcrCluster.TableGridCell(0, 0, 2, 2, "2686", 325, 20, 410, 50),
                new TableOcrCluster.TableGridCell(0, 0, 3, 3, "*京全", 415, 20, 515, 50),
                new TableOcrCluster.TableGridCell(0, 0, 4, 4, "3700874158685", 520, 20, 680, 50),
                new TableOcrCluster.TableGridCell(0, 0, 5, 5, "巩京全", 685, 20, 790, 50)
        );
        TableOcrCluster.TableParseResult r2 = TableOcrCluster.parseBaiduTable(1, 6, p2, 1000, 800, r1.colMap, 0.85f, 2);
        eq(r2.rows.size(), 1, "table v2 headerless p2 rows");
        eq(r2.rows.get(0).customerName, "巩京全", "table v2 p2 full name");
        eq(r2.rows.get(0).accountNo, "3700874158685", "table v2 p2 account");
        eq(r2.rows.get(0).address, "", "table v2 p2 no address leakage");
        ok(r1.rows.get(0).extraFields.containsKey("户名"), "v3.7 table v2 retains 户名 extra column");
        eq(r1.rows.get(0).extraFields.get("户名"), "朱西红", "v3.7 table v2 extra 户名 value");
        ok(r1.rows.get(0).extraFields.containsKey("后四位"), "v3.7 table v2 retains 后四位 extra column");
    }
}
