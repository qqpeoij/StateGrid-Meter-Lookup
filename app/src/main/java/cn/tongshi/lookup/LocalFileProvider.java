package cn.tongshi.lookup;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/** Minimal zero-dependency FileProvider serving only app-owned updates, photos, and crash logs. */
public final class LocalFileProvider extends ContentProvider {
    public static final String AUTHORITY = "cn.tongshi.lookup.files";

    public static Uri uriFor(String category, String fileName) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(category)
                .appendPath(fileName)
                .build();
    }

    @Override public boolean onCreate() { return true; }

    private File resolveSafe(Uri uri) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null || uri == null) throw new FileNotFoundException("Invalid context");
        java.util.List<String> segs = uri.getPathSegments();
        if (segs.size() != 2) throw new FileNotFoundException("Invalid path");
        String cat = segs.get(0), name = segs.get(1);
        if (name.contains("..") || name.contains("/") || name.contains("\\")) {
            throw new FileNotFoundException("Blocked path traversal");
        }
        File base;
        if ("updates".equals(cat)) base = new File(ctx.getCacheDir(), "updates");
        else if ("photos".equals(cat)) base = new File(ctx.getFilesDir(), "photos");
        else if ("crash-logs".equals(cat)) base = new File(ctx.getFilesDir(), "crash-logs");
        else if ("mc-crops".equals(cat)) base = new File(ctx.getFilesDir(), "mc-crops");
        else if ("mc-photos".equals(cat)) base = new File(ctx.getFilesDir(), "mc-photos");
        else if ("mc-exports".equals(cat)) base = new File(ctx.getCacheDir(), "mc-exports");
        else if ("exports".equals(cat)) base = new File(ctx.getCacheDir(), "exports");
        else if ("mc-tmp".equals(cat)) base = new File(ctx.getCacheDir(), "mc-tmp");
        else throw new FileNotFoundException("Unknown category");
        try {
            File target = new File(base, name).getCanonicalFile();
            File baseCanon = base.getCanonicalFile();
            if (!target.getPath().startsWith(baseCanon.getPath() + File.separator)) {
                throw new FileNotFoundException("Outside allowed directory");
            }
            return target;
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolveSafe(uri);
        int pfdMode = mode != null && mode.contains("w")
                ? (ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE)
                : ParcelFileDescriptor.MODE_READ_ONLY;
        if ((pfdMode & ParcelFileDescriptor.MODE_CREATE) != 0) {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
        }
        return ParcelFileDescriptor.open(file, pfdMode);
    }

    @Override public String getType(Uri uri) {
        String p = uri.getLastPathSegment();
        if (p == null) return "application/octet-stream";
        String lower = p.toLowerCase();
        if (lower.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (lower.endsWith(".kml")) return "application/vnd.google-earth.kml+xml";
        if (lower.endsWith(".kmz")) return "application/vnd.google-earth.kmz";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File f = resolveSafe(uri);
            String[] cols = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
            MatrixCursor cursor = new MatrixCursor(cols, 1);
            MatrixCursor.RowBuilder rb = cursor.newRow();
            for (String col : cols) {
                if (OpenableColumns.DISPLAY_NAME.equals(col)) rb.add(f.getName());
                else if (OpenableColumns.SIZE.equals(col)) rb.add(f.exists() ? f.length() : 0L);
                else rb.add(null);
            }
            return cursor;
        } catch (FileNotFoundException e) {
            return null;
        }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
}
