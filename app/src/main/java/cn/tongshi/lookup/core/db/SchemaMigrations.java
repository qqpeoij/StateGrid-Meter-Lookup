package cn.tongshi.lookup.core.db;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;

import cn.tongshi.lookup.core.media.MediaStoreManager;

/**
 * Explicit versioned migration coordinator for v4.0.0+.
 * Records completed migrations in the `meta` table so every upgrade step is
 * idempotent, observable, and lossless.
 */
public final class SchemaMigrations {
    public static final int TARGET_SCHEMA_VERSION = 5;
    private static final String META_SCHEMA_VER = "core_schema_version";
    private static final String META_MEDIA_MIGRATED = "media_migrated_v4";

    private SchemaMigrations() {}

    public static int currentVersion(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT value FROM meta WHERE key=?", new String[]{META_SCHEMA_VER})) {
            if (c.moveToFirst()) return Integer.parseInt(c.getString(0));
        } catch (Exception ignored) {}
        return 3;
    }

    public static int runPostOpenMigrations(Context ctx, SQLiteDatabase db) {
        int migratedMedia = 0;
        if (db == null || ctx == null) return 0;
        try {
            boolean mediaDone = false;
            try (Cursor c = db.rawQuery("SELECT value FROM meta WHERE key=?", new String[]{META_MEDIA_MIGRATED})) {
                if (c.moveToFirst()) {
                    String v = c.getString(0);
                    mediaDone = v != null && v.startsWith("1:");
                }
            } catch (Exception ignored) {}
            if (mediaDone && currentVersion(db) >= TARGET_SCHEMA_VERSION) {
                return 0;
            }
            if (!mediaDone) {
                migratedMedia = MediaStoreManager.migrateLegacyBase64(ctx, db);
                setMeta(db, META_MEDIA_MIGRATED, "1:" + System.currentTimeMillis() + ":" + migratedMedia);
            }
            if (currentVersion(db) < TARGET_SCHEMA_VERSION) {
                setMeta(db, META_SCHEMA_VER, String.valueOf(TARGET_SCHEMA_VERSION));
            }
        } catch (Exception ignored) {}
        return migratedMedia;
    }

    private static void setMeta(SQLiteDatabase db, String key, String value) {
        try (SQLiteStatement st = db.compileStatement("INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)")) {
            st.bindString(1, key);
            st.bindString(2, value == null ? "" : value);
            st.executeInsert();
        }
    }
}
