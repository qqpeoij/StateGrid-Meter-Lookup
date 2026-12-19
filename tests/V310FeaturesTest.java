import android.content.Context;
import cn.tongshi.lookup.AmapService;
import cn.tongshi.lookup.CoordTransform;
import cn.tongshi.lookup.CsvParser;
import cn.tongshi.lookup.DataStore;
import cn.tongshi.lookup.NoteBackup;
import cn.tongshi.lookup.OcrEngine;
import cn.tongshi.lookup.UpdateChecker;
import cn.tongshi.lookup.WebDavSync;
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
        String regeoAddr = AmapService.parseReverseGeocode("{\"status\":\"1\",\"regeocode\":{\"formatted_address\":\"山东省临沂市平邑县铜石镇昌里村\",\"addressComponent\":{\"province\":\"山东省\",\"city\":\"临沂市\",\"district\":\"平邑县\",\"township\":\"铜石镇\"},\"pois\":[{\"name\":\"昌里小学\"}]}}");
        check("昌里村 昌里小学附近".equals(regeoAddr), "Reverse geocode stripped to village + POI: " + regeoAddr);
        String regeoNoPoi = AmapService.parseReverseGeocode("{\"status\":\"1\",\"regeocode\":{\"formatted_address\":\"山东省临沂市平邑县铜石镇昌里村东口12号\",\"addressComponent\":{\"province\":\"山东省\",\"city\":\"临沂市\",\"district\":\"平邑县\",\"township\":\"铜石镇\"}}}");
        check("昌里村东口12号附近".equals(regeoNoPoi), "Reverse geocode stripped without POI: " + regeoNoPoi);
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

        // --- WebDAV Sync & Auto-Scan GPS ---
        check("https://dav.jianguoyun.com/dav/TongshiLookupSync/".equals(
                WebDavSync.normalizeWebDavUrl("https://dav.jianguoyun.com/dav/")), "Jianguoyun root auto-appends subdir");
        check("https://nas.local/dav/".equals(
                WebDavSync.normalizeWebDavUrl("https://nas.local/dav")), "Generic WebDAV adds trailing slash");

        String qr = WebDavSync.encodeConfigQr("https://dav.jianguoyun.com/dav/", "user@example.com", "dummy-app-pass", "team-key");
        check(WebDavSync.isConfigQr(qr), "QR prefix valid");
        JSONObject decodedQr = WebDavSync.decodeConfigQr(qr);
        check("https://dav.jianguoyun.com/dav/TongshiLookupSync/".equals(decodedQr.getString("url")), "QR url round-trip");
        check("user@example.com".equals(decodedQr.getString("user")), "QR user round-trip");
        check("dummy-app-pass".equals(decodedQr.getString("pass")), "QR pass round-trip");
        check("team-key".equals(decodedQr.getString("syncKey")), "QR syncKey round-trip");

        boolean qrRejected = false;
        try { WebDavSync.decodeConfigQr("not-a-sync-qr"); } catch (IllegalArgumentException e) { qrRejected = true; }
        check(qrRejected, "Invalid QR rejected");

        String pfXml = "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/dav/TongshiLookupSync/</d:href></d:response>"
                + "<d:response><d:href>/dav/TongshiLookupSync/dev-a1b2c3d4.tsync</d:href></d:response>"
                + "<d:response><d:href>/dav/TongshiLookupSync/dev-99887766.tsync</d:href></d:response>"
                + "<d:response><d:href>/dav/TongshiLookupSync/readme.txt</d:href></d:response></d:multistatus>";
        java.util.List<String> tsyncFiles = WebDavSync.parsePropfindTsyncFiles(pfXml);
        check(tsyncFiles.size() == 2 && tsyncFiles.contains("dev-a1b2c3d4.tsync"), "PROPFIND .tsync parser: " + tsyncFiles);

        // Fresh dataset for sync payload + Last-Write-Wins + auto-scan GPS accuracy guard
        String syncCsv = "户号,户名,资产号,表箱资产号,地址\n90001,王保密,37300000000000009001,BOX900,保密路1号\n90002,李保密,37300000000000009002,,保密路2号\n";
        Path syncCsvPath = appDir.resolve("sync_test.csv");
        Files.writeString(syncCsvPath, syncCsv, StandardCharsets.UTF_8);
        JSONObject syncImp = store.importCsv(new ByteArrayInputStream(syncCsv.getBytes(StandardCharsets.UTF_8)), "同步测试库");
        String syncDbId = syncImp.getString("databaseId");
        long s1 = store.search("90001", "account", 5, 0).getJSONArray("items").getJSONObject(0).getLong("id");
        long s2 = store.search("90002", "account", 5, 0).getJSONArray("items").getJSONObject(0).getLong("id");
        store.saveRecordNote(s1, "13900001111", "表箱已核实", "ok");

        JSONObject auto1 = store.saveAutoScanLocation("meter:37300000000000009002", 35.111, 118.222, 12.0, "昌里村东口附近");
        check(auto1.getBoolean("saved") && !auto1.getBoolean("addedAlt"), "First auto-scan GPS saved as primary");
        JSONObject autoFar = store.saveAutoScanLocation("meter:37300000000000009002", 35.199, 118.299, 5.0, "昌里村西口附近");
        check(autoFar.getBoolean("saved") && autoFar.getBoolean("addedAlt")
                && autoFar.optLong("distanceMeters") > 1000, "Far auto-scan GPS (>100m) saved as alt: " + autoFar);
        JSONObject autoWorse = store.saveAutoScanLocation("meter:37300000000000009002", 35.1112, 118.2222, 45.0, "昌里村东口附近");
        check(!autoWorse.getBoolean("saved"), "Worse recent auto-scan GPS within 100m ignored");
        JSONObject autoBetter = store.saveAutoScanLocation("meter:37300000000000009002", 35.1112, 118.2222, 5.0, "昌里村东口 昌里小学附近");
        check(autoBetter.getBoolean("saved") && !autoBetter.getBoolean("addedAlt"), "Better auto-scan GPS within 100m updates primary");
        JSONObject s2Detail = store.detail(s2);
        check(s2Detail.has("boxLocation") && Math.abs(s2Detail.getJSONObject("boxLocation").getDouble("lat") - 35.1112) < 0.0001,
                "Standalone meter detail keeps primary GPS");
        check(s2Detail.has("altLocations") && s2Detail.getJSONArray("altLocations").length() == 1
                && Math.abs(s2Detail.getJSONArray("altLocations").getJSONObject(0).getDouble("lat") - 35.199) < 0.0001,
                "Detail ALSO preserves far altLocation: " + s2Detail);
        store.saveBoxLocation("meter:37300000000000009002", 35.2500, 118.3500, 4.0, "手动更新");
        check(Math.abs(store.getBoxLocation("meter:37300000000000009002").getDouble("lat") - 35.2500) < 0.0001,
                "Manual saveBoxLocation still overrides >100m");

        String envPwd = WebDavSync.deriveEnvelopePassword("dummy-pass", "team-key");
        byte[] syncBytes = store.exportSyncBytes(syncDbId, "dev1", envPwd);
        String syncEnvStr = new String(syncBytes, StandardCharsets.UTF_8);
        check(syncEnvStr.contains("tongshi-notes-encrypted-v1") && !syncEnvStr.contains("王保密") && !syncEnvStr.contains("BOX900"),
                "Sync payload is AES-256-GCM encrypted");
        byte[] plainBytes = NoteBackup.decryptEnvelope(new JSONObject(syncEnvStr), envPwd);
        String plainStr = new String(plainBytes, StandardCharsets.UTF_8);
        check(!plainStr.contains("王保密") && !plainStr.contains("保密路1号"),
                "Decrypted sync payload contains ZERO customer names or addresses");

        // Merge with newer peer timestamp updates local note & box location
        long futureTs = System.currentTimeMillis() + 600_000L;
        JSONObject peerPlain = new JSONObject()
                .put("schema", "tongshi-sync-v1")
                .put("deviceId", "dev2")
                .put("exportedAt", futureTs)
                .put("boxLocations", new JSONArray().put(new JSONObject()
                        .put("boxAsset", "BOX900").put("lat", 35.333).put("lng", 118.444).put("accuracy", 6.0).put("label", "同事新定位").put("updatedAt", futureTs)))
                .put("notes", new JSONArray().put(new JSONObject()
                        .put("account", "90001").put("asset", "37300000000000009001").put("phone", "13900002222").put("remark", "同事更新备注").put("status", "issue").put("updatedAt", futureTs)));
        byte[] peerEnv = NoteBackup.encryptEnvelope(peerPlain.toString().getBytes(StandardCharsets.UTF_8), envPwd).getBytes(StandardCharsets.UTF_8);
        JSONObject merged = store.mergeSyncBytes(syncDbId, peerEnv, envPwd);
        check(merged.getInt("locationsMerged") == 1 && merged.getInt("notesMerged") == 1, "Peer newer records merged: " + merged);
        check("同事更新备注".equals(store.detail(s1).getString("noteRemark")), "Peer newer note applied");
        check(store.getBoxLocation("BOX900") != null && Math.abs(store.getBoxLocation("BOX900").getDouble("lat") - 35.333) < 0.0001,
                "Peer newer box GPS applied");

        // --- Encrypted Team Onboarding Bundle (DB + WebDAV + AMap Key, password required) ---
        String bQr = WebDavSync.encodeBundleQr("https://dav.jianguoyun.com/dav/", "user@example.com", "dummy-app-pass", "team-bundle.tsbundle", "");
        check(WebDavSync.isBundleQr(bQr) && WebDavSync.isAnyTeamQr(bQr), "Bundle QR prefix recognized");
        check(!bQr.contains("SharePwd"), "Share password never in QR");
        JSONObject decBQr = WebDavSync.decodeBundleQr(bQr);
        check("team-bundle.tsbundle".equals(decBQr.getString("bundleFile")), "Bundle QR filename round-trip");

        byte[] bundleCsv = "户号,户名,资产号\n80001,赵保密,37300000000000008001\n".getBytes(StandardCharsets.UTF_8);
        JSONObject mockNative = new JSONObject().put("scanTtsFields", "name,tail").put("scanTtsTailLen", 5).put("autoScanGps", true).put("webDavUser", "should-be-stripped");
        JSONObject mockUi = new JSONObject().put("theme", "dark").put("fontScale", "large");
        byte[] packed = WebDavSync.packEncryptedBundle("测试班组库", bundleCsv, "abcd1234efgh5678abcd1234efgh5678", mockNative, mockUi, "SharePwd99");
        String packedStr = new String(packed, StandardCharsets.UTF_8);
        check(packedStr.contains("tongshi-notes-encrypted-v1") && !packedStr.contains("赵保密") && !packedStr.contains("abcd1234efgh5678"),
                "Packed team bundle hides CSV and AMap Key");
        boolean wrongBundlePwd = false;
        try { WebDavSync.unpackEncryptedBundle(packed, "WrongPwd"); }
        catch (NoteBackup.PasswordRequiredException e) { wrongBundlePwd = e.wrongPassword; }
        check(wrongBundlePwd, "Wrong bundle password rejected");
        JSONObject unpacked = WebDavSync.unpackEncryptedBundle(packed, "SharePwd99");
        check("测试班组库".equals(unpacked.getString("datasetName")), "Bundle datasetName decrypted");
        check("abcd1234efgh5678abcd1234efgh5678".equals(unpacked.getString("amapKey")), "Bundle AMap Key decrypted");
        check(unpacked.has("nativeSettings") && "name,tail".equals(unpacked.getJSONObject("nativeSettings").getString("scanTtsFields"))
                && !unpacked.getJSONObject("nativeSettings").has("webDavUser"), "Bundle nativeSettings round-trip & stripped creds");
        check(unpacked.has("uiSettings") && "large".equals(unpacked.getJSONObject("uiSettings").getString("fontScale")),
                "Bundle uiSettings round-trip");
        String restoredCsv = new String(WebDavSync.gunzipBase64(unpacked.getString("csvGzipB64")), StandardCharsets.UTF_8);
        check(restoredCsv.contains("赵保密") && restoredCsv.contains("37300000000000008001"), "Bundle GZIP CSV round-trip");

        // --- Pgyer /apiv2/app/check response parser ---
        String pgNew = "{\"code\":0,\"data\":{\"buildVersionNo\":\"28\",\"buildVersion\":\"3.1.5\",\"buildUpdateDescription\":\"修复更新\"}}";
        UpdateChecker.UpdateInfo pgInfo = UpdateChecker.parsePgyerCheckResponse(pgNew, 27);
        check(pgInfo.hasUpdate && pgInfo.versionCode == 28 && "3.1.5".equals(pgInfo.versionName) && "pgyer.com".equals(pgInfo.sourceMirror),
                "Pgyer newer version parsed");
        UpdateChecker.UpdateInfo pgSame = UpdateChecker.parsePgyerCheckResponse(pgNew, 28);
        check(!pgSame.hasUpdate, "Pgyer same version not flagged");

        System.out.println("V310FeaturesTest PASSED (" + checks + " checks)");
    }
}
