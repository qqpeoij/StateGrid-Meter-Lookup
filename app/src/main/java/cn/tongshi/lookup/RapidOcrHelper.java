package cn.tongshi.lookup;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.os.SystemClock;

import com.benjaminwan.ocrlibrary.OcrEngine;
import com.benjaminwan.ocrlibrary.OcrResult;
import com.benjaminwan.ocrlibrary.Point;
import com.benjaminwan.ocrlibrary.TextBlock;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Thread-safe lazy singleton wrapper around bundled RapidOCR (PP-OCRv3 ONNX).
 * Runs 100% offline with zero Google Play Services or network dependency.
 */
public final class RapidOcrHelper {
    public static final int DEFAULT_MAX_SIDE = 1280;

    public static final class ScanOutcome {
        public final List<String> candidates;
        public final String rawText;
        public final long elapsedMs;
        public final String error;

        public ScanOutcome(List<String> candidates, String rawText, long elapsedMs, String error) {
            this.candidates = candidates == null ? Collections.emptyList() : candidates;
            this.rawText = rawText == null ? "" : rawText;
            this.elapsedMs = elapsedMs;
            this.error = error;
        }
    }

    private static volatile OcrEngine engine;

    private RapidOcrHelper() {}

    private static synchronized OcrEngine getOrInit(Context context) {
        if (engine != null) return engine;
        engine = new OcrEngine(context.getApplicationContext());
        return engine;
    }

    /** Exposes the shared lazy-loaded PP-OCRv3 singleton to secondary modules (e.g., MeterCheck). */
    public static synchronized OcrEngine sharedEngine(Context context) {
        return getOrInit(context);
    }

    public static synchronized ScanOutcome recognizeBitmap(Context context, Bitmap source, ScanRules rules) {
        long start = SystemClock.uptimeMillis();
        if (source == null || source.isRecycled()) {
            return new ScanOutcome(Collections.emptyList(), "", 0L, "未获取到有效图像");
        }
        Bitmap working = null;
        boolean ownsWorking = false;
        Bitmap rotated = null;
        try {
            OcrEngine ocr = getOrInit(context);
            working = prepareInput(source, DEFAULT_MAX_SIDE);
            ownsWorking = working != source;

            PassResult first = runSinglePass(ocr, working, rules);
            if (!first.candidates.isEmpty()) {
                return new ScanOutcome(first.candidates, first.rawText, SystemClock.uptimeMillis() - start, null);
            }

            // If portrait orientation yielded no meter digits, retry once rotated 90 degrees.
            if (working.getHeight() > working.getWidth()) {
                rotated = rotateBitmap(working, 90);
                PassResult second = runSinglePass(ocr, rotated, rules);
                String combinedRaw = first.rawText.isEmpty() ? second.rawText
                        : (second.rawText.isEmpty() ? first.rawText : first.rawText + "\n" + second.rawText);
                return new ScanOutcome(second.candidates, combinedRaw, SystemClock.uptimeMillis() - start, null);
            }
            return new ScanOutcome(Collections.emptyList(), first.rawText, SystemClock.uptimeMillis() - start, null);
        } catch (Throwable err) {
            String msg = err.getMessage();
            if (msg == null || msg.trim().isEmpty()) msg = err.getClass().getSimpleName();
            return new ScanOutcome(Collections.emptyList(), "", SystemClock.uptimeMillis() - start, "离线 OCR 初始化或识别失败：" + msg);
        } finally {
            if (rotated != null && !rotated.isRecycled()) rotated.recycle();
            if (ownsWorking && working != null && !working.isRecycled()) working.recycle();
        }
    }

    private static final class PassResult {
        final List<String> candidates;
        final String rawText;
        PassResult(List<String> candidates, String rawText) {
            this.candidates = candidates;
            this.rawText = rawText;
        }
    }

