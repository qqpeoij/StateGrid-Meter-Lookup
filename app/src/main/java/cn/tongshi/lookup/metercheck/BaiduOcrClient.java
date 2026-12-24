package cn.tongshi.lookup.metercheck;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Minimal pure-Java client for Baidu AI Cloud OCR (accurate_basic + accurate with location).
 * Only talks to https://aip.baidubce.com using user-supplied keys stored locally on device.
 * Enforces >= 580ms request spacing to respect Baidu's default 2 QPS free-tier ceiling.
 */
public final class BaiduOcrClient {
    private static final String TOKEN_URL = "https://aip.baidubce.com/oauth/2.0/token";
    private static final String ACCURATE_BASIC_URL = "https://aip.baidubce.com/rest/2.0/ocr/v1/accurate_basic";
    private static final String ACCURATE_LOC_URL = "https://aip.baidubce.com/rest/2.0/ocr/v1/accurate";
    private static final String TABLE_V2_URL = "https://aip.baidubce.com/rest/2.0/ocr/v1/table";
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 18000;
    private static final long MIN_INTERVAL_MS = 580L;

    private static final Object LOCK = new Object();
    private static String cachedKeyPair = "";
    private static String cachedToken = "";
    private static long tokenExpireAtMs = 0L;
    private static long lastCallAtMs = 0L;

    public static final class LineResult {
        public final String text;
        public final float avgProb;
        public final float minProb;

        public LineResult(String text, float avgProb, float minProb) {
            this.text = text == null ? "" : text;
            this.avgProb = avgProb;
            this.minProb = minProb;
        }
    }

    public static final class CloudException extends IOException {
        public final int errorCode;

        public CloudException(int errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }
    }

    private BaiduOcrClient() {}

    /** Tests API Key + Secret Key by requesting an OAuth token (consumes ZERO OCR quota). */
    public static String testConnection(String apiKey, String secretKey) throws IOException {
        if (isBlank(apiKey) || isBlank(secretKey)) {
            throw new CloudException(-1, "请先填写 API Key 和 Secret Key");
        }
        synchronized (LOCK) {
            cachedToken = "";
            tokenExpireAtMs = 0L;
        }
        String token = getAccessToken(apiKey.trim(), secretKey.trim());
        return token != null && !token.isEmpty() ? "连接成功（未消耗识别次数）" : "未能获取 Token";
    }

