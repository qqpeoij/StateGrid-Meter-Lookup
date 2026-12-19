import android.content.Context;
import cn.tongshi.lookup.DataStore;
import cn.tongshi.lookup.NoteBackup;
import cn.tongshi.lookup.WebDavSync;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Tests v3.2.0 features: tombstone delete sync, promote alt location, author attribution, 7-day recycle bin, landmark backfill, quick scan lookup. */
public final class V320FeaturesTest {
    private static int checks = 0;

    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError("V320FeaturesTest failed (" + checks + "): " + msg);
    }

    public static void main(String[] args) throws Exception {
        Path appDir = Files.createTempDirectory("tongshi-v320-");
        Files.createDirectories(appDir.resolve("assets"));
        Files.writeString(appDir.resolve("assets/seed.csv"),
                "户号,户名,资产号,表箱资产号,行,列,台区\n"
                        + "1001,张测试,37300000000000010001,BOX100,1,2,测试东变\n"
                        + "1002,李测试,37300000000000010002,BOX100,1,3,测试东变\n",
                StandardCharsets.UTF_8);

        DataStore store = new DataStore(new Context(appDir.toFile()));
        store.ensureSeed();
        String dbId = store.activeDatabaseId();

        // 1. Quick scan lookup for batch scanner viewfinder
        JSONObject qMeter = store.quickScanLookup("37300000000000010001");
        check(qMeter != null && !qMeter.getBoolean("isBox") && "张测试".equals(qMeter.getString("name"))
                && "1".equals(qMeter.getString("boxRow")), "quickScanLookup meter hit");
        JSONObject qBox = store.quickScanLookup("BOX100");
        check(qBox != null && qBox.getBoolean("isBox") && qBox.getInt("count") == 2, "quickScanLookup box hit");

        // 2. Author attribution + Promote alternate location
        JSONObject saved1 = store.saveBoxLocation("BOX100", 35.100, 118.200, 12.0, "村东口附近", "老王");
        check("老王".equals(saved1.optString("author")), "Primary location author saved");
        JSONObject altRes = store.saveAutoScanLocation("BOX100", 35.150, 118.250, 5.0, "昌里村小学附近", "小李");
        check(altRes.getBoolean("addedAlt"), "Far spot added as alternate");
        String altKey = altRes.getString("altKey");

        JSONObject promo = store.promoteAltBoxLocation("BOX100", altKey);
        JSONArray allAfter = promo.getJSONArray("allLocations");
        check(Math.abs(allAfter.getJSONObject(0).getDouble("lat") - 35.150) < 0.0001
                && "小李".equals(allAfter.getJSONObject(0).optString("author")), "Alternate promoted to primary with author");
        check(Math.abs(allAfter.getJSONObject(1).getDouble("lat") - 35.100) < 0.0001, "Old primary demoted to alt");

        // 3. Note author attribution
        long r1 = store.search("1001", "account", 5, 0).getJSONArray("items").getJSONObject(0).getLong("id");
        JSONObject d1 = store.saveRecordNote(r1, "13900001111", "门锁坏了", "issue", "老王");
        check("老王".equals(d1.optString("noteAuthor")), "Note author saved");

        // 4. Landmark backfill queue
        store.saveBoxLocation("BOX_EMPTY", 35.200, 118.300, 8.0, "表箱", "老王");
        JSONArray needGeo = store.listLocationsNeedingGeocode(10);
        check(needGeo.length() == 1 && "BOX_EMPTY".equals(needGeo.getJSONObject(0).getString("boxAsset")), "Found location needing landmark");
        store.updateBoxLocationLabel("BOX_EMPTY", "西山村村委会附近");
        check(store.listLocationsNeedingGeocode(10).length() == 0, "Landmark backfill cleared queue");

        // 5. Location deletion tombstone sync (prevents zombie resurrection)
        store.deleteBoxLocation("BOX_EMPTY");
        byte[] syncBytes = store.exportSyncBytes(dbId, "dev1", "sync-pwd");
        String decStr = new String(NoteBackup.decryptEnvelope(new JSONObject(new String(syncBytes, StandardCharsets.UTF_8)), "sync-pwd"), StandardCharsets.UTF_8);
        check(decStr.contains("deletedLocations") && decStr.contains("BOX_EMPTY"), "Tombstone exported in sync payload");

        // Peer tries to resurrect BOX_EMPTY with an older timestamp -> blocked by tombstone!
        long oldTs = System.currentTimeMillis() - 60_000L;
        JSONObject oldPeer = new JSONObject()
                .put("schema", "tongshi-sync-v1").put("deviceId", "dev2").put("exportedAt", oldTs)
                .put("boxLocations", new JSONArray().put(new JSONObject()
                        .put("boxAsset", "BOX_EMPTY").put("lat", 35.2).put("lng", 118.3).put("accuracy", 5).put("label", "复活").put("updatedAt", oldTs)))
                .put("notes", new JSONArray());
        byte[] oldPeerEnv = NoteBackup.encryptEnvelope(oldPeer.toString().getBytes(StandardCharsets.UTF_8), "sync-pwd").getBytes(StandardCharsets.UTF_8);
        store.mergeSyncBytes(dbId, oldPeerEnv, "sync-pwd");
        check(store.getBoxLocation("BOX_EMPTY") == null, "Deleted location NOT resurrected by older peer");

        // Peer sends newer deletion tombstone for BOX100 -> deletes BOX100 locally!
        long delTs = System.currentTimeMillis() + 600_000L;
        JSONObject delPeer = new JSONObject()
                .put("schema", "tongshi-sync-v1").put("deviceId", "dev2").put("exportedAt", delTs)
                .put("boxLocations", new JSONArray())
                .put("deletedLocations", new JSONArray().put(new JSONObject().put("boxAsset", "BOX100").put("deletedAt", delTs)))
                .put("notes", new JSONArray());
        byte[] delPeerEnv = NoteBackup.encryptEnvelope(delPeer.toString().getBytes(StandardCharsets.UTF_8), "sync-pwd").getBytes(StandardCharsets.UTF_8);
        JSONObject mergedDel = store.mergeSyncBytes(dbId, delPeerEnv, "sync-pwd");
        check(mergedDel.getInt("locationsDeleted") == 1 && store.getBoxLocation("BOX100") == null, "Remote deletion tombstone deletes local location");

        // 6. 7-day Recycle Bin (trash -> list -> restore) + findPreviousDatasetByName
        String csv2 = "户号,户名,资产号,表箱资产号\n2001,王二,37300000000000020001,BOX200\n";
        JSONObject imp2 = store.importCsv(new ByteArrayInputStream(csv2.getBytes(StandardCharsets.UTF_8)), "可回收测试库");
        String id2 = imp2.getString("databaseId");
        store.trashDatabase(id2);
        check(store.listDatabases().length() == 1, "Trashed DB hidden from active list");
        JSONArray trashed = store.listTrashedDatabases();
        check(trashed.length() == 1 && id2.equals(trashed.getJSONObject(0).getString("id")), "Trashed DB visible in recycle bin");
        store.restoreDatabase(id2);
        check(store.listDatabases().length() == 2 && store.listTrashedDatabases().length() == 0, "Restored DB back in active list");

        // Duplicate name lookup for auto-note migration
        JSONObject imp2b = store.importCsv(new ByteArrayInputStream(csv2.getBytes(StandardCharsets.UTF_8)), "可回收测试库");
        String id2b = imp2b.getString("databaseId");
        check(id2.equals(store.findPreviousDatasetByName("可回收测试库", id2b)), "findPreviousDatasetByName finds previous same-name DB");

        System.out.println("V320FeaturesTest PASSED (" + checks + " checks)");
    }
}
