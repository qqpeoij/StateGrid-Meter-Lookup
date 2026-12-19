package cn.tongshi.lookup;

import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-offline, zero-dependency Chinese pinyin-initial helper.
 * Uses standard GB18030 level-1 area boundaries (0xB0A1..0xD7F9) plus a curated
 * table of common level-2 surnames and power-grid place characters.
 */
public final class PinyinHelper {
    private static final Charset GB18030 = Charset.forName("GB18030");
    private static final int[] GB_BOUNDARIES = {
            0xB0A1, 0xB0C5, 0xB2C1, 0xB4EE, 0xB6EA, 0xB7A2, 0xB8C1, 0xB9FE,
            0xBBF7, 0xBFA6, 0xC0AC, 0xC2E8, 0xC4C3, 0xC5B6, 0xC5BE, 0xC6DA,
            0xC8BB, 0xC8F6, 0xCBFA, 0xCDDA, 0xCEF4, 0xD1B9, 0xD4D1
    };
    private static final char[] GB_INITIALS = {
            'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h',
            'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q',
            'r', 's', 't', 'w', 'x', 'y', 'z'
    };
    private static final Map<Character, Character> EXTRA = new HashMap<>();

    static {
        String[][] groups = {
                {"b", "亳邴"},
                {"c", "岑宸驰"},
                {"d", "窦埭"},
                {"f", "畈"},
                {"g", "垴"},
                {"h", "昊皓潢荟"},
                {"j", "嵇靳婧莒骏泾"},
                {"k", "鲲"},
                {"l", "崂岚琳麟栾漯"},
                {"m", "淼缪茗闵"},
                {"n", ""},
                {"p", "鹏坪邳濮"},
                {"q", "琪麒杞覃衢"},
                {"r", "睿芮"},
                {"s", "晟泗睢"},
                {"t", "滕婷霆"},
                {"w", "玮雯汶邬圩"},
                {"x", "曦娴骁鑫轩萱"},
                {"y", "娅闫鄢焱垚驿沂颍昱苑峪塬"},
                {"z", "柘淄梓"}
        };
        for (String[] g : groups) {
            char init = g[0].charAt(0);
            String chars = g[1];
            for (int i = 0; i < chars.length(); i++) {
                EXTRA.put(chars.charAt(i), init);
            }
        }
    }

    private PinyinHelper() {}

    /** Converts text to lowercase pinyin initials + lowercase ASCII alphanumerics. */
    public static String initials(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) {
                out.append(ch);
            } else if (ch >= 'A' && ch <= 'Z') {
                out.append((char) (ch + ('a' - 'A')));
            } else if (ch >= '\uFF10' && ch <= '\uFF19') {
                out.append((char) ('0' + (ch - '\uFF10')));
            } else if (ch >= '\uFF21' && ch <= '\uFF3A') {
                out.append((char) ('a' + (ch - '\uFF21')));
            } else if (ch >= '\uFF41' && ch <= '\uFF5A') {
                out.append((char) ('a' + (ch - '\uFF41')));
            } else if (ch >= '\u4E00' && ch <= '\u9FFF') {
                char initial = charInitial(ch);
                if (initial != 0) out.append(initial);
            }
        }
        return out.toString();
    }

    /** Returns true if query has length >= 2 and consists purely of ASCII letters. */
    public static boolean isAsciiLetters(String s) {
        if (s == null) return false;
        String trimmed = s.trim();
        if (trimmed.length() < 2) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z'))) return false;
        }
        return true;
    }

    public static String normalizeQuery(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    private static char charInitial(char ch) {
        Character mapped = EXTRA.get(ch);
        if (mapped != null) return mapped;
        byte[] bytes = String.valueOf(ch).getBytes(GB18030);
        if (bytes.length != 2) return 0;
        int code = ((bytes[0] & 0xFF) << 8) | (bytes[1] & 0xFF);
        if (code < 0xB0A1 || code > 0xD7F9) return 0;
        for (int i = GB_BOUNDARIES.length - 1; i >= 0; i--) {
            if (code >= GB_BOUNDARIES[i]) return GB_INITIALS[i];
        }
        return 0;
    }
}
