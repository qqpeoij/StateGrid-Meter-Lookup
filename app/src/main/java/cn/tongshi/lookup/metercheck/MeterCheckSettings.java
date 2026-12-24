package cn.tongshi.lookup.metercheck;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Local-only app preferences stored strictly inside device SharedPreferences. */
public final class MeterCheckSettings {
    private static final String PREF = "metercheck_prefs";
    private static final String KEY_TTS = "tts_enabled";
    private static final String KEY_SOUND = "sound_enabled";
    private static final String KEY_VIBRATE = "vibrate_enabled";
    private static final String KEY_COOLDOWN = "scan_cooldown_ms";
    private static final String KEY_FUZZY_DIST = "fuzzy_distance";
    private static final String KEY_LOW_CONF = "low_conf_thresh";
    private static final String KEY_TAGS = "custom_tags";
    private static final String KEY_LAST_BANDS = "last_ocr_bands";
    private static final String KEY_CLOUD_ENABLED = "cloud_ocr_enabled";
    private static final String KEY_BAIDU_AK = "baidu_api_key";
    private static final String KEY_BAIDU_SK = "baidu_secret_key";
    private static final String KEY_CLOUD_AUTO_REVIEW = "cloud_auto_review";
    private static final String KEY_CLOUD_FULL_MODE = "cloud_full_page_mode";
    private static final String KEY_OCR_ENGINE_MODE = "ocr_engine_mode"; // "local", "cloud", "table"
    private static final String KEY_AUTO_PHOTO = "auto_scan_photo";
    private static final String KEY_AUTO_GPS = "auto_scan_gps";
    private static final String KEY_DOUBLE_FRAME = "double_frame_consensus";
    private static final String KEY_PREFIX_ENABLED = "prefix_filter_enabled";
    private static final String KEY_GLOBAL_PREFIXES = "global_asset_prefixes";
    private static final String KEY_TTS_FIELDS = "tts_fields_order";
    private static final String KEY_TTS_CUSTOM_COL = "tts_custom_col";
    private static final String KEY_SHOW_JUMP_PILL = "show_jump_pill";
    public static final String DEFAULT_TTS_FIELDS = "name,phase,pv";

    public static final List<String> DEFAULT_TAGS = Arrays.asList(
            "疑似串台区",
            "新换未入账",
            "拆表未归档",
            "表位空",
            "条码破损手录",
            "找不到/进不去",
            "表箱锁死"
    );

