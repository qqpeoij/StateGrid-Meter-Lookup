import cn.tongshi.lookup.DataStore;
import cn.tongshi.lookup.WebDavSync;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Tests v3.5.0 per-field editing (with record_anchors + FastSearchIndex instant updates + revert),
 * shared box profiles, compressed box environment photos (+ deletion tombstones), live scan footprints,
 * custom quick-tags sync, and two-device WebDavSync latest-timestamp-wins round trips.
 */
public final class V350FieldCollabTest {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        File baseDir = args.length > 0 ? new File(args[0]) : Files.createTempDirectory("v350test").toFile();
        File dirA = new File(baseDir, "v350-dev-a");
        File dirB = new File(baseDir, "v350-dev-b");
        deleteTree(dirA);
        deleteTree(dirB);
        dirA.mkdirs();
        dirB.mkdirs();

        String csv = "户号,户名,联系电话,用户分类,地址,台区,电能表资产号,电表箱资产号,行,列\n"
                + "000100000001,示例甲,13800001111,低压居民,示例街1号,东区一公变,0000000000000000010001,0000000000000000099001,1,1\n"
                + "000100000002,示例乙,13800002222,低压居民,示例街2号,东区一公变,0000000000000000010002,0000000000000000099001,1,2\n"
                + "000100000003,示例丙,,低压居民,示例街3号,西区中变,0000000000000000010003,0000000000000000099002,2,1\n";

        DataStore storeA = new DataStore(new android.content.Context(dirA));
        DataStore storeB = new DataStore(new android.content.Context(dirB));
        try {
            new File(dirA, "assets").mkdirs();
            new File(dirB, "assets").mkdirs();
            Files.writeString(new File(dirA, "assets/seed.csv").toPath(), csv, StandardCharsets.UTF_8);
            Files.writeString(new File(dirB, "assets/seed.csv").toPath(), csv, StandardCharsets.UTF_8);
            storeA.ensureSeed();
            storeB.ensureSeed();
            String dbA = storeA.activeDatabaseId();
            String dbB = storeB.activeDatabaseId();

            // Warm FastSearchIndex on both devices before edits
            storeA.warmSearchIndex();
            storeB.warmSearchIndex();

            // 1. Find record 1 and edit name, asset, raw address, and box position
            JSONObject found = storeA.search("000100000001", "account", 5, 0);
            long recA1 = found.getJSONArray("items").getJSONObject(0).getLong("id");

            JSONObject d1 = storeA.updateRecordField(recA1, "name", "修订甲户", "老王");
            check("name updated in detail", "修订甲户".equals(d1.getString("name")));
            check("override recorded for name", d1.getJSONObject("fieldOverrides").has("name"));
            check("orig name preserved", "示例甲".equals(d1.getJSONObject("fieldOverrides").getJSONObject("name").getString("origValue")));
            check("FastSearchIndex finds new name immediately",
                    storeA.search("修订甲户", "name", 5, 0).getLong("total") == 1);
            check("FastSearchIndex no longer returns old name",
                    storeA.search("示例甲", "name", 5, 0).getLong("total") == 0);

            // Edit meter asset number (preserves leading zeros + anchors original asset!)
            String newAsset = "0000000000000000088001";
            JSONObject d2 = storeA.updateRecordField(recA1, "asset", newAsset, "老王");
            check("asset updated", newAsset.equals(d2.getString("asset")));
            check("FastSearchIndex finds new asset",
                    storeA.search(newAsset, "asset", 5, 0).getLong("total") == 1);

            // Edit arbitrary raw column (index 4 = 地址)
            JSONObject d3 = storeA.updateRecordField(recA1, "raw:4", "村委会东巷9号", "老王");
            check("raw:4 updated", "村委会东巷9号".equals(d3.getJSONArray("fields").getJSONObject(4).getString("value")));
            check("raw:4 override recorded", d3.getJSONObject("fieldOverrides").has("raw:4"));

            // Edit box position atomically
            JSONObject d4 = storeA.updateRecordBoxPosition(recA1, "3", "4", "老王");
            check("boxRow updated", "3".equals(d4.getString("boxRow")));
            check("boxColumn updated", "4".equals(d4.getString("boxColumn")));

            // Export CSV reflects edited values
            ByteArrayOutputStream csvOut = new ByteArrayOutputStream();
            storeA.exportCsv(dbA, csvOut);
            String exportedCsv = new String(csvOut.toByteArray(), StandardCharsets.UTF_8);
            check("CSV export contains edited name", exportedCsv.contains("修订甲户"));
            check("CSV export contains edited asset", exportedCsv.contains(newAsset));
            check("CSV export contains edited address", exportedCsv.contains("村委会东巷9号"));

            // 2. Shared box profile (visible on both household 1 & household 2 in same box)
            String box1 = "0000000000000000099001";
            storeA.saveBoxProfile(box1, "[\"🪜 较高需带梯子\",\"胡同内拐角\"]", "村委东第二胡同北墙", "老王");
            JSONObject found2 = storeA.search("000100000002", "account", 5, 0);
            long recA2 = found2.getJSONArray("items").getJSONObject(0).getLong("id");
            JSONObject dA2 = storeA.detail(recA2);
            check("box profile shared to sibling household",
                    dA2.has("boxProfile") && dA2.getJSONObject("boxProfile").getString("note").equals("村委东第二胡同北墙"));

            // 3. Shared box environment photo + bytes
            byte[] fakeJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3, 4, (byte) 0xFF, (byte) 0xD9};
            JSONObject phMeta = storeA.saveBoxPhoto(box1, fakeJpeg, "老王");
            check("box photo sha1 saved", !phMeta.getString("sha1").isEmpty());
            byte[] readBack = storeA.getBoxPhotoBytes(box1);
            check("box photo bytes round-trip", readBack != null && readBack.length == fakeJpeg.length);
            check("box shared summary includes profile & photo",
                    storeA.getBoxSharedSummary(box1).has("boxProfile") && storeA.getBoxSharedSummary(box1).has("boxPhotoMeta"));

