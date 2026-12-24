package cn.tongshi.lookup;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.Result;
import com.google.zxing.common.BitArray;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.multi.GenericMultipleBarcodeReader;
import com.google.zxing.oned.Code128Reader;
import com.google.zxing.oned.ITFReader;
import com.google.zxing.oned.OneDReader;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Reused by one camera worker. Fast meter-label rows first; broad recovery is infrequent. */
public final class LiveBarcodeDecoder {
    public static final float GUIDE_CENTER_Y = .44f;
    public static final float GUIDE_SIDE_MARGIN = .09f;
    private static final int FALLBACK_INTERVAL = 4;
    private final ScanRules rules;
    private final Map<DecodeHintType, Object> fastHints = new EnumMap<>(DecodeHintType.class);
    private final Map<DecodeHintType, Object> broadHints = new EnumMap<>(DecodeHintType.class);
    private final OneDReader fastReader;
    private final MultiFormatReader broadReader = new MultiFormatReader();
    private final GenericMultipleBarcodeReader multipleReader;
    private volatile int[] region;
    private byte[] roiRotation = new byte[0];
    private byte[] fullRotation = new byte[0];
    private int frameNumber;
    private boolean usedFallback;
    private int fastPixels;
    private int rotatedPixels;
    private BooleanSupplier cancelled = () -> false;

    public LiveBarcodeDecoder(ScanRules rules) {
        this.rules = rules;
        fastHints.put(DecodeHintType.POSSIBLE_FORMATS,
                Arrays.asList(BarcodeFormat.CODE_128, BarcodeFormat.ITF));
        // This hint helps ITF decode unusual lengths. Exact acceptance still happens on every
        // result: ITF permits lengths above its maximum and Code 128 ignores ALLOWED_LENGTHS.
        if (rules.enabled()) fastHints.put(DecodeHintType.ALLOWED_LENGTHS, rules.lengths());
        broadHints.putAll(fastHints);
        broadHints.put(DecodeHintType.POSSIBLE_FORMATS, Arrays.asList(BarcodeFormat.CODE_128,
                BarcodeFormat.CODE_39, BarcodeFormat.CODE_93, BarcodeFormat.ITF,
                BarcodeFormat.EAN_13, BarcodeFormat.EAN_8, BarcodeFormat.UPC_A,
                BarcodeFormat.UPC_E, BarcodeFormat.QR_CODE, BarcodeFormat.DATA_MATRIX));
        broadHints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        broadHints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        fastReader = new AcceptedRows();
        broadReader.setHints(broadHints);
        multipleReader = new GenericMultipleBarcodeReader(broadReader);
    }

    public void setRegion(int[] value) { region = value == null ? null : value.clone(); }
    public boolean lastUsedFallback() { return usedFallback; }
    public int lastFastPixels() { return fastPixels; }
    public int lastRotatedPixels() { return rotatedPixels; }