    private MeterCheckSettings() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static boolean isTtsEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_TTS, true); }
    public static void setTtsEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_TTS, v).apply(); }

    public static boolean isSoundEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_SOUND, true); }
    public static void setSoundEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_SOUND, v).apply(); }

    public static boolean isVibrateEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_VIBRATE, true); }
    public static void setVibrateEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_VIBRATE, v).apply(); }

    public static int getCooldownMs(Context ctx) { return prefs(ctx).getInt(KEY_COOLDOWN, 2000); }
    public static void setCooldownMs(Context ctx, int v) {
        prefs(ctx).edit().putInt(KEY_COOLDOWN, Math.max(500, Math.min(8000, v))).apply();
    }

    public static int getFuzzyDistance(Context ctx) { return prefs(ctx).getInt(KEY_FUZZY_DIST, 2); }
    public static void setFuzzyDistance(Context ctx, int v) {
        prefs(ctx).edit().putInt(KEY_FUZZY_DIST, Math.max(0, Math.min(3, v))).apply();
    }

    public static float getLowConfThreshold(Context ctx) { return prefs(ctx).getFloat(KEY_LOW_CONF, 0.85f); }
    public static void setLowConfThreshold(Context ctx, float v) {
        prefs(ctx).edit().putFloat(KEY_LOW_CONF, Math.max(0.50f, Math.min(0.98f, v))).apply();
    }

    public static List<String> getTags(Context ctx) {
        String raw = prefs(ctx).getString(KEY_TAGS, "");
        if (raw == null || raw.trim().isEmpty()) return new ArrayList<>(DEFAULT_TAGS);
        try {
            JSONArray arr = new JSONArray(raw);
            List<String> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                String t = arr.optString(i, "").trim();
                if (!t.isEmpty() && !out.contains(t)) out.add(t);
            }
            return out.isEmpty() ? new ArrayList<>(DEFAULT_TAGS) : out;
        } catch (Exception e) {
            return new ArrayList<>(DEFAULT_TAGS);
        }
    }

    public static void setTags(Context ctx, List<String> tags) {
        JSONArray arr = new JSONArray();
        if (tags != null) {
            for (String t : tags) {
                String s = t == null ? "" : t.trim();
                if (!s.isEmpty()) arr.put(s);
            }
        }
        prefs(ctx).edit().putString(KEY_TAGS, arr.toString()).apply();
    }

    public static void resetTags(Context ctx) {
        prefs(ctx).edit().remove(KEY_TAGS).apply();
    }

    public static String getLastOcrBands(Context ctx) { return prefs(ctx).getString(KEY_LAST_BANDS, ""); }
    public static void setLastOcrBands(Context ctx, String json) { prefs(ctx).edit().putString(KEY_LAST_BANDS, json == null ? "" : json).apply(); }

    public static boolean isCloudOcrEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_CLOUD_ENABLED, false); }
    public static void setCloudOcrEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_CLOUD_ENABLED, v).apply(); }

    public static boolean isCloudAutoReview(Context ctx) { return prefs(ctx).getBoolean(KEY_CLOUD_AUTO_REVIEW, true); }
    public static void setCloudAutoReview(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_CLOUD_AUTO_REVIEW, v).apply(); }

    public static boolean isCloudFullMode(Context ctx) { return !"local".equals(getOcrEngineMode(ctx)); }
    public static void setCloudFullMode(Context ctx, boolean v) { setOcrEngineMode(ctx, v ? "cloud" : "local"); }

    public static String getOcrEngineMode(Context ctx) {
        String m = prefs(ctx).getString(KEY_OCR_ENGINE_MODE, "");
        if ("local".equals(m) || "cloud".equals(m) || "table".equals(m)) return m;
        return prefs(ctx).getBoolean(KEY_CLOUD_FULL_MODE, false) ? "cloud" : "local";
    }

    public static void setOcrEngineMode(Context ctx, String mode) {
        String norm = ("table".equals(mode) || "cloud".equals(mode)) ? mode : "local";
        prefs(ctx).edit()
                .putString(KEY_OCR_ENGINE_MODE, norm)
                .putBoolean(KEY_CLOUD_FULL_MODE, !"local".equals(norm))
                .apply();
    }

    public static String getBaiduApiKey(Context ctx) { return prefs(ctx).getString(KEY_BAIDU_AK, "").trim(); }
    public static void setBaiduApiKey(Context ctx, String v) { prefs(ctx).edit().putString(KEY_BAIDU_AK, v == null ? "" : v.trim()).apply(); }

    public static String getBaiduSecretKey(Context ctx) { return prefs(ctx).getString(KEY_BAIDU_SK, "").trim(); }
    public static void setBaiduSecretKey(Context ctx, String v) { prefs(ctx).edit().putString(KEY_BAIDU_SK, v == null ? "" : v.trim()).apply(); }

    public static boolean isCloudReady(Context ctx) {
        return isCloudOcrEnabled(ctx) && !getBaiduApiKey(ctx).isEmpty() && !getBaiduSecretKey(ctx).isEmpty();
    }

    // ---- v3.7.0 Field Scanning Upgrades ----

    public static boolean isAutoPhotoEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_AUTO_PHOTO, true); }
    public static void setAutoPhotoEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_AUTO_PHOTO, v).apply(); }

    public static boolean isAutoGpsEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_AUTO_GPS, true); }
    public static void setAutoGpsEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_AUTO_GPS, v).apply(); }

    public static boolean isDoubleFrameEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_DOUBLE_FRAME, true); }
    public static void setDoubleFrameEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_DOUBLE_FRAME, v).apply(); }

    public static boolean isPrefixEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_PREFIX_ENABLED, false); }
    public static void setPrefixEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_PREFIX_ENABLED, v).apply(); }

    public static String getGlobalPrefixes(Context ctx) { return prefs(ctx).getString(KEY_GLOBAL_PREFIXES, "").trim(); }
    public static void setGlobalPrefixes(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_GLOBAL_PREFIXES, v == null ? "" : v.trim()).apply();
    }

    public static String getTtsFields(Context ctx) {
        String s = prefs(ctx).getString(KEY_TTS_FIELDS, DEFAULT_TTS_FIELDS);
        return s == null ? DEFAULT_TTS_FIELDS : s.trim();
    }
    public static void setTtsFields(Context ctx, String csv) {
        prefs(ctx).edit().putString(KEY_TTS_FIELDS, csv == null ? "" : csv.trim()).apply();
    }

    public static String getTtsCustomCol(Context ctx) { return prefs(ctx).getString(KEY_TTS_CUSTOM_COL, "").trim(); }
    public static void setTtsCustomCol(Context ctx, String col) {
        prefs(ctx).edit().putString(KEY_TTS_CUSTOM_COL, col == null ? "" : col.trim()).apply();
    }

    public static boolean isShowJumpPill(Context ctx) { return prefs(ctx).getBoolean(KEY_SHOW_JUMP_PILL, true); }
    public static void setShowJumpPill(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_SHOW_JUMP_PILL, v).apply(); }

    /**
     * Checks whether a decoded asset number matches any comma/space/semicolon-separated prefix.
     * Empty prefix list always returns true (filter disabled).
     */
    public static boolean matchesPrefixList(String prefixesCsv, String code) {
        if (prefixesCsv == null || prefixesCsv.trim().isEmpty()) return true;
        if (code == null || code.isEmpty()) return false;
        String[] parts = prefixesCsv.split("[,，;；\\s]+");
        int validParts = 0;
        for (String p : parts) {
            String clean = p.replaceAll("\\D", "");
            if (clean.isEmpty()) continue;
            validParts++;
            if (code.startsWith(clean)) return true;
        }
        return validParts == 0;
    }

    /** Composes custom TTS broadcast text from user-ordered fields (e.g., "朱西红，单相表"). */
    public static String buildTtsSpeech(Context ctx, org.json.JSONObject meter) {
        if (meter == null) return "匹配成功";
        String fieldsCsv = getTtsFields(ctx);
        String customCol = getTtsCustomCol(ctx);
        if (fieldsCsv.isEmpty()) return "匹配成功";
        String[] keys = fieldsCsv.split(",");
        StringBuilder sb = new StringBuilder();
        String phase = meter.optString("meterPhase", "");
        boolean isPv = meter.optBoolean("isPv", false);
        org.json.JSONObject extra = null;
        String extraRaw = meter.optString("extraJson", "");
        if (!extraRaw.isEmpty() && !"{}".equals(extraRaw)) {
            try { extra = new org.json.JSONObject(extraRaw); } catch (Exception ignored) {}
        }
        for (String rawK : keys) {
            String k = rawK == null ? "" : rawK.trim();
            String part = "";
            if ("name".equals(k)) {
                part = meter.optString("customerName", "").trim();
            } else if ("phase".equals(k)) {
                if ("SINGLE".equals(phase)) part = "单相表";
                else if ("THREE".equals(phase)) part = "三相表";
            } else if ("pv".equals(k)) {
                if (isPv) part = "光伏";
            } else if ("tail4".equals(k)) {
                String a = meter.optString("assetNo", "");
                if (a.length() >= 4) part = "尾号" + a.substring(a.length() - 4);
            } else if ("address".equals(k)) {
                part = meter.optString("address", "").trim();
            } else if ("box".equals(k)) {
                String b = meter.optString("boxAssetNo", "").trim();
                if (!b.isEmpty()) part = "表箱" + (b.length() > 4 ? b.substring(b.length() - 4) : b);
            } else if ("custom".equals(k) && !customCol.isEmpty() && extra != null) {
                part = extra.optString(customCol, "").trim();
            } else if (k.startsWith("extra:") && extra != null) {
                part = extra.optString(k.substring(6), "").trim();
            }
            if (!part.isEmpty()) {
                if (sb.length() > 0) sb.append("，");
                sb.append(part);
            }
        }
        return sb.length() > 0 ? sb.toString() : "匹配成功";
    }

    /** Serializes tool settings for encrypted team bundle sharing; cloud OCR keys are strictly opt-in. */
    public static org.json.JSONObject toBundleJson(Context ctx, boolean includeCloudKeys) throws org.json.JSONException {
        org.json.JSONObject obj = new org.json.JSONObject();
        obj.put("ttsEnabled", isTtsEnabled(ctx));
        obj.put("soundEnabled", isSoundEnabled(ctx));
        obj.put("vibrateEnabled", isVibrateEnabled(ctx));
        obj.put("cooldownMs", getCooldownMs(ctx));
        obj.put("fuzzyDistance", getFuzzyDistance(ctx));
        obj.put("lowConfThreshold", (double) getLowConfThreshold(ctx));
        obj.put("tags", new JSONArray(getTags(ctx)));
        obj.put("cloudAutoReview", isCloudAutoReview(ctx));
        obj.put("ocrEngineMode", getOcrEngineMode(ctx));
        obj.put("autoPhoto", isAutoPhotoEnabled(ctx));
        obj.put("autoGps", isAutoGpsEnabled(ctx));
        obj.put("doubleFrame", isDoubleFrameEnabled(ctx));
        obj.put("prefixEnabled", isPrefixEnabled(ctx));
        obj.put("globalPrefixes", getGlobalPrefixes(ctx));
        obj.put("ttsFields", getTtsFields(ctx));
        obj.put("ttsCustomCol", getTtsCustomCol(ctx));
        obj.put("showJumpPill", isShowJumpPill(ctx));
        String ak = includeCloudKeys ? getBaiduApiKey(ctx) : "";
        String sk = includeCloudKeys ? getBaiduSecretKey(ctx) : "";
        boolean hasKeys = includeCloudKeys && !ak.isEmpty() && !sk.isEmpty();
        obj.put("cloudKeysIncluded", hasKeys);
        if (hasKeys) {
            obj.put("cloudOcrEnabled", isCloudOcrEnabled(ctx));
            obj.put("baiduApiKey", ak);
            obj.put("baiduSecretKey", sk);
        }
        return obj;
    }

    /** Applies tool settings from an encrypted team bundle; returns true if cloud OCR keys were imported. */
    public static boolean applyBundleJson(Context ctx, org.json.JSONObject obj) {
        if (obj == null) return false;
        if (obj.has("ttsEnabled")) setTtsEnabled(ctx, obj.optBoolean("ttsEnabled", true));
        if (obj.has("soundEnabled")) setSoundEnabled(ctx, obj.optBoolean("soundEnabled", true));
        if (obj.has("vibrateEnabled")) setVibrateEnabled(ctx, obj.optBoolean("vibrateEnabled", true));
        if (obj.has("cooldownMs")) setCooldownMs(ctx, obj.optInt("cooldownMs", 2000));
        if (obj.has("fuzzyDistance")) setFuzzyDistance(ctx, obj.optInt("fuzzyDistance", 2));
        if (obj.has("lowConfThreshold")) setLowConfThreshold(ctx, (float) obj.optDouble("lowConfThreshold", 0.85));
        JSONArray tags = obj.optJSONArray("tags");
        if (tags != null && tags.length() > 0) {
            List<String> list = new ArrayList<>();
            for (int i = 0; i < tags.length(); i++) {
                String t = tags.optString(i, "").trim();
                if (!t.isEmpty() && !list.contains(t)) list.add(t);
            }
            if (!list.isEmpty()) setTags(ctx, list);
        }
        if (obj.has("cloudAutoReview")) setCloudAutoReview(ctx, obj.optBoolean("cloudAutoReview", true));
        if (obj.has("ocrEngineMode")) setOcrEngineMode(ctx, obj.optString("ocrEngineMode", "local"));
        if (obj.has("autoPhoto")) setAutoPhotoEnabled(ctx, obj.optBoolean("autoPhoto", true));
        if (obj.has("autoGps")) setAutoGpsEnabled(ctx, obj.optBoolean("autoGps", true));
        if (obj.has("doubleFrame")) setDoubleFrameEnabled(ctx, obj.optBoolean("doubleFrame", true));
        if (obj.has("prefixEnabled")) setPrefixEnabled(ctx, obj.optBoolean("prefixEnabled", false));
        if (obj.has("globalPrefixes")) setGlobalPrefixes(ctx, obj.optString("globalPrefixes", ""));
        if (obj.has("ttsFields")) setTtsFields(ctx, obj.optString("ttsFields", DEFAULT_TTS_FIELDS));
        if (obj.has("ttsCustomCol")) setTtsCustomCol(ctx, obj.optString("ttsCustomCol", ""));
        if (obj.has("showJumpPill")) setShowJumpPill(ctx, obj.optBoolean("showJumpPill", true));
        if (obj.optBoolean("cloudKeysIncluded", false)) {
            String ak = obj.optString("baiduApiKey", "").trim();
            String sk = obj.optString("baiduSecretKey", "").trim();
            if (!ak.isEmpty() && !sk.isEmpty()) {
                setBaiduApiKey(ctx, ak);
                setBaiduSecretKey(ctx, sk);
                setCloudOcrEnabled(ctx, obj.optBoolean("cloudOcrEnabled", true));
                return true;
            }
        }
        return false;
    }
}
