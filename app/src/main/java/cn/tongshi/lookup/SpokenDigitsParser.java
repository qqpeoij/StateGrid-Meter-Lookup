package cn.tongshi.lookup;

import java.util.List;

/**
 * Pure-Java parser for spoken meter tail numbers (e.g. "尾号 85384", "幺零三八四", "后五位是零九拐勾二").
 * Keeps zero Android framework dependencies so it runs directly inside host JUnit/SQLite tests.
 */
public final class SpokenDigitsParser {
    public static final class Result {
        public final String text;
        public final String rawText;
        public final boolean isDigits;

        public Result(String text, String rawText, boolean isDigits) {
            this.text = text == null ? "" : text;
            this.rawText = rawText == null ? "" : rawText;
            this.isDigits = isDigits;
        }
    }

    private static final String[] FILLER_PREFIXES = {
        "查一下", "查询一下", "查询", "搜索一下", "搜索", "搜一下", "找一下", "查找", "帮我查", "看一下", "查看"
    };

    private SpokenDigitsParser() {}

    /** Converts Arabic, full-width, and Chinese numeral homophones (incl. 幺/两/洞/拐/勾) into ASCII digits. */
    public static String extractDigits(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String norm = CsvParser.normalizeWidthAndSpaces(raw)
                .replaceAll("(最后|后|前)[一二三四五六七八九两0-9]+位", " ")
                .replace("尾号", " ")
                .replace("表尾", " ");
        StringBuilder out = new StringBuilder(norm.length());
        for (int i = 0; i < norm.length(); i++) {
            char ch = norm.charAt(i);
            if (ch >= '0' && ch <= '9') {
                out.append(ch);
                continue;
            }
            char mapped = mapChineseDigit(ch);
            if (mapped != 0) out.append(mapped);
        }
        return out.toString();
    }

    private static char mapChineseDigit(char ch) {
        switch (ch) {
            case '零': case '〇': case '洞': case '０': return '0';
            case '一': case '壹': case '幺': case '妖': case '依': case '伊': return '1';
            case '二': case '贰': case '两': case '俩': case '而': return '2';
            case '三': case '叁': return '3';
            case '四': case '肆': return '4';
            case '五': case '伍': case '舞': return '5';
            case '六': case '陆': case '流': return '6';
            case '七': case '柒': case '拐': return '7';
            case '八': case '捌': case '巴': return '8';
            case '九': case '玖': case '勾': return '9';
            default: return 0;
        }
    }

    /** Picks the best meter-tail or account/asset digits from speech recognizer candidates, else cleaned text. */
    public static Result parseCandidates(List<String> candidates) {
        if (candidates == null || candidates.isEmpty()) return new Result("", "", false);
        String bestTail = null, bestTailRaw = null;
        String bestLong = null, bestLongRaw = null;
        String fallbackRaw = "";

        for (String cand : candidates) {
            if (cand == null) continue;
            String trimmed = CsvParser.normalizeWidthAndSpaces(cand).trim();
            if (trimmed.isEmpty()) continue;
            if (fallbackRaw.isEmpty()) fallbackRaw = trimmed;
            String digits = extractDigits(trimmed);
            if (digits.length() >= 4 && digits.length() <= 8) {
                if (bestTail == null || (digits.length() == 5 && bestTail.length() != 5)) {
                    bestTail = digits;
                    bestTailRaw = trimmed;
                }
            } else if (digits.length() > 8 && digits.length() <= 24) {
                if (bestLong == null) {
                    bestLong = digits;
                    bestLongRaw = trimmed;
                }
            }
        }
        if (bestTail != null) return new Result(bestTail, bestTailRaw, true);
        if (bestLong != null) return new Result(bestLong, bestLongRaw, true);
        String clean = stripFillerPrefixes(fallbackRaw);
        return new Result(clean, fallbackRaw, false);
    }

    public static String stripFillerPrefixes(String raw) {
        String s = raw == null ? "" : CsvParser.normalizeWidthAndSpaces(raw).trim();
        s = s.replaceAll("[。，！？、；：,.!?;:]+$", "").trim();
        boolean changed = true;
        while (changed && !s.isEmpty()) {
            changed = false;
            for (String p : FILLER_PREFIXES) {
                if (s.startsWith(p)) {
                    s = s.substring(p.length()).trim();
                    changed = true;
                    break;
                }
            }
        }
        return s;
    }
}
