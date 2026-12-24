package cn.tongshi.lookup.metercheck;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java layout parser for computer-screen table OCR results.
 * Clusters RapidOCR TextBlocks into rows by center Y, detects/applies column X bands
 * (asset number + account number + address), preserves tight crop rects for review,
 * and deduplicates overlapping multi-photo screen captures.
 */
public final class TableOcrCluster {
    private TableOcrCluster() {}

    public static final class OcrCell {
        public final float left, top, right, bottom;
        public final String text;
        public final float boxScore;
        public final float[] charScores;
        public final int angleIndex; // 0 = upright, 1 = 180° upside-down

        public OcrCell(float left, float top, float right, float bottom,
                       String text, float boxScore, float[] charScores) {
            this(left, top, right, bottom, text, boxScore, charScores, 0);
        }

        public OcrCell(float left, float top, float right, float bottom,
                       String text, float boxScore, float[] charScores, int angleIndex) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.text = text == null ? "" : text;
            this.boxScore = boxScore;
            this.charScores = charScores;
            this.angleIndex = angleIndex;
        }

        public float centerX() { return (left + right) * 0.5f; }
        public float centerY() { return (top + bottom) * 0.5f; }
        public float height() { return Math.max(1f, bottom - top); }
        public float width() { return Math.max(1f, right - left); }
    }

    /** Normalized [0..1] column horizontal bands so the same config works across scrolled screenshots. */
    public static final class ColumnBands {
        public final float assetMinX, assetMaxX;
        public final float accountMinX, accountMaxX; // -1 if disabled
        public final float addressMinX, addressMaxX; // -1 if disabled
        public final boolean autoDetected;

        public ColumnBands(float assetMinX, float assetMaxX,
                           float accountMinX, float accountMaxX,
                           float addressMinX, float addressMaxX,
                           boolean autoDetected) {
            this.assetMinX = assetMinX;
            this.assetMaxX = assetMaxX;
            this.accountMinX = accountMinX;
            this.accountMaxX = accountMaxX;
            this.addressMinX = addressMinX;
            this.addressMaxX = addressMaxX;
            this.autoDetected = autoDetected;
        }

        public boolean hasAccount() { return accountMinX >= 0f && accountMaxX > accountMinX; }
        public boolean hasAddress() { return addressMinX >= 0f && addressMaxX > addressMinX; }
    }

    public static final class ParsedRow {
        public String assetNo;
        public String rawAssetText;
        public String accountNo;
        public String customerName = "";
        public String address;
        public String boxAssetNo = "";
        public String districtName = "";
        public String meterPhase = ""; // "SINGLE", "THREE", or ""
        public boolean isPv = false;
        public boolean validLength;
        public boolean needsReview;
        public int[] lowConfIndices;
        public float minCharScore;
        public String warning;
        /** Original image pixel rect [left, top, right, bottom] for the asset-number cell thumbnail. */
        public int[] cropRect;
        public String cropPath;
        public int sourcePage;
        public String cloudStatus = ""; // "", "AGREED", "SUGGESTED", "CONFLICT", "CLOUD_FULL"
        public String cloudNote = "";
        public String cloudSuggestedNo = "";
        public Map<String, String> extraFields = new java.util.LinkedHashMap<>();

        public ParsedRow(String assetNo, String rawAssetText, String accountNo, String address,
                         boolean validLength, boolean needsReview, int[] lowConfIndices,
                         float minCharScore, String warning, int[] cropRect, int sourcePage) {
            this.assetNo = assetNo == null ? "" : assetNo;
            this.rawAssetText = rawAssetText == null ? "" : rawAssetText;
            this.accountNo = accountNo == null ? "" : accountNo;
            this.address = address == null ? "" : address;
            this.validLength = validLength;
            this.needsReview = needsReview;
            this.lowConfIndices = lowConfIndices == null ? new int[0] : lowConfIndices;
            this.minCharScore = minCharScore;
            this.warning = warning == null ? "" : warning;
            this.cropRect = cropRect;
            this.sourcePage = sourcePage;
        }
    }

    public static final class PageParseResult {
        public final List<ParsedRow> rows;
        public final ColumnBands detectedBands;
        public final int headerRowSkipped;

        public PageParseResult(List<ParsedRow> rows, ColumnBands detectedBands, int headerRowSkipped) {
            this.rows = rows;
            this.detectedBands = detectedBands;
            this.headerRowSkipped = headerRowSkipped;
        }
    }

    public static final class MergeResult {
        public final List<ParsedRow> merged;
        public final int addedCount;
        public final int dedupedCount;
        public final int conflictCount;

        public MergeResult(List<ParsedRow> merged, int addedCount, int dedupedCount, int conflictCount) {
            this.merged = merged;
            this.addedCount = addedCount;
            this.dedupedCount = dedupedCount;
            this.conflictCount = conflictCount;
        }
    }

    /** Clusters cells into horizontal rows sorted top-to-bottom, each row sorted left-to-right. */
    public static List<List<OcrCell>> clusterRows(List<OcrCell> cells) {
        List<List<OcrCell>> rows = new ArrayList<>();
        if (cells == null || cells.isEmpty()) return rows;
        List<OcrCell> valid = new ArrayList<>();
        for (OcrCell c : cells) {
            if (c != null && !c.text.trim().isEmpty()) valid.add(c);
        }
        if (valid.isEmpty()) return rows;

        // Median cell height gives an adaptive row tolerance resilient to font scaling.
        float[] heights = new float[valid.size()];
        for (int i = 0; i < valid.size(); i++) heights[i] = valid.get(i).height();
        Arrays.sort(heights);
        float medianH = heights[heights.length / 2];
        float yTol = Math.max(8f, medianH * 0.62f);

        valid.sort(Comparator.comparingDouble(OcrCell::centerY));
        List<Float> rowCenters = new ArrayList<>();

        for (OcrCell cell : valid) {
            int bestRow = -1;
            float bestDist = Float.MAX_VALUE;
            float cy = cell.centerY();
            for (int r = 0; r < rows.size(); r++) {
                float d = Math.abs(cy - rowCenters.get(r));
                if (d <= yTol && d < bestDist) {
                    bestDist = d;
                    bestRow = r;
                }
            }
            if (bestRow < 0) {
                List<OcrCell> nr = new ArrayList<>();
                nr.add(cell);
                rows.add(nr);
                rowCenters.add(cy);
            } else {
                List<OcrCell> target = rows.get(bestRow);
                target.add(cell);
                float sum = 0f;
                for (OcrCell tc : target) sum += tc.centerY();
                rowCenters.set(bestRow, sum / target.size());
            }
        }

        for (List<OcrCell> row : rows) {
            row.sort(Comparator.comparingDouble(c -> c.left));
        }
        rows.sort((r1, r2) -> {
            float y1 = 0f, y2 = 0f;
            for (OcrCell c : r1) y1 += c.centerY();
            for (OcrCell c : r2) y2 += c.centerY();
            return Float.compare(y1 / r1.size(), y2 / r2.size());
        });
        return rows;
    }

    /** Detects asset/account/address column horizontal bands from header keywords and digit-length statistics. */
    public static ColumnBands detectColumns(List<List<OcrCell>> rows, int imageWidth) {
        float w = Math.max(1f, imageWidth);
        float assetMin = -1f, assetMax = -1f;
        float accMin = -1f, accMax = -1f;
        float addrMin = -1f, addrMax = -1f;

        // 1) Try header keywords first (top 5 rows)
        int maxHeaderScan = Math.min(5, rows.size());
        for (int r = 0; r < maxHeaderScan; r++) {
            for (OcrCell cell : rows.get(r)) {
                String t = cell.text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
                if (assetMin < 0f && isAssetHeader(t)) {
                    assetMin = Math.max(0f, (cell.left - w * 0.04f) / w);
                    assetMax = Math.min(1f, (cell.right + w * 0.06f) / w);
                } else if (accMin < 0f && isAccountHeader(t)) {
                    accMin = Math.max(0f, (cell.left - w * 0.02f) / w);
                    accMax = Math.min(1f, (cell.right + w * 0.03f) / w);
                } else if (addrMin < 0f && isAddressHeader(t)) {
                    addrMin = Math.max(0f, (cell.left - w * 0.02f) / w);
                    addrMax = Math.min(1f, (cell.right + w * 0.14f) / w);
                }
            }
        }

        // 2) Reinforce/discover asset column from cells resembling 18~24 digit numbers
        List<OcrCell> assetSamples = new ArrayList<>();
        List<OcrCell> accountSamples = new ArrayList<>();
        List<OcrCell> addrSamples = new ArrayList<>();
        for (List<OcrCell> row : rows) {
            for (OcrCell cell : row) {
                AssetNoRules.NormalizedAsset na = AssetNoRules.normalizeOcrAsset(
                        cell.text, cell.charScores, AssetNoRules.DEFAULT_LOW_CONF_THRESHOLD);
                if (na.value.length() >= 18 && na.value.length() <= 24 && !hasManyChinese(cell.text)) {
                    assetSamples.add(cell);
                } else if (na.value.length() >= 8 && na.value.length() <= 16 && !hasManyChinese(cell.text)) {
                    accountSamples.add(cell);
                } else if (hasManyChinese(cell.text) && cell.text.trim().length() >= 4 && !isHeaderText(cell.text)) {
                    addrSamples.add(cell);
                }
            }
        }

        if (!assetSamples.isEmpty()) {
            float[] bounds = tightNormalizedBounds(assetSamples, w, 0.015f);
            assetMin = bounds[0];
            assetMax = bounds[1];
        }
        if (accMin < 0f && !accountSamples.isEmpty()) {
            // Pick strongest X cluster of account-like cells that doesn't overlap the asset column
            List<OcrCell> filtered = new ArrayList<>();
            for (OcrCell c : accountSamples) {
                float cx = c.centerX() / w;
                if (assetMin < 0f || cx < assetMin || cx > assetMax) filtered.add(c);
            }
            if (!filtered.isEmpty()) {
                float[] bounds = dominantColumnCluster(filtered, w, 0.015f);
                accMin = bounds[0];
                accMax = bounds[1];
            }
        }
        if (addrMin < 0f && !addrSamples.isEmpty()) {
            List<OcrCell> filtered = new ArrayList<>();
            for (OcrCell c : addrSamples) {
                float cx = c.centerX() / w;
                boolean hitAsset = assetMin >= 0f && cx >= assetMin && cx <= assetMax;
                boolean hitAcc = accMin >= 0f && cx >= accMin && cx <= accMax;
                if (!hitAsset && !hitAcc) filtered.add(c);
            }
            if (!filtered.isEmpty()) {
                float[] bounds = dominantColumnCluster(filtered, w, 0.02f);
                addrMin = bounds[0];
                addrMax = bounds[1];
            }
        }

        // Strip stray leading vertical-line '1' that occasionally touches the left edge of 22-digit boxes.
        if (addrMin < 0f) {
            // Check right-most Chinese text column cleanly (prefers unmasked full name `户名` over `*张` masked name)
        }
        if (assetMin < 0f) {
            assetMin = 0f;
            assetMax = 1f;
        }
        if (accMin >= 0f && accMin < assetMax && accMax > assetMin) {
            if (accMin < assetMin) accMax = assetMin;
            else accMin = assetMax;
            if (accMax - accMin < 0.03f) { accMin = -1f; accMax = -1f; }
        }
        if (addrMin >= 0f && addrMin < assetMax && addrMax > assetMin) {
            if (addrMin < assetMin) addrMax = assetMin;
            else addrMin = assetMax;
            if (addrMax - addrMin < 0.04f) { addrMin = -1f; addrMax = -1f; }
        }

        boolean auto = assetMin > 0f || assetMax < 1f;
        return new ColumnBands(assetMin, assetMax, accMin, accMax, addrMin, addrMax, auto);
    }

    /** Parses one screenshot's OCR cells into structured meter rows using detected or user-supplied column bands. */
    public static PageParseResult parsePage(List<OcrCell> cells, int imageWidth, int imageHeight,
                                            ColumnBands overrideBands, float lowConfThresh, int sourcePage) {
        List<List<OcrCell>> rows = clusterRows(cells);
        ColumnBands bands = overrideBands != null ? overrideBands : detectColumns(rows, imageWidth);
        List<ParsedRow> parsed = new ArrayList<>();
        int skippedHeaders = 0;
        float w = Math.max(1f, imageWidth);

        for (List<OcrCell> row : rows) {
            if (isHeaderRow(row)) {
                skippedHeaders++;
                continue;
            }
            OcrCell assetCell = null;
            List<OcrCell> assetParts = new ArrayList<>();
            List<OcrCell> accParts = new ArrayList<>();
            List<OcrCell> addrParts = new ArrayList<>();

            for (OcrCell cell : row) {
                float cx = cell.centerX() / w;
                if (cx >= bands.assetMinX && cx <= bands.assetMaxX) {
                    assetParts.add(cell);
                } else if (bands.hasAccount() && cx >= bands.accountMinX && cx <= bands.accountMaxX) {
                    accParts.add(cell);
                } else if (bands.hasAddress() && cx >= bands.addressMinX && cx <= bands.addressMaxX) {
                    addrParts.add(cell);
                }
            }

            if (assetParts.isEmpty()) {
                // Fallback: look anywhere in the row for an explicit 18~24 digit candidate if column band missed it.
                for (OcrCell cell : row) {
                    AssetNoRules.NormalizedAsset na = AssetNoRules.normalizeOcrAsset(cell.text, cell.charScores, lowConfThresh);
                    if (na.value.length() >= 19 && na.value.length() <= 24 && !hasManyChinese(cell.text)) {
                        assetParts.add(cell);
                        break;
                    }
                }
            }
            if (assetParts.isEmpty()) continue;

            // Choose best cell or concatenate split numeric fragments inside asset column
            String combinedRaw;
            float[] combinedScores;
            int[] cropRect;
            if (assetParts.size() == 1) {
                assetCell = assetParts.get(0);
                combinedRaw = assetCell.text;
                combinedScores = assetCell.charScores;
                cropRect = makeCropRect(assetCell, imageWidth, imageHeight);
            } else {
                // Prefer a single cell that already looks like 18~24 digits; otherwise concat numeric fragments
                OcrCell best = null;
                for (OcrCell c : assetParts) {
                    AssetNoRules.NormalizedAsset tmp = AssetNoRules.normalizeOcrAsset(c.text, c.charScores, lowConfThresh);
                    if (tmp.value.length() >= 18 && tmp.value.length() <= 24) {
                        if (best == null || Math.abs(tmp.value.length() - 22) < Math.abs(
                                AssetNoRules.normalizeOcrAsset(best.text, best.charScores, lowConfThresh).value.length() - 22)) {
                            best = c;
                        }
                    }
                }
                if (best != null) {
                    combinedRaw = best.text;
                    combinedScores = best.charScores;
                    cropRect = makeCropRect(best, imageWidth, imageHeight);
                } else {
                    StringBuilder rawSb = new StringBuilder();
                    List<Float> scoreList = new ArrayList<>();
                    float minL = Float.MAX_VALUE, minT = Float.MAX_VALUE, maxR = 0f, maxB = 0f;
                    for (OcrCell c : assetParts) {
                        rawSb.append(c.text);
                        boolean okScores = c.charScores != null && c.charScores.length == c.text.length();
                        for (int i = 0; i < c.text.length(); i++) {
                            scoreList.add(okScores ? c.charScores[i] : c.boxScore);
                        }
                        if (c.left < minL) minL = c.left;
                        if (c.top < minT) minT = c.top;
                        if (c.right > maxR) maxR = c.right;
                        if (c.bottom > maxB) maxB = c.bottom;
                    }
                    combinedRaw = rawSb.toString();
                    combinedScores = new float[scoreList.size()];
                    for (int i = 0; i < scoreList.size(); i++) combinedScores[i] = scoreList.get(i);
                    cropRect = makeCropRect(minL, minT, maxR, maxB, imageWidth, imageHeight);
                }
            }

            AssetNoRules.NormalizedAsset norm = AssetNoRules.normalizeOcrAsset(combinedRaw, combinedScores, lowConfThresh);
            // Skip obvious noise cells (e.g., row index "1", "2", status text "正常")
            if (norm.value.length() < 12) continue;

            StringBuilder accSb = new StringBuilder();
            for (OcrCell c : accParts) {
                String n = AssetNoRules.normalizeAccountNo(c.text);
                if (!n.isEmpty()) {
                    if (accSb.length() > 0) accSb.append(' ');
                    accSb.append(n);
                }
            }
            StringBuilder addrSb = new StringBuilder();
            for (OcrCell c : addrParts) {
                String t = c.text.trim();
                if (!t.isEmpty() && !isHeaderText(t)) {
                    if (addrSb.length() > 0) addrSb.append(' ');
                    addrSb.append(t);
                }
            }
            String account = accSb.toString().trim();
            String address = addrSb.toString().trim();
            // Extra safeguard: if address is empty, grab longest remaining Chinese text cell to the right of asset/account
            if (address.isEmpty() && !bands.hasAddress()) {
                for (OcrCell c : row) {
                    if (assetParts.contains(c) || accParts.contains(c)) continue;
                    if (hasManyChinese(c.text) && c.text.trim().length() >= 4 && !isHeaderText(c.text)) {
                        if (address.length() < c.text.trim().length()) address = c.text.trim();
                    }
                }
            }

            String warning = AssetNoRules.buildWarning(norm, "");
            ParsedRow prow = new ParsedRow(
                    norm.value,
                    combinedRaw,
                    account,
                    address,
                    norm.validLength,
                    norm.needsReview(),
                    norm.lowConfIndices,
                    norm.minCharScore,
                    warning,
                    cropRect,
                    sourcePage
            );
            // v3.7.0: also extract unmasked customerName, phase (单相/三相/DD/DT), PV (光伏) and extra cells in parsePage!
            String inferredName = "";
            String inferredPhase = AssetNoRules.parseMeterPhase(address);
            boolean inferredPv = AssetNoRules.parseIsPv("", false, address);
            List<String> extraTexts = new ArrayList<>();
            for (OcrCell c : row) {
                if (assetParts.contains(c) || accParts.contains(c)) continue;
                String ct = c.text.trim();
                if (ct.isEmpty() || isHeaderText(ct)) continue;
                String ph = AssetNoRules.parseMeterPhase(ct);
                if (!ph.isEmpty() && inferredPhase.isEmpty()) inferredPhase = ph;
                if (AssetNoRules.parseIsPv(ct, false, ct)) inferredPv = true;
                String cleaned = cleanCustomerName(ct);
                String noTick = ct.replaceAll("[✓√✔\\s]+", "");
                boolean isSeqOrTail = noTick.matches("\\d{1,4}");
                boolean isMasked = cleaned.contains("*");
                if (!isSeqOrTail && !isMasked && !cleaned.isEmpty()) {
                    extraTexts.add(cleaned);
                    // Prefer unmasked 2~4 char Chinese name (especially rightmost column like `户名`!)
                    int zh = countChinese(cleaned);
                    if (zh >= 2 && cleaned.length() <= 5 && cleaned.length() == zh) {
                        inferredName = cleaned;
                    }
                }
            }
            if (!inferredName.isEmpty()) {
                prow.customerName = inferredName;
                // If `address` only accidentally grabbed tail/masked name (`√√ 1954 *西红`), clear the dirty address!
                if (prow.address.contains("*") || prow.address.replaceAll("[✓√✔\\s\\d]+", "").length() <= 2) {
                    prow.address = "";
                }
            }
            prow.meterPhase = inferredPhase;
            prow.isPv = inferredPv;
            for (int ei = 0; ei < extraTexts.size(); ei++) {
                String ev = extraTexts.get(ei);
                if (ev.equals(prow.customerName) || ev.equals(prow.address)) continue;
                prow.extraFields.put("列" + (ei + 1), ev);
            }
            parsed.add(prow);
        }
        return new PageParseResult(parsed, bands, skippedHeaders);
    }

    /**
     * Merges a newly parsed page into an existing list across scrolled screen photos.
     * Deduplicates exact asset numbers (filling missing account/address and preferring higher confidence).
     * Flags same-account + different-asset conflicts instead of silently dropping either row.
     */
    public static MergeResult mergeRows(List<ParsedRow> existing, List<ParsedRow> incoming) {
        List<ParsedRow> merged = new ArrayList<>();
        Map<String, Integer> byAsset = new HashMap<>();
        Map<String, Integer> byAccount = new HashMap<>();
        if (existing != null) {
            for (ParsedRow r : existing) {
                int idx = merged.size();
                merged.add(r);
                if (!r.assetNo.isEmpty() && !byAsset.containsKey(r.assetNo)) byAsset.put(r.assetNo, idx);
                if (!r.accountNo.isEmpty() && !byAccount.containsKey(r.accountNo)) byAccount.put(r.accountNo, idx);
            }
        }
        int added = 0, deduped = 0, conflicts = 0;
        if (incoming != null) {
            for (ParsedRow r : incoming) {
                Integer sameAssetIdx = !r.assetNo.isEmpty() ? byAsset.get(r.assetNo) : null;
                if (sameAssetIdx != null) {
                    ParsedRow prev = merged.get(sameAssetIdx);
                    if (prev.accountNo.isEmpty() && !r.accountNo.isEmpty()) prev.accountNo = r.accountNo;
                    if (prev.customerName.isEmpty() && !r.customerName.isEmpty()) prev.customerName = r.customerName;
                    if (prev.address.isEmpty() && !r.address.isEmpty()) prev.address = r.address;
                    if (prev.meterPhase.isEmpty() && !r.meterPhase.isEmpty()) prev.meterPhase = r.meterPhase;
                    if (!prev.isPv && r.isPv) prev.isPv = true;
                    if (r.extraFields != null && !r.extraFields.isEmpty()) {
                        for (Map.Entry<String, String> e : r.extraFields.entrySet()) {
                            if (!prev.extraFields.containsKey(e.getKey()) && e.getValue() != null && !e.getValue().isEmpty()) {
                                prev.extraFields.put(e.getKey(), e.getValue());
                            }
                        }
                    }
                    if (r.minCharScore > prev.minCharScore && r.lowConfIndices.length <= prev.lowConfIndices.length) {
                        prev.minCharScore = r.minCharScore;
                        prev.lowConfIndices = r.lowConfIndices;
                        prev.needsReview = r.needsReview;
                        prev.warning = r.warning;
                        if (r.cropPath != null && !r.cropPath.isEmpty()) prev.cropPath = r.cropPath;
                    }
                    deduped++;
                    continue;
                }
                Integer sameAccIdx = !r.accountNo.isEmpty() ? byAccount.get(r.accountNo) : null;
                if (sameAccIdx != null) {
                    ParsedRow prev = merged.get(sameAccIdx);
                    int dist = AssetNoRules.editDistance(prev.assetNo, r.assetNo, 2);
                    if (dist >= 1 && dist <= 2) {
                        // Same household scrolled onto next photo, OCR differed by 1~2 digits: keep cleaner one and mark review!
                        if (r.validLength && !prev.validLength) {
                            String oldAsset = prev.assetNo;
                            prev.assetNo = r.assetNo;
                            prev.rawAssetText = r.rawAssetText;
                            prev.validLength = r.validLength;
                            prev.lowConfIndices = r.lowConfIndices;
                            prev.minCharScore = r.minCharScore;
                            prev.cropRect = r.cropRect;
                            if (r.cropPath != null) prev.cropPath = r.cropPath;
                            prev.needsReview = true;
                            prev.warning = "跨图去重发现 1~2 位差异（原 " + oldAsset + "），请复核";
                            byAsset.put(prev.assetNo, sameAccIdx);
                        } else if (!r.validLength && prev.validLength) {
                            prev.needsReview = true;
                            prev.warning = appendWarning(prev.warning, "另一张截图读作 " + r.assetNo + "，请核对");
                        } else {
                            // Both 22 digits, keep higher confidence & warn
                            if (r.minCharScore > prev.minCharScore) {
                                String oldAsset = prev.assetNo;
                                prev.assetNo = r.assetNo;
                                prev.lowConfIndices = r.lowConfIndices;
                                prev.minCharScore = r.minCharScore;
                                prev.cropRect = r.cropRect;
                                if (r.cropPath != null) prev.cropPath = r.cropPath;
                                prev.warning = appendWarning(r.warning, "跨图读值不一致（另一图为 " + oldAsset + "）");
                                byAsset.put(prev.assetNo, sameAccIdx);
                            } else {
                                prev.warning = appendWarning(prev.warning, "跨图读值不一致（另一图为 " + r.assetNo + "）");
                            }
                            prev.needsReview = true;
                        }
                        if (prev.address.isEmpty() && !r.address.isEmpty()) prev.address = r.address;
                        deduped++;
                        conflicts++;
                        continue;
                    }
                    // Different meter under same account (e.g. dual-meter household): keep both and tag!
                    r.warning = appendWarning(r.warning, "同户号存在多块表，请确认");
                }
                int newIdx = merged.size();
                merged.add(r);
                if (!r.assetNo.isEmpty()) byAsset.put(r.assetNo, newIdx);
                if (!r.accountNo.isEmpty() && !byAccount.containsKey(r.accountNo)) byAccount.put(r.accountNo, newIdx);
                added++;
            }
        }
        return new MergeResult(merged, added, deduped, conflicts);
    }

    /** Runs batch prefix consensus check AND strips stray table-border '1' digits (23-digit `1`+22 matching dominant prefix). */
    public static AssetNoRules.BatchPrefixReport applyPrefixChecks(List<ParsedRow> rows) {
        List<String> assets = new ArrayList<>();
        for (ParsedRow r : rows) assets.add(r.assetNo);
        AssetNoRules.BatchPrefixReport report = AssetNoRules.analyzeBatchPrefixes(assets);
        if (report.prefixLength >= 4 && !report.dominantPrefix.isEmpty()) {
            for (ParsedRow r : rows) {
                if (r.assetNo.length() == 23 && (r.assetNo.startsWith("1") || r.assetNo.startsWith("7"))) {
                    String trimmed = r.assetNo.substring(1);
                    if (AssetNoRules.isValidAssetNo(trimmed) && trimmed.startsWith(report.dominantPrefix)) {
                        r.assetNo = trimmed;
                        r.validLength = true;
                        r.warning = appendWarning(r.warning, "已剔除左边框干扰符，请核对切片");
                        r.needsReview = true;
                    }
                } else if (r.assetNo.length() == 23 && (r.assetNo.endsWith("1") || r.assetNo.endsWith("7"))) {
                    String trimmed = r.assetNo.substring(0, 22);
                    if (AssetNoRules.isValidAssetNo(trimmed) && trimmed.startsWith(report.dominantPrefix)) {
                        r.assetNo = trimmed;
                        r.validLength = true;
                        r.warning = appendWarning(r.warning, "已剔除右边框干扰符，请核对切片");
                        r.needsReview = true;
                    }
                }
            }
            // Re-run consensus after stripping border lines
            assets.clear();
            for (ParsedRow r : rows) assets.add(r.assetNo);
            report = AssetNoRules.analyzeBatchPrefixes(assets);
        }
        for (Map.Entry<Integer, String> e : report.outlierReasons.entrySet()) {
            ParsedRow r = rows.get(e.getKey());
            r.needsReview = true;
            r.warning = appendWarning(r.warning, e.getValue());
        }
        return report;
    }

    private static String appendWarning(String base, String add) {
        if (add == null || add.isEmpty()) return base == null ? "" : base;
        if (base == null || base.isEmpty()) return add;
        if (base.contains(add)) return base;
        return base + "；" + add;
    }

    private static int[] makeCropRect(OcrCell cell, int w, int h) {
        return makeCropRect(cell.left, cell.top, cell.right, cell.bottom, w, h);
    }

    private static int[] makeCropRect(float left, float top, float right, float bottom, int w, int h) {
        // Keep tight vertical/horizontal margins so table grid lines and adjacent rows do NOT leak into cloud OCR crops!
        float cellH = Math.max(10f, bottom - top);
        float padX = Math.max(3f, cellH * 0.14f);
        float padY = Math.max(1f, cellH * 0.06f);
        int l = Math.max(0, (int) Math.floor(left - padX));
        int t = Math.max(0, (int) Math.floor(top - padY));
        int r = Math.min(w, (int) Math.ceil(right + padX));
        int b = Math.min(h, (int) Math.ceil(bottom + padY));
        if (r <= l || b <= t) return null;
        return new int[]{l, t, r, b};
    }

    private static float[] tightNormalizedBounds(List<OcrCell> samples, float w, float pad) {
        float[] lefts = new float[samples.size()];
        float[] rights = new float[samples.size()];
        for (int i = 0; i < samples.size(); i++) {
            lefts[i] = samples.get(i).left / w;
            rights[i] = samples.get(i).right / w;
        }
        Arrays.sort(lefts);
        Arrays.sort(rights);
        int trim = samples.size() >= 6 ? 1 : 0;
        float minX = Math.max(0f, lefts[trim] - pad);
        float maxX = Math.min(1f, rights[rights.length - 1 - trim] + pad);
        return new float[]{minX, maxX};
    }

    private static float[] dominantColumnCluster(List<OcrCell> samples, float w, float pad) {
        // Group cells whose centerX is within 12% of image width; keep largest cluster.
        List<List<OcrCell>> clusters = new ArrayList<>();
        samples.sort(Comparator.comparingDouble(OcrCell::centerX));
        for (OcrCell c : samples) {
            float cx = c.centerX() / w;
            List<OcrCell> target = null;
            for (List<OcrCell> cl : clusters) {
                float sum = 0f;
                for (OcrCell cc : cl) sum += cc.centerX() / w;
                if (Math.abs(cx - (sum / cl.size())) <= 0.14f) {
                    target = cl;
                    break;
                }
            }
            if (target == null) {
                target = new ArrayList<>();
                clusters.add(target);
            }
            target.add(c);
        }
        List<OcrCell> best = clusters.get(0);
        for (List<OcrCell> cl : clusters) if (cl.size() > best.size()) best = cl;
        return tightNormalizedBounds(best, w, pad);
    }

    private static boolean isHeaderRow(List<OcrCell> row) {
        int hits = 0;
        for (OcrCell c : row) {
            String t = c.text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            if (isAssetHeader(t) || isAccountHeader(t) || isAddressHeader(t)
                    || t.equals("序号") || t.equals("户名") || t.equals("用户名称") || t.equals("台区名称")) {
                hits++;
            }
        }
        return hits >= 2;
    }

    private static boolean isHeaderText(String text) {
        String t = text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        return isAssetHeader(t) || isAccountHeader(t) || isAddressHeader(t);
    }

    private static boolean isAssetHeader(String t) {
        return t.contains("资产号") || t.contains("资产编号") || t.contains("资产编码")
                || t.contains("电能表号") || t.contains("表计资产") || t.equals("表号");
    }

    private static boolean isAccountHeader(String t) {
        return t.contains("户号") || t.contains("用户编号") || t.contains("客户编号")
                || t.contains("客户号") || t.equals("用户号");
    }

    private static boolean isAddressHeader(String t) {
        return t.contains("地址") || t.contains("用电地址") || t.contains("安装位置")
                || t.contains("表箱位置") || t.contains("装表地址");
    }

    private static boolean hasManyChinese(String s) {
        if (s == null) return false;
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\u4E00' && c <= '\u9FFF') count++;
        }
        return count >= 2;
    }

    // ==================== BAIDU TABLE OCR V2 STRUCTURED GRID PARSER ====================

    public static final class TableGridCell {
        public final int rowStart, rowEnd, colStart, colEnd;
        public final String text;
        public final float left, top, right, bottom;

        public TableGridCell(int rowStart, int rowEnd, int colStart, int colEnd,
                             String text, float left, float top, float right, float bottom) {
            this.rowStart = rowStart;
            this.rowEnd = rowEnd;
            this.colStart = colStart;
            this.colEnd = colEnd;
            this.text = text == null ? "" : text.trim();
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    public static final class TableColumnMap {
        public int assetCol = -1;
        public int accountCol = -1;
        public int customerNameCol = -1;
        public int maskedNameCol = -1;
        public int addressCol = -1;
        public int boxCol = -1;
        public int districtCol = -1;
        public int phaseCol = -1;
        public int pvCol = -1;
        public int tailCol = -1;
        public int seqCol = -1;
        public String[] colHeaders = new String[0];

        public TableColumnMap copy() {
            TableColumnMap m = new TableColumnMap();
            m.assetCol = assetCol; m.accountCol = accountCol; m.customerNameCol = customerNameCol;
            m.maskedNameCol = maskedNameCol; m.addressCol = addressCol; m.boxCol = boxCol;
            m.districtCol = districtCol; m.phaseCol = phaseCol; m.pvCol = pvCol;
            m.tailCol = tailCol; m.seqCol = seqCol;
            m.colHeaders = colHeaders == null ? new String[0] : colHeaders.clone();
            return m;
        }

        public String describeZh() {
            List<String> parts = new ArrayList<>();
            if (assetCol >= 0) parts.add("资产号(第" + (assetCol + 1) + "列)");
            if (accountCol >= 0) parts.add("户号(第" + (accountCol + 1) + "列)");
            if (customerNameCol >= 0) parts.add("户名(第" + (customerNameCol + 1) + "列)");
            else if (maskedNameCol >= 0) parts.add("脱敏户名(第" + (maskedNameCol + 1) + "列)");
            if (addressCol >= 0) parts.add("地址(第" + (addressCol + 1) + "列)");
            if (boxCol >= 0) parts.add("表箱(第" + (boxCol + 1) + "列)");
            if (phaseCol >= 0) parts.add("相别(第" + (phaseCol + 1) + "列)");
            if (pvCol >= 0) parts.add("光伏(第" + (pvCol + 1) + "列)");
            List<String> skipped = new ArrayList<>();
            if (seqCol >= 0) skipped.add("序号");
            if (tailCol >= 0) skipped.add("后四位");
            if (maskedNameCol >= 0 && customerNameCol >= 0) skipped.add("脱敏名称");
            String base = String.join(" · ", parts);
            if (!skipped.isEmpty()) base += "；已跳过" + String.join("/", skipped) + "列";
            return base;
        }
    }

    public static final class TableParseResult {
        public final List<ParsedRow> rows;
        public final TableColumnMap colMap;
        public final ColumnBands bands;
        public final int headerRowsSkipped;
        public final String summary;

        public TableParseResult(List<ParsedRow> rows, TableColumnMap colMap, ColumnBands bands,
                                int headerRowsSkipped, String summary) {
            this.rows = rows;
            this.colMap = colMap;
            this.bands = bands;
            this.headerRowsSkipped = headerRowsSkipped;
            this.summary = summary;
        }
    }

    /** Parses a structured grid returned by Baidu Table OCR V2 with exact row/col separation. */
    public static TableParseResult parseBaiduTable(
            int rowNum,
            int colNum,
            List<TableGridCell> cells,
            int imageWidth,
            int imageHeight,
            TableColumnMap preferredColMap,
            float lowConfThresh,
            int sourcePage
    ) {
        if (cells == null || cells.isEmpty() || rowNum <= 0 || colNum <= 0) {
            return new TableParseResult(new ArrayList<>(), preferredColMap, null, 0, "");
        }
        String[][] grid = new String[rowNum][colNum];
        TableGridCell[][] objGrid = new TableGridCell[rowNum][colNum];
        for (TableGridCell c : cells) {
            if (c.rowStart < 0 || c.rowStart >= rowNum || c.colStart < 0 || c.colStart >= colNum) continue;
            // Ignore merged title banners spanning >= 3 columns when filling data cells
            boolean isWideBanner = (c.colEnd - c.colStart) >= 2 && c.rowStart <= 1;
            if (isWideBanner) continue;
            grid[c.rowStart][c.colStart] = c.text;
            objGrid[c.rowStart][c.colStart] = c;
        }

        // 1. Detect explicit header row within top 3 rows
        int headerRow = -1;
        TableColumnMap map = new TableColumnMap();
        int maxHdrScan = Math.min(3, rowNum);
        for (int r = 0; r < maxHdrScan; r++) {
            int hits = 0;
            TableColumnMap cand = new TableColumnMap();
            for (int c = 0; c < colNum; c++) {
                String raw = grid[r][c];
                if (raw == null || raw.isEmpty()) continue;
                String t = raw.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
                if (t.equals("序号") || t.equals("no") || t.equals("编号")) { cand.seqCol = c; hits++; }
                else if (isAssetHeader(t)) { cand.assetCol = c; hits++; }
                else if (t.contains("后四位") || t.contains("后4位") || t.equals("尾号") || t.contains("资产尾")) { cand.tailCol = c; hits++; }
                else if (isAccountHeader(t)) { cand.accountCol = c; hits++; }
                else if (t.contains("用户名称") || t.contains("客户名称") || t.contains("名称")) {
                    if (cand.maskedNameCol < 0) cand.maskedNameCol = c;
                    hits++;
                } else if (t.contains("户名") || t.contains("姓名") || t.contains("联系人")) {
                    if (cand.customerNameCol < 0) cand.customerNameCol = c;
                    hits++;
                } else if (isAddressHeader(t)) { cand.addressCol = c; hits++; }
                else if (t.contains("表箱") || t.contains("箱号") || t.contains("箱资产")) { cand.boxCol = c; hits++; }
                else if (t.contains("台区")) { cand.districtCol = c; hits++; }
                else if (t.contains("相别") || t.contains("相数") || t.contains("表型") || t.contains("表类型") || t.contains("接线") || t.contains("单三相") || t.contains("型号")) {
                    cand.phaseCol = c; hits++;
                } else if (t.contains("光伏") || t.contains("分布式") || t.contains("发电") || t.contains("并网") || t.contains("双向")) {
                    cand.pvCol = c; hits++;
                }
            }
            if (hits >= 2 && (cand.assetCol >= 0 || hits >= 3)) {
                headerRow = r;
                cand.colHeaders = new String[colNum];
                for (int hc = 0; hc < colNum; hc++) {
                    cand.colHeaders[hc] = safe(grid[r][hc]).replaceAll("\\s+", "");
                }
                map = cand;
                break;
            }
        }

        // 2. If headerless (e.g. continuation pages 2~4), reuse previous page's colMap when column count matches!
        int dataStart = headerRow >= 0 ? headerRow + 1 : 0;
        if (headerRow < 0 && preferredColMap != null && preferredColMap.assetCol >= 0 && preferredColMap.assetCol < colNum) {
            map = preferredColMap.copy();
        }

        // 3. Statistical discovery/repair for any missing columns (never guesses seq/tail as address!)
        inferMissingTableCols(grid, colNum, dataStart, rowNum, map);

        // If maskedNameCol actually contains unmasked names and customerNameCol is empty, promote it cleanly.
        if (map.customerNameCol < 0 && map.maskedNameCol >= 0) {
            map.customerNameCol = map.maskedNameCol;
            map.maskedNameCol = -1;
        }
        // Conversely, if header labeled `用户名称` vs `户名` swapped stars, pick the column without '*'.
        if (map.customerNameCol >= 0 && map.maskedNameCol >= 0) {
            int starA = countStarsInCol(grid, map.customerNameCol, dataStart, rowNum);
            int starB = countStarsInCol(grid, map.maskedNameCol, dataStart, rowNum);
            if (starA > starB) {
                int tmp = map.customerNameCol;
                map.customerNameCol = map.maskedNameCol;
                map.maskedNameCol = tmp;
            }
        }

        List<ParsedRow> parsed = new ArrayList<>();
        List<OcrCell> assetBoxes = new ArrayList<>();
        List<OcrCell> accBoxes = new ArrayList<>();
        List<OcrCell> rightBoxes = new ArrayList<>();

        for (int r = dataStart; r < rowNum; r++) {
            String rawAsset = map.assetCol >= 0 ? safe(grid[r][map.assetCol]) : "";
            TableGridCell assetCell = map.assetCol >= 0 ? objGrid[r][map.assetCol] : null;
            AssetNoRules.NormalizedAsset norm = AssetNoRules.normalizeOcrAsset(rawAsset, null, lowConfThresh);
            if (norm.value.length() < 12) {
                // Fallback: look across row for an 18~24 digit cell if Baidu shifted one column
                for (int c = 0; c < colNum; c++) {
                    String cand = safe(grid[r][c]);
                    if (cand.isEmpty() || hasManyChinese(cand)) continue;
                    AssetNoRules.NormalizedAsset tmp = AssetNoRules.normalizeOcrAsset(cand, null, lowConfThresh);
                    if (tmp.value.length() >= 18 && tmp.value.length() <= 24) {
                        rawAsset = cand;
                        assetCell = objGrid[r][c];
                        norm = tmp;
                        break;
                    }
                }
            }
            if (norm.value.length() < 12) continue;

            String account = (map.accountCol >= 0 && map.accountCol < colNum)
                    ? AssetNoRules.normalizeAccountNo(safe(grid[r][map.accountCol])) : "";
            String custName = (map.customerNameCol >= 0 && map.customerNameCol < colNum)
                    ? cleanCustomerName(safe(grid[r][map.customerNameCol])) : "";
            String address = (map.addressCol >= 0 && map.addressCol < colNum)
                    ? safe(grid[r][map.addressCol]) : "";
            String boxNo = (map.boxCol >= 0 && map.boxCol < colNum) ? safe(grid[r][map.boxCol]) : "";
            String distName = (map.districtCol >= 0 && map.districtCol < colNum) ? safe(grid[r][map.districtCol]) : "";

            String phaseRaw = (map.phaseCol >= 0 && map.phaseCol < colNum) ? safe(grid[r][map.phaseCol]) : "";
            String phase = AssetNoRules.parseMeterPhase(phaseRaw);
            String pvRaw = (map.pvCol >= 0 && map.pvCol < colNum) ? safe(grid[r][map.pvCol]) : "";
            boolean isPv = AssetNoRules.parseIsPv(pvRaw, map.pvCol >= 0, address, custName, phaseRaw);
            if (phase.isEmpty()) phase = AssetNoRules.parseMeterPhase(address);
            // Also scan remaining cells for 单相/三相/光伏 if not in dedicated column
            for (int ec = 0; ec < colNum; ec++) {
                String cv = safe(grid[r][ec]);
                if (cv.isEmpty()) continue;
                if (phase.isEmpty()) { String ph = AssetNoRules.parseMeterPhase(cv); if (!ph.isEmpty()) phase = ph; }
                if (!isPv && AssetNoRules.parseIsPv(cv, false, cv)) isPv = true;
            }

            int[] cropRect = null;
            if (assetCell != null && assetCell.right > assetCell.left && assetCell.bottom > assetCell.top) {
                cropRect = makeCropRect(assetCell.left, assetCell.top, assetCell.right, assetCell.bottom, imageWidth, imageHeight);
                assetBoxes.add(new OcrCell(assetCell.left, assetCell.top, assetCell.right, assetCell.bottom, rawAsset, 0.99f, null));
            }
            if (map.accountCol >= 0 && map.accountCol < colNum && objGrid[r][map.accountCol] != null) {
                TableGridCell ac = objGrid[r][map.accountCol];
                if (ac.right > ac.left) accBoxes.add(new OcrCell(ac.left, ac.top, ac.right, ac.bottom, account, 0.99f, null));
            }
            int rightCol = map.addressCol >= 0 ? map.addressCol : map.customerNameCol;
            if (rightCol >= 0 && rightCol < colNum && objGrid[r][rightCol] != null) {
                TableGridCell rc = objGrid[r][rightCol];
                if (rc.right > rc.left) rightBoxes.add(new OcrCell(rc.left, rc.top, rc.right, rc.bottom, custName, 0.99f, null));
            }

            ParsedRow pr = new ParsedRow(
                    norm.value, rawAsset, account, address,
                    norm.validLength, norm.needsReview(), norm.lowConfIndices,
                    norm.minCharScore, AssetNoRules.buildWarning(norm, ""),
                    cropRect, sourcePage
            );
            pr.customerName = custName;
            pr.boxAssetNo = boxNo;
            pr.districtName = distName;
            pr.meterPhase = phase;
            pr.isPv = isPv;
            pr.cloudStatus = "TABLE_V2";
            pr.cloudNote = "百度表格V2分列识别";
            // Retain ALL table columns verbatim for custom TTS broadcast, inspection & Excel export!
            for (int ec = 0; ec < colNum; ec++) {
                if (ec == map.assetCol) continue;
                String cv = safe(grid[r][ec]);
                if (cv.isEmpty()) continue;
                String hName = (map.colHeaders != null && ec < map.colHeaders.length && !map.colHeaders[ec].isEmpty())
                        ? map.colHeaders[ec] : ("第" + (ec + 1) + "列");
                pr.extraFields.put(hName, cv);
            }
            parsed.add(pr);
        }

        ColumnBands bands = buildBandsFromBoxes(assetBoxes, accBoxes, rightBoxes, imageWidth);
        return new TableParseResult(parsed, map, bands, Math.max(0, headerRow + 1), map.describeZh());
    }

    private static void inferMissingTableCols(String[][] grid, int colNum, int startRow, int endRow, TableColumnMap map) {
        if (map.assetCol < 0) {
            int bestC = -1, bestHits = 0;
            for (int c = 0; c < colNum; c++) {
                int hits = 0;
                for (int r = startRow; r < endRow; r++) {
                    String s = safe(grid[r][c]);
                    if (s.isEmpty() || hasManyChinese(s)) continue;
                    AssetNoRules.NormalizedAsset na = AssetNoRules.normalizeOcrAsset(s, null, 0f);
                    if (na.value.length() >= 18 && na.value.length() <= 24) hits++;
                }
                if (hits > bestHits) { bestHits = hits; bestC = c; }
            }
            if (bestHits >= 1) map.assetCol = bestC;
        }
        if (map.accountCol < 0) {
            int bestC = -1, bestHits = 0;
            for (int c = 0; c < colNum; c++) {
                if (c == map.assetCol || c == map.seqCol || c == map.tailCol) continue;
                int hits = 0;
                for (int r = startRow; r < endRow; r++) {
                    String s = safe(grid[r][c]);
                    if (s.isEmpty() || hasManyChinese(s)) continue;
                    String digits = s.replaceAll("\\D", "");
                    if (digits.length() >= 8 && digits.length() <= 16) hits++;
                }
                if (hits > bestHits) { bestHits = hits; bestC = c; }
            }
            if (bestHits >= 2) map.accountCol = bestC;
        }
        // Detect unmasked short Chinese name column (户名) and masked *name column vs tail/seq/address!
        int bestNameCol = -1, bestNameScore = 0;
        int bestMaskedCol = -1, bestMaskedHits = 0;
        int bestAddrCol = -1, bestAddrScore = 0;
        for (int c = 0; c < colNum; c++) {
            if (c == map.assetCol || c == map.accountCol || c == map.seqCol || c == map.tailCol) continue;
            int stars = 0, cleanNames = 0, tailHits = 0, seqHits = 0, longAddr = 0, nonEmpty = 0;
            for (int r = startRow; r < endRow; r++) {
                String s = safe(grid[r][c]);
                if (s.isEmpty()) continue;
                nonEmpty++;
                if (s.contains("*")) stars++;
                String stripped = s.replaceAll("[✓√✔\\s]+", "");
                if (stripped.matches("\\d{1,3}") && r < endRow) seqHits++;
                else if (stripped.matches("\\d{4}")) tailHits++;
                int zh = countChinese(s);
                if (zh >= 2 && s.length() <= 6 && !s.contains("*")) cleanNames++;
                else if (zh >= 4 && s.length() >= 7 && !s.contains("*")) longAddr++;
            }
            if (nonEmpty == 0) continue;
            if (map.seqCol < 0 && seqHits * 2 >= nonEmpty && c <= 1) { map.seqCol = c; continue; }
            if (map.tailCol < 0 && tailHits * 2 >= nonEmpty) { map.tailCol = c; continue; }
            if (stars >= 2 && stars > bestMaskedHits) { bestMaskedHits = stars; bestMaskedCol = c; }
            if (cleanNames >= 2 && cleanNames > bestNameScore && stars == 0) { bestNameScore = cleanNames; bestNameCol = c; }
            if (longAddr >= 2 && longAddr > bestAddrScore && c != bestMaskedCol && stars == 0) { bestAddrScore = longAddr; bestAddrCol = c; }
        }
        if (map.maskedNameCol < 0 && bestMaskedCol >= 0) map.maskedNameCol = bestMaskedCol;
        if (map.customerNameCol < 0 && bestNameCol >= 0) map.customerNameCol = bestNameCol;
        if (map.addressCol < 0 && bestAddrCol >= 0 && bestAddrCol != map.customerNameCol) map.addressCol = bestAddrCol;
    }

    private static int countStarsInCol(String[][] grid, int col, int startRow, int endRow) {
        int n = 0;
        for (int r = startRow; r < endRow; r++) if (safe(grid[r][col]).contains("*")) n++;
        return n;
    }

    private static int countChinese(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\u4E00' && c <= '\u9FFF') n++;
        }
        return n;
    }

    private static String cleanCustomerName(String raw) {
        if (raw == null) return "";
        String s = raw.replaceAll("[✓√✔]+", "").trim();
        if ("#N/A".equalsIgnoreCase(s) || "N/A".equalsIgnoreCase(s)) return "";
        return s;
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static ColumnBands buildBandsFromBoxes(List<OcrCell> asset, List<OcrCell> acc, List<OcrCell> right, int imageWidth) {
        float w = Math.max(1f, imageWidth);
        if (asset.isEmpty()) return null;
        float[] ab = tightNormalizedBounds(asset, w, 0.008f);
        float accMin = -1f, accMax = -1f, addrMin = -1f, addrMax = -1f;
        if (!acc.isEmpty()) {
            float[] b = tightNormalizedBounds(acc, w, 0.008f);
            accMin = b[0]; accMax = b[1];
        }
        if (!right.isEmpty()) {
            float[] b = tightNormalizedBounds(right, w, 0.008f);
            addrMin = b[0]; addrMax = b[1];
        }
        return new ColumnBands(ab[0], ab[1], accMin, accMax, addrMin, addrMax, true);
    }
}
