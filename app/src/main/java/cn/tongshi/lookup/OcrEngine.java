package cn.tongshi.lookup;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extensible OCR adapter for worn/damaged meter asset barcodes.
 * Extracts likely meter/account/box numbers from text; detects optional native ML Kit/PaddleOCR
 * model plugin if linked in future Gradle builds without bloating the offline APK today.
 */
public final class OcrEngine {
    private static final Pattern CODE_PATTERN = Pattern.compile("[A-Za-z0-9]{8,26}");
    private static final Pattern PURE_DIGITS = Pattern.compile("^[0-9]{8,26}$");

    private OcrEngine() {}

    public static boolean isNativeModelAvailable() {
        String[] candidates = {
            "com.benjaminwan.ocrlibrary.OcrEngine",
            "com.google.mlkit.vision.text.TextRecognition"
        };
        for (String cls : candidates) {
            try {
                Class.forName(cls);
                return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    public static List<String> extractCandidateCodes(String rawText) {
        Set<String> out = new LinkedHashSet<>();
        if (rawText == null || rawText.trim().isEmpty()) return new ArrayList<>();
        // Collapse spaces inside OCR-split numeric groups only when safe (e.g., "3730 0010 0000 1234")
        String cleaned = rawText.replaceAll("(?<=\\d)[\\s\\-](?=\\d)", "");
        Matcher m = CODE_PATTERN.matcher(cleaned);
        while (m.find()) {
            String tok = m.group().trim();
            if (PURE_DIGITS.matcher(tok).matches() || tok.length() >= 10) {
                out.add(tok);
            }
        }
        return new ArrayList<>(out);
    }
}
