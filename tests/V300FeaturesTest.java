import android.content.Context;
import cn.tongshi.lookup.DataStore;
import cn.tongshi.lookup.PinyinHelper;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Verifies v3.0.0 backend features: PinyinHelper, activeDatabaseId, status notes, boxAudits, tail fallback, cross-DB search, backup, diff, VACUUM, seed.csv. */
public final class V300FeaturesTest {
    private static int checks = 0;

    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError("Check failed (" + checks + "): " + msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. PinyinHelper checks
        check("zjg".equals(PinyinHelper.initials("张建国")), "Expected zjg, got " + PinyinHelper.initials("张建国"));
        check("clygb".equals(PinyinHelper.initials("昌里一公变")), "Expected clygb, got " + PinyinHelper.initials("昌里一公变"));
        check(PinyinHelper.isAsciiLetters("zjg"), "isAsciiLetters true for zjg");
        check(!PinyinHelper.isAsciiLetters("zjg123"), "isAsciiLetters false for zjg123");
        check("zjg".equals(PinyinHelper.normalizeQuery(" ZJG ")), "normalizeQuery trims outer spaces and lowercases");

        Path root = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("v300-test");
        Path appDir = root.resolve("v300-app");
        Files.createDirectories(appDir.resolve("assets"));
        Path realSeed = Path.of("D:/1ruanjian/gemini/TongshiLookup/app/src/main/assets/seed.csv");
        Files.copy(realSeed, appDir.resolve("assets/seed.csv"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        Context ctx = new Context(appDir.toFile());
        DataStore store = new DataStore(ctx);
        store.ensureSeed();

        // 2. Seed & activeDatabaseId
        String activeId = store.activeDatabaseId();
        check(activeId != null && !activeId.isEmpty(), "activeDatabaseId should be non-empty");
        JSONObject seedStats = store.stats();
        check(seedStats.getInt("count") == 11, "seed.csv should have 11 rows, got " + seedStats.getInt("count"));
        check(DataStore.BUNDLED_TEMPLATE_NAME.equals(seedStats.getString("databaseName")),
                "seed databaseName should be 数据导入模板（示例）, got " + seedStats.getString("databaseName"));
        check(activeId.equals(seedStats.getString("databaseId")), "activeDatabaseId matches stats.databaseId");

        // 3. Import Dataset A (old) and Dataset B (new) for pinyin, status, batch audit, cross-db, backup, diff
        String csvOld = ""
                + "户号,户名,电表资产号,表箱资产号,箱内行,箱内列,台区,手机号码\n"
                + "1001,张建国,37300010000000000001,BOX100,1,1,昌里一公变,13800000001\n"
                + "1002,李明,37300010000000000002,BOX100,1,2,昌里一公变,13800000002\n"
                + "1003,王老五,37300010000000000003,BOX100,2,1,昌里一公变,13800000003\n"
                + "1004,赵老六,37300010000000000004,BOX200,1,1,昌里二公变,13800000004\n";
        Path oldCsvPath = root.resolve("old_db.csv");
        Files.writeString(oldCsvPath, csvOld, StandardCharsets.UTF_8);
        JSONObject oldDb = store.importCsv(new java.io.ByteArrayInputStream(csvOld.getBytes(StandardCharsets.UTF_8)), "旧台账.csv");
        String oldDbId = oldDb.getString("databaseId");

        // Pinyin search in oldDb
        JSONObject pyRes = store.search("zjg", "all", 10, 0);
        check(pyRes.getInt("total") >= 1 && "张建国".equals(pyRes.getJSONArray("items").getJSONObject(0).getString("name")),
                "Pinyin search 'zjg' should find 张建国");
        JSONObject pyArea = store.search("clygb", "all", 10, 0);
        check(pyArea.getInt("total") == 3, "Pinyin search 'clygb' should match 3 rows in 昌里一公变, got " + pyArea.getInt("total"));

        // Notes with status + advanced -5/-6 filters + CSV export
        long rec1 = pyRes.getJSONArray("items").getJSONObject(0).getLong("id");
        long rec2 = store.search("1002", "account", 10, 0).getJSONArray("items").getJSONObject(0).getLong("id");
        store.saveRecordNote(rec1, "13900001111", "已核实无误", "ok");
        store.saveRecordNote(rec2, "", "表箱上锁", "issue");

        JSONObject okRes = store.searchAdvanced("", "all", 10, 0, "[{\"i\":-5,\"op\":\"statusOk\"}]", false);
        check(okRes.getInt("total") == 1 && okRes.getJSONArray("items").getJSONObject(0).getLong("id") == rec1,
                "Filter -5 statusOk should return rec1");
        JSONObject issueRes = store.searchAdvanced("", "all", 10, 0, "[{\"i\":-6,\"op\":\"statusIssue\"}]", false);
        check(issueRes.getInt("total") == 1 && issueRes.getJSONArray("items").getJSONObject(0).getLong("id") == rec2,
                "Filter -6 statusIssue should return rec2");

        ByteArrayOutputStream csvOut = new ByteArrayOutputStream();
        store.exportFilteredCsv(oldDbId, "", "all", "[]", false, csvOut);
        String exportedCsv = csvOut.toString(StandardCharsets.UTF_8);
        check(exportedCsv.contains("巡检状态") && exportedCsv.contains("已核实") && exportedCsv.contains("待消缺"),
                "Exported CSV should include 巡检状态 column when status is set");

        // Batch scan audit & 4-8 digit tail fallback
        JSONObject batchRes = store.batchScanSearch("[\"00001\",\"37300010000000000002\"]");
        check(batchRes.getInt("total") == 2, "Batch tail+full should match 2 records, got " + batchRes.getInt("total"));
        JSONArray audits = batchRes.getJSONArray("boxAudits");
        check(audits.length() == 1, "Expected 1 boxAudit for BOX100");
        JSONObject bAudit = audits.getJSONObject(0);
        check("BOX100".equals(bAudit.getString("boxAsset")) && bAudit.getInt("totalInBox") == 3 && bAudit.getInt("scannedCount") == 2,
                "BOX100 audit should be totalInBox=3, scannedCount=2, got " + bAudit);
        check(bAudit.getJSONArray("missingMeters").length() == 1 && "王老五".equals(bAudit.getJSONArray("missingMeters").getJSONObject(0).getString("name")),
                "Missing meter in BOX100 should be 王老五");

        // Import Dataset B (new): 1001 meterChanged, 1002 phoneChanged, 1003 removed, 1005 added
        String csvNew = ""
                + "户号,户名,电表资产号,表箱资产号,箱内行,箱内列,台区,手机号码\n"
                + "1001,张建国,37300010000000009999,BOX100,1,1,昌里一公变,13800000001\n"
                + "1002,李明,37300010000000000002,BOX100,1,2,昌里一公变,13899999999\n"
                + "1004,赵老六,37300010000000000004,BOX200,1,1,昌里二公变,13800000004\n"
                + "1005,新装户,37300010000000000005,BOX200,1,2,昌里二公变,13800000005\n";
        Path newCsvPath = root.resolve("new_db.csv");
        Files.writeString(newCsvPath, csvNew, StandardCharsets.UTF_8);
        JSONObject newDb = store.importCsv(new java.io.ByteArrayInputStream(csvNew.getBytes(StandardCharsets.UTF_8)), "新台账.csv");
        String newDbId = newDb.getString("databaseId");

        // Cross-DB search: 37300010000000000003 (王老五) is not in newDb, but exists in oldDb!
        JSONArray otherHits = store.searchOtherDatabases("37300010000000000003", "all");
        check(otherHits.length() == 1 && oldDbId.equals(otherHits.getJSONObject(0).getString("databaseId")),
                "Cross-DB search should find 王老五 in oldDb");

        // DatasetDiff
        JSONObject diff = store.compareDatabases(oldDbId, newDbId);
        check(diff.getInt("addedCount") == 1 && diff.getInt("removedCount") == 1 && diff.getInt("meterChangedCount") == 1 && diff.getInt("phoneChangedCount") == 1,
                "Diff counts mismatch: " + diff);
        ByteArrayOutputStream diffCsvOut = new ByteArrayOutputStream();
        store.exportDiffCsv(oldDbId, newDbId, diffCsvOut);
        String diffCsv = diffCsvOut.toString(StandardCharsets.UTF_8);
        check(diffCsv.contains("新装户") && diffCsv.contains("王老五") && diffCsv.contains("换表"),
                "Diff CSV should contain added, removed, and meterChanged rows");

        // NoteBackup export & import into newDb
        ByteArrayOutputStream bakOut = new ByteArrayOutputStream();
        store.exportNoteBackup(oldDbId, bakOut);
        String bakJson = bakOut.toString(StandardCharsets.UTF_8);
        check(bakJson.contains("tongshi-notes-v1") && bakJson.contains("已核实无误"), "Backup JSON format check");
        JSONObject impRes = store.importNoteBackup(newDbId, new java.io.ByteArrayInputStream(bakJson.getBytes(StandardCharsets.UTF_8)), false);
        check(impRes.getInt("imported") == 2, "NoteBackup import should import 2 notes into newDb, got " + impRes);

        // Stale cache cleanup (> 24h old .tmp deleted, fresh .tmp kept)
        File cacheDir = store.importCacheDir();
        File oldTmp = new File(cacheDir, "old.tmp");
        File freshTmp = new File(cacheDir, "fresh.tmp");
        Files.writeString(oldTmp.toPath(), "old", StandardCharsets.UTF_8);
        Files.writeString(freshTmp.toPath(), "fresh", StandardCharsets.UTF_8);
        oldTmp.setLastModified(System.currentTimeMillis() - 30L * 3600L * 1000L);
        store.clearStaleImportCache(24L * 3600L * 1000L);
        check(!oldTmp.exists() && freshTmp.exists(), "clearStaleImportCache should delete >24h file and keep fresh file");

        // Delete oldDb (triggers VACUUM)
        store.deleteDatabase(oldDbId);
        check(newDbId.equals(store.activeDatabaseId()), "activeDatabaseId stays on newDb after deleting oldDb");

        System.out.println("V300FeaturesTest PASSED (" + checks + " checks)");
    }
}
