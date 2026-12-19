package cn.tongshi.lookup;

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

/** Resizes field-evidence photos and draws a crisp bottom watermark (time, account, meter, GPS). */
public final class PhotoWatermark {
    private static final int MAX_EDGE = 1600;
    private static final int JPEG_QUALITY = 82;

    private PhotoWatermark() {}

    public static void stampAndSave(File srcFile, File destFile, String account, String name,
                                    String assetTail, String coordsText) throws IOException {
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
        Canvas canvas = new Canvas(out);

        int w = out.getWidth(), h = out.getHeight();
        float textSize = Math.max(20f, Math.min(42f, w / 34f));
        float pad = textSize * 0.85f;
        float lineH = textSize * 1.38f;
        String timeStr = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date());
        String line1 = "电能表速查 · " + timeStr;
        String line2 = "户号 " + safe(account, "—")
                + (name == null || name.trim().isEmpty() ? "" : " · " + name.trim())
                + (assetTail == null || assetTail.trim().isEmpty() ? "" : " · 表尾 " + assetTail.trim());
        String line3 = coordsText == null || coordsText.trim().isEmpty() ? "" : "坐标 " + coordsText.trim();
        int lines = line3.isEmpty() ? 2 : 3;
        float barH = pad * 2 + lineH * lines;

        Paint bg = new Paint();
        bg.setColor(Color.argb(168, 12, 34, 28));
        canvas.drawRect(0, h - barH, w, h, bg);

        Paint accent = new Paint();
        accent.setColor(Color.rgb(244, 198, 92));
        canvas.drawRect(0, h - barH, Math.max(6f, w * 0.01f), h, accent);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.WHITE);
        paint.setTextSize(textSize);
        float tx = pad * 1.25f;
        float ty = h - barH + pad + textSize;
        canvas.drawText(line1, tx, ty, paint);
        paint.setColor(Color.rgb(218, 244, 232));
        canvas.drawText(line2, tx, ty + lineH, paint);
        if (!line3.isEmpty()) {
            paint.setColor(Color.rgb(244, 212, 130));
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
