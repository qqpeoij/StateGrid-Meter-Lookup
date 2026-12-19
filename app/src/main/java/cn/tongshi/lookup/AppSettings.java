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
                .putInt(KEY_SKIPPED_UPDATE_CODE, 0)
                .apply();
        return toJson(context);
    }
}
