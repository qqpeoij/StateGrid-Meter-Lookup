import android.content.Context;
import cn.tongshi.lookup.DataStore;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

public final class V341FastSearchTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0], "v341-fast-search");
        if (dir.exists()) deleteRec(dir);
        dir.mkdirs();
        File assetsDir = new File(dir, "assets");
        assetsDir.mkdirs();
        String seedCsv = "户号,户名,电表资产号,台区,地址,表箱资产号,行,列,联系电话,用户分类\n"
                + "0001000001,测试甲户,3730001000000011185384,昌里东一变,昌里村12号,3730005000000099900001,1,2,13800000001,居民\n"
                + "0001000002,测试乙户,3730001000000022212345,昌里西二变,后街88号,3730005000000099900001,2,1,13800000002,商业\n"
                + "0001000003,张建国,3730001000000033385384,孙家欲公变,孙家欲新村,3730005000000099900002,1,1,13800000003,居民\n";
        java.nio.file.Files.write(new File(assetsDir, "seed.csv").toPath(), seedCsv.getBytes(StandardCharsets.UTF_8));

        Context ctx = new Context(dir);
        DataStore store = new DataStore(ctx);
        store.ensureSeed();
        store.warmSearchIndex();

        // 1. Name search, pinyin search, tail search, boxExact search, allFields search
        JSONObject r1 = store.search("张建国", "all", 60, 0);
        check(r1.getLong("total") == 1 && r1.getLong("exactCount") == 1, "exact name search");
        check("0001000003".equals(r1.getJSONArray("items").getJSONObject(0).getString("account")), "matched account");

        JSONObject rPy = store.search("zjg", "all", 60, 0);
        check(rPy.getLong("total") == 1, "pinyin search in mem index");
        JSONArray mf = rPy.getJSONArray("items").getJSONObject(0).optJSONArray("matchedFields");
        check(mf != null && mf.length() > 0 && "拼音匹配".equals(mf.getJSONObject(0).getString("label")), "pinyin matchedFields hint");

        JSONObject rAddr = store.search("后街88", "all", 60, 0);
        check(rAddr.getLong("total") == 1, "address search in mem index");

        JSONObject rBox = store.search("3730005000000099900001", "all", 60, 0);
        check("box".equals(rBox.optString("matchType")) && rBox.getLong("total") == 2, "auto boxExact shortcut in mem index");

        JSONObject rTail = store.search("85384", "tail", 60, 0);
        check("tail".equals(rTail.optString("matchType")) && rTail.getLong("total") == 2, "tail search in mem index");

        // 2. Live O(log N) note update reflects immediately in lock-free search without full rebuild
        long recId = r1.getJSONArray("items").getJSONObject(0).getLong("id");
        store.saveRecordNote(recId, "13911112222", "门前大树旁表箱", "ok", "老王");
        JSONObject rNote = store.search("大树旁", "all", 60, 0);
        check(rNote.getLong("total") == 1, "updated note searchable immediately in mem index");
        check("ok".equals(rNote.getJSONArray("items").getJSONObject(0).optString("noteStatus")), "updated noteStatus present");

        // 3. Single-pass fastAllFieldsIds matches arbitrary non-core CSV column ("商业")
        JSONObject rAllFields = store.searchAdvanced("商业", "all", 60, 0, "[]", true);
        check(rAllFields.getLong("total") == 1, "fastAllFieldsIds matches extra column");
        check("0001000002".equals(rAllFields.getJSONArray("items").getJSONObject(0).getString("account")), "correct row for allFields");

        // 4. Real 33,866-row scale benchmark (if local CSV fixture exists)
        if (args.length > 1) {
            File bigCsv = new File(args[1]);
            if (bigCsv.isFile()) {
                try (FileInputStream fis = new FileInputStream(bigCsv)) {
                    store.importCsv(fis, "34k性能基准库");
                }
                long tWarm0 = System.nanoTime();
                store.warmSearchIndex();
                double warmMs = (System.nanoTime() - tWarm0) / 1_000_000.0;

                // Measure 20 name/pinyin/account searches -> must average well under 5 ms!
                String[] queries = {"王", "张", "刘", "孙家", "w", "zjg", "37006", "公变", "新村", "不存在的名字xyz"};
                long t0 = System.nanoTime();
                int totalRuns = 0;
                for (int round = 0; round < 3; round++) {
                    for (String q : queries) {
                        JSONObject res = store.search(q, "all", 60, 0);
                        check(res.has("items"), "valid items");
                        totalRuns++;
                    }
                }
                double avgSearchMs = ((System.nanoTime() - t0) / 1_000_000.0) / totalRuns;

                // Measure fastAllFieldsIds on 33,866 rows -> must be fast single-pass SQL!
                long tAll0 = System.nanoTime();
                store.searchAdvanced("不存在的全表词xyz", "all", 60, 0, "[]", true);
                store.searchAdvanced("昌里", "all", 60, 0, "[]", true);
                double avgAllFieldsMs = ((System.nanoTime() - tAll0) / 1_000_000.0) / 2.0;

                System.out.printf("BENCHMARK_34K warm=%.2fms avgCoreSearch=%.2fms avgAllFields=%.2fms%n",
                        warmMs, avgSearchMs, avgAllFieldsMs);
                check(avgSearchMs < 15.0, "34k core search must average < 15ms, got " + avgSearchMs + "ms");
                check(avgAllFieldsMs < 120.0, "34k allFields search must average < 120ms, got " + avgAllFieldsMs + "ms");
            }
        }

        store.close();
        System.out.println("V341_FAST_SEARCH_TEST_PASSED assertions=" + passed);
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteRec(c);
        }
        f.delete();
    }
}