    public String decode(byte[] frame, int width, int height, int displayOrientation,
                  boolean forceFallback, BooleanSupplier isCancelled) {
        usedFallback = false;
        fastPixels = rotatedPixels = 0;
        cancelled = isCancelled;
        if (frame == null || width <= 0 || height <= 0
                || (long) width * height > frame.length || isCancelled.getAsBoolean()) return null;
        int[] crop = region;
        if (crop == null || crop.length < 4 || crop[0] < 0 || crop[1] < 0 || crop[2] <= 0
                || crop[3] <= 0 || (long) crop[0] + crop[2] > width
                || (long) crop[1] + crop[3] > height) {
            boolean portrait = displayOrientation == 90 || displayOrientation == 270;
            crop = roiForPreview(width, height, displayOrientation,
                    portrait ? height : width, portrait ? width : height, 1f);
        }
        frameNumber++;
        try {
            int left = crop[0], top = crop[1], cropW = crop[2], cropH = crop[3];
            fastPixels = cropW * cropH;
            PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(frame,
                    width, height, left, top, cropW, cropH, false);
            if (roiRotation.length < fastPixels) roiRotation = new byte[fastPixels];
            boolean portrait = displayOrientation == 90 || displayOrientation == 270;
            String found;
            if (portrait) {
                rotateCrop(frame, width, left, top, cropW, cropH, roiRotation);
                rotatedPixels += fastPixels;
                found = fast(new PlanarYUVLuminanceSource(roiRotation, cropH, cropW,
                        0, 0, cropH, cropW, false));
                if (found != null) return found;
                found = fast(source);
            } else {
                found = fast(source);
                if (found != null) return found;
                rotateCrop(frame, width, left, top, cropW, cropH, roiRotation);
                rotatedPixels += fastPixels;
                found = fast(new PlanarYUVLuminanceSource(roiRotation, cropH, cropW,
                        0, 0, cropH, cropW, false));
            }
            if (found != null) return found;
            checkCancelled();
            // The fixed guide avoids full-frame work on every frame. If it misses, try a
            // tight 1D crop inside the guide before paying for the broad/full fallback.
            if (portrait) {
                found = locate(roiRotation, cropH, cropW);
                if (found != null) { usedFallback = true; return found; }
            }
            // Every other failed frame gets one display-oriented full-frame 1D locator pass.
            // This catches labels below/above the guide without scanning 10 formats per frame.
            if ((frameNumber & 1) == 1 || forceFallback) {
                checkCancelled();
                if (portrait) {
                    if (fullRotation.length < width * height) fullRotation = new byte[width * height];
                    rotateCrop(frame, width, 0, 0, width, height, fullRotation);
                    rotatedPixels += width * height;
                    found = locate(fullRotation, height, width);
                } else {
                    found = locate(frame, width, height);
                }
                if (found != null) { usedFallback = true; return found; }
            }
            if (!forceFallback && frameNumber % FALLBACK_INTERVAL != 0) return null;
            usedFallback = true;
            // Only the fourth unsuccessful frame pays for all formats, dense row scanning and
            // a full-frame rotation. Buffers are reused across frames and zoom generations.
            PlanarYUVLuminanceSource full = new PlanarYUVLuminanceSource(frame, width, height,
                    0, 0, width, height, false);
            found = broad(full, false);
            if (found != null) return found;
            checkCancelled();
            if (fullRotation.length < width * height) fullRotation = new byte[width * height];
            rotateCrop(frame, width, 0, 0, width, height, fullRotation);
            rotatedPixels += width * height;
            PlanarYUVLuminanceSource rotated = new PlanarYUVLuminanceSource(fullRotation,
                    height, width, 0, 0, height, width, false);
            found = broad(rotated, false);
            if (found != null) return found;
            found = broad(full, true);
            if (found != null) return found;
            return broad(rotated, true);
        } catch (CancellationException ignored) {
            return null;
        }
    }

    private String fast(PlanarYUVLuminanceSource source) {
        checkCancelled();
        try {
            Result result = fastReader.decode(new BinaryBitmap(new HybridBinarizer(source)), fastHints);
            String value = result.getText();
            return rules.accepts(value) ? value.trim() : null;
        } catch (ReaderException | IllegalArgumentException ignored) {
            return null;
        } finally { fastReader.reset(); }
    }

    private String locate(byte[] image, int width, int height) {
        checkCancelled();
        List<String> values = BarcodeLocator.locate(image, width, height, rules, cancelled,
                System.nanoTime());
        return values.isEmpty() ? null : values.get(0);
    }

    private String broad(PlanarYUVLuminanceSource source, boolean inverted) {
        checkCancelled();
        BinaryBitmap binary = new BinaryBitmap(new HybridBinarizer(inverted ? source.invert() : source));
        try {
            // The usual recovery case already contains one valid code. Return it before
            // recursively searching every surrounding region for additional candidates.
            try {
                Result first = broadReader.decodeWithState(binary);
                if (rules.accepts(first.getText())) return first.getText().trim();
            } catch (ReaderException ignored) { return null; }
            checkCancelled();
            Result[] results = multipleReader.decodeMultiple(binary, broadHints);
            for (Result result : results) {
                checkCancelled();
                if (rules.accepts(result.getText())) return result.getText().trim();
            }
        } catch (ReaderException | IllegalArgumentException ignored) {
            // Keep looking in another direction and in later frames after an unrelated code.
        } finally { broadReader.reset(); }
        return null;
    }

