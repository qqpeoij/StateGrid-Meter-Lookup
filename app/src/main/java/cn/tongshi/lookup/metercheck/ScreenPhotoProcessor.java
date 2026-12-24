package cn.tongshi.lookup.metercheck;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ExifInterface;
import android.net.Uri;
import android.util.Log;

import com.benjaminwan.ocrlibrary.OcrEngine;
import com.benjaminwan.ocrlibrary.OcrResult;
import com.benjaminwan.ocrlibrary.Point;
import com.benjaminwan.ocrlibrary.TextBlock;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Offline computer-screen & A4 printed table OCR processor built on bundled RapidOCR (PP-OCRv3 ONNX),
 * with:
 * - automatic 0°/90°/270° sideways-scan orientation detection
 * - 3-strip high-res overlapping OCR for dense 40~60 row A4 sheets
 * - optional Baidu AI Cloud `accurate` (with location) full-page re-recognition
 */
public final class ScreenPhotoProcessor {
    private static final String TAG = "MeterCheck";
    private static final int MAX_WORK_SIDE = 2400;
    private static final int PROBE_MAX_SIDE = 1024;
    private static final int CROP_JPEG_QUALITY = 86;
    public static final String LAST_FULL_FILE_NAME = "last_full_ocr.jpg";
    
    private static volatile int lastAppliedRotation = -1;

    public static void resetSessionRotation() { lastAppliedRotation = -1; }

    public static final class QualityReport {
        public final double blurScore;
        public final double glareRatio;
        public final boolean blurry;
        public final boolean glare;
        public final String hint;

        public QualityReport(double blurScore, double glareRatio, boolean blurry, boolean glare, String hint) {
            this.blurScore = blurScore;
            this.glareRatio = glareRatio;
            this.blurry = blurry;
            this.glare = glare;
            this.hint = hint;
        }
    }

    public static final class ProcessOutcome {
        public final List<TableOcrCluster.ParsedRow> rows;
        public final TableOcrCluster.ColumnBands detectedBands;
        public final QualityReport quality;
        public final int imageWidth;
        public final int imageHeight;
        public final int headerRowsSkipped;
        public final long elapsedMs;
        public final String previewPath;
        public final int appliedRotation;
        public final TableOcrCluster.TableColumnMap detectedTableCols;
        public final String columnSummary;

        public ProcessOutcome(List<TableOcrCluster.ParsedRow> rows, TableOcrCluster.ColumnBands detectedBands,
                              QualityReport quality, int imageWidth, int imageHeight,
                              int headerRowsSkipped, long elapsedMs, String previewPath, int appliedRotation) {
            this(rows, detectedBands, quality, imageWidth, imageHeight,
                    headerRowsSkipped, elapsedMs, previewPath, appliedRotation, null, "");
        }

        public ProcessOutcome(List<TableOcrCluster.ParsedRow> rows, TableOcrCluster.ColumnBands detectedBands,
                              QualityReport quality, int imageWidth, int imageHeight,
                              int headerRowsSkipped, long elapsedMs, String previewPath, int appliedRotation,
                              TableOcrCluster.TableColumnMap detectedTableCols, String columnSummary) {
            this.rows = rows;
            this.detectedBands = detectedBands;
            this.quality = quality;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
            this.headerRowsSkipped = headerRowsSkipped;
            this.elapsedMs = elapsedMs;
            this.previewPath = previewPath;
            this.appliedRotation = appliedRotation;
            this.detectedTableCols = detectedTableCols;
            this.columnSummary = columnSummary == null ? "" : columnSummary;
        }
    }

    private ScreenPhotoProcessor() {}

    private static synchronized OcrEngine getEngine(Context ctx) {
        return cn.tongshi.lookup.RapidOcrHelper.sharedEngine(ctx);
    }

