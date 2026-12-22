import cn.tongshi.lookup.MeterOcrParser;
import cn.tongshi.lookup.OcrEngine;
import cn.tongshi.lookup.ScanRules;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class V340MeterOcrTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        ScanRules rules22 = new ScanRules(new int[]{22}, true);

        // 1. Horizontal row merging reassembles split 22-digit asset numbers
        List<MeterOcrParser.TextBox> splitBoxes = Arrays.asList(
                new MeterOcrParser.TextBox("0000 0811 7676 13", 220, 102, 520, 134, 0.96f),
                new MeterOcrParser.TextBox("3730 0010", 40, 100, 210, 132, 0.98f),
                new MeterOcrParser.TextBox("220V 5(60)A 50Hz", 40, 160, 320, 190, 0.99f)
        );
        List<String> merged = MeterOcrParser.mergeHorizontalRows(splitBoxes);
        check(merged.size() == 2, "expected 2 merged rows, got " + merged.size());
        check(merged.get(0).equals("3730 0010 0000 0811 7676 13"), "left-to-right merge order");

        List<String> cands = MeterOcrParser.extractCandidates(splitBoxes, rules22);
        check(!cands.isEmpty(), "should extract 22-digit candidate from merged row");
        check("3730001000000811767613".equals(cands.get(0)), "top candidate must be merged 22-digit code, got " + cands.get(0));

        // 2. Conservative OCR confusion repair on digit-dominant spans
        List<String> confused = MeterOcrParser.extractCandidatesFromLines(
                Collections.singletonList("资产号: 373O0010000008ll767613"), rules22);
        check(!confused.isEmpty() && "3730001000000811767613".equals(confused.get(0)),
                "should repair O/l in digit-dominant span, got " + confused);

        // 3. Reject electric meter nameplate boilerplate and standalone years
        List<String> noise = MeterOcrParser.extractCandidatesFromLines(Arrays.asList(
                "220V 5(60)A 50Hz 1200imp/kWh",
                "GB/T 17215.321-2021 Q/GDW 1354-2013",
                "2023年 10月 15日 95598",
                "JJG 596-2012",
                "2024"
        ), rules22);
        check(noise.isEmpty(), "nameplate specs & years must be filtered out, got " + noise);

        // 4. Full-width digits normalization
        List<String> fw = MeterOcrParser.extractCandidatesFromLines(
                Collections.singletonList("３７３０００１００００００８１１７６７６１３"), rules22);
        check(!fw.isEmpty() && "3730001000000811767613".equals(fw.get(0)),
                "full-width digits must convert cleanly, got " + fw);

        // 5. Partial tail fallback when barcode glare leaves only suffix visible
        List<String> partial = MeterOcrParser.extractCandidatesFromLines(
                Collections.singletonList("...811767613"), rules22);
        check(!partial.isEmpty() && "811767613".equals(partial.get(0)),
                "partial suffix fallback should keep 9-digit segment, got " + partial);

        // 6. Tier ordering: exact rule match (22) ranks above 12-26 and 5-11
        List<String> tiered = MeterOcrParser.extractCandidatesFromLines(
                Arrays.asList("767613", "37300010000008117", "3730001000000811767613"), rules22);
        check(tiered.size() == 3, "expected 3 tiered candidates, got " + tiered);
        check("3730001000000811767613".equals(tiered.get(0)), "tier1 must come first");
        check("37300010000008117".equals(tiered.get(1)), "tier2 must come second");
        check("767613".equals(tiered.get(2)), "tier3 must come third");

        // 7. Describe match hint formatting
        check(MeterOcrParser.describeMatchHint("3730001000000811767613", 1, "张三", "", 0, "").contains("张三"),
                "exact match hint includes name");
        check(MeterOcrParser.describeMatchHint("3730001000000811767613", 0, "", "767613", 1, "李四").contains("767613"),
                "tail fallback hint includes tail code");

        // 8. Backwards compatibility for legacy OcrEngine.extractCandidateCodes
        List<String> legacy = OcrEngine.extractCandidateCodes("编号 3730 0010 0000 123456");
        check(!legacy.isEmpty() && legacy.get(0).equals("373000100000123456"),
                "legacy OcrEngine.extractCandidateCodes must stay compatible");

        System.out.println("V340_METER_OCR_TEST_PASSED assertions=" + passed);
    }
}
