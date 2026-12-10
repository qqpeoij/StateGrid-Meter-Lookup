package cn.tongshi.lookup;

import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;

/** Immutable barcode-shape rules. Identifiers are always strings, including their leading zeroes. */
public final class ScanRules {
    private static final Pattern SCIENTIFIC = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)[eE][+-]?[0-9]+");
    private final int[] lengths;
    private final boolean numericOnly;

    public ScanRules(int[] allowedLengths, boolean numericOnly) {
        int[] copy = allowedLengths == null ? new int[0] : allowedLengths.clone();
        for (int length : copy) {
            if (length < 1 || length > 128) throw new IllegalArgumentException("扫描长度规则须在 1 到 128 位之间。");
        }
        Arrays.sort(copy);
        int unique = 0;
        for (int length : copy) if (unique == 0 || copy[unique - 1] != length) copy[unique++] = length;
        this.lengths = Arrays.copyOf(copy, unique);
        this.numericOnly = numericOnly;
    }

    public boolean accepts(String value) {
        if (value == null) return false;
        String text = value.trim();
        if (text.isEmpty()) return false;
        if (enabled() && Arrays.binarySearch(lengths, text.length()) < 0) return false;
        return !numericOnly || isAsciiDigits(text);
    }

    public int[] lengths() { return lengths.clone(); }
    public boolean numericOnly() { return numericOnly; }
    public boolean enabled() { return lengths.length > 0; }

    static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    /** Excludes missing values and recognizably masked examples from database-derived rules. */
    static boolean isUsableIdentifier(String value) {
        if (value == null) return false;
        String text = value.trim();
        if (text.isEmpty() || text.length() > 128) return false;
        switch (text.toUpperCase(Locale.ROOT)) {
            case "N/A": case "NA": case "NULL": case "NONE": case "NIL": case "NAN":
            case "#N/A": case "#REF!": case "#VALUE!": case "#DIV/0!": case "#NAME?": case "#NUM!": case "#NULL!":
            case "无": case "暂无": case "未知": case "未填写": case "未录入": case "未提供": case "不详":
            case "空": case "空值": case "(空)": case "（空）": case "待补充": case "已打码": case "已脱敏":
                return false;
            default: break;
        }
        boolean punctuationOnly = true, digitsOrMask = true, repeatedMask = false;
        int maskRun = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '*' || ch == '＊' || ch == '•' || ch == '●' || ch == '…' || Character.isISOControl(ch)) return false;
            if (ch != '-' && ch != '—' && ch != '_' && ch != '.' && ch != '/' && ch != '?') punctuationOnly = false;
            if (ch == 'x' || ch == 'X' || ch == '_') { if (++maskRun >= 2) repeatedMask = true; }
            else { maskRun = 0; if (ch < '0' || ch > '9') digitsOrMask = false; }
        }
        if (punctuationOnly || (digitsOrMask && repeatedMask)) return false;
        return !SCIENTIFIC.matcher(text).matches();
    }
}
