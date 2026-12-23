package cn.tongshi.lookup;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONException;
import org.json.JSONObject;

/** Shared native scanner feedback preferences accessible from both Settings UI and ScannerActivity. */
public final class AppSettings {
    private static final String PREFS_NAME = "tongshi_settings";
    private static final String LEGACY_SCANNER_PREFS = "ScannerActivity";

    static final String KEY_BEEP = "scan_beep_enabled";
    static final String KEY_SOUND_LOUD = "scan_sound_loud";
    static final String KEY_AUDIO_STREAM = "scan_audio_stream";
    static final String KEY_VIBRATE = "scan_vibrate_enabled";
    static final String KEY_DEFAULT_TORCH = "scan_default_torch";
    static final String KEY_BATCH_COOLDOWN = "scan_batch_cooldown_ms";
    static final String KEY_PRESERVE_BG = "preserve_on_background";
    static final String KEY_CLOSEUP_ZOOM = "scan_closeup_zoom";
    static final String KEY_AUTO_CHECK_UPDATE = "auto_check_update";
    static final String KEY_SKIPPED_UPDATE_CODE = "skipped_update_code";
    static final String KEY_DISMISSED_NOTICE_ID = "dismissed_notice_id";
    static final String KEY_REMOTE_ALIASES = "remote_header_aliases";
    static final String KEY_LATEST_NOTICE = "latest_remote_notice";
    static final String KEY_AMAP_KEY = "amap_web_api_key";
    static final String KEY_SCAN_TTS = "scan_tts_enabled";
    static final String KEY_SCAN_TTS_FIELDS = "scan_tts_fields";
    static final String KEY_SCAN_TTS_TAIL_LEN = "scan_tts_tail_len";
    static final String KEY_AUTO_SCAN_GPS = "auto_scan_gps";
    static final String KEY_WEBDAV_URL = "webdav_url";
    static final String KEY_WEBDAV_USER = "webdav_user";
    static final String KEY_WEBDAV_PASS = "webdav_pass";
    static final String KEY_WEBDAV_KEY = "webdav_sync_key";
    static final String KEY_WEBDAV_AUTO = "webdav_auto_sync";
    static final String KEY_WEBDAV_DEVICE_ID = "webdav_device_id";
    static final String KEY_WEBDAV_LAST_SYNC = "webdav_last_sync_at";
    static final String KEY_WEBDAV_AUTHOR = "webdav_author";
    static final String KEY_WEBDAV_PENDING_UPLOAD = "webdav_pending_upload";
    public static final String DEFAULT_SCAN_TTS_FIELDS = "name,tail";
    private static final String[] TTS_FIELD_ORDER = {"pos", "name", "tail", "account", "area", "issue"};

    private AppSettings() {}

