package cn.tongshi.lookup.core.media;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * Unified disk-backed media store (v4.0).
 * Replaces inline Base64 JPEG blobs inside SQLite `box_photos.jpeg_b64` with
 * deduplicated files under `filesDir/box_photos/<sha1>.jpg`, storing only the
 * lightweight marker `file:<sha1>.jpg` in SQLite.
 * Fully backward-compatible with legacy Base64 rows.
 */
public final class MediaStoreManager {
    public static final String FILE_MARKER_PREFIX = "file:";
    private static final String SUBDIR = "box_photos";

    private MediaStoreManager() {}

    public static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), SUBDIR);
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    /** Writes JPEG bytes atomically to disk named by SHA-1 and returns marker `file:<sha1>.jpg`. */
    public static String saveBytes(Context ctx, String sha1, byte[] jpegBytes) throws IOException {
        if (jpegBytes == null || jpegBytes.length == 0) {
            throw new IOException("Empty media bytes");
        }
        String safeSha = (sha1 == null || sha1.isEmpty()) ? sha1Hex(jpegBytes) : sha1.replaceAll("[^a-fA-F0-9]", "");
        if (safeSha.length() < 8) safeSha = sha1Hex(jpegBytes);
        String name = safeSha.toLowerCase(Locale.ROOT) + ".jpg";
        File target = new File(dir(ctx), name);
        if (!target.isFile() || target.length() != jpegBytes.length) {
            File tmp = new File(dir(ctx), name + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(jpegBytes);
                out.flush();
            }
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            if (!tmp.renameTo(target)) {
                try (FileOutputStream out = new FileOutputStream(target)) {
                    out.write(jpegBytes);
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
        return FILE_MARKER_PREFIX + name;
    }

    /** Reads bytes from either a v4 `file:<sha1>.jpg` marker or a legacy Base64 payload. */
    public static byte[] readPayload(Context ctx, String stored) {
        if (stored == null || stored.isEmpty()) return null;
        if (stored.startsWith(FILE_MARKER_PREFIX)) {
            String name = stored.substring(FILE_MARKER_PREFIX.length()).trim();
            if (name.isEmpty() || name.contains("..") || name.contains("/") || name.contains("\\")) {
                return null;
            }
            File f = new File(dir(ctx), name);
            if (!f.isFile()) return null;
            try (FileInputStream in = new FileInputStream(f);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                return out.toByteArray();
            } catch (IOException ignored) {
                return null;
            }
        }
        try {
            return Base64.getDecoder().decode(stored);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /**
     * Losslessly migrates any legacy inline Base64 `box_photos.jpeg_b64` rows out of SQLite to disk.
     * Safe and idempotent to run repeatedly on startup.
     */
    public static int migrateLegacyBase64(Context ctx, SQLiteDatabase db) {
        if (ctx == null || db == null) return 0;
        List<String[]> pending = new ArrayList<>();
        try (Cursor c = db.rawQuery(
                "SELECT boxAsset, sha1, jpeg_b64 FROM box_photos "
                        + "WHERE jpeg_b64 <> '' AND jpeg_b64 NOT LIKE 'file:%'", null)) {
            while (c.moveToNext()) {
                pending.add(new String[]{c.getString(0), c.getString(1), c.getString(2)});
            }
        } catch (RuntimeException ignored) {
            return 0;
        }
        int migrated = 0;
        for (String[] row : pending) {
            try {
                byte[] bytes = Base64.getDecoder().decode(row[2]);
                if (bytes == null || bytes.length == 0) continue;
                String marker = saveBytes(ctx, row[1], bytes);
                try (SQLiteStatement st = db.compileStatement(
                        "UPDATE box_photos SET jpeg_b64=? WHERE boxAsset=?")) {
                    st.bindString(1, marker);
                    st.bindString(2, row[0]);
                    st.executeUpdateDelete();
                    migrated++;
                }
            } catch (Throwable ignored) {}
        }
        return migrated;
    }

    /** Returns storage footprint statistics for diagnostics / settings panel. */
    public static JSONObject getStorageStats(Context ctx) throws JSONException {
        File d = dir(ctx);
        int count = 0;
        long bytes = 0L;
        File[] files = d.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(".jpg")) {
                    count++;
                    bytes += f.length();
                }
            }
        }
        return new JSONObject()
                .put("boxPhotoFiles", count)
                .put("boxPhotoBytes", bytes)
                .put("storageDir", SUBDIR);
    }

    public static String sha1Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] dig = md.digest(data);
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(data.length);
        }
    }
}
