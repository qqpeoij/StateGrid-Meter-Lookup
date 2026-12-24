package cn.tongshi.lookup.core.config;

import android.content.Context;

import cn.tongshi.lookup.AppSettings;
import cn.tongshi.lookup.metercheck.MeterCheckSettings;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Formal 3-tier settings registry introduced in v4.0.0.
 * Classifies every configuration namespace by sensitivity so team bundle sharing,
 * backups, and future mini-tools obey explicit safety rules.
 */
public final class SettingsRegistry {
    public static final int SCHEMA_VERSION = 4;

    public enum Tier {
        PUBLIC,          // Appearance, TTS order, prefix rules (safe to share by default)
        TEAM_SHARED,     // WebDAV directory, shared box tags (encrypted team bundle only)
        PERSONAL_SECRET  // Baidu OCR AK/SK, AMap key, App Lock PIN (opt-in only, never in QR)
    }

    private SettingsRegistry() {}

    public static JSONObject describeSchema(Context ctx) throws JSONException {
        JSONArray namespaces = new JSONArray()
                .put(new JSONObject()
                        .put("id", "lookup_prefs")
                        .put("label", "主程序与外观偏好")
                        .put("tier", Tier.PUBLIC.name())
                        .put("hasSecrets", AppSettings.isWebDavConfigured(ctx) || !AppSettings.amapWebKey(ctx).isEmpty()))
                .put(new JSONObject()
                        .put("id", "metercheck_prefs")
                        .put("label", "台区核表与识别偏好")
                        .put("tier", Tier.PUBLIC.name())
                        .put("hasSecrets", !MeterCheckSettings.getBaiduApiKey(ctx).isEmpty()));
        return new JSONObject()
                .put("schemaVersion", SCHEMA_VERSION)
                .put("namespaces", namespaces)
                .put("tiers", new JSONArray()
                        .put(Tier.PUBLIC.name())
                        .put(Tier.TEAM_SHARED.name())
                        .put(Tier.PERSONAL_SECRET.name()));
    }
}
