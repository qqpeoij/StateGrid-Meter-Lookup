package cn.tongshi.lookup;

import android.content.Context;
import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** Local privacy app lock using salted SHA-256 PIN plus optional platform BiometricPrompt. */
public final class AppLock {
    private static final String KEY_ENABLED = "app_lock_enabled";
    private static final String KEY_PIN_SALT = "app_lock_pin_salt";
    private static final String KEY_PIN_HASH = "app_lock_pin_hash";
    private static final String KEY_BIOMETRIC = "app_lock_biometric";
    private static final String KEY_TIMEOUT_MS = "app_lock_timeout_ms";
    public static final long DEFAULT_TIMEOUT_MS = 60_000L;

    private AppLock() {}

    public static boolean isValidPinFormat(String pin) {
        if (pin == null) return false;
        String t = pin.trim();
        return t.matches("^[0-9]{4,6}$");
    }

    public static String newSaltBase64() {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return Base64.getEncoder().encodeToString(salt);
    }

    public static String hashPin(String pin, String saltBase64) {
        try {
            byte[] salt = Base64.getDecoder().decode(saltBase64);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt);
            md.update(pin.trim().getBytes(StandardCharsets.UTF_8));
            byte[] hash = md.digest();
            for (int i = 0; i < 10000; i++) {
                md.reset();
                md.update(salt);
                md.update(hash);
                hash = md.digest();
            }
            return Base64.getEncoder().encodeToString(hash);
        } catch (Exception e) {
            throw new IllegalStateException("PIN hashing failed", e);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] x = a.getBytes(StandardCharsets.UTF_8);
        byte[] y = b.getBytes(StandardCharsets.UTF_8);
        if (x.length != y.length) return false;
        int diff = 0;
        for (int i = 0; i < x.length; i++) diff |= x[i] ^ y[i];
        return diff == 0;
    }

    public static boolean isEnabled(Context context) {
        SharedPreferences p = AppSettings.prefs(context);
        return p.getBoolean(KEY_ENABLED, false) && !p.getString(KEY_PIN_HASH, "").isEmpty();
    }

    public static boolean isBiometricEnabled(Context context) {
        return AppSettings.prefs(context).getBoolean(KEY_BIOMETRIC, true);
    }

    public static void setBiometricEnabled(Context context, boolean enabled) {
        AppSettings.prefs(context).edit().putBoolean(KEY_BIOMETRIC, enabled).apply();
    }

    public static long timeoutMs(Context context) {
        return AppSettings.prefs(context).getLong(KEY_TIMEOUT_MS, DEFAULT_TIMEOUT_MS);
    }

    public static void enableWithPin(Context context, String pin, boolean biometric) {
        if (!isValidPinFormat(pin)) throw new IllegalArgumentException("请输入 4 到 6 位数字密码");
        String salt = newSaltBase64();
        String hash = hashPin(pin, salt);
        AppSettings.prefs(context).edit()
                .putBoolean(KEY_ENABLED, true)
                .putString(KEY_PIN_SALT, salt)
                .putString(KEY_PIN_HASH, hash)
                .putBoolean(KEY_BIOMETRIC, biometric)
                .apply();
    }

    public static void disable(Context context) {
        AppSettings.prefs(context).edit()
                .putBoolean(KEY_ENABLED, false)
                .remove(KEY_PIN_SALT)
                .remove(KEY_PIN_HASH)
                .apply();
    }

    public static boolean verify(Context context, String pin) {
        if (!isValidPinFormat(pin)) return false;
        SharedPreferences p = AppSettings.prefs(context);
        String salt = p.getString(KEY_PIN_SALT, "");
        String expected = p.getString(KEY_PIN_HASH, "");
        if (salt.isEmpty() || expected.isEmpty()) return false;
        return constantTimeEquals(expected, hashPin(pin, salt));
    }
}
