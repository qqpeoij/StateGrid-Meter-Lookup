package cn.tongshi.lookup.metercheck;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java rules for State Grid 22-digit numeric meter asset numbers.
 * Zero Android dependencies so every edge case runs in desktop JVM unit tests.
 */
public final class AssetNoRules {
    public static final int STANDARD_LENGTH = 22;
    public static final float DEFAULT_LOW_CONF_THRESHOLD = 0.85f;
    public static final int MAX_FUZZY_DISTANCE = 2;
    private static final Pattern EXTRACT_22 = Pattern.compile("(?<!\\d)(\\d{22})(?!\\d)");
    private static final Pattern ACCOUNT_DIGITS = Pattern.compile("(?<!\\d)(\\d{8,16})(?!\\d)");
    private static final Pattern SCIENTIFIC = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)[eE][+-]?[0-9]+");

    private AssetNoRules() {}

    /** Result of normalizing an OCR-read asset number with aligned per-character confidence. */
    public static final class NormalizedAsset {
        public final String value;
        public final String rawText;
        public final boolean validLength;
        public final boolean hadAmbiguousFix;
        public final boolean hadInvalidChars;
        public final int[] lowConfIndices;
        public final int[] correctedIndices;
        public final float minCharScore;

        public NormalizedAsset(String value, String rawText, boolean validLength,
                               boolean hadAmbiguousFix, boolean hadInvalidChars,
                               int[] lowConfIndices, int[] correctedIndices, float minCharScore) {
            this.value = value;
            this.rawText = rawText;
            this.validLength = validLength;
            this.hadAmbiguousFix = hadAmbiguousFix;
            this.hadInvalidChars = hadInvalidChars;
            this.lowConfIndices = lowConfIndices;
            this.correctedIndices = correctedIndices;
            this.minCharScore = minCharScore;
        }

        public boolean needsReview() {
            return !validLength || hadInvalidChars || hadAmbiguousFix || lowConfIndices.length > 0;
        }

        public String lowConfCsv() {
            return joinInts(lowConfIndices);
        }
    }

    public static final class FuzzyCandidate {
        public final long meterId;
        public final String assetNo;
        public final String accountNo;
        public final String address;
        public final int distance;
        public final int[] diffPositions;

        public FuzzyCandidate(long meterId, String assetNo, String accountNo, String address,
                              int distance, int[] diffPositions) {
            this.meterId = meterId;
            this.assetNo = assetNo;
            this.accountNo = accountNo;
            this.address = address;
            this.distance = distance;
            this.diffPositions = diffPositions;
        }
    }

    public static final class MeterLite {
        public final long id;
        public final String assetNo;
        public final String accountNo;
        public final String address;

        public MeterLite(long id, String assetNo, String accountNo, String address) {
            this.id = id;
            this.assetNo = assetNo == null ? "" : assetNo;
            this.accountNo = accountNo == null ? "" : accountNo;
            this.address = address == null ? "" : address;
        }
    }

    public static final class BatchPrefixReport {
        public final String dominantPrefix;
        public final int prefixLength;
        public final int dominantCount;
        public final int totalValid;
        public final Map<Integer, String> outlierReasons;

        public BatchPrefixReport(String dominantPrefix, int prefixLength, int dominantCount,
                                 int totalValid, Map<Integer, String> outlierReasons) {
            this.dominantPrefix = dominantPrefix;
            this.prefixLength = prefixLength;
            this.dominantCount = dominantCount;
            this.totalValid = totalValid;
            this.outlierReasons = outlierReasons;
        }
    }

    /** Maps visually ambiguous OCR characters to digits. Returns -1 when unmappable. */
    public static char mapAmbiguousDigit(char ch) {
        if (ch >= '0' && ch <= '9') return ch;
        switch (ch) {
            case '０': return '0';
            case '１': return '1';
            case '２': return '2';
            case '３': return '3';
            case '４': return '4';
            case '５': return '5';
            case '６': return '6';
            case '７': return '7';
            case '８': return '8';
            case '９': return '9';
            case 'O': case 'o': case 'D': case 'Q': case '〇': return '0';
            case 'I': case 'i': case 'l': case '|': case '!': case '！': case '丨': return '1';
            case 'Z': case 'z': return '2';
            case 'S': case 's': return '5';
            case 'G': case 'b': return '6';
            case 'T': return '7';
            case 'B': return '8';
            case 'q': case 'g': return '9';
            default: return 0;
        }
    }

    private static boolean isIgnorableSeparator(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '\u00A0'
                || ch == '-' || ch == '—' || ch == '–' || ch == '_' || ch == '.'
                || ch == ',' || ch == '，' || ch == '、' || ch == ':' || ch == '：'
                || ch == ';' || ch == '；' || ch == '/' || ch == '\\';
    }

    /**
     * Cleans an OCR asset-number string, preserves aligned per-character confidence scores,
     * and flags length errors, invalid residue, substituted digits, and low-confidence positions.
     */
    public static NormalizedAsset normalizeOcrAsset(String rawText, float[] charScores, float lowConfThresh) {
        String safeRaw = rawText == null ? "" : rawText;
        StringBuilder sb = new StringBuilder(Math.max(22, safeRaw.length()));
        List<Integer> lowIdx = new ArrayList<>();
        List<Integer> fixedIdx = new ArrayList<>();
        boolean hadFix = false;
        boolean hadInvalid = false;
        float minScore = 1.0f;
        boolean hasScores = charScores != null && charScores.length == safeRaw.length();

        for (int i = 0; i < safeRaw.length(); i++) {
            char ch = safeRaw.charAt(i);
            if (isIgnorableSeparator(ch)) continue;
            float score = hasScores ? charScores[i] : 1.0f;
            if (ch >= '0' && ch <= '9') {
                int pos = sb.length();
                sb.append(ch);
                if (score < minScore) minScore = score;
                if (hasScores && score < lowConfThresh) lowIdx.add(pos);
            } else {
                char mapped = mapAmbiguousDigit(ch);
                if (mapped != 0) {
                    int pos = sb.length();
                    sb.append(mapped);
                    boolean fullWidth = ch >= '０' && ch <= '９';
                    if (!fullWidth) {
                        hadFix = true;
                        fixedIdx.add(pos);
                    }
                    if (score < minScore) minScore = score;
                    if (!fullWidth || (hasScores && score < lowConfThresh)) {
                        if (!lowIdx.contains(pos)) lowIdx.add(pos);
                    }
                } else {
                    hadInvalid = true;
                }
            }
        }

        String cleaned = sb.toString();
        // If OCR accidentally picked up a short prefix/suffix label like "资产号:3301..." keep exact 22 run if present.
        if (cleaned.length() > STANDARD_LENGTH) {
            Matcher m = EXTRACT_22.matcher(cleaned);
            if (m.find()) {
                int start = m.start(1);
                int end = m.end(1);
                List<Integer> shiftedLow = new ArrayList<>();
                for (int idx : lowIdx) {
                    if (idx >= start && idx < end) shiftedLow.add(idx - start);
                }
                List<Integer> shiftedFix = new ArrayList<>();
                for (int idx : fixedIdx) {
                    if (idx >= start && idx < end) shiftedFix.add(idx - start);
                }
                cleaned = m.group(1);
                lowIdx = shiftedLow;
                fixedIdx = shiftedFix;
                hadInvalid = true;
            }
        }

        boolean validLen = cleaned.length() == STANDARD_LENGTH && isAsciiDigits(cleaned);
        if (cleaned.isEmpty()) minScore = 0f;
        return new NormalizedAsset(cleaned, safeRaw, validLen, hadFix, hadInvalid,
                toIntArray(lowIdx), toIntArray(fixedIdx), minScore);
    }

    /** Cleans an imported/typed account number (keeps digits only, strips whitespace/punctuation). */
    public static String normalizeAccountNo(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || SCIENTIFIC.matcher(trimmed).matches()) return trimmed;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (isIgnorableSeparator(ch)) continue;
            char mapped = mapAmbiguousDigit(ch);
            if (mapped != 0) sb.append(mapped);
            else if (ch >= 'A' && ch <= 'Z' || ch >= 'a' && ch <= 'z') sb.append(ch);
        }
        String s = sb.toString();
        if (s.length() > 16) {
            Matcher m = ACCOUNT_DIGITS.matcher(s);
            if (m.find()) return m.group(1);
        }
        return s;
    }

    /** Extracts a 22-digit State Grid asset number from barcode/QR raw text. */
    public static String extractBarcodeAssetNo(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        String digitsOnly = stripWhitespaceAndFullWidth(trimmed);
        if (digitsOnly.length() == STANDARD_LENGTH && isAsciiDigits(digitsOnly)) {
            return digitsOnly;
        }
        Matcher m = EXTRACT_22.matcher(digitsOnly);
        if (m.find()) {
            return m.group(1);
        }
        // Fallback: check pure numeric extraction if barcode had minor separators
        StringBuilder onlyNum = new StringBuilder();
        for (int i = 0; i < digitsOnly.length(); i++) {
            char c = digitsOnly.charAt(i);
            if (c >= '0' && c <= '9') onlyNum.append(c);
        }
        if (onlyNum.length() == STANDARD_LENGTH) return onlyNum.toString();
        return digitsOnly;
    }

    public static String stripWhitespaceAndFullWidth(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\u00A0') continue;
            if (c >= '０' && c <= '９') sb.append((char) ('0' + (c - '０')));
            else sb.append(c);
        }
        return sb.toString();
    }

    public static boolean isValidAssetNo(String value) {
        return value != null && value.length() == STANDARD_LENGTH && isAsciiDigits(value);
    }

    /** Detects Excel-truncated scientific notation such as 3.30102E+21 so bad IDs are blocked early. */
    public static boolean isScientificNotation(String value) {
        if (value == null) return false;
        String s = value.trim();
        return !s.isEmpty() && SCIENTIFIC.matcher(s).matches();
    }

    /** Infers meter phase ("SINGLE", "THREE", or "") from phase/type/wiring/model text. */
    public static String parseMeterPhase(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        String up = s.toUpperCase(Locale.ROOT);
        if (s.contains("三相") || s.contains("3相") || up.contains("3P") || up.contains("THREE")) return "THREE";
        if (s.contains("单相") || s.contains("1相") || up.contains("1P") || up.contains("SINGLE")) return "SINGLE";
        // Common State Grid meter model prefixes: DD* = single-phase, DT*/DS* = three-phase
        if (up.startsWith("DTSD") || up.startsWith("DTZY") || up.startsWith("DTZ") || up.startsWith("DT")
                || up.startsWith("DSZD") || up.startsWith("DSS") || up.startsWith("DS")) return "THREE";
        if (up.startsWith("DDSD") || up.startsWith("DDZY") || up.startsWith("DDSI") || up.startsWith("DD")) return "SINGLE";
        return "";
    }

    /** Infers PV (分布式光伏/双向发电户) flag from dedicated PV column or combined descriptive text. */
    public static boolean parseIsPv(String pvColVal, boolean isDedicatedPvCol, String... fallbackTexts) {
        if (pvColVal != null) {
            String v = pvColVal.trim();
            if (isPvKeyword(v)) return true;
            if (isDedicatedPvCol && isAffirmative(v)) return true;
        }
        if (fallbackTexts != null) {
            for (String t : fallbackTexts) {
                if (t != null && isPvKeyword(t)) return true;
            }
        }
        return false;
    }

    private static boolean isPvKeyword(String s) {
        if (s == null || s.isEmpty()) return false;
        String up = s.toUpperCase(Locale.ROOT);
        return s.contains("光伏") || s.contains("分布式") || s.contains("并网")
                || s.contains("反送") || s.contains("余电上网") || s.contains("发电户")
                || s.contains("光伏发电") || s.contains("双向表") || s.contains("双向计量")
                || up.contains("PV");
    }

    private static boolean isAffirmative(String s) {
        String up = s.trim().toUpperCase(Locale.ROOT);
        return "是".equals(up) || "有".equals(up) || "Y".equals(up) || "YES".equals(up)
                || "TRUE".equals(up) || "1".equals(up) || "✓".equals(up) || "√".equals(up);
    }

    public static String phaseLabelZh(String phase) {
        if ("THREE".equals(phase)) return "三相";
        if ("SINGLE".equals(phase)) return "单相";
        return "";
    }

    public static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    /** Formats a 22-digit asset number as 4-4-4-4-4-2 for fast visual inspection. */
    public static String formatGrouped(String assetNo) {
        if (assetNo == null) return "";
        if (assetNo.length() != STANDARD_LENGTH) return assetNo;
        return assetNo.substring(0, 4) + " "
                + assetNo.substring(4, 8) + " "
                + assetNo.substring(8, 12) + " "
                + assetNo.substring(12, 16) + " "
                + assetNo.substring(16, 20) + " "
                + assetNo.substring(20, 22);
    }

    public static String tail(String assetNo, int count) {
        if (assetNo == null) return "";
        if (assetNo.length() <= count) return assetNo;
        return assetNo.substring(assetNo.length() - count);
    }

    /** Standard Levenshtein edit distance (fast early exit when exceeding maxDist). */
    public static int editDistance(String a, String b, int maxDist) {
        if (a == null) a = "";
        if (b == null) b = "";
        int n = a.length(), m = b.length();
        if (Math.abs(n - m) > maxDist) return maxDist + 1;
        if (n == 0) return m;
        if (m == 0) return n;
        int[] prev = new int[m + 1];
        int[] curr = new int[m + 1];
        for (int j = 0; j <= m; j++) prev[j] = j;
        for (int i = 1; i <= n; i++) {
            curr[0] = i;
            int rowMin = curr[0];
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= m; j++) {
                int cost = ca == b.charAt(j - 1) ? 0 : 1;
                int v = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                curr[j] = v;
                if (v < rowMin) rowMin = v;
            }
            if (rowMin > maxDist) return maxDist + 1;
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[m];
    }

    /** Returns character indices in `target` that differ from `scanned` (alignment-aware for equal length, LCS-diff fallback). */
    public static int[] diffPositions(String scanned, String target) {
        if (scanned == null) scanned = "";
        if (target == null) target = "";
        List<Integer> diffs = new ArrayList<>();
        if (scanned.length() == target.length()) {
            for (int i = 0; i < target.length(); i++) {
                if (scanned.charAt(i) != target.charAt(i)) diffs.add(i);
            }
            return toIntArray(diffs);
        }
        // Simple Needleman-Wunsch style backtrack for small length mismatch (21 vs 22 or 23 vs 22)
        int n = scanned.length(), m = target.length();
        int[][] dp = new int[n + 1][m + 1];
        for (int i = 0; i <= n; i++) dp[i][0] = i;
        for (int j = 0; j <= m; j++) dp[0][j] = j;
        for (int i = 1; i <= n; i++) {
            for (int j = 1; j <= m; j++) {
                int cost = scanned.charAt(i - 1) == target.charAt(j - 1) ? 0 : 1;
                dp[i][j] = Math.min(Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1), dp[i - 1][j - 1] + cost);
            }
        }
        int i = n, j = m;
        while (i > 0 || j > 0) {
            if (i > 0 && j > 0 && dp[i][j] == dp[i - 1][j - 1] + (scanned.charAt(i - 1) == target.charAt(j - 1) ? 0 : 1)) {
                if (scanned.charAt(i - 1) != target.charAt(j - 1)) diffs.add(j - 1);
                i--; j--;
            } else if (j > 0 && dp[i][j] == dp[i][j - 1] + 1) {
                diffs.add(j - 1);
                j--;
            } else {
                if (j > 0) diffs.add(j - 1);
                i--;
            }
        }
        Collections.sort(diffs);
        List<Integer> unique = new ArrayList<>();
        for (int d : diffs) {
            if (unique.isEmpty() || unique.get(unique.size() - 1) != d) unique.add(d);
        }
        return toIntArray(unique);
    }

    /** Finds fuzzy candidates within edit distance <= maxDistance (sorted closest first). */
    public static List<FuzzyCandidate> findFuzzyCandidates(String scanned, List<MeterLite> pool, int maxDistance) {
        if (scanned == null || scanned.isEmpty() || pool == null || pool.isEmpty()) {
            return Collections.emptyList();
        }
        int limit = Math.max(1, maxDistance);
        List<FuzzyCandidate> hits = new ArrayList<>();
        for (MeterLite m : pool) {
            if (m.assetNo.isEmpty() || m.assetNo.equals(scanned)) continue;
            int d = editDistance(scanned, m.assetNo, limit);
            if (d >= 1 && d <= limit) {
                hits.add(new FuzzyCandidate(m.id, m.assetNo, m.accountNo, m.address, d, diffPositions(scanned, m.assetNo)));
            }
        }
        hits.sort((a, b) -> {
            if (a.distance != b.distance) return Integer.compare(a.distance, b.distance);
            return a.assetNo.compareTo(b.assetNo);
        });
        return hits.size() > 5 ? hits.subList(0, 5) : hits;
    }

    /**
     * Checks batch prefix consensus across imported 22-digit asset numbers.
     * Picks the strongest prefix length (8 -> 6 -> 4) where at least 60% of valid meters share the prefix.
     * Flags meters diverging from that dominant prefix as warnings (never rejects valid cross-batch meters).
     */
    public static BatchPrefixReport analyzeBatchPrefixes(List<String> assetNumbers) {
        if (assetNumbers == null || assetNumbers.size() < 8) {
            return new BatchPrefixReport("", 0, 0, 0, Collections.<Integer, String>emptyMap());
        }
        int totalValid = 0;
        for (String s : assetNumbers) if (isValidAssetNo(s)) totalValid++;
        if (totalValid < 8) {
            return new BatchPrefixReport("", 0, 0, totalValid, Collections.<Integer, String>emptyMap());
        }
        int chosenLen = 0;
        String chosenPrefix = "";
        int chosenCount = 0;
        int[] candidateLens = new int[]{12, 10, 8, 6, 4};
        for (int len : candidateLens) {
            Map<String, Integer> freq = new HashMap<>();
            for (String s : assetNumbers) {
                if (!isValidAssetNo(s)) continue;
                String p = s.substring(0, len);
                Integer c = freq.get(p);
                freq.put(p, c == null ? 1 : c + 1);
            }
            String bestP = "";
            int bestC = 0;
            for (Map.Entry<String, Integer> e : freq.entrySet()) {
                if (e.getValue() > bestC) {
                    bestC = e.getValue();
                    bestP = e.getKey();
                }
            }
            if (bestC * 100 >= totalValid * 65) {
                chosenLen = len;
                chosenPrefix = bestP;
                chosenCount = bestC;
                break;
            }
        }
        if (chosenLen == 0) {
            return new BatchPrefixReport("", 0, 0, totalValid, Collections.<Integer, String>emptyMap());
        }
        Map<Integer, String> outliers = new HashMap<>();
        for (int i = 0; i < assetNumbers.size(); i++) {
            String s = assetNumbers.get(i);
            if (!isValidAssetNo(s)) continue;
            String p = s.substring(0, chosenLen);
            if (!p.equals(chosenPrefix)) {
                outliers.put(i, "前缀 " + p + " 与本台区主流前缀 " + chosenPrefix + " 不一致，请核对");
            }
        }
        return new BatchPrefixReport(chosenPrefix, chosenLen, chosenCount, totalValid, outliers);
    }

    public static String joinInts(int[] arr) {
        if (arr == null || arr.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(arr[i]);
        }
        return sb.toString();
    }

    public static int[] parseIntCsv(String csv) {
        if (csv == null || csv.trim().isEmpty()) return new int[0];
        String[] parts = csv.split(",");
        List<Integer> list = new ArrayList<>();
        for (String p : parts) {
            try { list.add(Integer.parseInt(p.trim())); } catch (NumberFormatException ignored) {}
        }
        return toIntArray(list);
    }

    private static int[] toIntArray(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }

    /** Formats a human-readable warning summary for a normalized OCR asset number. */
    public static String buildWarning(NormalizedAsset norm, String prefixWarning) {
        List<String> notes = new ArrayList<>();
        if (norm.value.isEmpty()) {
            notes.add("未识别到有效数字");
        } else if (norm.value.length() != STANDARD_LENGTH) {
            notes.add("长度 " + norm.value.length() + " 位（标准 22 位）");
        }
        if (norm.hadAmbiguousFix) notes.add("已自动纠偏易混字符");
        if (norm.hadInvalidChars) notes.add("含异常字符已剔除");
        if (norm.lowConfIndices.length > 0) notes.add("有 " + norm.lowConfIndices.length + " 位置信度偏低");
        if (prefixWarning != null && !prefixWarning.isEmpty()) notes.add(prefixWarning);
        if (notes.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < notes.size(); i++) {
            if (i > 0) sb.append("；");
            sb.append(notes.get(i));
        }
        return sb.toString();
    }
}