    public static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        SharedPreferences shared = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!shared.getBoolean("migrated_v210", false)) {
            SharedPreferences old = app.getSharedPreferences(LEGACY_SCANNER_PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor editor = shared.edit();
            if (!shared.contains(KEY_BEEP) && old.contains(KEY_BEEP)) {
                editor.putBoolean(KEY_BEEP, old.getBoolean(KEY_BEEP, true));
            }
            editor.putBoolean("migrated_v210", true).apply();
        }
        return shared;
    }

    public static boolean isBeepEnabled(Context context) {
        return prefs(context).getBoolean(KEY_BEEP, true);
    }

    public static void setBeepEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_BEEP, enabled).apply();
    }

    public static boolean isSoundLoud(Context context) {
        return prefs(context).getBoolean(KEY_SOUND_LOUD, true);
    }

    public static String audioStream(Context context) {
        return normalizeAudioStream(prefs(context).getString(KEY_AUDIO_STREAM, "media"));
    }

    public static boolean isAlarmAudio(Context context) {
        return "alarm".equals(audioStream(context));
    }

    public static String normalizeAudioStream(String raw) {
        return "alarm".equalsIgnoreCase(raw == null ? "" : raw.trim()) ? "alarm" : "media";
    }

    /** WebView host must ignore system fontScale (page controls its own size); native screens get a safe cap. */
    public static float clampNativeFontScale(float rawScale, boolean webViewHost) {
        if (Float.isNaN(rawScale) || Float.isInfinite(rawScale) || rawScale <= 0f) rawScale = 1.0f;
        if (webViewHost) return 1.0f;
        return Math.max(0.95f, Math.min(1.12f, rawScale));
    }

    /** Maps the phone's system font scale to the in-app font level recommended on first launch. */
    public static String recommendedFontScale(float systemFontScale) {
        if (Float.isNaN(systemFontScale) || Float.isInfinite(systemFontScale) || systemFontScale <= 0f) return "normal";
        if (systemFontScale >= 1.35f) return "large";
        if (systemFontScale >= 1.15f) return "medium";
        return "normal";
    }

    public static boolean isVibrateEnabled(Context context) {
        return prefs(context).getBoolean(KEY_VIBRATE, true);
    }

    public static boolean isDefaultTorch(Context context) {
        return prefs(context).getBoolean(KEY_DEFAULT_TORCH, false);
    }

    public static int batchCooldownMs(Context context) {
        return normalizeCooldown(prefs(context).getInt(KEY_BATCH_COOLDOWN, 1800));
    }

    public static boolean isPreserveOnBackground(Context context) {
        return prefs(context).getBoolean(KEY_PRESERVE_BG, true);
    }

    public static boolean isCloseupZoom(Context context) {
        return prefs(context).getBoolean(KEY_CLOSEUP_ZOOM, false);
    }

    public static boolean isAutoCheckUpdate(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_CHECK_UPDATE, true);
    }

    public static int skippedUpdateCode(Context context) {
        return prefs(context).getInt(KEY_SKIPPED_UPDATE_CODE, 0);
    }

    public static void setSkippedUpdateCode(Context context, int versionCode) {
        prefs(context).edit().putInt(KEY_SKIPPED_UPDATE_CODE, versionCode).apply();
    }

    public static String dismissedNoticeId(Context context) {
        return prefs(context).getString(KEY_DISMISSED_NOTICE_ID, "");
    }

    public static void setDismissedNoticeId(Context context, String id) {
        prefs(context).edit().putString(KEY_DISMISSED_NOTICE_ID, id == null ? "" : id.trim()).apply();
    }

    public static String remoteHeaderAliases(Context context) {
        return prefs(context).getString(KEY_REMOTE_ALIASES, "");
    }

    public static void setRemoteHeaderAliases(Context context, String json) {
        prefs(context).edit().putString(KEY_REMOTE_ALIASES, json == null ? "" : json.trim()).apply();
    }

    public static String latestRemoteNotice(Context context) {
        return prefs(context).getString(KEY_LATEST_NOTICE, "");
    }

    public static void setLatestRemoteNotice(Context context, String json) {
        prefs(context).edit().putString(KEY_LATEST_NOTICE, json == null ? "" : json.trim()).apply();
    }

    public static String amapWebKey(Context context) {
        return prefs(context).getString(KEY_AMAP_KEY, "").trim();
    }

    public static void setAmapWebKey(Context context, String key) {
        prefs(context).edit().putString(KEY_AMAP_KEY, key == null ? "" : key.trim()).apply();
    }

    public static boolean isScanTtsEnabled(Context context) {
        return prefs(context).getBoolean(KEY_SCAN_TTS, true);
    }

    public static String scanTtsFields(Context context) {
        return normalizeTtsFields(prefs(context).getString(KEY_SCAN_TTS_FIELDS, DEFAULT_SCAN_TTS_FIELDS));
    }

    public static int scanTtsTailLen(Context context) {
        return normalizeTtsTailLen(prefs(context).getInt(KEY_SCAN_TTS_TAIL_LEN, 5));
    }

    /** Normalizes a comma-separated list of TTS fields into canonical order; falls back to name,tail. */
    public static String normalizeTtsFields(String raw) {
        if (raw == null || raw.trim().isEmpty()) return DEFAULT_SCAN_TTS_FIELDS;
        java.util.Set<String> picked = new java.util.HashSet<>();
        for (String part : raw.split(",")) {
            String t = part.trim().toLowerCase(java.util.Locale.ROOT);
            if (!t.isEmpty()) picked.add(t);
        }
        StringBuilder sb = new StringBuilder();
        for (String key : TTS_FIELD_ORDER) {
            if (picked.contains(key)) {
                if (sb.length() > 0) sb.append(',');
                sb.append(key);
            }
        }
        return sb.length() == 0 ? DEFAULT_SCAN_TTS_FIELDS : sb.toString();
    }

    public static int normalizeTtsTailLen(int len) {
        if (len <= 4) return 4;
        if (len >= 6) return 6;
        return 5;
    }

    public static boolean isAutoScanGps(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_SCAN_GPS, true);
    }

    public static String webDavUrl(Context context) {
        return prefs(context).getString(KEY_WEBDAV_URL, "").trim();
    }

    public static String webDavUser(Context context) {
        return prefs(context).getString(KEY_WEBDAV_USER, "").trim();
    }

    public static String webDavPass(Context context) {
        return prefs(context).getString(KEY_WEBDAV_PASS, "").trim();
    }

    public static String webDavSyncKey(Context context) {
        return prefs(context).getString(KEY_WEBDAV_KEY, "").trim();
    }

    public static boolean isWebDavAutoSync(Context context) {
        return prefs(context).getBoolean(KEY_WEBDAV_AUTO, true);
    }

    public static boolean isWebDavConfigured(Context context) {
        return !webDavUrl(context).isEmpty() && !webDavUser(context).isEmpty() && !webDavPass(context).isEmpty();
    }

    public static String webDavDeviceId(Context context) {
        SharedPreferences p = prefs(context);
        String id = p.getString(KEY_WEBDAV_DEVICE_ID, "").trim();
        if (id.isEmpty()) {
            id = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 8).toLowerCase(java.util.Locale.ROOT);
            p.edit().putString(KEY_WEBDAV_DEVICE_ID, id).apply();
        }
        return id;
    }

    public static long webDavLastSyncAt(Context context) {
        return prefs(context).getLong(KEY_WEBDAV_LAST_SYNC, 0L);
    }

    public static void setWebDavLastSyncAt(Context context, long ts) {
        prefs(context).edit().putLong(KEY_WEBDAV_LAST_SYNC, ts).apply();
    }

    public static String webDavAuthor(Context context) {
        String a = prefs(context).getString(KEY_WEBDAV_AUTHOR, "").trim();
        return a.length() > 24 ? a.substring(0, 24) : a;
    }

    public static void setWebDavAuthor(Context context, String author) {
        String clean = author == null ? "" : author.trim();
        if (clean.length() > 24) clean = clean.substring(0, 24);
        prefs(context).edit().putString(KEY_WEBDAV_AUTHOR, clean).apply();
    }

    public static boolean isWebDavPendingUpload(Context context) {
        return prefs(context).getBoolean(KEY_WEBDAV_PENDING_UPLOAD, false);
    }

    public static void setWebDavPendingUpload(Context context, boolean pending) {
        prefs(context).edit().putBoolean(KEY_WEBDAV_PENDING_UPLOAD, pending).apply();
    }

    public static void saveWebDavConfig(Context context, String url, String user, String pass, String syncKey, boolean autoSync) {
        String normUrl = WebDavSync.normalizeWebDavUrl(url);
        if (!normUrl.isEmpty() && !(normUrl.startsWith("https://") || normUrl.startsWith("http://"))) {
            throw new IllegalArgumentException("WebDAV 地址必须以 https:// 或 http:// 开头");
        }
        SharedPreferences p = prefs(context);
        String finalPass = (pass == null || pass.trim().isEmpty()) ? p.getString(KEY_WEBDAV_PASS, "") : pass.trim();
        String finalKey = syncKey == null ? p.getString(KEY_WEBDAV_KEY, "") : syncKey.trim();
        p.edit()
                .putString(KEY_WEBDAV_URL, normUrl)
                .putString(KEY_WEBDAV_USER, user == null ? "" : user.trim())
                .putString(KEY_WEBDAV_PASS, finalPass)
                .putString(KEY_WEBDAV_KEY, finalKey)
                .putBoolean(KEY_WEBDAV_AUTO, autoSync)
                .apply();
    }

    public static void clearWebDavConfig(Context context) {
        prefs(context).edit()
                .remove(KEY_WEBDAV_URL)
                .remove(KEY_WEBDAV_USER)
                .remove(KEY_WEBDAV_PASS)
                .remove(KEY_WEBDAV_KEY)
                .putLong(KEY_WEBDAV_LAST_SYNC, 0L)
                .apply();
    }

    public static int normalizeCooldown(int ms) {
        if (ms <= 1000) return 800;
        if (ms >= 2500) return 3000;
        return 1800;
    }

    public static JSONObject toJson(Context context) throws JSONException {
        SharedPreferences p = prefs(context);
        return new JSONObject()
                .put("scanBeepEnabled", p.getBoolean(KEY_BEEP, true))
                .put("scanSoundLoud", p.getBoolean(KEY_SOUND_LOUD, true))
                .put("scanAudioStream", normalizeAudioStream(p.getString(KEY_AUDIO_STREAM, "media")))
                .put("scanVibrateEnabled", p.getBoolean(KEY_VIBRATE, true))
                .put("scanDefaultTorch", p.getBoolean(KEY_DEFAULT_TORCH, false))
                .put("batchCooldownMs", normalizeCooldown(p.getInt(KEY_BATCH_COOLDOWN, 1800)))
                .put("preserveOnBackground", p.getBoolean(KEY_PRESERVE_BG, true))
                .put("scanCloseupZoom", p.getBoolean(KEY_CLOSEUP_ZOOM, false))
                .put("autoCheckUpdate", p.getBoolean(KEY_AUTO_CHECK_UPDATE, true))
                .put("scanTtsEnabled", p.getBoolean(KEY_SCAN_TTS, true))
                .put("scanTtsFields", normalizeTtsFields(p.getString(KEY_SCAN_TTS_FIELDS, DEFAULT_SCAN_TTS_FIELDS)))
                .put("scanTtsTailLen", normalizeTtsTailLen(p.getInt(KEY_SCAN_TTS_TAIL_LEN, 5)))
                .put("autoScanGps", p.getBoolean(KEY_AUTO_SCAN_GPS, true))
                .put("webDavConfigured", !p.getString(KEY_WEBDAV_URL, "").trim().isEmpty()
                        && !p.getString(KEY_WEBDAV_USER, "").trim().isEmpty()
                        && !p.getString(KEY_WEBDAV_PASS, "").trim().isEmpty())
                .put("webDavUrl", p.getString(KEY_WEBDAV_URL, "").trim())
                .put("webDavUser", p.getString(KEY_WEBDAV_USER, "").trim())
                .put("webDavPassMasked", maskKey(p.getString(KEY_WEBDAV_PASS, "")))
                .put("webDavHasKey", !p.getString(KEY_WEBDAV_KEY, "").trim().isEmpty())
                .put("webDavAutoSync", p.getBoolean(KEY_WEBDAV_AUTO, true))
                .put("webDavLastSyncAt", p.getLong(KEY_WEBDAV_LAST_SYNC, 0L))
                .put("webDavAuthor", webDavAuthor(context))
                .put("webDavPendingUpload", p.getBoolean(KEY_WEBDAV_PENDING_UPLOAD, false))
                .put("webDavDeviceId", webDavDeviceId(context))
                .put("amapKey", p.getString(KEY_AMAP_KEY, "").trim())
                .put("amapKeySet", !p.getString(KEY_AMAP_KEY, "").trim().isEmpty())
                .put("amapKeyMasked", maskKey(p.getString(KEY_AMAP_KEY, "")));
    }

    private static String maskKey(String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.length() <= 8) return t.isEmpty() ? "" : "****";
        return t.substring(0, 4) + "****" + t.substring(t.length() - 4);
    }

    public static JSONObject updateFromJson(Context context, String json) throws JSONException {
        SharedPreferences p = prefs(context);
        SharedPreferences.Editor editor = p.edit();
        JSONObject obj = json == null || json.trim().isEmpty() ? new JSONObject() : new JSONObject(json);
        if (obj.has("scanBeepEnabled")) editor.putBoolean(KEY_BEEP, obj.optBoolean("scanBeepEnabled", true));
        if (obj.has("scanSoundLoud")) editor.putBoolean(KEY_SOUND_LOUD, obj.optBoolean("scanSoundLoud", true));
        if (obj.has("scanAudioStream")) {
            editor.putString(KEY_AUDIO_STREAM, normalizeAudioStream(obj.optString("scanAudioStream", "media")));
        }
        if (obj.has("scanVibrateEnabled")) editor.putBoolean(KEY_VIBRATE, obj.optBoolean("scanVibrateEnabled", true));
        if (obj.has("scanDefaultTorch")) editor.putBoolean(KEY_DEFAULT_TORCH, obj.optBoolean("scanDefaultTorch", false));
        if (obj.has("batchCooldownMs")) {
            editor.putInt(KEY_BATCH_COOLDOWN, normalizeCooldown(obj.optInt("batchCooldownMs", 1800)));
        }
        if (obj.has("preserveOnBackground")) {
            editor.putBoolean(KEY_PRESERVE_BG, obj.optBoolean("preserveOnBackground", true));
        }
        if (obj.has("scanCloseupZoom")) {
            editor.putBoolean(KEY_CLOSEUP_ZOOM, obj.optBoolean("scanCloseupZoom", false));
        }
        if (obj.has("autoCheckUpdate")) {
            editor.putBoolean(KEY_AUTO_CHECK_UPDATE, obj.optBoolean("autoCheckUpdate", true));
        }
        if (obj.has("scanTtsEnabled")) {
            editor.putBoolean(KEY_SCAN_TTS, obj.optBoolean("scanTtsEnabled", true));
        }
        if (obj.has("scanTtsFields")) {
            editor.putString(KEY_SCAN_TTS_FIELDS, normalizeTtsFields(obj.optString("scanTtsFields", DEFAULT_SCAN_TTS_FIELDS)));
        }
        if (obj.has("scanTtsTailLen")) {
            editor.putInt(KEY_SCAN_TTS_TAIL_LEN, normalizeTtsTailLen(obj.optInt("scanTtsTailLen", 5)));
        }
        if (obj.has("autoScanGps")) {
            editor.putBoolean(KEY_AUTO_SCAN_GPS, obj.optBoolean("autoScanGps", true));
        }
        if (obj.has("webDavAutoSync")) {
            editor.putBoolean(KEY_WEBDAV_AUTO, obj.optBoolean("webDavAutoSync", true));
        }
        if (obj.has("webDavAuthor")) {
            String clean = obj.optString("webDavAuthor", "").trim();
            if (clean.length() > 24) clean = clean.substring(0, 24);
            editor.putString(KEY_WEBDAV_AUTHOR, clean);
        }
        editor.apply();
        return toJson(context);
    }

    public static JSONObject resetScanDefaults(Context context) throws JSONException {
        prefs(context).edit()
                .putBoolean(KEY_BEEP, true)
                .putBoolean(KEY_SOUND_LOUD, true)
                .putString(KEY_AUDIO_STREAM, "media")
                .putBoolean(KEY_VIBRATE, true)
                .putBoolean(KEY_DEFAULT_TORCH, false)
                .putInt(KEY_BATCH_COOLDOWN, 1800)
                .putBoolean(KEY_PRESERVE_BG, true)
                .putBoolean(KEY_CLOSEUP_ZOOM, false)
                .putBoolean(KEY_AUTO_CHECK_UPDATE, true)
                .putBoolean(KEY_SCAN_TTS, true)
                .putString(KEY_SCAN_TTS_FIELDS, DEFAULT_SCAN_TTS_FIELDS)
                .putInt(KEY_SCAN_TTS_TAIL_LEN, 5)
                .putBoolean(KEY_AUTO_SCAN_GPS, true)
                .putInt(KEY_SKIPPED_UPDATE_CODE, 0)
                .apply();
        return toJson(context);
    }

    public static boolean isInitialPermPromptDone(Context context) {
        return prefs(context).getBoolean("initial_perm_prompt_done_v1", false);
    }

    public static void setInitialPermPromptDone(Context context, boolean done) {
        prefs(context).edit().putBoolean("initial_perm_prompt_done_v1", done).apply();
    }
}
