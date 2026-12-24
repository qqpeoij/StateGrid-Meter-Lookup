package cn.tongshi.lookup.metercheck;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.pdf.PdfDocument;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Report exporter (v2) with dedicated 偏远免扫清单 sheet/section/CSV,
 * honest real-scan coverage rate (never counting SKIPPED as MATCHED),
 * plus customer_name and box_asset_no columns.
 */
public final class ReportExporter {
    private static final SimpleDateFormat TIME_FMT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
    private static final SimpleDateFormat FILE_FMT = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA);

    private ReportExporter() {}

    public static File export(Context ctx, long districtId, String format, boolean diffOnly) throws IOException {
        JSONObject snap = MeterCheckDb.get(ctx).exportSnapshot(districtId);
        String distName = snap.optString("districtName", "台区");
        String safeName = distName.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (safeName.isEmpty()) safeName = "台区";
        String stamp = FILE_FMT.format(new Date());
        File dir = new File(ctx.getFilesDir(), "mc-exports");
        if (!dir.exists()) dir.mkdirs();

        String fmt = format == null ? "xlsx" : format.toLowerCase(Locale.ROOT);
        if ("csv".equals(fmt)) {
            File out = new File(dir, "核表_" + safeName + "_" + stamp + ".csv");
            writeCsv(out, snap, diffOnly);
            return out;
        }
        if ("pdf".equals(fmt)) {
            File out = new File(dir, "核表报告_" + safeName + "_" + stamp + ".pdf");
            writePdf(ctx, out, snap, diffOnly);
            return out;
        }
        File out = new File(dir, "核表_" + safeName + "_" + stamp + ".xlsx");
        writeXlsx(out, snap, diffOnly);
        return out;
    }

    private static void writeXlsx(File out, JSONObject snap, boolean diffOnly) throws IOException {
        String dist = snap.optString("districtName", "");
        JSONObject st = snap.optJSONObject("stats");
        if (st == null) st = new JSONObject();
        int total = st.optInt("total"), matched = st.optInt("matched"),
                skipped = st.optInt("skipped"), unverified = st.optInt("unverified"),
                suspect = st.optInt("suspect"), otherDist = st.optInt("otherDistrict"),
                extra = st.optInt("extra");
        String realPct = total > 0 ? String.format(Locale.CHINA, "%.1f%%", matched * 100.0 / total) : "0.0%";
        String closedPct = total > 0 ? String.format(Locale.CHINA, "%.1f%%", (matched + skipped) * 100.0 / total) : "0.0%";

        List<SimpleXlsxIO.SheetData> sheets = new ArrayList<>();

        List<List<String>> sumRows = new ArrayList<>();
        sumRows.add(Arrays.asList("项目", "数值"));
        sumRows.add(Arrays.asList("台区名称", dist));
        sumRows.add(Arrays.asList("导出时间", TIME_FMT.format(new Date())));
        sumRows.add(Arrays.asList("台账总表数", String.valueOf(total)));
        sumRows.add(Arrays.asList("已实扫核对(匹配)", String.valueOf(matched)));
        sumRows.add(Arrays.asList("偏远免扫(未赴现场)", String.valueOf(skipped)));
        sumRows.add(Arrays.asList("未核对(盘亏/待扫)", String.valueOf(unverified)));
        sumRows.add(Arrays.asList("实扫完成率(不含免扫)", realPct));
        sumRows.add(Arrays.asList("台账闭环率(含免扫)", closedPct));
        sumRows.add(Arrays.asList("疑似待确认", String.valueOf(suspect)));
        sumRows.add(Arrays.asList("串台区(属本机其他台区)", String.valueOf(otherDist)));
        sumRows.add(Arrays.asList("多出/盘盈", String.valueOf(extra)));
        sumRows.add(Arrays.asList("单相表(总计 / 未扫)", st.optInt("singleTotal") + " / " + st.optInt("unvSingle")));
        sumRows.add(Arrays.asList("三相表(总计 / 未扫)", st.optInt("threeTotal") + " / " + st.optInt("unvThree")));
        sumRows.add(Arrays.asList("光伏用户(总计 / 未扫)", st.optInt("pvTotal") + " / " + st.optInt("unvPv")));
        sheets.add(new SimpleXlsxIO.SheetData("核对汇总", sumRows));

        // Sheet 2: unverified
        List<List<String>> unvRows = new ArrayList<>();
        unvRows.add(Arrays.asList("序号", "资产号(22位)", "户号", "户名/俗称", "单/三相", "光伏", "地址", "表箱号", "状态", "异常标签", "备注", "现场照片"));
        JSONArray unv = snap.optJSONArray("unverified");
        if (unv != null) {
            for (int i = 0; i < unv.length(); i++) {
                JSONObject m = unv.optJSONObject(i);
                String statusZh = "MISSING".equals(m.optString("status")) ? "找不到/缺表" : "未扫到";
                unvRows.add(Arrays.asList(String.valueOf(i + 1), m.optString("assetNo"), m.optString("accountNo"),
                        m.optString("customerName"), AssetNoRules.phaseLabelZh(m.optString("meterPhase")),
                        m.optBoolean("isPv") ? "是" : "", m.optString("address"), m.optString("boxAssetNo"),
                        statusZh, joinTags(m.optJSONArray("tags")), m.optString("remark"),
                        joinTags(m.optJSONArray("evidencePhotos"))));
            }
        }
        sheets.add(new SimpleXlsxIO.SheetData("未核对盘亏", unvRows));

        // Sheet 3: skipped (偏远免扫清单 — strictly separated!)
        List<List<String>> skipRows = new ArrayList<>();
        skipRows.add(Arrays.asList("序号", "资产号(22位)", "户号", "户名/俗称", "单/三相", "光伏", "地址", "表箱号", "免扫原因", "异常标签", "备注"));
        JSONArray skipArr = snap.optJSONArray("skipped");
        if (skipArr != null) {
            for (int i = 0; i < skipArr.length(); i++) {
                JSONObject m = skipArr.optJSONObject(i);
                skipRows.add(Arrays.asList(String.valueOf(i + 1), m.optString("assetNo"), m.optString("accountNo"),
                        m.optString("customerName"), AssetNoRules.phaseLabelZh(m.optString("meterPhase")),
                        m.optBoolean("isPv") ? "是" : "", m.optString("address"), m.optString("boxAssetNo"),
                        m.optString("skipReason"), joinTags(m.optJSONArray("tags")), m.optString("remark")));
            }
        }
        sheets.add(new SimpleXlsxIO.SheetData("偏远免扫清单", skipRows));

        // Sheet 4: extra & other district
        List<List<String>> extRows = new ArrayList<>();
        extRows.add(Arrays.asList("序号", "实扫资产号", "判定类型", "归属台区", "归属户号", "归属地址", "扫码时间", "异常标签", "备注", "现场照片"));
        JSONArray ext = snap.optJSONArray("extra");
        if (ext != null) {
            for (int i = 0; i < ext.length(); i++) {
                JSONObject s = ext.optJSONObject(i);
                String typeZh = "OTHER_DISTRICT".equals(s.optString("matchType")) ? "串台区" : "多出/盘盈";
                extRows.add(Arrays.asList(String.valueOf(i + 1), s.optString("scannedAssetNo"), typeZh,
                        s.optString("sourceDistrictName"), s.optString("sourceAccountNo"), s.optString("sourceAddress"),
                        fmtTime(s.optLong("scannedAt")), joinTags(s.optJSONArray("tags")),
                        s.optString("remark"), joinTags(s.optJSONArray("evidencePhotos"))));
            }
        }
        sheets.add(new SimpleXlsxIO.SheetData("多出与串台区", extRows));

        // Sheet 5: suspect
        List<List<String>> susRows = new ArrayList<>();
        susRows.add(Arrays.asList("序号", "实扫资产号", "疑似台账资产号", "户号", "地址", "扫码时间", "备注"));
        JSONArray sus = snap.optJSONArray("suspect");
        if (sus != null) {
            for (int i = 0; i < sus.length(); i++) {
                JSONObject s = sus.optJSONObject(i);
                JSONObject cand = s.optJSONObject("candidate");
                susRows.add(Arrays.asList(String.valueOf(i + 1), s.optString("scannedAssetNo"),
                        cand == null ? "" : cand.optString("assetNo"),
                        cand == null ? "" : cand.optString("accountNo"),
                        cand == null ? "" : cand.optString("address"),
                        fmtTime(s.optLong("scannedAt")), s.optString("remark")));
            }
        }
        sheets.add(new SimpleXlsxIO.SheetData("疑似待确认", susRows));

        if (!diffOnly) {
            List<List<String>> mRows = new ArrayList<>();
            mRows.add(Arrays.asList("序号", "资产号(22位)", "原OCR识别值", "户号", "户名/俗称", "单/三相", "光伏", "地址", "表箱号", "核对方式", "核对时间", "标签", "备注", "现场照片"));
            JSONArray matchedArr = snap.optJSONArray("matched");
            if (matchedArr != null) {
                for (int i = 0; i < matchedArr.length(); i++) {
                    JSONObject m = matchedArr.optJSONObject(i);
                    String orig = m.optString("originalOcrNo");
                    if (orig.equals(m.optString("assetNo"))) orig = "";
                    mRows.add(Arrays.asList(String.valueOf(i + 1), m.optString("assetNo"), orig,
                            m.optString("accountNo"), m.optString("customerName"),
                            AssetNoRules.phaseLabelZh(m.optString("meterPhase")), m.optBoolean("isPv") ? "是" : "",
                            m.optString("address"), m.optString("boxAssetNo"), methodZh(m.optString("verifyMethod")),
                            fmtTime(m.optLong("verifiedAt")), joinTags(m.optJSONArray("tags")),
                            m.optString("remark"), joinTags(m.optJSONArray("evidencePhotos"))));
                }
            }
            sheets.add(new SimpleXlsxIO.SheetData("已核对明细", mRows));
        }

        SimpleXlsxIO.writeWorkbook(out, sheets);
    }

    private static void writeCsv(File out, JSONObject snap, boolean diffOnly) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("台区,分类,资产号,户号,户名/俗称,地址,表箱号,归属台区/原OCR值/免扫原因,时间,方式,标签,备注,照片文件名\n");
        String dist = snap.optString("districtName", "");
        JSONArray unv = snap.optJSONArray("unverified");
        if (unv != null) {
            for (int i = 0; i < unv.length(); i++) {
                JSONObject m = unv.optJSONObject(i);
                appendCsvRow(sb, dist, "MISSING".equals(m.optString("status")) ? "找不到/缺表" : "未核对盘亏",
                        m.optString("assetNo"), m.optString("accountNo"), m.optString("customerName"),
                        m.optString("address"), m.optString("boxAssetNo"), "", "", "",
                        joinTags(m.optJSONArray("tags")), m.optString("remark"),
                        joinTags(m.optJSONArray("evidencePhotos")));
            }
        }
        JSONArray skipArr = snap.optJSONArray("skipped");
        if (skipArr != null) {
            for (int i = 0; i < skipArr.length(); i++) {
                JSONObject m = skipArr.optJSONObject(i);
                appendCsvRow(sb, dist, "免扫未赴现场", m.optString("assetNo"), m.optString("accountNo"),
                        m.optString("customerName"), m.optString("address"), m.optString("boxAssetNo"),
                        m.optString("skipReason"), "", "免扫", joinTags(m.optJSONArray("tags")),
                        m.optString("remark"), "");
            }
        }
        JSONArray ext = snap.optJSONArray("extra");
        if (ext != null) {
            for (int i = 0; i < ext.length(); i++) {
                JSONObject s = ext.optJSONObject(i);
                appendCsvRow(sb, dist, "OTHER_DISTRICT".equals(s.optString("matchType")) ? "串台区" : "多出盘盈",
                        s.optString("scannedAssetNo"), s.optString("sourceAccountNo"), "",
                        s.optString("sourceAddress"), "", s.optString("sourceDistrictName"),
                        fmtTime(s.optLong("scannedAt")), "扫码", joinTags(s.optJSONArray("tags")),
                        s.optString("remark"), joinTags(s.optJSONArray("evidencePhotos")));
            }
        }
        JSONArray sus = snap.optJSONArray("suspect");
        if (sus != null) {
            for (int i = 0; i < sus.length(); i++) {
                JSONObject s = sus.optJSONObject(i);
                JSONObject cand = s.optJSONObject("candidate");
                appendCsvRow(sb, dist, "疑似待确认", s.optString("scannedAssetNo"),
                        cand == null ? "" : cand.optString("accountNo"),
                        cand == null ? "" : cand.optString("customerName"),
                        cand == null ? "" : cand.optString("address"),
                        cand == null ? "" : cand.optString("boxAssetNo"),
                        cand == null ? "" : cand.optString("assetNo"),
                        fmtTime(s.optLong("scannedAt")), "扫码", "", s.optString("remark"), "");
            }
        }
        if (!diffOnly) {
            JSONArray matched = snap.optJSONArray("matched");
            if (matched != null) {
                for (int i = 0; i < matched.length(); i++) {
                    JSONObject m = matched.optJSONObject(i);
                    String orig = m.optString("originalOcrNo");
                    if (orig.equals(m.optString("assetNo"))) orig = "";
                    appendCsvRow(sb, dist, "已核对", m.optString("assetNo"), m.optString("accountNo"),
                            m.optString("customerName"), m.optString("address"), m.optString("boxAssetNo"),
                            orig, fmtTime(m.optLong("verifiedAt")), methodZh(m.optString("verifyMethod")),
                            joinTags(m.optJSONArray("tags")), m.optString("remark"),
                            joinTags(m.optJSONArray("evidencePhotos")));
                }
            }
        }
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void appendCsvRow(StringBuilder sb, String dist, String cat, String asset,
                                     String account, String name, String addr, String boxNo,
                                     String extra, String time, String method, String tags,
                                     String remark, String photos) {
        sb.append(SimpleCsvReader.escapeCsv(dist)).append(',')
                .append(SimpleCsvReader.escapeCsv(cat)).append(',')
                .append(SimpleCsvReader.excelTextCsv(asset)).append(',')
                .append(SimpleCsvReader.excelTextCsv(account)).append(',')
                .append(SimpleCsvReader.escapeCsv(name)).append(',')
                .append(SimpleCsvReader.escapeCsv(addr)).append(',')
                .append(SimpleCsvReader.excelTextCsv(boxNo)).append(',')
                .append(SimpleCsvReader.escapeCsv(extra)).append(',')
                .append(SimpleCsvReader.escapeCsv(time)).append(',')
                .append(SimpleCsvReader.escapeCsv(method)).append(',')
                .append(SimpleCsvReader.escapeCsv(tags)).append(',')
                .append(SimpleCsvReader.escapeCsv(remark)).append(',')
                .append(SimpleCsvReader.escapeCsv(photos)).append('\n');
    }

    private static void writePdf(Context ctx, File out, JSONObject snap, boolean diffOnly) throws IOException {
        final int pageW = 595, pageH = 842, margin = 32;
        PdfDocument doc = new PdfDocument();
        PdfWriterState s = new PdfWriterState(doc, pageW, pageH, margin);

        String dist = snap.optString("districtName", "未命名台区");
        JSONObject st = snap.optJSONObject("stats");
        if (st == null) st = new JSONObject();

        Paint banner = new Paint();
        banner.setColor(Color.rgb(15, 106, 91));
        s.canvas.drawRect(0, 0, pageW, 74, banner);
        Paint titleP = new Paint(Paint.ANTI_ALIAS_FLAG);
        titleP.setColor(Color.WHITE);
        titleP.setTextSize(18f);
        titleP.setFakeBoldText(true);
        s.canvas.drawText("台区电能表现场核对报告", margin, 34, titleP);
        titleP.setTextSize(10.5f);
        titleP.setFakeBoldText(false);
        titleP.setColor(Color.rgb(212, 240, 233));
        s.canvas.drawText("台区：" + dist + "  |  导出时间：" + TIME_FMT.format(new Date()), margin, 56, titleP);
        s.y = 96;

        int total = st.optInt("total"), matched = st.optInt("matched"),
                skipCnt = st.optInt("skipped"), unvCnt = st.optInt("unverified"),
                extraCnt = st.optInt("extraTotal"), susCnt = st.optInt("suspect");
        String[] labels = {"台账总表", "已实扫", "偏远免扫", "未核对", "疑似", "多出/串台"};
        String[] vals = {String.valueOf(total), String.valueOf(matched), String.valueOf(skipCnt),
                String.valueOf(unvCnt), String.valueOf(susCnt), String.valueOf(extraCnt)};
        int[] colors = {Color.rgb(55, 65, 81), Color.rgb(22, 163, 74), Color.rgb(79, 70, 229),
                Color.rgb(217, 119, 6), Color.rgb(202, 138, 4), Color.rgb(220, 38, 38)};
        float gap = 6f;
        float cw = (pageW - margin * 2 - gap * 5) / 6f;
        for (int i = 0; i < 6; i++) {
            float x = margin + i * (cw + gap);
            Paint box = new Paint();
            box.setColor(Color.rgb(245, 248, 247));
            s.canvas.drawRoundRect(x, s.y, x + cw, s.y + 52, 6, 6, box);
            Paint num = new Paint(Paint.ANTI_ALIAS_FLAG);
            num.setColor(colors[i]);
            num.setTextSize(16f);
            num.setFakeBoldText(true);
            num.setTextAlign(Paint.Align.CENTER);
            s.canvas.drawText(vals[i], x + cw / 2, s.y + 26, num);
            num.setColor(Color.rgb(100, 116, 139));
            num.setTextSize(8f);
            num.setFakeBoldText(false);
            s.canvas.drawText(labels[i], x + cw / 2, s.y + 42, num);
        }
        s.y += 70;

        File photosDir = new File(ctx.getFilesDir(), "mc-photos");

        s.drawSectionTitle("一、未核对（盘亏）明细（" + unvCnt + " 块）", Color.rgb(180, 83, 9));
        JSONArray unv = snap.optJSONArray("unverified");
        if (unv == null || unv.length() == 0) s.drawSmallLine("无未核对记录。");
        else for (int i = 0; i < unv.length(); i++) {
            JSONObject m = unv.optJSONObject(i);
            String line = (i + 1) + ". " + AssetNoRules.formatGrouped(m.optString("assetNo"))
                    + optPart("  ", m.optString("customerName"))
                    + optPart("  [", AssetNoRules.phaseLabelZh(m.optString("meterPhase"))) + (AssetNoRules.phaseLabelZh(m.optString("meterPhase")).isEmpty() ? "" : "]")
                    + (m.optBoolean("isPv") ? " [光伏]" : "")
                    + "  " + ("MISSING".equals(m.optString("status")) ? "[找不到]" : "[未扫]");
            String sub = "户号：" + dash(m.optString("accountNo"))
                    + " | 地址：" + dash(m.optString("address"))
                    + optPart(" | 表箱：", m.optString("boxAssetNo"))
                    + optPart(" | 备注：", m.optString("remark"));
            s.drawEntryCard(line, sub, photosDir, m.optJSONArray("evidencePhotos"));
        }

        s.drawSectionTitle("二、偏远免扫清单（未赴现场，" + skipCnt + " 块）", Color.rgb(79, 70, 229));
        JSONArray skipArr = snap.optJSONArray("skipped");
        if (skipArr == null || skipArr.length() == 0) s.drawSmallLine("无偏远免扫记录。");
        else for (int i = 0; i < skipArr.length(); i++) {
            JSONObject m = skipArr.optJSONObject(i);
            String line = (i + 1) + ". " + AssetNoRules.formatGrouped(m.optString("assetNo"))
                    + optPart("  ", m.optString("customerName"))
                    + "  [" + dash(m.optString("skipReason")) + "]";
            String sub = "户号：" + dash(m.optString("accountNo"))
                    + " | 地址：" + dash(m.optString("address"))
                    + optPart(" | 备注：", m.optString("remark"));
            s.drawEntryCard(line, sub, null, null);
        }

        s.drawSectionTitle("三、多出与串台区（盘盈，" + extraCnt + " 块）", Color.rgb(185, 28, 28));
        JSONArray ext = snap.optJSONArray("extra");
        if (ext == null || ext.length() == 0) s.drawSmallLine("无多出或串台区记录。");
        else for (int i = 0; i < ext.length(); i++) {
            JSONObject x = ext.optJSONObject(i);
            boolean cross = "OTHER_DISTRICT".equals(x.optString("matchType"));
            String line = (i + 1) + ". " + AssetNoRules.formatGrouped(x.optString("scannedAssetNo"))
                    + (cross ? "  [串台区→" + x.optString("sourceDistrictName") + "]" : "  [多出/盘盈]");
            String sub = "扫码时间：" + fmtTime(x.optLong("scannedAt"))
                    + optPart(" | 户号：", x.optString("sourceAccountNo"))
                    + optPart(" | 地址：", x.optString("sourceAddress"))
                    + optPart(" | 备注：", x.optString("remark"));
            s.drawEntryCard(line, sub, photosDir, x.optJSONArray("evidencePhotos"));
        }

        if (!diffOnly) {
            JSONArray mArr = snap.optJSONArray("matched");
            s.drawSectionTitle("四、已实扫核对明细（" + (mArr == null ? 0 : mArr.length()) + " 块）", Color.rgb(21, 128, 61));
            if (mArr != null) {
                for (int i = 0; i < mArr.length(); i++) {
                    JSONObject m = mArr.optJSONObject(i);
                    String line = (i + 1) + ". " + AssetNoRules.formatGrouped(m.optString("assetNo"))
                            + optPart("  ", m.optString("customerName"))
                            + "  户号:" + dash(m.optString("accountNo"))
                            + "  [" + methodZh(m.optString("verifyMethod")) + "]";
                    s.drawCompactLine(line);
                }
            }
        }

        s.finish();
        try (FileOutputStream fos = new FileOutputStream(out)) {
            doc.writeTo(fos);
        } finally {
            doc.close();
        }
    }

    private static final class PdfWriterState {
        final PdfDocument doc;
        final int pageW, pageH, margin;
        int pageNum = 0;
        PdfDocument.Page page;
        Canvas canvas;
        float y;
        final Paint textP = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint lineP = new Paint();

        PdfWriterState(PdfDocument doc, int pageW, int pageH, int margin) {
            this.doc = doc; this.pageW = pageW; this.pageH = pageH; this.margin = margin;
            lineP.setColor(Color.rgb(226, 232, 240));
            lineP.setStrokeWidth(0.7f);
            newPage();
        }
        void newPage() {
            if (page != null) finishPageFooter();
            pageNum++;
            page = doc.startPage(new PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create());
            canvas = page.getCanvas();
            canvas.drawColor(Color.WHITE);
            y = margin + 12;
        }
        void ensureSpace(float needed) { if (y + needed > pageH - margin - 20) newPage(); }
        void drawSectionTitle(String title, int color) {
            ensureSpace(34);
            y += 6;
            Paint bar = new Paint(); bar.setColor(color);
            canvas.drawRect(margin, y, margin + 3.5f, y + 15, bar);
            textP.setColor(color); textP.setTextSize(12f); textP.setFakeBoldText(true);
            canvas.drawText(title, margin + 9, y + 12.5f, textP);
            textP.setFakeBoldText(false);
            y += 22;
        }
        void drawSmallLine(String text) {
            ensureSpace(18);
            textP.setColor(Color.rgb(100, 116, 139)); textP.setTextSize(9.5f);
            canvas.drawText(text, margin + 4, y + 10, textP);
            y += 18;
        }
        void drawCompactLine(String text) {
            ensureSpace(15);
            textP.setColor(Color.rgb(30, 41, 59)); textP.setTextSize(8.2f);
            canvas.drawText(clip(text, 92), margin + 4, y + 10, textP);
            y += 13.5f;
        }
        void drawEntryCard(String main, String sub, File photosDir, JSONArray photos) {
            boolean hasPhotos = photosDir != null && photos != null && photos.length() > 0;
            ensureSpace((hasPhotos ? 92f : 33f) + 4);
            textP.setColor(Color.rgb(15, 23, 42)); textP.setTextSize(9.2f); textP.setFakeBoldText(true);
            canvas.drawText(clip(main, 78), margin + 4, y + 11, textP);
            textP.setFakeBoldText(false);
            textP.setColor(Color.rgb(71, 85, 105)); textP.setTextSize(8.1f);
            canvas.drawText(clip(sub, 92), margin + 4, y + 23, textP);
            float curY = y + 29;
            if (hasPhotos) {
                float px = margin + 4; int shown = 0;
                for (int i = 0; i < photos.length() && shown < 4; i++) {
                    File pf = new File(photosDir, photos.optString(i, ""));
                    if (!pf.isFile()) continue;
                    Bitmap bmp = decodeThumb(pf, 160);
                    if (bmp == null) continue;
                    float drawH = 54f;
                    float drawW = Math.min(110f, drawH * bmp.getWidth() / Math.max(1f, bmp.getHeight()));
                    canvas.drawBitmap(bmp, null, new Rect((int) px, (int) curY, (int) (px + drawW), (int) (curY + drawH)), null);
                    bmp.recycle();
                    px += drawW + 8; shown++;
                }
                curY += 59;
            }
            canvas.drawLine(margin, curY, pageW - margin, curY, lineP);
            y = curY + 5;
        }
        private void finishPageFooter() {
            textP.setColor(Color.rgb(148, 163, 184)); textP.setTextSize(7.5f); textP.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("台区核表 · 核查报告 · 第 " + pageNum + " 页", pageW / 2f, pageH - 16, textP);
            textP.setTextAlign(Paint.Align.LEFT);
            doc.finishPage(page);
        }
        void finish() { if (page != null) { finishPageFooter(); page = null; } }
    }

    private static Bitmap decodeThumb(File file, int maxEdge) {
        try {
            BitmapFactory.Options bo = new BitmapFactory.Options(); bo.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bo);
            int sample = 1;
            while (Math.max(bo.outWidth, bo.outHeight) / sample > maxEdge * 2) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options(); opts.inSampleSize = sample;
            return BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
        } catch (Throwable ignored) { return null; }
    }

    private static String joinTags(JSONArray arr) {
        if (arr == null || arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) { if (i > 0) sb.append("、"); sb.append(arr.optString(i, "")); }
        return sb.toString();
    }
    private static String methodZh(String m) {
        if ("FUZZY_CONFIRMED".equals(m)) return "疑似修正";
        if ("MANUAL".equals(m)) return "手录核对";
        return "扫码";
    }
    private static String fmtTime(long ms) { return ms <= 0 ? "" : TIME_FMT.format(new Date(ms)); }
    private static String dash(String s) { return s == null || s.trim().isEmpty() ? "—" : s.trim(); }
    private static String optPart(String prefix, String val) { return val == null || val.trim().isEmpty() ? "" : prefix + val.trim(); }
    private static String clip(String s, int max) { if (s == null) return ""; return s.length() <= max ? s : s.substring(0, max - 1) + "…"; }
}
