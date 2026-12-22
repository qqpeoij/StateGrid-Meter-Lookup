import android.content.Context;
import cn.tongshi.lookup.CsvParser;
import cn.tongshi.lookup.DataStore;
import cn.tongshi.lookup.DatasetDiff;
import cn.tongshi.lookup.NoteBackup;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class V330FeaturesTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static ByteArrayInputStream csv(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("tongshi-v330-");
        Path assets = tmp.resolve("assets");
        Files.createDirectories(assets);
        Files.writeString(assets.resolve("seed.csv"), "户号,户名,资产号\n000001,模板户,T0001\n", StandardCharsets.UTF_8);
        Context ctx = new Context(tmp.toFile());
        DataStore store = new DataStore(ctx);
        store.ensureSeed();

        // 1. Full-width digits, full-width spaces, leading single-quote normalization
        check("00123456".equals(CsvParser.normalizeIdentifier("'00123456")), "leading single-quote id norm");
        check("ABC 123".equals(CsvParser.normalizeWidthAndSpaces("ＡＢＣ\u3000１２３")), "full-width space & letters norm");

        // Import base dataset with leading zero account, 22-digit asset, and multi-meter account
        String baseCsv = "户号,户名,资产号,台区,地址,表箱资产号,行,列,手机号码\n"
                + "'001001,张三,3730001000000000000001,昌里一公变,东大街10号,BX01,1,1,13800001111\n"
                + "001001,张三,3730001000000000000002,昌里一公变,东大街10号,BX01,1,2,13800001111\n"
                + "001002,李四,3730001000000000000003,昌里中变,西河村88号,BX02,1,1,13900002222\n"
                + "001003,王五,3730001000000000000003,南山公变,南山路5号,BX03,1,1,13700003333\n";
        store.importCsv(csv(baseCsv), "v330_base.csv");
        String dbId = store.stats().getString("databaseId");
        check(store.stats().getInt("count") == 4, "base imported 4 rows");

        // 2. Single-token "all" search matches area & address & full-width input
        check(store.search("昌里一公变", "all", 10, 0).getInt("total") == 2, "single-token area match");
        check(store.search("西河村", "all", 10, 0).getInt("total") == 1, "single-token address match");
        check(store.search("００１００２", "all", 10, 0).getInt("total") == 1, "full-width digit search match");
        check(store.search("张三\u3000东大街", "all", 10, 0).getInt("total") == 2, "full-width space multi-token match");

        // 3. Excel-safe CSV export + roundtrip
        ByteArrayOutputStream expOut = new ByteArrayOutputStream();
        store.exportCsv(dbId, expOut);
        String expStr = new String(expOut.toByteArray(), StandardCharsets.UTF_8);
        check(expStr.contains("=\"\"001001\"\"") && expStr.contains("=\"\"3730001000000000000001\"\""),
                "exportCsv wraps leading-zero and 22-digit IDs");
        CsvParser.Table round = CsvParser.read(new ByteArrayInputStream(expOut.toByteArray()));
        check("001001".equals(round.value(round.rows.get(0), round.accountColumn)), "roundtrip preserves leading zero account");
        check("3730001000000000000001".equals(round.value(round.rows.get(0), round.assetColumn)), "roundtrip preserves 22-digit asset");

        // 4. Duplicate meter asset detection in quickScanLookup
        JSONObject dupHit = store.quickScanLookup("3730001000000000000003");
        check(dupHit != null && dupHit.getInt("matchCount") == 2, "quickScanLookup reports duplicate matchCount=2");

        // 5. Sub-divided statuses + advanced filters -6/-7/-8/-9 + author attribution
        long id1 = store.search("3730001000000000000001", "asset", 10, 0).getJSONArray("items").getJSONObject(0).getLong("id");
        long id2 = store.search("3730001000000000000002", "asset", 10, 0).getJSONArray("items").getJSONObject(0).getLong("id");
        long id3 = store.search("001002", "account", 10, 0).getJSONArray("items").getJSONObject(0).getLong("id");
        store.saveRecordNote(id1, "", "表计老化", "replace", "老王");
        store.saveRecordNote(id2, "", "屏幕黑屏", "fault", "老李");
        store.saveRecordNote(id3, "", "电话停机", "unreachable", "老张");
        check(NoteBackup.isIssueStatus("replace") && NoteBackup.isIssueStatus("fault") && NoteBackup.isIssueStatus("unreachable"),
                "sub-divided statuses count as issues");
        check(store.searchAdvanced("", "all", 10, 0, "[{\"i\":-6,\"op\":\"statusIssue\"}]", false).getInt("total") == 3,
                "statusIssue filter matches all 3 subtypes");
        check(store.searchAdvanced("", "all", 10, 0, "[{\"i\":-7,\"op\":\"statusReplace\"}]", false).getInt("total") == 1,
                "statusReplace filter matches 1");
        check(store.searchAdvanced("", "all", 10, 0, "[{\"i\":-8,\"op\":\"statusFault\"}]", false).getInt("total") == 1,
                "statusFault filter matches 1");
        check(store.searchAdvanced("", "all", 10, 0, "[{\"i\":-9,\"op\":\"statusUnreachable\"}]", false).getInt("total") == 1,
                "statusUnreachable filter matches 1");

        // 6. Favorites + photo caption
        JSONObject fav1 = store.toggleFavorite(dbId, id1);
        check(fav1.getBoolean("isFavorite"), "toggleFavorite adds favorite");
        check(store.detail(id1).getBoolean("isFavorite"), "detail reports isFavorite=true");
        check(store.listFavorites(dbId).length() == 1, "listFavorites returns 1 item");
        JSONObject ph = store.addRecordPhoto(dbId, id1, "test.jpg", "现场");
        JSONObject phUp = store.updateRecordPhotoCaption(dbId, ph.getLong("id"), "封印");
        check("封印".equals(phUp.getString("caption")), "photo caption updated");

        // 7. Area progress stats dashboard
        store.saveBoxLocation("BX01", 36.1234, 117.1234, 8.0, "昌里村口", "老王");
        JSONObject areaStats = store.listAreaStats(dbId, "昌里");
        check(areaStats.getInt("totalAreas") == 2, "listAreaStats filters to 2 昌里 areas");
        JSONObject firstArea = areaStats.getJSONArray("items").getJSONObject(0);
        check(firstArea.getInt("totalCount") == 2 && firstArea.getInt("locatedBoxCount") == 1 && firstArea.getInt("issueCount") == 2,
                "area stats aggregates located boxes & issues accurately");

        // 8. Incremental merge + auto-snapshot + rollback + meter replacement note
        String mergeCsv = "户号,户名,资产号,台区,地址,表箱资产号,行,列,手机号码\n"
                + "001001,张三,3730001000000000000001,昌里一公变,东大街10号,BX01,1,1,13800009999\n"
                + "001002,李四,3730001000000000000099,昌里中变,西河村88号,BX02,1,1,13900002222\n"
                + "001004,赵六,3730001000000000000004,昌里一公变,东大街99号,BX01,2,1,13600004444\n";
        JSONObject mergeRes = store.mergeImportFile(dbId, csv(mergeCsv), "v330_merge.csv", null, null);
        check(mergeRes.getInt("updated") == 1, "merge updated 1 row");
        check(mergeRes.getInt("meterReplaced") == 1, "merge detected 1 meter replacement");
        check(mergeRes.getInt("added") == 1, "merge added 1 new row");
        String snapId = mergeRes.getString("snapshotId");
        check(!snapId.isEmpty() && store.listSnapshots().length() >= 1, "auto-snapshot created before merge");
        String replacedNote = store.detail(id3).optString("noteRemark", "");
        check(replacedNote.contains("换表历史") && replacedNote.contains("3730001000000000000003"),
                "meter replacement appends history note");
        check("老王".equals(store.detail(id1).optString("noteAuthor", "")) && store.detail(id1).getBoolean("isFavorite"),
                "merge preserves note author and favorite on unchanged record ID");

        // Rollback snapshot
        store.restoreSnapshot(snapId);
        check(store.stats().getInt("count") == 4, "restoreSnapshot rolls back to 4 rows");
        check(!store.detail(id3).optString("noteRemark", "").contains("换表历史"),
                "restoreSnapshot rolls back auto-appended note");

        // 9. Recycle bin isolation for switchDatabase & searchOtherDatabases
        store.importCsv(csv("户号,户名,资产号\n999999,隔离用户,ISO001\n"), "trash_me.csv");
        String trashId = store.stats().getString("databaseId");
        store.trashDatabase(trashId);
        check(store.searchOtherDatabases("隔离用户", "all").length() == 0,
                "searchOtherDatabases excludes trashed DB");
        boolean rejected = false;
        try { store.switchDatabase(trashId); } catch (IllegalArgumentException ok) { rejected = true; }
        check(rejected, "switchDatabase rejects trashed DB");

        // 10. NoteBackup preserves author and composite multi-meter keys
        ByteArrayOutputStream bakOut = new ByteArrayOutputStream();
        store.exportNoteBackup(dbId, bakOut, null, true);
        String bakJson = new String(bakOut.toByteArray(), StandardCharsets.UTF_8);
        check(bakJson.contains("\"author\":\"老王\"") || bakJson.contains("\"author\": \"老王\""),
                "NoteBackup exports author field");
        store.importCsv(csv(baseCsv), "v330_restore_target.csv");
        String targetId = store.stats().getString("databaseId");
        JSONObject bakImp = store.importNoteBackup(targetId, new ByteArrayInputStream(bakOut.toByteArray()), true, null);
        check(bakImp.getInt("imported") == 3, "NoteBackup restores all 3 notes incl multi-meter account");
        long restoredId2 = store.search("3730001000000000000002", "asset", 10, 0).getJSONArray("items").getJSONObject(0).getLong("id");
        check("fault".equals(store.detail(restoredId2).optString("noteStatus")) && "老李".equals(store.detail(restoredId2).optString("noteAuthor")),
                "multi-meter note #2 preserves fault status and author");

        // 11. findPreviousDatasetByName matches suffixed libraries
        check(!store.findPreviousDatasetByName("v330_base（3）", dbId).isEmpty() || store.findPreviousDatasetByName("v330_base（3）", "none").equals(dbId),
                "findPreviousDatasetByName strips numeric suffix");

        store.close();
        System.out.println("V330_FEATURES_TEST_PASSED assertions=" + passed);
    }
}
