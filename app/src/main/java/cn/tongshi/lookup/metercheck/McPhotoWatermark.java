package cn.tongshi.lookup.metercheck;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ExifInterface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Resizes field-evidence photos offline and overlays a clean watermark strip (district, asset no, tags, time). */
public final class McPhotoWatermark {
    private static final int MAX_EDGE = 1280;
    private static final int JPEG_QUALITY = 80;

    private McPhotoWatermark() {}

    public static void stampAndSave(File srcFile, File destFile, String districtName,
                                    String assetNo, String accountNo, String tagsText) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(srcFile.getAbsolutePath(), bounds);
        int sample = 1;
        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        while (longest / sample > MAX_EDGE * 2) sample *= 2;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap raw = BitmapFactory.decodeFile(srcFile.getAbsolutePath(), opts);
        if (raw == null) throw new IOException("无法读取拍摄的照片");

        int rotation = readExifRotation(srcFile);
        Bitmap oriented = raw;
        if (rotation != 0) {
            Matrix m = new Matrix();
            m.postRotate(rotation);
            oriented = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
            if (oriented != raw) raw.recycle();
        }

        Bitmap scaled = oriented;
        int curMax = Math.max(oriented.getWidth(), oriented.getHeight());
        if (curMax > MAX_EDGE) {
            float ratio = (float) MAX_EDGE / curMax;
            scaled = Bitmap.createScaledBitmap(oriented,
                    Math.max(1, Math.round(oriented.getWidth() * ratio)),
                    Math.max(1, Math.round(oriented.getHeight() * ratio)), true);
            if (scaled != oriented) oriented.recycle();
        }

        Bitmap out = scaled.copy(Bitmap.Config.ARGB_8888, true);
        if (out != scaled) scaled.recycle();
        stampCanvasAndSave(out, destFile, districtName, assetNo, accountNo, tagsText);
    }

    /** Zero-freeze auto-photo: converts live NV21 preview frame to upright watermarked JPEG on background worker. */
    public static void stampNv21AndSave(byte[] nv21, int frameW, int frameH, int displayOrientation,
                                        File destFile, String districtName, String assetNo,
                                        String accountNo, String tagsText) throws IOException {
        if (nv21 == null || frameW <= 0 || frameH <= 0 || nv21.length < frameW * frameH) {
            throw new IOException("预览帧无效");
        }
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(frameW * frameH / 3);
        android.graphics.YuvImage yuv = new android.graphics.YuvImage(nv21, android.graphics.ImageFormat.NV21, frameW, frameH, null);
        if (!yuv.compressToJpeg(new android.graphics.Rect(0, 0, frameW, frameH), 90, baos)) {
            throw new IOException("预览帧编码失败");
        }
        byte[] jpeg = baos.toByteArray();
        Bitmap raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (raw == null) throw new IOException("预览帧解码失败");
        int deg = ((displayOrientation % 360) + 360) % 360;
        Bitmap oriented = raw;
        if (deg != 0) {
            Matrix m = new Matrix();
            m.postRotate(deg);
            oriented = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
            if (oriented != raw) raw.recycle();
        }
        Bitmap out = oriented.isMutable() ? oriented : oriented.copy(Bitmap.Config.ARGB_8888, true);
        if (out != oriented) oriented.recycle();
        stampCanvasAndSave(out, destFile, districtName, assetNo, accountNo, tagsText);
    }

    private static void stampCanvasAndSave(Bitmap out, File destFile, String districtName,
                                           String assetNo, String accountNo, String tagsText) throws IOException {
        Canvas canvas = new Canvas(out);

        int w = out.getWidth(), h = out.getHeight();
        float textSize = Math.max(20f, Math.min(36f, w / 34f));
        float pad = textSize * 0.8f;
        float lineH = textSize * 1.38f;
        String timeStr = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date());
        String line1 = "台区核表(离线) · " + safe(districtName, "未命名台区") + " · " + timeStr;
        String line2 = "资产号 " + AssetNoRules.formatGrouped(safe(assetNo, "—"))
                + (accountNo == null || accountNo.trim().isEmpty() ? "" : "  |  户号 " + accountNo.trim());
        String line3 = tagsText == null || tagsText.trim().isEmpty() ? "" : "标签：" + tagsText.trim();
        int lines = line3.isEmpty() ? 2 : 3;
        float barH = pad * 2 + lineH * lines;

        Paint bg = new Paint();
        bg.setColor(Color.argb(176, 11, 53, 46));
        canvas.drawRect(0, h - barH, w, h, bg);

        Paint accent = new Paint();
        accent.setColor(Color.rgb(245, 188, 66));
        canvas.drawRect(0, h - barH, Math.max(6f, w * 0.01f), h, accent);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.WHITE);
        paint.setTextSize(textSize);
        float tx = pad * 1.3f;
        float ty = h - barH + pad + textSize;
        canvas.drawText(line1, tx, ty, paint);
        paint.setColor(Color.rgb(220, 246, 237));
        canvas.drawText(line2, tx, ty + lineH, paint);
        if (!line3.isEmpty()) {
            paint.setColor(Color.rgb(252, 211, 108));
            canvas.drawText(line3, tx, ty + lineH * 2, paint);
        }

        File parent = destFile.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(destFile)) {
            if (!out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)) {
                throw new IOException("保存水印照片失败");
            }
        } finally {
            out.recycle();
        }
    }

    private static int readExifRotation(File file) {
        try {
            ExifInterface exif = new ExifInterface(file.getAbsolutePath());
            int o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270) return 270;
        } catch (Throwable ignored) {}
        return 0;
    }

    private static String safe(String v, String fallback) {
        return v == null || v.trim().isEmpty() ? fallback : v.trim();
    }
}
