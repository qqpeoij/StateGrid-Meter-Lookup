package cn.tongshi.lookup.core.repo;

import cn.tongshi.lookup.metercheck.AssetNoRules;

import java.util.Locale;

/**
 * Pure-Java data hygiene helper for State Grid meter spreadsheets & OCR exports.
 * Filters placeholder box asset strings (e.g. "#N/A") and infers SINGLE/THREE phase
 * from voltage-level columns (e.g. "交流220V" -> SINGLE, "交流380V"/"10kV" -> THREE).
 */
public final class BoxAssetSanitizer {
    private BoxAssetSanitizer() {}

    public static boolean isPlaceholder(String raw) {
        if (raw == null) return true;
        String t = raw.trim();
        if (t.isEmpty()) return true;
        String u = t.toUpperCase(Locale.ROOT);
        return "#N/A".equals(u)
                || "N/A".equals(u)
                || "NA".equals(u)
                || "NULL".equals(u)
                || "NONE".equals(u)
                || "-".equals(u)
                || "--".equals(u)
                || "—".equals(u)
                || "/".equals(u)
                || "无".equals(t)
                || "空".equals(t)
                || "暂无".equals(t)
                || "未填".equals(t)
                || "0".equals(u);
    }

    /**
     * Checks whether a spreadsheet cell value is empty or a placeholder (e.g. "#N/A", "N/A", "-").
     * Unlike {@link #isPlaceholder(String)}, does NOT treat numeric "0" as a placeholder.
     */
    public static boolean isCellPlaceholder(String raw) {
        if (raw == null) return true;
        String t = raw.trim();
        if (t.isEmpty()) return true;
        String u = t.toUpperCase(Locale.ROOT);
        return "#N/A".equals(u)
                || "N/A".equals(u)
                || "NA".equals(u)
                || "NULL".equals(u)
                || "NONE".equals(u)
                || "-".equals(u)
                || "--".equals(u)
                || "—".equals(u)
                || "/".equals(u)
                || "无".equals(t)
                || "空".equals(t)
                || "暂无".equals(t)
                || "未填".equals(t);
    }

    /** Returns trimmed cell value, or "" if empty or a spreadsheet placeholder like "#N/A". */
    public static String cleanCell(String raw) {
        if (isCellPlaceholder(raw)) return "";
        return raw.trim();
    }

    /** Returns trimmed box asset number, or "" if it is empty or a spreadsheet placeholder like "#N/A". */
    public static String cleanBoxAsset(String raw) {
        if (isPlaceholder(raw)) return "";
        return raw.trim();
    }

    /** Infers meter phase ("SINGLE", "THREE", or "") from a voltage level value like "交流220V" or "380V". */
    public static String inferPhaseFromVoltage(String voltage) {
        if (voltage == null) return "";
        String s = voltage.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        if (s.isEmpty() || isPlaceholder(s)) return "";
        if (s.contains("380V") || s.contains("0.38KV") || s.contains("10KV")
                || s.contains("35KV") || s.contains("110KV") || s.contains("6KV")
                || s.contains("三相")) {
            return "THREE";
        }
        if (s.contains("220V") || s.contains("0.22KV") || s.contains("单相")) {
            return "SINGLE";
        }
        return "";
    }

    /**
     * Resolves meter phase using explicit phase/type/model columns first,
     * falling back cleanly to voltage level (220V -> SINGLE, 380V/10kV -> THREE).
     */
    public static String resolveMeterPhase(String phaseVal, String typeVal, String modelVal, String voltageVal) {
        String p = AssetNoRules.parseMeterPhase(phaseVal);
        if (!p.isEmpty()) return p;
        p = AssetNoRules.parseMeterPhase(typeVal);
        if (!p.isEmpty()) return p;
        p = AssetNoRules.parseMeterPhase(modelVal);
        if (!p.isEmpty()) return p;
        return inferPhaseFromVoltage(voltageVal);
    }
}
