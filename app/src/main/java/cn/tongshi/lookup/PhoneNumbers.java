package cn.tongshi.lookup;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Produces dialable numbers without changing the original CSV value. */
public final class PhoneNumbers {
    private PhoneNumbers() {}

    public static String normalize(String value) {
        if (value == null) return "";
        // A line break may separate two contacts; do not turn it into one number.
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0
                || value.indexOf('\u2028') >= 0 || value.indexOf('\u2029') >= 0) return "";
        String source = CsvParser.normalizeIdentifier(value.replace('\u3000', ' ').replace('\u00A0', ' ').replace('\u202F', ' '));
        StringBuilder number = new StringBuilder();
        int digits = 0;
        for (int i = 0; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (ch >= '\uFF10' && ch <= '\uFF19') ch = (char) ('0' + ch - '\uFF10');
            if (ch == '\uFF0B') ch = '+';
            if (ch == ' ' || ch == '\u00A0' || ch == '\u3000' || ch == '\u202F'
                    || ch == '-' || ch == '\uFF0D' || ch == '(' || ch == ')'
                    || ch == '\uFF08' || ch == '\uFF09') continue;
            if (ch >= '0' && ch <= '9') { number.append(ch); digits++; }
            else if (ch == '+' && number.length() == 0) number.append(ch);
            else return ""; // Includes scientific notation, extensions and multiple-number separators.
        }
        return digits >= 5 && digits <= 20 ? number.toString() : "";
    }

    /** Extracts one or more valid phone numbers from multi-number cells (slash, comma, semicolon, newline, or multi-space separated). */
    public static List<String> extractAll(String value) {
        Set<String> found = new LinkedHashSet<>();
        if (value == null || value.trim().isEmpty()) return new ArrayList<>(found);
        String single = normalize(value);
        if (!single.isEmpty()) {
            found.add(single);
            return new ArrayList<>(found);
        }
        String[] parts = value.split("[/\\\\,;；，、|\\r\\n\\u2028\\u2029\\t]+|\\s{2,}");
        for (String part : parts) {
            String n = normalize(part);
            if (!n.isEmpty()) {
                found.add(n);
            } else {
                // Also handle single-space separated two complete phone numbers like "13800001111 13900002222"
                String[] spaceParts = part.trim().split("\\s+");
                if (spaceParts.length > 1) {
                    List<String> sub = new ArrayList<>();
                    boolean allPhones = true;
                    for (String sp : spaceParts) {
                        String sn = normalize(sp);
                        if (sn.isEmpty() || digitsCount(sn) < 7) { allPhones = false; break; }
                        sub.add(sn);
                    }
                    if (allPhones) found.addAll(sub);
                }
            }
        }
        return new ArrayList<>(found);
    }

    private static int digitsCount(String phone) {
        int c = 0;
        for (int i = 0; i < phone.length(); i++) {
            char ch = phone.charAt(i);
            if (ch >= '0' && ch <= '9') c++;
        }
        return c;
    }
}
