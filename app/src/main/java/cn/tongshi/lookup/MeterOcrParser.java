package cn.tongshi.lookup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser for extracting electric meter asset numbers and tail codes from OCR text boxes.
 * Handles horizontal row merging, OCR confusion repair on digit-dominant spans, and nameplate filtering.
 */
public final class MeterOcrParser {
    public static final class TextBox {
        public final String text;
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;
        public final float score;

        public TextBox(String text, int left, int top, int right, int bottom, float score) {
            this.text = text == null ? "" : text.trim();
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.score = score;
        }

        public int height() { return Math.max(1, bottom - top); }
        public float centerY() { return (top + bottom) / 2f; }
    }

    private static final Pattern BOILERPLATE_UNIT = Pattern.compile(
            "(?i)(?:\\d+(?:\\.\\d+)?(?:\\(\\d+\\))?\\s*(?:v|kv|a|ma|hz|kwh|kvarh|imp|mm|°c|℃|w|kw))"
                    + "|(?:gb/?t\\s*[0-9.\\-]+)"
                    + "|(?:q/?gdw\\s*[0-9.\\-]+)"
                    + "|(?:jjg\\s*[0-9.\\-]+)"
                    + "|(?:dl/?t\\s*[0-9.\\-]+)"
                    + "|(?:\\b(?:19|20)\\d{2}\\s*年(?:\\s*\\d{1,2}\\s*月(?:\\s*\\d{1,2}\\s*日)?)?)"
                    + "|(?:\\b95598\\b)"
    );
    private static final Pattern SPAN_PATTERN = Pattern.compile("[0-9OoDdQqIl|ZzSsB\\s\\-]{4,}");
    private static final Pattern PURE_DIGITS = Pattern.compile("^[0-9]+$");

    private MeterOcrParser() {}