            // 4. Live scan footprint
            storeA.recordScanFootprint(newAsset, box1, "老李");
            JSONObject fp = storeA.detail(recA1).optJSONObject("scanFootprint");
            check("scan footprint recorded", fp != null && "老李".equals(fp.getString("meterAuthor")) && "老李".equals(fp.getString("boxAuthor")));

            // 5. Custom tags sync
            JSONObject customTags = new JSONObject()
                    .put("tool", new JSONArray().put("🪜 较高需带梯子").put("需带绝缘手套"))
                    .put("mount", new JSONArray().put("外墙明显处"))
                    .put("visit", new JSONArray().put("先联系村电工"));
            storeA.saveCustomTagsSync(customTags.toString());
            JSONObject loadedTags = storeA.loadCustomTagsSync();
            check("custom tags persisted locally", loadedTags != null && loadedTags.getJSONArray("tool").length() == 2);

            // 6. Sync A -> B via encrypted WebDAV payload (latest-timestamp-wins!)
            String pwd = "sync-test-password";
            byte[] payloadA = storeA.exportSyncBytes(dbA, "devA", pwd);
            JSONObject mergedB = storeB.mergeSyncBytes(dbB, payloadA, pwd);
            check("overrides merged into B", mergedB.getInt("overridesMerged") >= 5);
            check("box profile merged into B", mergedB.getInt("profilesMerged") == 1);
            check("footprint merged into B", mergedB.getInt("footprintsMerged") >= 1);
            check("custom tags merged into B", mergedB.getBoolean("customTagsMerged"));
            check("pending photo queued in B", mergedB.getJSONArray("pendingPhotos").length() == 1);

            JSONObject bRec1Search = storeB.search("修订甲户", "name", 5, 0);
            check("B FastSearchIndex updated with synced name", bRec1Search.getLong("total") == 1);
            long recB1 = bRec1Search.getJSONArray("items").getJSONObject(0).getLong("id");
            JSONObject bDetail1 = storeB.detail(recB1);
            check("B received synced asset", newAsset.equals(bDetail1.getString("asset")));
            check("B received synced raw:4 address", "村委会东巷9号".equals(bDetail1.getJSONArray("fields").getJSONObject(4).getString("value")));
            check("B received synced boxPos", "3".equals(bDetail1.getString("boxRow")) && "4".equals(bDetail1.getString("boxColumn")));
            check("B received synced box profile", bDetail1.has("boxProfile"));
            check("B received synced custom tags",
                    storeB.loadCustomTagsSync().getJSONArray("visit").getString(0).equals("先联系村电工"));

            // 7. Second edit on B (AFTER asset was already changed once!) syncs back to A via record_anchors!
            Thread.sleep(20);
            storeB.updateRecordField(recB1, "name", "复核乙改名", "小张");
            byte[] payloadB = storeB.exportSyncBytes(dbB, "devB", pwd);
            JSONObject mergedA = storeA.mergeSyncBytes(dbA, payloadB, pwd);
            check("B later edit overrides A", mergedA.getInt("overridesMerged") >= 1);
            check("A now searches latest B name", storeA.search("复核乙改名", "name", 5, 0).getLong("total") == 1);
            check("A author updated to 小张",
                    "小张".equals(storeA.detail(recA1).getJSONObject("fieldOverrides").getJSONObject("name").getString("author")));

            // 8. Revert field on A restores original value and syncs cleanly
            JSONObject rev = storeA.revertRecordField(recA1, "name", "老王");
            check("revert restores original name", "示例甲".equals(rev.getString("name")));
            check("reverted field removed from active overrides", !rev.getJSONObject("fieldOverrides").has("name"));
            JSONObject revPos = storeA.revertRecordField(recA1, "boxPos", "老王");
            check("revert boxPos restores 1-1", "1".equals(revPos.getString("boxRow")) && "1".equals(revPos.getString("boxColumn")));

            // 9. Box photo delete tombstone propagates A -> B
            storeB.saveBoxPhoto(box1, fakeJpeg, "老王");
            Thread.sleep(20);
            storeA.deleteBoxPhoto(box1, "老王");
            byte[] payloadADel = storeA.exportSyncBytes(dbA, "devA", pwd);
            JSONObject mergedBDel = storeB.mergeSyncBytes(dbB, payloadADel, pwd);
            check("photo tombstone synced", mergedBDel.getInt("photosDeleted") == 1);
            check("B photo deleted after tombstone", storeB.getBoxPhotoBytes(box1) == null);

            System.out.println("V350_FIELD_COLLAB_PASSED (" + passed + " checks)");
        } finally {
            storeA.close();
            storeB.close();
        }
    }

    private static void check(String label, boolean cond) {
        if (!cond) throw new AssertionError("FAILED: " + label);
        passed++;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteTree(c);
        f.delete();
    }
}
