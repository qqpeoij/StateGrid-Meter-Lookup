package cn.tongshi.lookup;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ExifInterface;
import android.net.Uri;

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
import com.google.zxing.multi.GenericMultipleBarcodeReader;
import com.google.zxing.multi.qrcode.QRCodeMultiReader;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Bounded, offline image decoding. The selected image is never copied to app storage. */
final class PhotoBarcodeDecoder {
    private static final int MAX_PIXELS = 4 * 1024 * 1024;
    private static final int MAX_SIDE = 4096;
    private static final int MAX_RESULTS = 24;
    private static final long MAX_DECODE_NANOS = 15_000_000_000L;
    private static final int LOCATOR_WHITE_PAD = 8;
    private static final int LOCATOR_MIN_ROW_SCORE = 42;

    private PhotoBarcodeDecoder() { }

    static List<BarcodeFormat> formats() {
        return Arrays.asList(BarcodeFormat.CODE_128, BarcodeFormat.CODE_39,
                BarcodeFormat.CODE_93, BarcodeFormat.ITF, BarcodeFormat.EAN_13,
                BarcodeFormat.EAN_8, BarcodeFormat.UPC_A, BarcodeFormat.UPC_E,
                BarcodeFormat.QR_CODE, BarcodeFormat.DATA_MATRIX);
    }

    static List<String> decode(ContentResolver resolver, Uri uri, BooleanSupplier cancelled)
            throws IOException {
        return decode(resolver, uri, new ScanRules(new int[0], false), cancelled);
    }

    static List<String> decode(ContentResolver resolver, Uri uri, ScanRules rules, BooleanSupplier cancelled)
            throws IOException {
        if (uri == null || (!"content".equalsIgnoreCase(uri.getScheme()) && !"file".equalsIgnoreCase(uri.getScheme())))
            throw new IOException("请选择本地图片文件");
        checkCancelled(cancelled);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = open(resolver, uri)) {
            BitmapFactory.decodeStream(input, null, bounds);
        }
        int sample = sampleSize(bounds.outWidth, bounds.outHeight);
        checkCancelled(cancelled);
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try (InputStream input = open(resolver, uri)) {
            orientation = new ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException | RuntimeException ignored) {
            // PNG, WebP and documents from some providers have no readable EXIF metadata.
        }
        checkCancelled(cancelled);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inScaled = false;
        Bitmap bitmap = null;
        try {
            try (InputStream input = open(resolver, uri)) {
                bitmap = BitmapFactory.decodeStream(input, null, options);
            }
            if (bitmap == null) throw new IOException("图片损坏或格式不受支持");
            int width = bitmap.getWidth(), height = bitmap.getHeight();
            if (width <= 0 || height <= 0 || width > MAX_SIDE || height > MAX_SIDE
                    || (long) width * height > MAX_PIXELS)
                throw new IOException("图片尺寸过大，请先裁剪条码区域后重试");
            checkCancelled(cancelled);
            // Convert one row at a time to avoid another full-size ARGB allocation.
            byte[] luminance = new byte[width * height];
            int[] row = new int[width];
            for (int y = 0; y < height; y++) {
                checkCancelled(cancelled);
                bitmap.getPixels(row, 0, width, 0, y, width, 1);
                for (int x = 0; x < width; x++) {
                    int pixel = row[x], alpha = pixel >>> 24;
                    int gray = (((pixel >>> 16) & 255) + 2 * ((pixel >>> 8) & 255)
                            + (pixel & 255)) / 4;
                    // Transparent screenshot margins should be white, never false black bars.
                    luminance[y * width + x] = (byte) ((gray * alpha + 255 * (255 - alpha)) / 255);
                }
            }
            bitmap.recycle();
            bitmap = null;
            return decodeLuminance(luminance, width, height, orientation, rules, cancelled);
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    private static InputStream open(ContentResolver resolver, Uri uri) throws IOException {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            String path = uri.getPath();
            if (path == null || path.trim().isEmpty()) throw new IOException("无法读取所选图片");
            File file = new File(path);
            if (!file.isFile() || !file.canRead()) throw new IOException("无法读取所选图片");
            return new FileInputStream(file);
        }
        InputStream stream = resolver.openInputStream(uri);
        if (stream == null) throw new IOException("无法读取所选图片");
        return stream;
    }

    static int sampleSize(int width, int height) throws IOException {
        if (width <= 0 || height <= 0 || width > 50000 || height > 50000
                || (long) width * height > 256L * 1024 * 1024)
            throw new IOException("图片损坏或尺寸不受支持");
        int sample = 1;
        while ((width + sample - 1) / sample > MAX_SIDE
                || (height + sample - 1) / sample > MAX_SIDE
                || (long) ((width + sample - 1) / sample)
                * ((height + sample - 1) / sample) > MAX_PIXELS) sample *= 2;
        return sample;
    }

    /** Package-visible pure luminance path for generated-image regression tests. */
    static List<String> decodeLuminance(byte[] pixels, int width, int height,
                                        int orientation, BooleanSupplier cancelled) {
        return decodeLuminance(pixels, width, height, orientation, new ScanRules(new int[0], false), cancelled);
    }