    public static File getLastFullFile(Context ctx) {
        File dir = new File(ctx.getCacheDir(), "mc-tmp");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, LAST_FULL_FILE_NAME);
    }

    public static synchronized ProcessOutcome processImage(
            Context ctx,
            Uri uri,
            File file,
            float[] quadNormalized,
            TableOcrCluster.ColumnBands overrideBands,
            float lowConfThresh,
            int sourcePage,
            boolean splitStrips
    ) throws IOException {
        long t0 = System.currentTimeMillis();
        Bitmap raw = loadOrientedBitmap(ctx, uri, file, MAX_WORK_SIDE);
        if (raw == null) throw new IOException("无法读取图片文件");

        Bitmap working = raw;
        if (quadNormalized != null && quadNormalized.length == 8) {
            Bitmap warped = perspectiveWarp(raw, quadNormalized);
            if (warped != null && warped != raw) {
                raw.recycle();
                working = warped;
            }
        }

        OcrEngine ocr = getEngine(ctx);

        // Auto-detect sideways 90° / 270° scans (common for photographed/scanned A4 sheets!)
        int bestRot = detectBestRotation(ocr, working, overrideBands != null ? lastAppliedRotation : -1);
        lastAppliedRotation = bestRot;
        if (bestRot != 0) {
            Bitmap rotated = rotateBitmap(working, bestRot);
            if (rotated != working) {
                working.recycle();
                working = rotated;
            }
        }

        saveFullCache(ctx, working);
        QualityReport quality = assessQuality(working);
        String previewName = savePreview(ctx, working);

        Bitmap enhanced = enhanceForPrintAndMonitor(working);
        List<TableOcrCluster.OcrCell> cells;
        try {
            if (splitStrips && enhanced.getHeight() >= 1350) {
                cells = runThreeStrips(ocr, enhanced);
            } else {
                cells = runSinglePass(ocr, enhanced, 0, Math.min(MAX_WORK_SIDE, Math.max(enhanced.getWidth(), enhanced.getHeight())), false);
            }
        } finally {
            if (enhanced != working) enhanced.recycle();
        }

        TableOcrCluster.PageParseResult parsed = TableOcrCluster.parsePage(
                cells, working.getWidth(), working.getHeight(), overrideBands, lowConfThresh, sourcePage);

        File cropsDir = new File(ctx.getFilesDir(), "mc-crops");
        if (!cropsDir.exists()) cropsDir.mkdirs();
        for (TableOcrCluster.ParsedRow row : parsed.rows) {
            if (row.cropRect != null) {
                row.cropPath = saveCrop(working, row.cropRect, cropsDir);
            }
        }
        int w = working.getWidth(), h = working.getHeight();
        long elapsed = System.currentTimeMillis() - t0;
        Log.i(TAG, "OCR page=" + sourcePage + " rot=" + bestRot + " size=" + w + "x" + h
                + " cells=" + cells.size() + " rows=" + parsed.rows.size() + " ms=" + elapsed);
        working.recycle();
        return new ProcessOutcome(parsed.rows, parsed.detectedBands, quality, w, h,
                parsed.headerRowSkipped, elapsed, previewName, bestRot);
    }

    /**
     * Fast orientation detector using a downscaled probe pass.
     * Scores 0° first; if text looks sideways (tall vertical boxes) or yields few horizontal digit lines,
     * tests +90° CW and +270° CCW and picks the rotation producing the most crisp 22-digit/long-digit lines.
     */
    private static int detectBestRotation(OcrEngine ocr, Bitmap full, int preferredRot) {
        Bitmap probe = scaleMaxSide(full, PROBE_MAX_SIDE);
        try {
            // Fast-path for continuation pages (pages 2~N): test preferredRot first!
            if (preferredRot == 90 || preferredRot == 270) {
                Bitmap pPref = rotateBitmap(probe, preferredRot);
                List<TableOcrCluster.OcrCell> cPref;
                try { cPref = runSinglePass(ocr, pPref, 0, PROBE_MAX_SIDE, true); }
                finally { pPref.recycle(); }
                int sPref = scoreOrientation(cPref);
                int hPref = countHorizontalBoxes(cPref);
                int vPref = countVerticalBoxes(cPref);
                int uPref = countUprightBlocks(cPref);
                if (sPref >= 120 && hPref >= vPref * 2 && uPref >= 0) {
                    Log.i(TAG, "Orientation fast-hit pref=" + preferredRot + " score=" + sPref + "(u=" + uPref + ",h=" + hPref + ",v=" + vPref + ")");
                    return preferredRot;
                }
            }

            List<TableOcrCluster.OcrCell> c0 = runSinglePass(ocr, probe, 0, PROBE_MAX_SIDE, true);
            int s0 = scoreOrientation(c0);
            int vert0 = countVerticalBoxes(c0);
            int horiz0 = countHorizontalBoxes(c0);
            int up0 = countUprightBlocks(c0);
            // Clearly upright with plenty of horizontal long-digit hits -> keep 0° immediately!
            if (s0 >= 120 && horiz0 >= vert0 * 2 && up0 >= 0) {
                return 0;
            }
            Bitmap p90 = rotateBitmap(probe, 90);
            List<TableOcrCluster.OcrCell> c90;
            try { c90 = runSinglePass(ocr, p90, 0, PROBE_MAX_SIDE, true); }
            finally { p90.recycle(); }
            int s90 = scoreOrientation(c90);
            int up90 = countUprightBlocks(c90);
            int h90 = countHorizontalBoxes(c90);
            int v90 = countVerticalBoxes(c90);
            // Clear upright hit at 90° -> skip 270° probe to save ~3s per page!
            if (s90 >= 1000 && up90 >= 10 && h90 >= v90 * 2 && s90 > s0 + 200) {
                Log.i(TAG, "Orientation fast-hit 90° score=" + s90 + "(u=" + up90 + ") vs 0°=" + s0);
                return 90;
            }

            Bitmap p270 = rotateBitmap(probe, 270);
            List<TableOcrCluster.OcrCell> c270;
            try { c270 = runSinglePass(ocr, p270, 0, PROBE_MAX_SIDE, true); }
            finally { p270.recycle(); }
            int s270 = scoreOrientation(c270);
            int up270 = countUprightBlocks(c270);

            // Multi-page consistency tiebreaker when 90° and 270° score close (e.g., partial page 4!)
            if (preferredRot == 90) s90 += 120;
            else if (preferredRot == 270) s270 += 120;

            Log.i(TAG, "Orientation scores: 0°=" + s0 + "(u=" + up0 + ",h=" + horiz0 + ",v=" + vert0
                    + "), 90°=" + s90 + "(u=" + up90 + "), 270°=" + s270 + "(u=" + up270 + ") pref=" + preferredRot);
            if (s90 >= s0 && s90 >= s270 && s90 > s0 + 10) return 90;
            if (s270 > s0 + 10 && s270 > s90) return 270;
            return 0;
        } finally {
            if (probe != full) probe.recycle();
        }
    }

    /** Positive when RapidOCR cls reports mostly upright (angleIndex==0), negative when upside-down (angleIndex==1). */
    private static int countUprightBlocks(List<TableOcrCluster.OcrCell> cells) {
        int net = 0;
        for (TableOcrCluster.OcrCell c : cells) {
            if (c.width() > c.height() * 1.3f) {
                net += (c.angleIndex == 0 ? 1 : -1);
            }
        }
        return net;
    }

    private static int scoreOrientation(List<TableOcrCluster.OcrCell> cells) {
        int score = 0;
        for (TableOcrCluster.OcrCell c : cells) {
            float w = c.width(), h = c.height();
            boolean horiz = w > h * 1.4f;
            if (horiz) {
                score += 2;
                int digits = countDigits(c.text);
                if (digits >= 18 && digits <= 24) score += 25;
                else if (digits >= 10 && digits <= 16) score += 8;
                if (c.boxScore > 0.75f) score += 1;
                // Strong upright tiebreaker from RapidOCR angle classifier (0=upright, 1=upside-down)!
                score += (c.angleIndex == 0 ? 12 : -12);
            } else if (h > w * 1.8f) {
                score -= 2;
            }
        }
        return score;
    }

    private static int countVerticalBoxes(List<TableOcrCluster.OcrCell> cells) {
        int n = 0;
        for (TableOcrCluster.OcrCell c : cells) if (c.height() > c.width() * 1.8f) n++;
        return n;
    }

    private static int countHorizontalBoxes(List<TableOcrCluster.OcrCell> cells) {
        int n = 0;
        for (TableOcrCluster.OcrCell c : cells) if (c.width() > c.height() * 1.6f) n++;
        return n;
    }

    private static int countDigits(String s) {
        if (s == null) return 0;
        int n = 0;
        for (int i = 0; i < s.length(); i++) { char ch = s.charAt(i); if (ch >= '0' && ch <= '9') n++; }
        return n;
    }

    /** Processes a photo via Baidu `表格文字识别V2` (`/rest/2.0/ocr/v1/table`) for exact row/col separation. */
    public static ProcessOutcome processImageWithBaiduTableV2(
            Context ctx,
            Uri uri,
            File file,
            String apiKey,
            String secretKey,
            TableOcrCluster.TableColumnMap preferredColMap,
            float lowConfThresh,
            int sourcePage,
            boolean usePrevRot
    ) throws IOException {
        long t0 = System.currentTimeMillis();
        Bitmap rawWorking = loadOrientedBitmap(ctx, uri, file, 2200);
        if (rawWorking == null) throw new IOException("无法读取图片文件");
        int preRot = 0;
        try {
            preRot = detectBestRotation(getEngine(ctx), rawWorking, usePrevRot ? lastAppliedRotation : -1);
            lastAppliedRotation = preRot;
        } catch (Throwable ignored) {
            preRot = 0;
        }
        Bitmap working = preRot != 0 ? rotateBitmap(rawWorking, preRot) : rawWorking;
        boolean ownsWorking = (working != rawWorking);
        try {
            saveFullCache(ctx, working);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            working.compress(Bitmap.CompressFormat.JPEG, 92, baos);
            List<BaiduOcrClient.TableResult> tables = BaiduOcrClient.recognizeTableV2(
                    apiKey, secretKey, baos.toByteArray());
            List<TableOcrCluster.ParsedRow> allRows = new ArrayList<>();
            TableOcrCluster.TableColumnMap bestColMap = preferredColMap;
            TableOcrCluster.ColumnBands bestBands = null;
            int totalHdr = 0;
            String colSummary = "";
            int totalGridRows = 0, totalGridCols = 0;
            File cropsDir = new File(ctx.getFilesDir(), "mc-crops");
            if (!cropsDir.exists()) cropsDir.mkdirs();

            int locHits = 0;
            for (BaiduOcrClient.TableResult tr : tables) {
                for (TableOcrCluster.TableGridCell gc : tr.cells) if (gc.right > gc.left && gc.bottom > gc.top) locHits++;
                totalGridRows += tr.rowNum;
                if (tr.colNum > totalGridCols) totalGridCols = tr.colNum;
                TableOcrCluster.TableParseResult tp = TableOcrCluster.parseBaiduTable(
                        tr.rowNum, tr.colNum, tr.cells,
                        working.getWidth(), working.getHeight(),
                        bestColMap, lowConfThresh, sourcePage);
                if (!tp.rows.isEmpty()) {
                    for (TableOcrCluster.ParsedRow r : tp.rows) {
                        if (r.cropRect != null) r.cropPath = saveCrop(working, r.cropRect, cropsDir);
                    }
                    allRows.addAll(tp.rows);
                    if (tp.colMap != null && tp.colMap.assetCol >= 0) bestColMap = tp.colMap;
                    if (tp.bands != null) bestBands = tp.bands;
                    totalHdr += tp.headerRowsSkipped;
                    if (colSummary.isEmpty() && tp.summary != null && !tp.summary.isEmpty()) colSummary = tp.summary;
                }
            }
            String previewName = savePreview(ctx, working);
            long elapsed = System.currentTimeMillis() - t0;
            Log.i(TAG, "TABLE_V2 page=" + sourcePage + " preRot=" + preRot + " tables=" + tables.size()
                    + " locHits=" + locHits
                    + " grid=" + totalGridRows + "x" + totalGridCols + " size=" + working.getWidth() + "x" + working.getHeight()
                    + " rows=" + allRows.size() + " cols=[" + colSummary + "] ms=" + elapsed);
            if (!allRows.isEmpty()) {
                TableOcrCluster.ParsedRow s0 = allRows.get(0);
                Log.i(TAG, "TABLE_V2_SAMPLE p=" + sourcePage + " asset=" + s0.assetNo
                        + " acc=" + s0.accountNo + " name=" + s0.customerName + " addr=" + s0.address);
            }
            return new ProcessOutcome(allRows, bestBands,
                    new QualityReport(999, 0, false, false, ""),
                    working.getWidth(), working.getHeight(),
                    totalHdr, elapsed, previewName, preRot, bestColMap, colSummary);
        } finally {
            if (ownsWorking) working.recycle();
            rawWorking.recycle();
        }
    }

    /** Processes a photo directly via Baidu AI Cloud `accurate` (with location + auto-direction) for max accuracy & speed. */
    public static ProcessOutcome processImageWithBaiduCloud(
            Context ctx,
            Uri uri,
            File file,
            String apiKey,
            String secretKey,
            TableOcrCluster.ColumnBands overrideBands,
            float lowConfThresh,
            int sourcePage
    ) throws IOException {
        long t0 = System.currentTimeMillis();
        Bitmap working = loadOrientedBitmap(ctx, uri, file, 2200);
        if (working == null) throw new IOException("无法读取图片文件");
        try {
            return runBaiduOnBitmap(ctx, working, apiKey, secretKey, overrideBands, lowConfThresh, sourcePage, t0);
        } finally {
            working.recycle();
        }
    }

    /** Re-runs the last captured/selected page through Baidu AI Cloud `accurate` (with location boxes). */
    public static ProcessOutcome processLastWithBaiduCloud(
            Context ctx,
            String apiKey,
            String secretKey,
            TableOcrCluster.ColumnBands overrideBands,
            float lowConfThresh,
            int sourcePage
    ) throws IOException {
        long t0 = System.currentTimeMillis();
        File last = getLastFullFile(ctx);
        if (!last.isFile()) throw new IOException("请先拍一张或选一张核查表照片");
        Bitmap working = BitmapFactory.decodeFile(last.getAbsolutePath());
        if (working == null) throw new IOException("缓存照片读取失败，请重新拍照");
        try {
            return runBaiduOnBitmap(ctx, working, apiKey, secretKey, overrideBands, lowConfThresh, sourcePage, t0);
        } finally {
            working.recycle();
        }
    }

    private static ProcessOutcome runBaiduOnBitmap(
            Context ctx,
            Bitmap rawWorking,
            String apiKey,
            String secretKey,
            TableOcrCluster.ColumnBands overrideBands,
            float lowConfThresh,
            int sourcePage,
            long t0
    ) throws IOException {
        // 1. Pre-rotate sideways/upside-down scans upright using the fast local probe (<1s) + cross-page tiebreaker
        //    so Baidu receives upright sheets (prevents sparse half-page misdetection like dir=0 on page 4)
        //    and returns upright pixel-aligned `location` boxes for exact single-line crops!
        int preRot = 0;
        try {
            preRot = detectBestRotation(getEngine(ctx), rawWorking, overrideBands != null ? lastAppliedRotation : -1);
            lastAppliedRotation = preRot;
        } catch (Throwable ignored) {
            preRot = 0;
        }

        Bitmap preRotated = rawWorking;
        boolean ownsPre = false;
        if (preRot != 0) {
            preRotated = rotateBitmap(rawWorking, preRot);
            ownsPre = (preRotated != rawWorking);
        }

        Bitmap working = preRotated;
        boolean ownsWorking = false;
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            preRotated.compress(Bitmap.CompressFormat.JPEG, 92, baos);
            BaiduOcrClient.PageResult cloudRes = BaiduOcrClient.recognizeAccuratePage(
                    apiKey, secretKey, baos.toByteArray());

            // 2. Fallback: if Baidu still reports a non-zero rotation (e.g., unusual scan where local probe returned 0°),
            //    rotate both the bitmap AND (if Baidu returned boxes in unrotated coords) transform cell boxes mathematically!
            int extraRot = 0;
            if (cloudRes.direction == 1) extraRot = 90;
            else if (cloudRes.direction == 2) extraRot = 180;
            else if (cloudRes.direction == 3) extraRot = 270;

            List<TableOcrCluster.OcrCell> cells = cloudRes.cells;
            String coordMode = "upright";
            if (extraRot != 0) {
                int origW = preRotated.getWidth();
                int origH = preRotated.getHeight();
                Bitmap rotated = rotateBitmap(preRotated, extraRot);
                if (rotated != preRotated) {
                    working = rotated;
                    ownsWorking = true;
                }
                float maxX = 0f, maxY = 0f;
                for (TableOcrCluster.OcrCell c : cells) {
                    if (c.right > maxX) maxX = c.right;
                    if (c.bottom > maxY) maxY = c.bottom;
                }
                int vert = countVerticalBoxes(cells);
                int horiz = countHorizontalBoxes(cells);
                boolean inOrigFrame = maxX > working.getWidth() * 1.05f
                        || maxY > working.getHeight() * 1.05f
                        || vert > horiz * 2;
                if (inOrigFrame) {
                    cells = rotateCells(cells, origW, origH, extraRot);
                    coordMode = "transformed";
                } else {
                    coordMode = "baidu_upright";
                }
            }

            int totalRot = (preRot + extraRot) % 360;
            lastAppliedRotation = totalRot;

            saveFullCache(ctx, working);
            TableOcrCluster.PageParseResult parsed = TableOcrCluster.parsePage(
                    cells, working.getWidth(), working.getHeight(), overrideBands, lowConfThresh, sourcePage);
            File cropsDir = new File(ctx.getFilesDir(), "mc-crops");
            if (!cropsDir.exists()) cropsDir.mkdirs();
            for (TableOcrCluster.ParsedRow row : parsed.rows) {
                row.cloudStatus = "CLOUD_FULL";
                row.cloudNote = "百度高精度整页识别";
                if (row.cropRect != null) {
                    row.cropPath = saveCrop(working, row.cropRect, cropsDir);
                }
            }
            String previewName = savePreview(ctx, working);
            long elapsed = System.currentTimeMillis() - t0;
            Log.i(TAG, "BAIDU_OCR page=" + sourcePage + " preRot=" + preRot + " dir=" + cloudRes.direction
                    + " extraRot=" + extraRot + " finalRot=" + totalRot + " coord=" + coordMode
                    + " h=" + countHorizontalBoxes(cells) + " v=" + countVerticalBoxes(cells)
                    + " size=" + working.getWidth() + "x" + working.getHeight()
                    + " cells=" + cells.size() + " rows=" + parsed.rows.size() + " ms=" + elapsed);
            return new ProcessOutcome(parsed.rows, parsed.detectedBands,
                    new QualityReport(999, 0, false, false, ""),
                    working.getWidth(), working.getHeight(),
                    parsed.headerRowSkipped, elapsed, previewName, totalRot);
        } finally {
            if (ownsWorking) working.recycle();
            if (ownsPre) preRotated.recycle();
        }
    }

    /** Transforms OCR bounding boxes from unrotated (origW x origH) frame into clockwise-rotated frame. */
    private static List<TableOcrCluster.OcrCell> rotateCells(
            List<TableOcrCluster.OcrCell> src, int origW, int origH, int rotDeg) {
        List<TableOcrCluster.OcrCell> out = new ArrayList<>(src.size());
        for (TableOcrCluster.OcrCell c : src) {
            float nl, nt, nr, nb;
            if (rotDeg == 90) {
                nl = origH - c.bottom;
                nt = c.left;
                nr = origH - c.top;
                nb = c.right;
            } else if (rotDeg == 180) {
                nl = origW - c.right;
                nt = origH - c.bottom;
                nr = origW - c.left;
                nb = origH - c.top;
            } else if (rotDeg == 270) {
                nl = c.top;
                nt = origW - c.right;
                nr = c.bottom;
                nb = origW - c.left;
            } else {
                nl = c.left; nt = c.top; nr = c.right; nb = c.bottom;
            }
            float l = Math.max(0f, Math.min(nl, nr));
            float r = Math.max(l + 1f, Math.max(nl, nr));
            float t = Math.max(0f, Math.min(nt, nb));
            float b = Math.max(t + 1f, Math.max(nt, nb));
            out.add(new TableOcrCluster.OcrCell(l, t, r, b, c.text, c.boxScore, c.charScores, c.angleIndex));
        }
        return out;
    }

    /** 3 overlapping vertical strips keep 40~60 row dense A4 sheets razor-sharp for RapidOCR. */
    private static List<TableOcrCluster.OcrCell> runThreeStrips(OcrEngine ocr, Bitmap full) {
        int w = full.getWidth();
        int h = full.getHeight();
        int stripH = (int) Math.ceil(h * 0.42f);
        int[] starts = new int[]{
                0,
                Math.max(0, (h - stripH) / 2),
                Math.max(0, h - stripH)
        };
        List<TableOcrCluster.OcrCell> merged = new ArrayList<>();
        for (int topY : starts) {
            int realH = Math.min(stripH, h - topY);
            if (realH <= 40) continue;
            Bitmap strip = Bitmap.createBitmap(full, 0, topY, w, realH);
            try {
                // Upscale thin strips slightly if width < 1400 so small 22-digit rows gain pixel clarity.
                int maxSide = Math.max(w, realH);
                List<TableOcrCluster.OcrCell> found = runSinglePass(ocr, strip, topY, Math.min(2000, maxSide), false);
                for (TableOcrCluster.OcrCell nc : found) {
                    boolean dup = false;
                    for (int i = 0; i < merged.size(); i++) {
                        TableOcrCluster.OcrCell ec = merged.get(i);
                        if (isSameBox(ec, nc)) {
                            if (nc.boxScore > ec.boxScore) merged.set(i, nc);
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) merged.add(nc);
                }
            } finally {
                strip.recycle();
            }
        }
        return merged;
    }

    private static boolean isSameBox(TableOcrCluster.OcrCell a, TableOcrCluster.OcrCell b) {
        float interL = Math.max(a.left, b.left);
        float interT = Math.max(a.top, b.top);
        float interR = Math.min(a.right, b.right);
        float interB = Math.min(a.bottom, b.bottom);
        if (interR <= interL || interB <= interT) return false;
        float inter = (interR - interL) * (interB - interT);
        float minArea = Math.min(a.width() * a.height(), b.width() * b.height());
        return minArea > 0f && inter / minArea >= 0.50f;
    }

    private static List<TableOcrCluster.OcrCell> runSinglePass(OcrEngine ocr, Bitmap input, int yOffset, int maxSide, boolean doAngle) {
        Bitmap out = Bitmap.createBitmap(input.getWidth(), input.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            // Tighter unClipRatio (1.55f vs 1.85f) avoids swallowing black vertical table border lines as leading '1'!
            OcrResult res = ocr.detect(input, out, 24, maxSide, 0.42f, 0.28f, 1.55f, doAngle, doAngle);
            List<TableOcrCluster.OcrCell> cells = new ArrayList<>();
            if (res == null || res.getTextBlocks() == null) return cells;
            for (TextBlock tb : res.getTextBlocks()) {
                if (tb == null || tb.getText() == null || tb.getText().trim().isEmpty()) continue;
                ArrayList<Point> pts = tb.getBoxPoint();
                if (pts == null || pts.isEmpty()) continue;
                float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = 0f, maxY = 0f;
                for (Point p : pts) {
                    if (p.getX() < minX) minX = p.getX();
                    if (p.getY() < minY) minY = p.getY();
                    if (p.getX() > maxX) maxX = p.getX();
                    if (p.getY() > maxY) maxY = p.getY();
                }
                cells.add(new TableOcrCluster.OcrCell(
                        minX, minY + yOffset, maxX, maxY + yOffset,
                        tb.getText(), tb.getBoxScore(), tb.getCharScores(), tb.getAngleIndex()));
            }
            return cells;
        } finally {
            out.recycle();
        }
    }

    private static Bitmap rotateBitmap(Bitmap src, int degrees) {
        Matrix m = new Matrix();
        m.postRotate(degrees);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
    }

    private static Bitmap scaleMaxSide(Bitmap src, int maxSide) {
        int cur = Math.max(src.getWidth(), src.getHeight());
        if (cur <= maxSide) return src;
        float r = (float) maxSide / cur;
        return Bitmap.createScaledBitmap(src,
                Math.max(1, Math.round(src.getWidth() * r)),
                Math.max(1, Math.round(src.getHeight() * r)), true);
    }

    private static Bitmap enhanceForPrintAndMonitor(Bitmap src) {
        Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        float contrast = 1.24f;
        float brightness = 6f;
        float translate = (-0.5f * contrast + 0.5f) * 255f + brightness;
        ColorMatrix cm = new ColorMatrix(new float[]{
                contrast, 0, 0, 0, translate,
                0, contrast, 0, 0, translate,
                0, 0, contrast, 0, translate,
                0, 0, 0, 1, 0
        });
        p.setColorFilter(new ColorMatrixColorFilter(cm));
        c.drawBitmap(src, 0, 0, p);
        return out;
    }

    private static Bitmap perspectiveWarp(Bitmap src, float[] q) {
        float w = src.getWidth(), h = src.getHeight();
        float[] srcPts = new float[]{
                q[0] * w, q[1] * h, q[2] * w, q[3] * h, q[4] * w, q[5] * h, q[6] * w, q[7] * h
        };
        float topW = dist(srcPts[0], srcPts[1], srcPts[2], srcPts[3]);
        float botW = dist(srcPts[6], srcPts[7], srcPts[4], srcPts[5]);
        float leftH = dist(srcPts[0], srcPts[1], srcPts[6], srcPts[7]);
        float rightH = dist(srcPts[2], srcPts[3], srcPts[4], srcPts[5]);
        int dstW = Math.max(400, Math.min(MAX_WORK_SIDE, Math.round(Math.max(topW, botW))));
        int dstH = Math.max(300, Math.min(MAX_WORK_SIDE, Math.round(Math.max(leftH, rightH))));
        float[] dstPts = new float[]{0, 0, dstW, 0, dstW, dstH, 0, dstH};
        Matrix m = new Matrix();
        if (!m.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) return null;
        Bitmap dst = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(dst);
        c.drawColor(Color.WHITE);
        c.drawBitmap(src, m, new Paint(Paint.FILTER_BITMAP_FLAG));
        return dst;
    }

    private static float dist(float x1, float y1, float x2, float y2) {
        float dx = x2 - x1, dy = y2 - y1;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    static QualityReport assessQuality(Bitmap src) {
        int sw = Math.min(360, src.getWidth());
        int sh = Math.max(1, Math.round(src.getHeight() * (sw / (float) src.getWidth())));
        Bitmap small = Bitmap.createScaledBitmap(src, sw, sh, true);
        int[] px = new int[sw * sh];
        small.getPixels(px, 0, sw, 0, 0, sw, sh);
        if (small != src) small.recycle();
        int[] gray = new int[px.length];
        int glarePixels = 0;
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
            gray[i] = (r * 30 + g * 59 + b * 11) / 100;
            if (r > 250 && g > 250 && b > 250) glarePixels++;
        }
        double sum = 0, sumSq = 0;
        int n = 0;
        for (int y = 1; y < sh - 1; y++) {
            int row = y * sw;
            for (int x = 1; x < sw - 1; x++) {
                int idx = row + x;
                int lap = gray[idx - sw] + gray[idx + sw] + gray[idx - 1] + gray[idx + 1] - 4 * gray[idx];
                sum += lap;
                sumSq += (double) lap * lap;
                n++;
            }
        }
        double mean = n > 0 ? sum / n : 0;
        double var = n > 0 ? (sumSq / n) - mean * mean : 0;
        double glareRatio = (double) glarePixels / Math.max(1, px.length);
        boolean blurry = var < 90.0;
        boolean glare = glareRatio > 0.65; // Clean scanned A4 sheets are naturally 50-62% white paper!
        String hint = "";
        if (blurry) hint = "画面偏模糊，建议对焦稳定或分上下半张拍摄";
        else if (glare) hint = "页面大面积过曝反光，若个别数字认错请对照切片修正";
        return new QualityReport(var, glareRatio, blurry, glare, hint);
    }

    private static Bitmap loadOrientedBitmap(Context ctx, Uri uri, File file, int maxSide) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        if (file != null) BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        else try (InputStream is = ctx.getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(is, null, bounds); }
        int sample = 1;
        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        while (longest / sample > maxSide * 2) sample *= 2;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap raw;
        if (file != null) raw = BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
        else try (InputStream is = ctx.getContentResolver().openInputStream(uri)) { raw = BitmapFactory.decodeStream(is, null, opts); }
        if (raw == null) return null;

        int rot = readExifRotation(ctx, uri, file);
        Bitmap oriented = raw;
        if (rot != 0) {
            Matrix m = new Matrix();
            m.postRotate(rot);
            oriented = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
            if (oriented != raw) raw.recycle();
        }
        Bitmap scaled = scaleMaxSide(oriented, maxSide);
        if (scaled != oriented) oriented.recycle();
        return scaled;
    }

    private static int readExifRotation(Context ctx, Uri uri, File file) {
        try {
            ExifInterface exif;
            if (file != null) exif = new ExifInterface(file.getAbsolutePath());
            else try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
                if (is == null) return 0;
                exif = new ExifInterface(is);
            }
            int o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270) return 270;
        } catch (Throwable ignored) {}
        return 0;
    }

    private static void saveFullCache(Context ctx, Bitmap src) {
        try {
            File dest = getLastFullFile(ctx);
            try (FileOutputStream fos = new FileOutputStream(dest)) {
                src.compress(Bitmap.CompressFormat.JPEG, 88, fos);
            }
        } catch (Throwable ignored) {}
    }

    private static String saveCrop(Bitmap src, int[] rect, File dir) {
        try {
            int l = Math.max(0, rect[0]);
            int t = Math.max(0, rect[1]);
            int w = Math.min(src.getWidth() - l, rect[2] - l);
            int h = Math.min(src.getHeight() - t, rect[3] - t);
            if (w < 16 || h < 8) return "";
            Bitmap crop = Bitmap.createBitmap(src, l, t, w, h);
            try {
                int targetW = w, targetH = h;
                if (w > 640) {
                    float r = 640f / w;
                    targetW = 640;
                    targetH = Math.max(24, Math.round(h * r));
                }
                Bitmap finalBmp = targetW != w ? Bitmap.createScaledBitmap(crop, targetW, targetH, true) : crop;
                String name = "c_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14) + ".jpg";
                File dest = new File(dir, name);
                try (FileOutputStream fos = new FileOutputStream(dest)) {
                    finalBmp.compress(Bitmap.CompressFormat.JPEG, CROP_JPEG_QUALITY, fos);
                }
                if (finalBmp != crop) finalBmp.recycle();
                return name;
            } finally {
                crop.recycle();
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String savePreview(Context ctx, Bitmap src) {
        try {
            File dir = new File(ctx.getCacheDir(), "mc-tmp");
            if (!dir.exists()) dir.mkdirs();
            Bitmap out = scaleMaxSide(src, 1280);
            String name = "prev_" + System.currentTimeMillis() + ".jpg";
            File dest = new File(dir, name);
            try (FileOutputStream fos = new FileOutputStream(dest)) {
                out.compress(Bitmap.CompressFormat.JPEG, 80, fos);
            }
            if (out != src) out.recycle();
            return name;
        } catch (Throwable ignored) {
            return "";
        }
    }
}