    /** Recognizes a cropped asset-number cell via `accurate_basic` (1,000 free/month personal). */
    public static List<LineResult> recognizeAccurateBasic(String apiKey, String secretKey, byte[] jpegBytes) throws IOException {
        JSONObject resp = callOcrApi(ACCURATE_BASIC_URL, apiKey, secretKey, jpegBytes, false);
        List<LineResult> out = new ArrayList<>();
        JSONArray arr = resp.optJSONArray("words_result");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            String w = item.optString("words", "").trim();
            if (w.isEmpty()) continue;
            JSONObject prob = item.optJSONObject("probability");
            float avg = prob == null ? 0.95f : (float) prob.optDouble("average", 0.95);
            float min = prob == null ? avg : (float) prob.optDouble("min", avg);
            out.add(new LineResult(w, avg, min));
        }
        return out;
    }

    public static final class PageResult {
        public final List<TableOcrCluster.OcrCell> cells;
        public final int direction; // -1 undef, 0 normal, 1 90° CCW, 2 180°, 3 270° CCW

        public PageResult(List<TableOcrCluster.OcrCell> cells, int direction) {
            this.cells = cells;
            this.direction = direction;
        }
    }

    /** Recognizes a full A4/screen table image via `accurate` with bounding boxes + detected direction. */
    public static PageResult recognizeAccuratePage(String apiKey, String secretKey, byte[] jpegBytes) throws IOException {
        JSONObject resp = callOcrApi(ACCURATE_LOC_URL, apiKey, secretKey, jpegBytes, true);
        int direction = resp.optInt("direction", 0);
        List<TableOcrCluster.OcrCell> cells = new ArrayList<>();
        JSONArray arr = resp.optJSONArray("words_result");
        if (arr == null) return new PageResult(cells, direction);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            String w = item.optString("words", "").trim();
            JSONObject loc = item.optJSONObject("location");
            if (w.isEmpty() || loc == null) continue;
            float left = (float) loc.optDouble("left", 0);
            float top = (float) loc.optDouble("top", 0);
            float width = (float) loc.optDouble("width", 1);
            float height = (float) loc.optDouble("height", 1);
            JSONObject prob = item.optJSONObject("probability");
            float avg = prob == null ? 0.96f : (float) prob.optDouble("average", 0.96);
            float min = prob == null ? avg : (float) prob.optDouble("min", avg);
            float[] charScores = new float[w.length()];
            float fill = Math.min(avg, min < 0.85f ? min : avg);
            for (int c = 0; c < charScores.length; c++) charScores[c] = fill;
            cells.add(new TableOcrCluster.OcrCell(left, top, left + width, top + height, w, avg, charScores, 0));
        }
        return new PageResult(cells, direction);
    }

    public static List<TableOcrCluster.OcrCell> recognizeAccurateWithLocation(String apiKey, String secretKey, byte[] jpegBytes) throws IOException {
        return recognizeAccuratePage(apiKey, secretKey, jpegBytes).cells;
    }

    public static final class TableResult {
        public final List<TableOcrCluster.TableGridCell> cells;
        public final int rowNum;
        public final int colNum;
        public final int tableCount;

        public TableResult(List<TableOcrCluster.TableGridCell> cells, int rowNum, int colNum, int tableCount) {
            this.cells = cells;
            this.rowNum = rowNum;
            this.colNum = colNum;
            this.tableCount = tableCount;
        }
    }

    /** Recognizes wired/wireless tables via Baidu `表格文字识别V2` (`/rest/2.0/ocr/v1/table`). */
    public static List<TableResult> recognizeTableV2(String apiKey, String secretKey, byte[] jpegBytes) throws IOException {
        JSONObject resp = callOcrApi(TABLE_V2_URL, apiKey, secretKey, jpegBytes, false, false);
        List<TableResult> out = new ArrayList<>();
        JSONArray tables = resp.optJSONArray("tables_result");
        if (tables == null) return out;
        for (int ti = 0; ti < tables.length(); ti++) {
            JSONObject t = tables.optJSONObject(ti);
            if (t == null) continue;
            int rowNum = t.optInt("row_num", 0);
            int colNum = t.optInt("col_num", 0);
            JSONArray body = t.optJSONArray("body");
            if (body == null) continue;
            List<TableOcrCluster.TableGridCell> cells = new ArrayList<>(body.length());
            int maxR = rowNum, maxC = colNum;
            for (int bi = 0; bi < body.length(); bi++) {
                JSONObject c = body.optJSONObject(bi);
                if (c == null) continue;
                int rs = c.optInt("row_start", 0);
                int re = c.optInt("row_end", rs);
                int cs = c.optInt("col_start", 0);
                int ce = c.optInt("col_end", cs);
                if (re + 1 > maxR) maxR = re + 1;
                if (ce + 1 > maxC) maxC = ce + 1;
                String w = c.optString("words", "").replace('\r', ' ').replace('\n', ' ').trim();
            JSONArray locArr = c.optJSONArray("cell_location");
            JSONObject locObj = c.optJSONObject("cell_location");
            float left = 0f, top = 0f, right = 0f, bottom = 0f;
            if (locObj != null) {
                left = (float) locObj.optDouble("left", 0);
                top = (float) locObj.optDouble("top", 0);
                right = left + (float) locObj.optDouble("width", 0);
                bottom = top + (float) locObj.optDouble("height", 0);
            } else if (locArr != null && locArr.length() >= 4) {
                float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = 0f, maxY = 0f;
                for (int k = 0; k < locArr.length(); k++) {
                    JSONObject pt = locArr.optJSONObject(k);
                    if (pt == null) continue;
                    float px = (float) pt.optDouble("x", 0);
                    float py = (float) pt.optDouble("y", 0);
                    if (px < minX) minX = px;
                    if (py < minY) minY = py;
                    if (px > maxX) maxX = px;
                    if (py > maxY) maxY = py;
                }
                if (maxX > minX && maxY > minY) { left = minX; top = minY; right = maxX; bottom = maxY; }
            }
            // Fallback to union of `cell_contents[*].poly_location` when cell_location is absent
            if (right <= left || bottom <= top) {
                JSONArray cc = c.optJSONArray("cell_contents");
                if (cc != null && cc.length() > 0) {
                    float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = 0f, maxY = 0f;
                    for (int m = 0; m < cc.length(); m++) {
                        JSONObject item = cc.optJSONObject(m);
                        JSONArray poly = item == null ? null : item.optJSONArray("poly_location");
                        if (poly == null) continue;
                        for (int k = 0; k < poly.length(); k++) {
                            JSONObject pt = poly.optJSONObject(k);
                            if (pt == null) continue;
                            float px = (float) pt.optDouble("x", 0);
                            float py = (float) pt.optDouble("y", 0);
                            if (px < minX) minX = px;
                            if (py < minY) minY = py;
                            if (px > maxX) maxX = px;
                            if (py > maxY) maxY = py;
                        }
                    }
                    if (maxX > minX && maxY > minY) { left = minX; top = minY; right = maxX; bottom = maxY; }
                }
            }
                cells.add(new TableOcrCluster.TableGridCell(rs, re, cs, ce, w, left, top, right, bottom));
            }
            if (!cells.isEmpty()) out.add(new TableResult(cells, maxR, maxC, tables.length()));
        }
        return out;
    }

    private static JSONObject callOcrApi(String endpoint, String apiKey, String secretKey,
                                         byte[] jpegBytes, boolean detectDirection) throws IOException {
        return callOcrApi(endpoint, apiKey, secretKey, jpegBytes, detectDirection, true);
    }

    private static JSONObject callOcrApi(String endpoint, String apiKey, String secretKey,
                                         byte[] jpegBytes, boolean detectDirection, boolean includeProb) throws IOException {
        if (isBlank(apiKey) || isBlank(secretKey)) {
            throw new CloudException(-1, "未配置百度云 API Key / Secret Key");
        }
        if (jpegBytes == null || jpegBytes.length == 0) {
            throw new CloudException(-2, "图片数据为空");
        }
        throttleForQps();
        String ak = apiKey.trim(), sk = secretKey.trim();
        String token = getAccessToken(ak, sk);
        JSONObject resp = postImage(endpoint, token, jpegBytes, detectDirection, includeProb);
        int err = resp.optInt("error_code", 0);
        if (err == 110 || err == 111) {
            // Token expired/invalid: force one refresh and retry once.
            synchronized (LOCK) {
                cachedToken = "";
                tokenExpireAtMs = 0L;
            }
            throttleForQps();
            token = getAccessToken(ak, sk);
            resp = postImage(endpoint, token, jpegBytes, detectDirection, includeProb);
            err = resp.optInt("error_code", 0);
        }
        if (err != 0) {
            throw new CloudException(err, friendlyError(err, resp.optString("error_msg", "识别接口报错")));
        }
        return resp;
    }

    private static JSONObject postImage(String endpoint, String token, byte[] jpegBytes,
                                        boolean detectDirection, boolean includeProb) throws IOException {
        String b64 = Base64.getEncoder().encodeToString(jpegBytes);
        StringBuilder bodySb = new StringBuilder();
        bodySb.append("image=").append(URLEncoder.encode(b64, "UTF-8"));
        if (includeProb) {
            bodySb.append("&probability=true");
            bodySb.append("&detect_direction=").append(detectDirection ? "true" : "false");
        }
        String body = bodySb.toString();
        URL url = new URL(endpoint + "?access_token=" + URLEncoder.encode(token, "UTF-8"));
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        try {
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            return readJsonResponse(conn);
        } finally {
            conn.disconnect();
        }
    }

    private static String getAccessToken(String apiKey, String secretKey) throws IOException {
        String pair = apiKey + "|" + secretKey;
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            if (pair.equals(cachedKeyPair) && !cachedToken.isEmpty() && now < tokenExpireAtMs) {
                return cachedToken;
            }
        }
        String query = TOKEN_URL + "?grant_type=client_credentials"
                + "&client_id=" + URLEncoder.encode(apiKey, "UTF-8")
                + "&client_secret=" + URLEncoder.encode(secretKey, "UTF-8");
        HttpURLConnection conn = (HttpURLConnection) new URL(query).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        try {
            JSONObject obj = readJsonResponse(conn);
            String token = obj.optString("access_token", "");
            if (token.isEmpty()) {
                String desc = obj.optString("error_description", obj.optString("error", "API Key 或 Secret Key 不正确"));
                throw new CloudException(-10, "鉴权失败：" + desc);
            }
            long expiresSec = obj.optLong("expires_in", 86400L);
            synchronized (LOCK) {
                cachedKeyPair = pair;
                cachedToken = token;
                // Refresh 10 minutes early
                tokenExpireAtMs = System.currentTimeMillis() + Math.max(60L, expiresSec - 600L) * 1000L;
            }
            return token;
        } finally {
            conn.disconnect();
        }
    }

    private static void throttleForQps() {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            long wait = MIN_INTERVAL_MS - (now - lastCallAtMs);
            if (wait > 0) {
                try { Thread.sleep(wait); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            lastCallAtMs = System.currentTimeMillis();
        }
    }

    private static JSONObject readJsonResponse(HttpURLConnection conn) throws IOException {
        int code = conn.getResponseCode();
        InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        if (is == null) throw new IOException("网络响应为空（HTTP " + code + "）");
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        String text = sb.toString();
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            throw new IOException("接口返回异常（HTTP " + code + "）");
        }
    }

    private static String friendlyError(int code, String rawMsg) {
        switch (code) {
            case 4: case 17: return "百度云本月免费额度已用完（错误码 " + code + "）";
            case 18: return "调用频率超限（默认 2 QPS），请稍后再试";
            case 19: return "请求总量超限，请检查百度云控制台额度";
            case 6: return "该应用未开通对应 OCR 接口权限，请到百度云控制台勾选“通用文字识别（高精度含位置版）/ 表格文字识别V2”并保存";
            case 216201: case 216202: return "图片格式或尺寸不符合要求";
            default: return rawMsg + "（错误码 " + code + "）";
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    public static byte[] readFileBytes(java.io.File file) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (java.io.FileInputStream fis = new java.io.FileInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
