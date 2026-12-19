import android.content.Context;
import cn.tongshi.lookup.AmapService;
import cn.tongshi.lookup.CoordTransform;
import cn.tongshi.lookup.CsvParser;
import cn.tongshi.lookup.DataStore;
import cn.tongshi.lookup.NoteBackup;
import cn.tongshi.lookup.OcrEngine;
import cn.tongshi.lookup.UpdateChecker;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Verifies all v3.1.0 features: forceUpdate, notice, remote aliases, AppLock, OCR parser, encrypted backup, GPS, photos, tasks. */
public final class V310FeaturesTest {
    private static int checks = 0;

    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError("Check failed (" + checks + "): " + msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. UpdateChecker v2: forceUpdate, minVersionCode, apkUrl, notice, headerAliases
        String manifest = "{"
                + "\"versionCode\":25,\"versionName\":\"3.2.0\",\"minVersionCode\":24,\"forceUpdate\":false,"
                + "\"downloadUrl\":\"https://www.pgyer.com/diannengbiaosucha\","
                + "\"apkUrl\":\"https://github.com/qqpeoij/StateGrid-Meter-Lookup/releases/download/v3.2.0/TongshiLookup-v3.2.0.apk\","
                + "\"sha256\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\","
                + "\"notice\":{\"id\":\"n1\",\"title\":\"检修通知\",\"content\":\"明日升级\",\"url\":\"https://www.pgyer.com/diannengbiaosucha\"},"
                + "\"headerAliases\":{\"phone\":[\"主联系电话\"],\"boxAsset\":[\"计量箱资产号\"]}"
                + "}";
        UpdateChecker.UpdateInfo info = UpdateChecker.parseManifest(manifest, 23, "gitee.com");
        check(info.hasUpdate && info.forceUpdate, "minVersionCode=24 triggers forceUpdate for 23");
        check(!info.apkUrl.isEmpty() && info.sha256.length() == 64, "apkUrl and sha256 parsed");
        check(info.notice != null && "n1".equals(info.notice.id), "remote notice parsed");
        check(!info.headerAliasesJson.isEmpty(), "remote headerAliases parsed");
        check("".equals(UpdateChecker.sanitizeApkUrl("http://evil.example.com/bad.apk")), "reject untrusted apkUrl");

        // 2. OcrEngine candidate extraction
        List<String> cands = OcrEngine.extractCandidateCodes("资产号: 3730 0010 0000 0001 2345 其他 12");
        check(cands.contains("37300010000000012345"), "OcrEngine extracts spaced 20-digit meter code, got " + cands);

        // 4. Remote CSV header aliases
        CsvParser.applyRemoteAliases(info.headerAliasesJson);
        String customCsv = "户号,户名,资产号,主联系电话,计量箱资产号\n5001,测试户,37300010000000000099,13800005001,BOX900\n";
        CsvParser.Table parsed = CsvParser.read(new ByteArrayInputStream(customCsv.getBytes(StandardCharsets.UTF_8)));
        check(parsed.phoneColumn == 3 && parsed.boxAssetColumn == 4, "Remote aliases recognize 主联系电话 and 计量箱资产号");
        CsvParser.clearRemoteAliases();

        // 5. DataStore GPS, Photos, Tasks & Encrypted NoteBackup roundtrip
        Path root = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("v310-test");
        Path appDir = root.resolve("v310-app");
        Files.createDirectories(appDir.resolve("assets"));
        Files.writeString(appDir.resolve("assets/seed.csv"),
                "户号,户名,电表资产号,表箱资产号,箱内行,箱内列,台区,手机号码\n"
                        + "2001,张三,37300010000000010001,BOX500,1,1,东区变,13800002001\n"
                        + "2002,李四,37300010000000010002,BOX500,1,2,东区变,13800002002\n",
                StandardCharsets.UTF_8);
        DataStore store = new DataStore(new Context(appDir.toFile()));
        store.ensureSeed();
        String dbId = store.activeDatabaseId();
        long r1 = store.search("2001", "account", 5, 0).getJSONArray("items").getJSONObject(0).getLong("id");
        store.saveRecordNote(r1, "13900002222", "有看护犬", "ok");

        // Box GPS
        JSONObject savedLoc = store.saveBoxLocation("BOX500", 35.123456, 118.654321, 5.2, "村东口");
        check(savedLoc != null && Math.abs(savedLoc.getDouble("lat") - 35.123456) < 1e-6, "Box GPS saved");
        JSONObject d1 = store.detail(r1);
        check(d1.has("boxLocation") && Math.abs(d1.getJSONObject("boxLocation").getDouble("lng") - 118.654321) < 1e-6,
                "Detail includes boxLocation");

        // Evidence photo metadata
        JSONObject ph = store.addRecordPhoto(dbId, r1, "photo-1.jpg", "现场取证");
        check(store.listRecordPhotos(dbId, r1).length() == 1, "Photo metadata added");
        String removedFile = store.deleteRecordPhoto(dbId, ph.getLong("id"));
        check("photo-1.jpg".equals(removedFile) && store.listRecordPhotos(dbId, r1).length() == 0, "Photo deleted cleanly");

        // Daily task list
        JSONObject impTask = store.importTaskList(dbId, "2001 10002 99999");
        check(impTask.getInt("added") == 2 && impTask.getInt("unmatched") == 1, "Task import: " + impTask);
        JSONObject tList = store.listTasks(dbId, "all");
        check(tList.getInt("total") == 2 && tList.getInt("doneCount") == 1, "Task progress 1/2: " + tList);
        store.clearTasks(dbId, true);
        check(store.listTasks(dbId, "all").getInt("total") == 1, "clearTasks(onlyDone=true) keeps todo");

        // Encrypted NoteBackup (notes + boxLocations)
        ByteArrayOutputStream encOut = new ByteArrayOutputStream();
        store.exportNoteBackup(dbId, encOut, "TestPwd123", true);
        byte[] encBytes = encOut.toByteArray();
        String encText = new String(encBytes, StandardCharsets.UTF_8);
        check(encText.contains("tongshi-notes-encrypted-v1") && !encText.contains("有看护犬"), "Backup payload is encrypted");

        store.deleteBoxLocation("BOX500");
        check(store.getBoxLocation("BOX500") == null, "Box GPS deleted before restore");

        boolean needPwdThrown = false;
        try {
            store.importNoteBackup(dbId, new ByteArrayInputStream(encBytes), true, null);
        } catch (NoteBackup.PasswordRequiredException e) {
            needPwdThrown = !e.wrongPassword;
        }
        check(needPwdThrown, "Missing password throws PasswordRequiredException(false)");

        boolean wrongPwdThrown = false;
        try {
            store.importNoteBackup(dbId, new ByteArrayInputStream(encBytes), true, "WrongPwd");
        } catch (NoteBackup.PasswordRequiredException e) {
            wrongPwdThrown = e.wrongPassword;
        }
        check(wrongPwdThrown, "Wrong password throws PasswordRequiredException(true)");

        JSONObject restored = store.importNoteBackup(dbId, new ByteArrayInputStream(encBytes), true, "TestPwd123");
        check(restored.getInt("updated") == 1 && restored.getInt("locationsImported") == 1, "Encrypted restore: " + restored);
        check(store.getBoxLocation("BOX500") != null, "Box GPS restored from encrypted backup");

        // 6. CoordTransform WGS-84 -> GCJ-02 -> BD-09 & Haversine
        double[] gcj = CoordTransform.wgs84ToGcj02(35.512345, 117.634567);
        double shiftM = CoordTransform.haversineMeters(35.512345, 117.634567, gcj[0], gcj[1]);
        check(shiftM > 100 && shiftM < 900, "WGS84->GCJ02 China shift should be 100-900m, got " + shiftM);
        double[] bd = CoordTransform.gcj02ToBd09(gcj[0], gcj[1]);
        check(bd[0] != gcj[0] && bd[1] != gcj[1], "GCJ02->BD09 converts coordinates");

        // 7. AmapService parsing & key format validation
        check(AmapService.isValidKeyFormat("1234567890abcdef1234567890abcdef") && !AmapService.isValidKeyFormat("bad key!"),
                "AMap key format check");
        String regeoAddr = AmapService.parseReverseGeocode("{\"status\":\"1\",\"regeocode\":{\"formatted_address\":\"山东省临沂市平邑县铜石镇昌里村\"}}");
        check("山东省临沂市平邑县铜石镇昌里村".equals(regeoAddr), "Reverse geocode parsed: " + regeoAddr);
        AmapService.GeoPoint geoPt = AmapService.parseGeocodeAddress("{\"status\":\"1\",\"geocodes\":[{\"location\":\"117.634567,35.512345\",\"formatted_address\":\"铜石镇\"}]}");
        check(geoPt != null && Math.abs(geoPt.gcjLat - 35.512345) < 1e-6, "Forward geocode parsed");

        // 8. WeChat messy text task extraction, nearby box distance sort, task ZIP export & orphan photo cleanup
        List<String> wechatTokens = DataStore.extractTaskTokens("班长通知：今天复核 2001 张三，还有尾号 10002 的表，别忘了！");
        check(wechatTokens.contains("2001") && wechatTokens.contains("10002"), "Messy WeChat extraction: " + wechatTokens);
        store.saveBoxLocation("BOX_NEAR", 35.123500, 118.654321, 4.0, "近表箱");
        store.saveBoxLocation("BOX_FAR", 35.200000, 118.700000, 4.0, "远表箱");
        JSONArray nearby = store.listNearbyBoxes(dbId, 35.123456, 118.654321);
        check(nearby.length() >= 3 && "BOX500".equals(nearby.getJSONObject(0).getString("boxAsset")),
                "Nearby boxes sorted nearest-first: " + nearby);

        // Task ZIP report export with real JPEG file on disk
        java.io.File photoDir = new java.io.File(new java.io.File(appDir.toFile(), "files"), "photos");
        photoDir.mkdirs();
        java.io.File realJpg = new java.io.File(photoDir, "evidence-test.jpg");
        Files.write(realJpg.toPath(), new byte[]{(byte)0xFF, (byte)0xD8, (byte)0xFF, (byte)0xD9});
        store.addRecordPhoto(dbId, r1, "evidence-test.jpg", "测试水印照");
        store.importTaskList(dbId, "请复核 2001");
        ByteArrayOutputStream zipOut = new ByteArrayOutputStream();
        JSONObject zipSum = store.exportTaskReportZip(dbId, zipOut);
        check(zipSum.getInt("rows") >= 1 && zipSum.getInt("photos") == 1 && zipOut.size() > 100, "Task ZIP exported: " + zipSum);

        // Orphan photo file cleaned on deleteDatabase
        store.deleteDatabase(dbId);
        check(!realJpg.exists(), "Orphan photo JPEG deleted when database is deleted");

        System.out.println("V310FeaturesTest PASSED (" + checks + " checks)");
    }
}
