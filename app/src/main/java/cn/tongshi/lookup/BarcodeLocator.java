package cn.tongshi.lookup;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.Result;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Pure luminance 1D locator. Finds a dense horizontal bar band, crops it with a white quiet
 * zone and tries a small set of margins. Used by still-photo decoding and as a low-frequency
 * live fallback when the fixed guide ROI misses a label.
 */
final class BarcodeLocator {
    private static final int WHITE_PAD = 8;
    private static final int MIN_ROW_SCORE = 34;

    private BarcodeLocator() { }

    static List<String> locate(byte[] pixels, int width, int height, ScanRules rules,
                               BooleanSupplier cancelled, long started) {
        List<String> results = new ArrayList<>();
        if (width < 200 || height < 120) return results;
        int win = Math.max(120, Math.min(360, width * 3 / 10));
        if (win >= width - 2) return results;
        int[] score = new int[height], prefix = new int[width];
        for (int y = 0; y < height; y++) {
            checkCancelled(cancelled);
            if (System.nanoTime() - started > 7_000_000_000L) return results;
            int min = 255, max = 0, row = y * width;
            for (int x = 0; x < width; x++) {
                int value = pixels[row + x] & 255;
                if (value < min) min = value;
                if (value > max) max = value;
            }
            if (max - min < 32) continue;
            int threshold = (min + max) / 2;
            prefix[0] = 0;
            boolean previous = (pixels[row] & 255) < threshold;
            for (int x = 1; x < width; x++) {
                boolean current = (pixels[row + x] & 255) < threshold;
                prefix[x] = prefix[x - 1] + (current != previous ? 1 : 0);
                previous = current;
            }
            int best = 0;
            for (int x = 0; x + win <= width; x++) {
                int count = prefix[x + win - 1] - prefix[x];
                if (count > best) best = count;
            }
            score[y] = best;
        }
        int runStart = -1, bestStart = -1, bestEnd = -1, bestLength = 0;
        for (int y = 0; y <= height; y++) {
            boolean strong = y < height && score[y] >= MIN_ROW_SCORE;
            if (strong && runStart < 0) runStart = y;
            if (!strong && runStart >= 0) {
                int end = y - 1, length = end - runStart + 1;
                if (length >= 16 && length > bestLength) {
                    bestStart = runStart; bestEnd = end; bestLength = length;
                }
                runStart = -1;
            }
        }
        if (bestStart < 0) return results;
        int y0 = bestStart, y1 = bestEnd, bandHeight = y1 - y0 + 1;
        int[] histogram = new int[256];
        for (int y = y0; y <= y1; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) histogram[pixels[row + x] & 255]++;
        }
        int total = bandHeight * width, cumulative = 0, p20 = 0, p70 = 0;
        for (int i = 0; i < 256; i++) {
            cumulative += histogram[i];
            if (p20 == 0 && cumulative * 100 >= total * 20) p20 = i;
            if (cumulative * 100 >= total * 70) { p70 = i; break; }
        }
        int threshold = Math.max(35, Math.min(230, (p20 + p70) / 2));
        int[] columns = new int[width];
        for (int y = y0; y <= y1; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++)
                if ((pixels[row + x] & 255) < threshold) columns[x]++;
        }
        int minDark = Math.max(3, bandHeight / 5), maxGap = Math.max(12, width / 40);
        List<int[]> clusters = new ArrayList<>();
        int clusterStart = -1, lastDark = -1;
        for (int x = 0; x < width; x++) {
            if (columns[x] >= minDark) {
                if (clusterStart < 0) clusterStart = x;
                lastDark = x;
            } else if (clusterStart >= 0 && x - lastDark > maxGap) {
                clusters.add(new int[]{clusterStart, lastDark});
                clusterStart = -1;
            }
        }
        if (clusterStart >= 0) clusters.add(new int[]{clusterStart, lastDark});
        int[] chosen = null;
        int chosenWidth = 0;
        for (int[] cluster : clusters) {
            int clusterWidth = cluster[1] - cluster[0] + 1;
            if (clusterWidth >= 80 && clusterWidth < width * .92 && clusterWidth > chosenWidth) {
                chosen = cluster; chosenWidth = clusterWidth;
            }
        }
        if (chosen == null) return results;
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Arrays.asList(BarcodeFormat.CODE_128, BarcodeFormat.ITF));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        int[] marginsX = {6, 10, 14, 18}, marginsY = {8, 12, 16};
        for (int marginY : marginsY) {
            for (int marginX : marginsX) {
                checkCancelled(cancelled);
                if (System.nanoTime() - started > 7_000_000_000L) return results;
                int left = Math.max(0, chosen[0] - marginX);
                int top = Math.max(0, y0 - marginY);
                int right = Math.min(width - 1, chosen[1] + marginX);
                int bottom = Math.min(height - 1, y1 + marginY);
                int cropWidth = right - left + 1, cropHeight = bottom - top + 1;
                byte[] crop = cropWithPadding(pixels, width, height, left, top, cropWidth, cropHeight);
                String value = decodeCrop(crop, cropWidth + WHITE_PAD * 2,
                        cropHeight + WHITE_PAD * 2, rules, hints);
                if (value != null) { results.add(value); return results; }
            }
        }
        return results;
    }

    private static byte[] cropWithPadding(byte[] pixels, int width, int height,
                                           int left, int top, int cropWidth, int cropHeight) {
        int outWidth = cropWidth + WHITE_PAD * 2, outHeight = cropHeight + WHITE_PAD * 2;
        byte[] output = new byte[outWidth * outHeight];
        Arrays.fill(output, (byte) 255);
        for (int y = 0; y < cropHeight; y++)
            System.arraycopy(pixels, (top + y) * width + left, output,
                    (y + WHITE_PAD) * outWidth + WHITE_PAD, cropWidth);
        return output;
    }

    private static String decodeCrop(byte[] crop, int width, int height, ScanRules rules,
                                     Map<DecodeHintType, Object> hints) {
        String value = decodePasses(crop, width, height, rules, hints);
        if (value != null) return value;
        if ((long) width * height * 4 > 4_000_000L) return null;
        return decodePasses(scale2x(crop, width, height), width * 2, height * 2, rules, hints);
    }

    private static String decodePasses(byte[] crop, int width, int height, ScanRules rules,
                                        Map<DecodeHintType, Object> hints) {
        for (int pass = 0; pass < 3; pass++) {
            try {
                LuminanceSource source = new PlanarYUVLuminanceSource(crop, width, height,
                        0, 0, width, height, false);
                if (pass == 2) source = source.invert();
                BinaryBitmap binary = new BinaryBitmap(pass == 1
                        ? new GlobalHistogramBinarizer(source) : new HybridBinarizer(source));
                MultiFormatReader reader = new MultiFormatReader();
                reader.setHints(hints);
                try {
                    Result result = reader.decodeWithState(binary);
                    if (result != null && rules.accepts(result.getText()))
                        return result.getText().trim();
                } finally {
                    reader.reset();
                }
            } catch (ReaderException | IllegalArgumentException ignored) {
                // Try the other binarizer, then the inverted image.
            }
        }
        return null;
    }

    private static byte[] scale2x(byte[] source, int width, int height) {
        int outWidth = width * 2, outHeight = height * 2;
        byte[] output = new byte[outWidth * outHeight];
        for (int y = 0; y < outHeight; y++) {
            double sourceY = (y + .5) / 2 - .5;
            int y0 = (int) Math.floor(sourceY);
            double fy = sourceY - y0;
            if (y0 < 0) { y0 = 0; fy = 0; }
            int y1 = Math.min(height - 1, y0 + 1);
            if (y0 >= height) y0 = height - 1;
            for (int x = 0; x < outWidth; x++) {
                double sourceX = (x + .5) / 2 - .5;
                int x0 = (int) Math.floor(sourceX);
                double fx = sourceX - x0;
                if (x0 < 0) { x0 = 0; fx = 0; }
                int x1 = Math.min(width - 1, x0 + 1);
                if (x0 >= width) x0 = width - 1;
                double a = (source[y0 * width + x0] & 255) * (1 - fx)
                        + (source[y0 * width + x1] & 255) * fx;
                double b = (source[y1 * width + x0] & 255) * (1 - fx)
                        + (source[y1 * width + x1] & 255) * fx;
                int value = (int) Math.round(a * (1 - fy) + b * fy);
                output[y * outWidth + x] = (byte) Math.max(0, Math.min(255, value));
            }
        }
        return output;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new CancellationException();
    }
}
