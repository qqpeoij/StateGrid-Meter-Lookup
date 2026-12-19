package cn.tongshi.lookup;

import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Verifies UpdateChecker manifest parsing, URL allowlist sanitization, and repo update.json validity. */
public final class V300UpdateCheckerTest {
    private static int checks = 0;

    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError("Check failed (" + checks + "): " + msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. Repo update.json must be valid and match v3.0.0 (21)
        String repoJson = Files.readString(Path.of("D:/1ruanjian/gemini/TongshiLookup/update.json"), StandardCharsets.UTF_8);
        JSONObject rawObj = new JSONObject(repoJson);
        check(rawObj.getInt("versionCode") == 23, "repo update.json versionCode == 23");
        check("3.1.0".equals(rawObj.getString("versionName")), "repo update.json versionName == 3.1.0");

        UpdateChecker.UpdateInfo same = UpdateChecker.parseManifest(repoJson, 23);
        check(!same.hasUpdate, "No update when current == 23");
        check(UpdateChecker.DEFAULT_DOWNLOAD_URL.equals(same.downloadUrl), "Default Pgyer URL matched");

        // 2. Newer version detection
        UpdateChecker.UpdateInfo newer = UpdateChecker.parseManifest(repoJson, 22);
        check(newer.hasUpdate && newer.versionCode == 23 && "3.1.0".equals(newer.versionName), "Update detected when current == 22");
        check(!newer.changelog.isEmpty(), "Changelog present");

        // 3. URL allowlist sanitization (reject untrusted/http URLs)
        check("https://www.pgyer.com/diannengbiaosucha".equals(
                UpdateChecker.sanitizeDownloadUrl("https://www.pgyer.com/diannengbiaosucha")), "Allow https pgyer");
        check("https://github.com/qqpeoij/StateGrid-Meter-Lookup/releases/latest".equals(
                UpdateChecker.sanitizeDownloadUrl("https://github.com/qqpeoij/StateGrid-Meter-Lookup/releases/latest")), "Allow official repo");
        check(UpdateChecker.DEFAULT_DOWNLOAD_URL.equals(
                UpdateChecker.sanitizeDownloadUrl("http://evil.example.com/fake.apk")), "Reject http/untrusted URL");
        check(UpdateChecker.DEFAULT_DOWNLOAD_URL.equals(
                UpdateChecker.sanitizeDownloadUrl("javascript:alert(1)")), "Reject javascript URL");

        // 4. AppSettings customizable TTS normalization
        check("name,tail".equals(AppSettings.normalizeTtsFields("")), "Empty TTS fields fallback to name,tail");
        check("name,tail".equals(AppSettings.normalizeTtsFields("unknown,invalid")), "Invalid TTS fields fallback to name,tail");
        check("pos,name,tail,area".equals(AppSettings.normalizeTtsFields("area, tail, name, tail, pos, bogus")), "Canonical TTS field order and dedup");
        check(AppSettings.normalizeTtsTailLen(3) == 4, "TTS tail len floor is 4");
        check(AppSettings.normalizeTtsTailLen(5) == 5, "TTS tail len keeps 5");
        check(AppSettings.normalizeTtsTailLen(8) == 6, "TTS tail len ceiling is 6");

        System.out.println("V300UpdateCheckerTest PASSED (" + checks + " checks)");
    }
}