    private void checkCancelled() {
        if (cancelled.getAsBoolean()) throw new CancellationException();
    }

    /** A wrong-length row must not stop OneDReader from examining its other sample rows. */
    private final class AcceptedRows extends OneDReader {
        private final Code128Reader code128 = new Code128Reader();
        private final ITFReader itf = new ITFReader();

        @Override public Result decodeRow(int rowNumber, BitArray row,
                                          Map<DecodeHintType, ?> hints) throws NotFoundException {
            checkCancelled();
            try {
                Result result = code128.decodeRow(rowNumber, row, hints);
                if (rules.accepts(result.getText())) return result;
            } catch (ReaderException ignored) { }
            checkCancelled();
            try {
                Result result = itf.decodeRow(rowNumber, row, hints);
                if (rules.accepts(result.getText())) return result;
            } catch (ReaderException ignored) { }
            throw NotFoundException.getNotFoundInstance();
        }

        @Override public void reset() { code128.reset(); itf.reset(); }
    }

    private static void rotateCrop(byte[] frame, int stride, int left, int top,
                                   int width, int height, byte[] target) {
        for (int y = 0; y < height; y++) {
            int offset = (top + y) * stride + left;
            for (int x = 0; x < width; x++) target[x * height + height - 1 - y] = frame[offset + x];
        }
    }

    public static float guideHalfHeight(int viewHeight, float density) {
        return Math.min(105f * density, viewHeight * .14f);
    }

    /** Inverse of the exact center-cropped, rotated camera preview used by ScannerActivity. */
    public static int[] roiForPreview(int frameW, int frameH, int orientation,
                              int viewW, int viewH, float density) {
        boolean portrait = orientation == 90 || orientation == 270;
        int previewW = portrait ? frameH : frameW, previewH = portrait ? frameW : frameH;
        float scale = Math.max((float) viewW / previewW, (float) viewH / previewH);
        float offsetX = (previewW * scale - viewW) / 2f;
        float offsetY = (previewH * scale - viewH) / 2f;
        float half = guideHalfHeight(viewH, density);
        float displayLeft = ((GUIDE_SIDE_MARGIN - .03f) * viewW + offsetX) / scale;
        float displayRight = ((1 - GUIDE_SIDE_MARGIN + .03f) * viewW + offsetX) / scale;
        float displayTop = (GUIDE_CENTER_Y * viewH - half - viewH * .03f + offsetY) / scale;
        float displayBottom = (GUIDE_CENTER_Y * viewH + half + viewH * .03f + offsetY) / scale;
        float left, top, right, bottom;
        if (orientation == 90) {
            left = displayTop; top = frameH - displayRight;
            right = displayBottom; bottom = frameH - displayLeft;
        } else if (orientation == 270) {
            left = frameW - displayBottom; top = displayLeft;
            right = frameW - displayTop; bottom = displayRight;
        } else if (orientation == 180) {
            left = frameW - displayRight; top = frameH - displayBottom;
            right = frameW - displayLeft; bottom = frameH - displayTop;
        } else {
            left = displayLeft; top = displayTop; right = displayRight; bottom = displayBottom;
        }
        int x = Math.max(0, Math.min(frameW - 1, (int) Math.floor(left)));
        int y = Math.max(0, Math.min(frameH - 1, (int) Math.floor(top)));
        int endX = Math.min(frameW, Math.max(x + 1, (int) Math.ceil(right)));
        int endY = Math.min(frameH, Math.max(y + 1, (int) Math.ceil(bottom)));
        return new int[]{x, y, endX - x, endY - y};
    }
}
