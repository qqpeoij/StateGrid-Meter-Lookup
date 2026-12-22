import android.content.Context;
import cn.tongshi.lookup.DataStore;
import cn.tongshi.lookup.SpokenDigitsParser;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

public final class V331TailVoiceTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static ByteArrayInputStream csv(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        // 1. SpokenDigitsParser tests
        check("85384".equals(SpokenDigitsParser.extractDigits("尾号 85384")), "extractDigits from phrase + Arabic");
        check("10384".equals(SpokenDigitsParser.extractDigits("幺零三八四")), "extractDigits from Chinese numerals + 幺");
        check("09792".equals(SpokenDigitsParser.extractDigits("洞九拐勾两")), "extractDigits from homophones 洞拐勾两");
        check("12345".equals(SpokenDigitsParser.extractDigits("后五位是１２３４５")), "extractDigits from full-width digits");

        SpokenDigitsParser.Result r1 = SpokenDigitsParser.parseCandidates(Arrays.asList("查一下尾号", "幺零三八四"));
        check(r1.isDigits && "10384".equals(r1.text), "parseCandidates picks 5-digit tail candidate");

        SpokenDigitsParser.Result r2 = SpokenDigitsParser.parseCandidates(Collections.singletonList("查一下昌里一公变。"));
        check(!r2.isDigits && "昌里一公变".equals(r2.text), "parseCandidates falls back to cleaned non-digit query");

        // 2. DataStore indexed tailSearch & scanSearch fallback
        Path tmp = Files.createTempDirectory("tongshi-v331-");
        Path assets = tmp.resolve("assets");
        Files.createDirectories(assets);
        Files.writeString(assets.resolve("seed.csv"), "户号,户名,资产号\n000001,模板户,T0001\n", StandardCharsets.UTF_8);
        Context ctx = new Context(tmp.toFile());
        DataStore store = new DataStore(ctx);
        store.ensureSeed();

        String baseCsv = "户号,户名,资产号,表箱资产号\n"
                + "001001,张三,3730001000000000085384,BX11111\n"
                + "001002,李四,3730001000000000010384,BX22222\n"
                + "001003,王五,3730001000000000099999,BX77889\n";
        store.importCsv(csv(baseCsv), "v331_tail.csv");
        String dbId = store.stats().getString("databaseId");

        JSONObject hit5 = store.tailSearch("85384", 10, 0);
        check(hit5.getInt("total") == 1 && "tail".equals(hit5.getString("matchType")), "5-digit exact tail index hit");
        check("张三".equals(hit5.getJSONArray("items").getJSONObject(0).getString("name")), "5-digit tail matches 张三");

        JSONObject hit6 = store.tailSearch("010384", 10, 0);
        check(hit6.getInt("total") == 1 && "李四".equals(hit6.getJSONArray("items").getJSONObject(0).getString("name")),
                "6-digit tail filters down to 李四");

        JSONObject hit4 = store.tailSearch("0384", 10, 0);
        check(hit4.getInt("total") == 1, "4-digit tail matches 李四");

        JSONObject hitFullWidth = store.search("８５３８４", "tail", 10, 0);
        check(hitFullWidth.getInt("total") == 1, "search mode=tail handles full-width digits");

        JSONObject hitBoxFallback = store.tailSearch("77889", 10, 0);
        check(hitBoxFallback.getInt("total") == 1 && "王五".equals(hitBoxFallback.getJSONArray("items").getJSONObject(0).getString("name")),
                "tailSearch falls back to boxAsset tail");

        JSONObject scanFallback = store.search("85384", "scan", 10, 0);
        check(scanFallback.getInt("total") == 1 && "tail".equals(scanFallback.getString("matchType")),
                "scan mode falls back to tailSearch for 4-8 digit codes");

        // 3. assetTail5 maintained after incremental merge meter replacement
        String mergeCsv = "户号,户名,资产号,表箱资产号\n"
                + "001001,张三,3730001000000000054321,BX11111\n";
        JSONObject mRes = store.mergeImportFile(dbId, csv(mergeCsv), "v331_merge.csv", null, null);
        check(mRes.getInt("meterReplaced") == 1, "merge replaces meter");
        check(store.tailSearch("54321", 10, 0).getInt("total") == 1, "assetTail5 updated after merge");
        check(store.tailSearch("85384", 10, 0).getInt("total") == 0, "old assetTail5 removed after merge");

        // 4. assetTail5 restored on snapshot rollback
        store.restoreSnapshot(mRes.getString("snapshotId"));
        check(store.tailSearch("85384", 10, 0).getInt("total") == 1, "assetTail5 restored after snapshot rollback");

        store.close();
        System.out.println("V331_TAIL_VOICE_TEST_PASSED assertions=" + passed);
    }
}