    static List<String> decodeLuminance(byte[] pixels, int width, int height,
                                        int orientation, ScanRules rules, BooleanSupplier cancelled) {
        if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS
                || pixels == null || pixels.length < (long) width * height)
            throw new IllegalArgumentException("Invalid image dimensions");
        checkCancelled(cancelled);
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, formats());
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        Set<String> found = new LinkedHashSet<>();
        byte[] image = pixels;
        // EXIF reflection cannot be corrected by rotation alone. All four rotations below
        // also cover EXIF 3, 6 and 8, including photos whose metadata was stripped.
        if (orientation == 2 || orientation == 4 || orientation == 5 || orientation == 7)
            image = mirror(image, width, height);
        long started = System.nanoTime();
        // Phone photos of meter labels are usually portrait with a lot of surrounding
        // cabinet/text. A tight 1D band crop decodes before whole-frame scanning can even
        // localize the label. Keep this fast path limited to configured, portrait photos;
        // landscape/multi-code images still use the full collector below.
        if (rules.enabled() && Math.max(width, height) >= 200 && Math.min(width, height) >= 120) {
            List<String> located = BarcodeLocator.locate(image, width, height, rules, cancelled, started);
            if (located.isEmpty() && width != height) {
                byte[] rotated90 = rotate(image, width, height);
                located = BarcodeLocator.locate(rotated90, height, width, rules, cancelled, started);
            }
            for (String value : located) if (found.size() < MAX_RESULTS) found.add(value);
            if (located.size() == 1) return new ArrayList<>(found);
        }
        for (int rotation = 0; rotation < 4; rotation++) {
            for (int attempt = 0; attempt < 4; attempt++) {
                checkCancelled(cancelled);
                if (found.size() >= MAX_RESULTS || System.nanoTime() - started > MAX_DECODE_NANOS)
                    return new ArrayList<>(found);
                LuminanceSource source = new PlanarYUVLuminanceSource(image, width, height,
                        0, 0, width, height, false);
                if ((attempt & 1) != 0) source = source.invert();
                BinaryBitmap binary = new BinaryBitmap(attempt < 2
                        ? new HybridBinarizer(source) : new GlobalHistogramBinarizer(source));
                MultiFormatReader reader = new MultiFormatReader();
                reader.setHints(hints);
                try {
                    add(found, new GenericMultipleBarcodeReader(reader).decodeMultiple(binary, hints), rules);
                } catch (ReaderException | IllegalArgumentException ignored) {
                    // Try the next orientation / contrast. Unsupported content is not a result.
                } finally {
                    reader.reset();
                }
                checkCancelled(cancelled);
                // QR multi-reader can separate neighbouring QR codes even when generic cropping
                // cannot. Never automatically choose between distinct decoded numbers.
                if (attempt == 0 || attempt == 1) {
                    try { add(found, new QRCodeMultiReader().decodeMultiple(binary, hints), rules); }
                    catch (ReaderException | IllegalArgumentException ignored) { }
                }
            }
            if (rotation < 3) {
                byte[] rotated = rotate(image, width, height);
                image = rotated;
                int previousWidth = width;
                width = height;
                height = previousWidth;
            }
        }
        return new ArrayList<>(found);
    }

    private static void add(Set<String> found, Result[] results, ScanRules rules) {
        for (Result result : results) {
            String value = result.getText();
            if (value != null && rules.accepts(value) && found.size() < MAX_RESULTS)
                found.add(value.trim());
        }
    }

    static byte[] rotate(byte[] pixels, int width, int height) {
        byte[] result = new byte[width * height];
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) result[x * height + height - y - 1] = pixels[y * width + x];
        return result;
    }

    private static byte[] mirror(byte[] pixels, int width, int height) {
        byte[] result = new byte[width * height];
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) result[y * width + width - x - 1] = pixels[y * width + x];
        return result;
    }

    static Bitmap loadUprightBitmap(ContentResolver resolver, Uri uri, int maxSide) throws IOException {
        if (uri == null || (!"content".equalsIgnoreCase(uri.getScheme()) && !"file".equalsIgnoreCase(uri.getScheme())))
            throw new IOException("请选择本地图片文件");
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = open(resolver, uri)) {
            BitmapFactory.decodeStream(input, null, bounds);
        }
        int sample = 1;
        int target = Math.max(256, maxSide);
        while (bounds.outWidth / sample > target * 2 || bounds.outHeight / sample > target * 2) {
            sample *= 2;
        }
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try (InputStream input = open(resolver, uri)) {
            orientation = new ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException | RuntimeException ignored) {}
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        opts.inScaled = false;
        Bitmap raw;
        try (InputStream input = open(resolver, uri)) {
            raw = BitmapFactory.decodeStream(input, null, opts);
        }
        if (raw == null) throw new IOException("图片损坏或格式不受支持");
        android.graphics.Matrix m = new android.graphics.Matrix();
        boolean transform = false;
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90: m.postRotate(90); transform = true; break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.postRotate(180); transform = true; break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.postRotate(270); transform = true; break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.postScale(-1, 1); transform = true; break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.postScale(1, -1); transform = true; break;
            default: break;
        }
        int curMax = Math.max(raw.getWidth(), raw.getHeight());
        if (curMax > target) {
            float scale = (float) target / curMax;
            m.postScale(scale, scale);
            transform = true;
        }
        if (!transform) return raw;
        Bitmap out = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
        if (out != raw && !raw.isRecycled()) raw.recycle();
        return out;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new CancellationException();
    }
}
