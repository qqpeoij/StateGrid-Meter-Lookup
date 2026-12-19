package cn.tongshi.lookup;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Optional BYOK (Bring Your Own Key) AMap Web Service REST client.
 * Zero SDK bloat; strictly sends ONLY coordinates or public addresses — NEVER customer PII.
 */
public final class AmapService {
    private static final int TIMEOUT_MS = 5000;
    private static final int MAX_JSON_BYTES = 128 * 1024;
    private static final int MAX_IMG_BYTES = 512 * 1024;

    public static final class GeoPoint {
        public final double gcjLat;
        public final double gcjLng;
        public final String formattedAddress;

        public GeoPoint(double gcjLat, double gcjLng, String formattedAddress) {
            this.gcjLat = gcjLat;
            this.gcjLng = gcjLng;
            this.formattedAddress = formattedAddress == null ? "" : formattedAddress;
        }
    }

    private AmapService() {}

    public static boolean isValidKeyFormat(String key) {
        if (key == null) return false;
        String t = key.trim();
        return t.matches("^[A-Za-z0-9]{16,64}$");
    }

    /** Reverse geocode GCJ-02 (lat, lng) into a concise village + nearby landmark (no province/city/county/township). */
    public static String reverseGeocode(String apiKey, double gcjLat, double gcjLng) throws IOException, JSONException {
        if (!isValidKeyFormat(apiKey)) return "";
        String loc = String.format(Locale.ROOT, "%.6f,%.6f", gcjLng, gcjLat);
        String url = "https://restapi.amap.com/v3/geocode/regeo?key=" + enc(apiKey.trim())
                + "&location=" + enc(loc) + "&extensions=all&radius=200&output=JSON";
        return parseReverseGeocode(fetchText(url));
    }

    public static String parseReverseGeocode(String jsonText) throws JSONException {
        JSONObject obj = new JSONObject(jsonText);
        if (!"1".equals(obj.optString("status"))) return "";
        JSONObject regeo = obj.optJSONObject("regeocode");
        if (regeo == null) return "";
        String formatted = regeo.optString("formatted_address", "").trim();
        if ("[]".equals(formatted)) formatted = "";

        JSONObject comp = regeo.optJSONObject("addressComponent");
        String shortAddr = stripAdminPrefix(formatted, comp);

        if (shortAddr.isEmpty() && comp != null) {
            StringBuilder fb = new StringBuilder();
            JSONObject nb = comp.optJSONObject("neighborhood");
            if (nb != null) {
                String nName = cleanJsonString(nb.optString("name", ""));
                if (!nName.isEmpty()) fb.append(nName);
            }
            JSONObject sn = comp.optJSONObject("streetNumber");
            if (sn != null) {
                String st = cleanJsonString(sn.optString("street", ""));
                String num = cleanJsonString(sn.optString("number", ""));
                if (!st.isEmpty()) fb.append(st);
                if (!num.isEmpty()) fb.append(num);
            }
            shortAddr = fb.toString().trim();
        }

        String poiName = "";
        JSONArray pois = regeo.optJSONArray("pois");
        if (pois != null && pois.length() > 0) {
            JSONObject first = pois.optJSONObject(0);
            if (first != null) poiName = cleanJsonString(first.optString("name", ""));
        }

        if (shortAddr.isEmpty() && poiName.isEmpty()) return "";
        if (!poiName.isEmpty() && !shortAddr.contains(poiName)) {
            if (shortAddr.isEmpty()) return poiName.endsWith("附近") ? poiName : poiName + "附近";
            String combined = shortAddr + " " + poiName;
            return combined.endsWith("附近") ? combined : combined + "附近";
        }
        return shortAddr.endsWith("附近") ? shortAddr : shortAddr + "附近";
    }

    private static String stripAdminPrefix(String formatted, JSONObject comp) {
        String s = formatted == null ? "" : formatted.trim();
        if (comp != null && !s.isEmpty()) {
            String[] keys = {"province", "city", "district", "township"};
            for (String k : keys) {
                String part = cleanJsonString(comp.optString(k, ""));
                if (!part.isEmpty() && s.startsWith(part)) {
                    s = s.substring(part.length()).trim();
                }
            }
        }
        // Fallback regex strip for any remaining province/city/county/township prefix
        if (!s.isEmpty()) {
            String stripped = s.replaceFirst("^.*?(省|自治区|特别行政区|市|自治州|地区|县|区|旗|镇|乡|街道)", "");
            if (!stripped.trim().isEmpty()) {
                // Keep stripping sequentially until no admin unit prefix remains
                String prev;
                do {
                    prev = s;
                    String next = s.replaceFirst("^[^村屯庄社区路街巷号]{1,8}(省|自治区|特别行政区|市|县|区|旗|镇|乡|街道)", "").trim();
                    if (!next.isEmpty() && !next.equals(s)) s = next;
                } while (!s.equals(prev));
            }
        }
        return s.trim();
    }

