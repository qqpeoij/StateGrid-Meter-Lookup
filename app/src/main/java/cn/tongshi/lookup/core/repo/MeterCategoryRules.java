package cn.tongshi.lookup.core.repo;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Strict column-scoped auto-tagging rule engine (v4.2.0).
 * Reads ONLY designated semantic columns so line names ("10kV2铜工线") and rural
 * addresses ("广阜村委会190号") NEVER trigger false positives.
 *
 * Column mapping:
 *  - voltage level (`交流220V` / `交流380V`): literal value from `电压等级` / `供电电压` / `计量电压`
 *  - PV (`pv`): `是否光伏`/`分布式电源`/`光伏容量`/`电源类型` OR `用电类型`/`用户分类`/`行业分类`
 *  - EV (`ev`): `是否充电桩`/`充电桩容量`/`充电设施` OR `用电类型`/`用户分类`/`行业分类`
 *  - Irrigation (`irrig`), Shop (`shop`), Public (`pub`): strictly `行业分类`/`用电类型`/`用户分类`
 */
public final class MeterCategoryRules {
    public static final String TAG_PV = "pv";
    public static final String TAG_EV = "ev";
    public static final String TAG_IRRIG = "irrig";
    public static final String TAG_SHOP = "shop";
    public static final String TAG_PUB = "pub";