    /** Groups OCR boxes sharing a horizontal baseline and joins them left-to-right with spaces. */
    public static List<String> mergeHorizontalRows(List<TextBox> boxes) {
        if (boxes == null || boxes.isEmpty()) return Collections.emptyList();
        List<TextBox> valid = new ArrayList<>();
        for (TextBox b : boxes) {
            if (b != null && !b.text.isEmpty()) valid.add(b);
        }
        if (valid.isEmpty()) return Collections.emptyList();

        valid.sort(Comparator.comparingDouble(TextBox::centerY).thenComparingInt(b -> b.left));

        List<List<TextBox>> rows = new ArrayList<>();
        List<Float> rowCenters = new ArrayList<>();
        List<Float> rowHeights = new ArrayList<>();
        for (TextBox b : valid) {
            boolean placed = false;
            for (int i = 0; i < rows.size(); i++) {
                float avgH = (rowHeights.get(i) + b.height()) / 2f;
                float tol = Math.max(8f, 0.6f * avgH);
                if (Math.abs(b.centerY() - rowCenters.get(i)) <= tol) {
                    List<TextBox> row = rows.get(i);
                    int n = row.size();
                    row.add(b);
                    rowCenters.set(i, (rowCenters.get(i) * n + b.centerY()) / (n + 1));
                    rowHeights.set(i, (rowHeights.get(i) * n + b.height()) / (n + 1));
                    placed = true;
                    break;
                }
            }
            if (!placed) {
                List<TextBox> row = new ArrayList<>();
                row.add(b);
                rows.add(row);
                rowCenters.add(b.centerY());
                rowHeights.add((float) b.height());
            }
        }

        List<String> lines = new ArrayList<>(rows.size());
        for (List<TextBox> row : rows) {
            row.sort(Comparator.comparingInt(b -> b.left));
            StringBuilder sb = new StringBuilder();
            for (TextBox b : row) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(b.text);
            }
            lines.add(sb.toString());
        }
        return lines;
    }

    public static List<String> extractCandidates(List<TextBox> boxes, ScanRules rules) {
        List<String> lines = new ArrayList<>();
        lines.addAll(mergeHorizontalRows(boxes));
        // Also inspect individual boxes in case two vertically adjacent labels were falsely grouped.
        if (boxes != null) {
            for (TextBox b : boxes) {
                if (b != null && !b.text.isEmpty()) lines.add(b.text);
            }
        }
        return extractCandidatesFromLines(lines, rules);
    }

    public static List<String> extractCandidatesFromLines(List<String> lines, ScanRules rules) {
        ScanRules effective = rules == null ? new ScanRules(new int[0], false) : rules;
        Set<String> rawCandidates = new LinkedHashSet<>();
        if (lines != null) {
            for (String line : lines) {
                collectFromLine(line, rawCandidates);
            }
        }

        List<String> tier1 = new ArrayList<>();
        List<String> tier2 = new ArrayList<>();
        List<String> tier3 = new ArrayList<>();
        for (String code : rawCandidates) {
            if (!PURE_DIGITS.matcher(code).matches()) continue;
            if (isLikelyYear(code)) continue;
            if (effective.enabled() && effective.accepts(code)) {
                tier1.add(code);
            } else if (code.length() >= 12 && code.length() <= 26) {
                tier2.add(code);
            } else if (code.length() >= 5 && code.length() <= 11) {
                tier3.add(code);
            }
        }

        final int targetLen = preferredLength(effective);
        Comparator<String> byLength = (a, b) -> {
            if (targetLen > 0) {
                int da = Math.abs(a.length() - targetLen);
                int db = Math.abs(b.length() - targetLen);
                if (da != db) return Integer.compare(da, db);
            }
            return Integer.compare(b.length(), a.length());
        };
        tier2.sort(byLength);
        tier3.sort((a, b) -> Integer.compare(b.length(), a.length()));

        Set<String> ranked = new LinkedHashSet<>();
        ranked.addAll(tier1);
        ranked.addAll(tier2);
        ranked.addAll(tier3);
        return new ArrayList<>(ranked);
    }

    private static void collectFromLine(String rawLine, Set<String> out) {
        if (rawLine == null || rawLine.trim().isEmpty()) return;
        String normalized = toHalfWidthDigits(rawLine);
        // Strip obvious electric-meter nameplate specs before extracting numeric runs.
        String stripped = BOILERPLATE_UNIT.matcher(normalized).replaceAll(" ");
        Matcher m = SPAN_PATTERN.matcher(stripped);
        while (m.find()) {
            String repaired = repairDigitSpan(m.group());
            if (repaired != null && repaired.length() >= 5) {
                if (repaired.length() <= 26) {
                    out.add(repaired);
                } else {
                    // Split overly long concatenated runs conservatively only if a pure 22-digit prefix/suffix exists.
                    out.add(repaired.substring(0, 22));
                    out.add(repaired.substring(repaired.length() - 22));
                }
            }
        }
    }

    /**
     * Repairs common OCR confusions (O/o/D/Q->0, I/l/|->1, Z/z->2, S/s->5, B->8)
     * strictly when the span is already digit-dominant (ratio >= 0.65 and >= 4 raw digits).
     */
    static String repairDigitSpan(String span) {
        if (span == null) return null;
        String compact = span.replaceAll("[\\s\\-]+", "");
        if (compact.length() < 5) return null;
        int rawDigits = 0;
        for (int i = 0; i < compact.length(); i++) {
            char c = compact.charAt(i);
            if (c >= '0' && c <= '9') rawDigits++;
        }
        if (rawDigits < 4) return null;
        if ((double) rawDigits / compact.length() < 0.65) return null;

        StringBuilder sb = new StringBuilder(compact.length());
        for (int i = 0; i < compact.length(); i++) {
            char c = compact.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
            else if (c == 'O' || c == 'o' || c == 'D' || c == 'Q') sb.append('0');
            else if (c == 'I' || c == 'l' || c == '|') sb.append('1');
            else if (c == 'Z' || c == 'z') sb.append('2');
            else if (c == 'S' || c == 's') sb.append('5');
            else if (c == 'B') sb.append('8');
            else return null;
        }
        return sb.toString();
    }

    private static String toHalfWidthDigits(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= '０' && c <= '９') sb.append((char) ('0' + (c - '０')));
            else if (c == '－' || c == '—' || c == '–') sb.append('-');
            else if (c == '\u3000') sb.append(' ');
            else sb.append(c);
        }
        return sb.toString();
    }

    private static boolean isLikelyYear(String code) {
        if (code.length() != 4) return false;
        try {
            int y = Integer.parseInt(code);
            return y >= 2000 && y <= 2039;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static int preferredLength(ScanRules rules) {
        int[] lengths = rules.lengths();
        if (lengths.length == 0) return 22;
        int best = lengths[0];
        for (int len : lengths) {
            if (len == 22) return 22;
            if (len > best) best = len;
        }
        return best;
    }

    public static String describeMatchHint(String code, int exactCount, String exactName,
                                           String tailCode, int tailCount, String tailName) {
        String safeCode = code == null ? "" : code.toUpperCase(Locale.ROOT);
        if (exactCount == 1) return "✓ 命中 1 户：" + (exactName == null ? "" : exactName);
        if (exactCount > 1) return "⚠ 重复表号（命中 " + exactCount + " 户）";
        if (tailCode != null && !tailCode.isEmpty() && tailCount == 1) {
            return "尾号 " + tailCode + " 命中 1 户：" + (tailName == null ? "" : tailName);
        }
        if (tailCode != null && !tailCode.isEmpty() && tailCount > 1) {
            return "尾号 " + tailCode + " 命中 " + tailCount + " 户";
        }
        return safeCode.length() >= 22 ? "未命中当前库（可微调数字或改用尾号查）" : "未命中当前库";
    }
}