    private static String cleanJsonString(String v) {
        if (v == null) return "";
        String t = v.trim();
        return "[]".equals(t) ? "" : t;
    }

    /** Forward geocode a public address/village name into GCJ-02 coordinates. */
    public static GeoPoint geocodeAddress(String apiKey, String address) throws IOException, JSONException {
        if (!isValidKeyFormat(apiKey) || address == null || address.trim().isEmpty()) return null;
        String url = "https://restapi.amap.com/v3/geocode/geo?key=" + enc(apiKey.trim())
                + "&address=" + enc(address.trim()) + "&output=JSON";
        return parseGeocodeAddress(fetchText(url));
    }

    public static GeoPoint parseGeocodeAddress(String jsonText) throws JSONException {
        JSONObject obj = new JSONObject(jsonText);
        if (!"1".equals(obj.optString("status"))) return null;
        JSONArray list = obj.optJSONArray("geocodes");
        if (list == null || list.length() == 0) return null;
        JSONObject first = list.optJSONObject(0);
        if (first == null) return null;
        String loc = first.optString("location", "").trim();
        String[] parts = loc.split(",");
        if (parts.length != 2) return null;
        double lng = Double.parseDouble(parts[0].trim());
        double lat = Double.parseDouble(parts[1].trim());
        return new GeoPoint(lat, lng, first.optString("formatted_address", "").trim());
    }

    /** Tests user-provided AMap Web Service Key using a public fixed landmark (zero user data). */
    public static JSONObject testKey(String apiKey) throws JSONException {
        if (!isValidKeyFormat(apiKey)) {
            return new JSONObject().put("ok", false).put("message", "Key 格式无效（应为 16-64 位字母数字，请选择高德“Web服务”类型 Key）");
        }
        try {
            String url = "https://restapi.amap.com/v3/geocode/regeo?key=" + enc(apiKey.trim())
                    + "&location=116.397428,39.90923&extensions=base&output=JSON";
            JSONObject obj = new JSONObject(fetchText(url));
            if ("1".equals(obj.optString("status"))) {
                return new JSONObject().put("ok", true).put("message", "高德 Web 服务 Key 验证通过，已解锁中文地标、精准地理编码与表箱小地图！");
            }
            String info = obj.optString("info", "验证失败");
            return new JSONObject().put("ok", false).put("message", "高德返回错误：" + info + "（请确认创建的是“Web服务”类型 Key）");
        } catch (Exception e) {
            return new JSONObject().put("ok", false).put("message", "网络请求失败：" + (e.getMessage() == null ? "请检查网络" : e.getMessage()));
        }
    }

    /** Fetches a static PNG map image centered on GCJ-02 coordinates for offline-safe WebView display. */
    public static byte[] fetchStaticMapPng(String apiKey, double gcjLat, double gcjLng) throws IOException {
        if (!isValidKeyFormat(apiKey)) throw new IOException("未配置高德 Key");
        String loc = String.format(Locale.ROOT, "%.6f,%.6f", gcjLng, gcjLat);
        String url = "https://restapi.amap.com/v3/staticmap?key=" + enc(apiKey.trim())
                + "&location=" + enc(loc) + "&zoom=16&size=440*210&scale=2&markers=mid,0x167463,B:" + enc(loc);
        return fetchBytes(url, MAX_IMG_BYTES);
    }

    private static String fetchText(String urlStr) throws IOException {
        return new String(fetchBytes(urlStr, MAX_JSON_BYTES), StandardCharsets.UTF_8);
    }

    private static byte[] fetchBytes(String urlStr, int maxBytes) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setUseCaches(false);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int total = 0, n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > maxBytes) throw new IOException("响应内容超出限制");
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String enc(String s) throws IOException {
        return URLEncoder.encode(s, "UTF-8");
    }
}