    private static final Pattern POSITIVE_KW_NUM = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)");

    private static final String[] PV_HEADERS = {
            "是否光伏", "分布式电源", "光伏容量", "电源类型", "光伏", "分布式", "并网", "光储"
    };
    private static final String[] PV_KEYWORDS = {
            "光伏", "分布式电源", "分布式发电", "并网发电", "余电上网", "自发自用", "光储", "发电户", "双向表"
    };
    private static final String[] EV_HEADERS = {
            "是否充电桩", "充电桩容量", "充电桩", "充换电", "充电设施", "汽车充电"
    };
    private static final String[] EV_KEYWORDS = {
            "充电桩", "充换电", "汽车充电", "电动自行车充电", "电动汽车", "充电设施", "新能源充电", "慢充", "快充"
    };
    private static final String[] IRRIG_KEYWORDS = {
            "排灌", "灌溉", "农业排灌", "农灌", "抽水", "井电", "鱼塘", "养殖", "机井", "抗旱"
    };
    private static final String[] SHOP_KEYWORDS = {
            "商业", "工商业", "商铺", "门面", "经营", "宾馆", "餐饮", "饭店", "超市", "零售", "门店"
    };
    private static final String[] PUB_KEYWORDS = {
            "公共", "路灯", "政府", "学校", "卫生室", "办公", "村委", "集体", "广场", "党群"
    };
    private static final String[] GATEWAY_EXACT = {
            "公用配变", "变电站", "分元件", "考核关口", "关口",
            "台区关口", "公变关口", "专变关口", "线路关口", "配变关口", "台区考核", "线路损失电量"
    };
    private static final String[] GATEWAY_SUBSTR = {
            "考核关口", "公用配变", "公变关口", "台区关口", "专变关口",
            "变电站关口", "配变关口", "关口表", "关口计量", "线路损失电量"
    };

    private MeterCategoryRules() {}

    public static String labelOf(String key) {
        if (TAG_PV.equals(key)) return "光伏";
        if (TAG_EV.equals(key)) return "充电桩";
        if (TAG_IRRIG.equals(key)) return "排灌/鱼塘";
        if (TAG_SHOP.equals(key)) return "商铺";
        if (TAG_PUB.equals(key)) return "公共";
        return key == null ? "" : key;
    }

    public static String normalizeTagKey(String raw) {
        if (raw == null) return "";
        String t = raw.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return "";
        if (t.equals(TAG_PV) || t.contains("光伏")) return TAG_PV;
        if (t.equals(TAG_EV) || t.contains("充电")) return TAG_EV;
        if (t.equals(TAG_IRRIG) || t.contains("排灌") || t.contains("鱼塘")) return TAG_IRRIG;
        if (t.equals(TAG_SHOP) || t.contains("商铺") || t.contains("商业")) return TAG_SHOP;
        if (t.equals(TAG_PUB) || t.contains("公共") || t.contains("村委")) return TAG_PUB;
        return t;
    }

    private static String cleanHeader(String h) {
        return h == null ? "" : h.replaceAll("\\s+", "");
    }

    public static boolean isVoltageHeader(String h) {
        String s = cleanHeader(h);
        return s.contains("电压等级") || s.contains("供电电压") || s.contains("计量电压") || s.equals("电压");
    }

    public static boolean isCategoryColumnHeader(String h) {
        String s = cleanHeader(h);
        return s.contains("用电类型") || s.contains("用户分类") || s.contains("行业分类")
                || s.contains("用电类别") || s.contains("用户类型") || s.contains("行业类别");
    }

    public static boolean isGatewayHeader(String h) {
        String s = cleanHeader(h);
        if (s.isEmpty()) return false;
        return s.contains("用户分类") || s.contains("用户类型")
                || s.contains("用电类型") || s.contains("用电类别")
                || s.contains("行业分类") || s.contains("行业类别")
                || s.contains("电价") || s.contains("计量点分类") || s.contains("计量点类型")
                || s.equalsIgnoreCase("custclsname");
    }

    /**
     * Strictly identifies gateway / transformer assessment meter rows (e.g. 公用配变 / 考核关口 / 线路损失电量)
     * by inspecting ONLY designated category headers so real customer names/addresses never false-positive.
     */
    public static boolean isGatewayMeter(String[] headers, String[] values) {
        if (headers == null || values == null) return false;
        int n = Math.min(headers.length, values.length);
        for (int i = 0; i < n; i++) {
            if (!isGatewayHeader(headers[i])) continue;
            String v = values[i] == null ? "" : values[i].trim();
            if (v.isEmpty()) continue;
            for (String ex : GATEWAY_EXACT) {
                if (ex.equals(v)) return true;
            }
            for (String sub : GATEWAY_SUBSTR) {
                if (v.contains(sub)) return true;
            }
        }
        return false;
    }

    private static boolean matchesHeader(String header, String[] keywords, List<String> extraAliases) {
        String h = cleanHeader(header);
        if (h.isEmpty()) return false;
        for (String kw : keywords) {
            if (h.contains(kw)) return true;
        }
        if (extraAliases != null) {
            for (String a : extraAliases) {
                String c = cleanHeader(a);
                if (!c.isEmpty() && h.contains(c)) return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, String[] keywords) {
        if (text == null || text.isEmpty()) return false;
        for (String kw : keywords) {
            if (text.contains(kw)) return true;
        }
        return false;
    }

    /** Distinguishes "是 / 有 / 1 / Y / true / 余电上网 / 5.5kW" from "否 / 无 / 0 / N / #N/A / 空". */
    public static boolean isTruthyFeatureValue(String val) {
        if (val == null) return false;
        String s = val.trim();
        if (s.isEmpty() || BoxAssetSanitizer.isPlaceholder(s)) return false;
        String u = s.toUpperCase(Locale.ROOT);
        if ("否".equals(s) || "无".equals(s) || "非光伏".equals(s) || "不是".equals(s)
                || "未接入".equals(s) || "未安装".equals(s) || "无光伏".equals(s)
                || "N".equals(u) || "NO".equals(u) || "FALSE".equals(u)
                || "0".equals(u) || "0.0".equals(u) || "0.00".equals(u)) {
            return false;
        }
        if ("是".equals(s) || "有".equals(s) || "Y".equals(u) || "YES".equals(u)
                || "TRUE".equals(u) || "1".equals(u) || "已并网".equals(s) || "已接入".equals(s)) {
            return true;
        }
        if (u.matches("^[0-9]+(\\.[0-9]+)?\\s*(KW|KWP|MW|千瓦|瓦)?$")) {
            Matcher m = POSITIVE_KW_NUM.matcher(u);
            if (m.find()) {
                try { return Double.parseDouble(m.group(1)) > 0.0; } catch (Exception ignored) {}
            }
        }
        return !(s.startsWith("否") || s.startsWith("无") || s.startsWith("非") || s.startsWith("未"));
    }

    /** Extracts exact literal voltage value (e.g. "交流220V" or "交流380V") strictly from `电压等级`. */
    public static String extractVoltageLevel(String[] headers, String[] values) {
        if (headers == null || values == null) return "";
        int n = Math.min(headers.length, values.length);
        for (int i = 0; i < n; i++) {
            if (isVoltageHeader(headers[i])) {
                String v = values[i] == null ? "" : values[i].trim();
                if (!v.isEmpty() && !BoxAssetSanitizer.isPlaceholder(v)) return v;
            }
        }
        return "";
    }

    /** Detects strict comma-separated auto tags using ONLY designated semantic columns. */
    public static String detectTagsCsv(String[] headers, String[] values,
                                       List<String> extraPvAliases, List<String> extraEvAliases) {
        Set<String> tags = new LinkedHashSet<>();
        int n = Math.min(headers == null ? 0 : headers.length, values == null ? 0 : values.length);
        for (int i = 0; i < n; i++) {
            String h = headers[i] == null ? "" : headers[i];
            String v = values[i] == null ? "" : values[i].trim();
            if (v.isEmpty() || BoxAssetSanitizer.isPlaceholder(v)) continue;

            // Dedicated marketing-system PV / EV feature columns (reserved hook)
            if (matchesHeader(h, PV_HEADERS, extraPvAliases)) {
                if (isTruthyFeatureValue(v)) tags.add(TAG_PV);
                continue;
            }
            if (matchesHeader(h, EV_HEADERS, extraEvAliases)) {
                if (isTruthyFeatureValue(v)) tags.add(TAG_EV);
                continue;
            }

            // General category columns ONLY: 用电类型 / 用户分类 / 行业分类
            if (isCategoryColumnHeader(h)) {
                if (containsAny(v, PV_KEYWORDS)) tags.add(TAG_PV);
                if (containsAny(v, EV_KEYWORDS)) tags.add(TAG_EV);
                if (containsAny(v, IRRIG_KEYWORDS)) tags.add(TAG_IRRIG);
                if (containsAny(v, SHOP_KEYWORDS)) tags.add(TAG_SHOP);
                if (containsAny(v, PUB_KEYWORDS)) tags.add(TAG_PUB);
            }
        }
        return joinCsv(tags);
    }

    public static String detectTagsCsv(String[] headers, String[] values) {
        return detectTagsCsv(headers, values, null, null);
    }

    public static boolean isEvText(String... texts) {
        if (texts == null) return false;
        for (String t : texts) {
            if (containsAny(t, EV_KEYWORDS)) return true;
        }
        return false;
    }

    public static String mergeTagsCsv(String autoCsv, String manualCsv) {
        Set<String> set = new LinkedHashSet<>();
        addCsv(set, autoCsv);
        addCsv(set, manualCsv);
        return joinCsv(set);
    }

    public static boolean hasTag(String csv, String tagKey) {
        if (csv == null || csv.isEmpty() || tagKey == null || tagKey.isEmpty()) return false;
        String wanted = normalizeTagKey(tagKey);
        for (String p : csv.split(",")) {
            if (wanted.equals(p.trim())) return true;
        }
        return false;
    }

    private static void addCsv(Set<String> target, String csv) {
        if (csv == null || csv.trim().isEmpty()) return;
        for (String p : csv.split(",")) {
            String k = normalizeTagKey(p);
            if (!k.isEmpty()) target.add(k);
        }
    }

    private static String joinCsv(Set<String> set) {
        if (set.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String k : set) {
            if (sb.length() > 0) sb.append(',');
            sb.append(k);
        }
        return sb.toString();
    }

    public static List<String> toList(String csv) {
        List<String> out = new ArrayList<>();
        if (csv == null || csv.trim().isEmpty()) return out;
        for (String p : csv.split(",")) {
            String k = p.trim();
            if (!k.isEmpty() && !out.contains(k)) out.add(k);
        }
        return out;
    }
}