    private static PassResult runSinglePass(OcrEngine ocr, Bitmap input, ScanRules rules) {
        int maxSide = Math.max(input.getWidth(), input.getHeight());
        Bitmap output = Bitmap.createBitmap(input.getWidth(), input.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            OcrResult res = ocr.detect(input, output, 50, maxSide, 0.5f, 0.3f, 1.6f, true, true);
            if (res == null) return new PassResult(Collections.emptyList(), "");
            List<MeterOcrParser.TextBox> boxes = new ArrayList<>();
            ArrayList<TextBlock> blocks = res.getTextBlocks();
            if (blocks != null) {
                for (TextBlock tb : blocks) {
                    if (tb == null || tb.getText() == null || tb.getText().trim().isEmpty()) continue;
                    int left = 0, top = 0, right = 0, bottom = 0;
                    ArrayList<Point> pts = tb.getBoxPoint();
                    if (pts != null && !pts.isEmpty()) {
                        left = Integer.MAX_VALUE;
                        top = Integer.MAX_VALUE;
                        right = Integer.MIN_VALUE;
                        bottom = Integer.MIN_VALUE;
                        for (Point p : pts) {
                            if (p == null) continue;
                            if (p.getX() < left) left = p.getX();
                            if (p.getY() < top) top = p.getY();
                            if (p.getX() > right) right = p.getX();
                            if (p.getY() > bottom) bottom = p.getY();
                        }
                    }
                    if (left == Integer.MAX_VALUE) { left = 0; top = 0; right = 0; bottom = 0; }
                    boxes.add(new MeterOcrParser.TextBox(tb.getText(), left, top, right, bottom, tb.getBoxScore()));
                }
            }
            List<String> candidates = MeterOcrParser.extractCandidates(boxes, rules);
            String raw = res.getStrRes() == null ? "" : res.getStrRes().trim();
            return new PassResult(candidates, raw);
        } finally {
            if (!output.isRecycled()) output.recycle();
        }
    }

    private static Bitmap prepareInput(Bitmap source, int maxSide) {
        int w = source.getWidth();
        int h = source.getHeight();
        int curMax = Math.max(w, h);
        Bitmap base = source;
        if (curMax > maxSide) {
            float scale = (float) maxSide / curMax;
            int nw = Math.max(1, Math.round(w * scale));
            int nh = Math.max(1, Math.round(h * scale));
            base = Bitmap.createScaledBitmap(source, nw, nh, true);
        }
        if (base.getConfig() != Bitmap.Config.ARGB_8888) {
            Bitmap copy = base.copy(Bitmap.Config.ARGB_8888, false);
            if (base != source && !base.isRecycled()) base.recycle();
            return copy;
        }
        return base;
    }

    /** Crops the NV21 preview frame around roi (+22% padding), decodes ARGB_8888, and rotates upright. */
    public static Bitmap nv21RoiToBitmap(byte[] nv21, int frameW, int frameH, int[] roi, int displayOrientation) {
        if (nv21 == null || frameW <= 0 || frameH <= 0 || nv21.length < frameW * frameH) return null;
        int left = 0, top = 0, right = frameW, bottom = frameH;
        if (roi != null && roi.length >= 4 && roi[2] > 0 && roi[3] > 0) {
            int padX = Math.round(roi[2] * 0.22f);
            int padY = Math.round(roi[3] * 0.22f);
            left = Math.max(0, roi[0] - padX) & ~1;
            top = Math.max(0, roi[1] - padY) & ~1;
            right = Math.min(frameW, roi[0] + roi[2] + padX);
            bottom = Math.min(frameH, roi[1] + roi[3] + padY);
            right = right - (right % 2);
            bottom = bottom - (bottom % 2);
            if (right - left < 16 || bottom - top < 16) {
                left = 0; top = 0; right = frameW; bottom = frameH;
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(4096, (right - left) * (bottom - top) / 2));
        YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, frameW, frameH, null);
        if (!yuv.compressToJpeg(new Rect(left, top, right, bottom), 95, baos)) return null;
        byte[] jpeg = baos.toByteArray();
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap crop = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opts);
        if (crop == null) return null;
        int deg = ((displayOrientation % 360) + 360) % 360;
        if (deg == 0) return crop;
        Bitmap rotated = rotateBitmap(crop, deg);
        if (rotated != crop && !crop.isRecycled()) crop.recycle();
        return rotated;
    }

    private static Bitmap rotateBitmap(Bitmap src, int degrees) {
        if (degrees == 0) return src;
        Matrix m = new Matrix();
        m.postRotate(degrees);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
    }
}
