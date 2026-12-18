package com.example.remotebot;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Base64;

import java.security.SecureRandom;
import java.security.spec.KeySpec;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * PBKDF2 ভিত্তিক PIN হ্যাশিং ম্যানেজার।
 *
 * নিরাপত্তা বৈশিষ্ট্য:
 * - API 26+ : PBKDF2WithHmacSHA256
 * - API 24-25: PBKDF2WithHmacSHA1 (fallback)
 * - 12000 বার পুনরাবৃত্তি
 * - 16-বাইট SecureRandom salt (প্রতি PIN-এ অনন্য)
 * - 256-বিট derived key
 * - SharedPreferences-এ Base64 হ্যাশ + salt সংরক্ষণ
 * - constant-time তুলনা (timing attack প্রতিরোধ)
 * - পুরানো সাদা টেক্সট PIN স্বয়ংক্রিয় মাইগ্রেশন
 *
 * PIN কখনো Telegram-এ পাঠানো হয় না।
 * PIN শুধুমাত্র MainActivity থেকে স্থানীয়ভাবে সেট করা যায়।
 */
public class PinManager {

    private static final String PREF = "bot_prefs";
    private static final String KEY_HASH = "pin_hash";
    private static final String KEY_SALT = "pin_salt";
    private static final String KEY_LEGACY_PIN = "pin";

    private static final int ITERATIONS = 12000;
    private static final int KEY_LENGTH = 256;
    private static final int SALT_BYTES = 16;

    private static String getAlgorithm() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return "PBKDF2WithHmacSHA256";
        }
        return "PBKDF2WithHmacSHA1";
    }

    public static void migrateIfNeeded(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String legacy = sp.getString(KEY_LEGACY_PIN, null);
        if (legacy != null && !legacy.isEmpty() && !sp.contains(KEY_HASH)) {
            setPin(ctx, legacy);
            sp.edit().remove(KEY_LEGACY_PIN).apply();
        }
    }

    public static boolean setPin(Context ctx, String pin) {
        if (pin == null || pin.isEmpty()) return false;
        try {
            byte[] salt = new byte[SALT_BYTES];
            new SecureRandom().nextBytes(salt);
            byte[] hash = pbkdf2(pin.toCharArray(), salt);
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            sp.edit()
                    .putString(KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                    .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                    .remove(KEY_LEGACY_PIN)
                    .apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean verify(Context ctx, String pin) {
        if (pin == null || pin.isEmpty()) return false;
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String storedHash = sp.getString(KEY_HASH, null);
        String storedSalt = sp.getString(KEY_SALT, null);

        if (storedHash == null || storedSalt == null) {
            String legacy = sp.getString(KEY_LEGACY_PIN, null);
            return legacy != null && legacy.equals(pin);
        }
        try {
            byte[] salt = Base64.decode(storedSalt, Base64.NO_WRAP);
            byte[] expected = Base64.decode(storedHash, Base64.NO_WRAP);
            byte[] actual = pbkdf2(pin.toCharArray(), salt);
            return constantTimeEquals(expected, actual);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean hasPin(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        return sp.contains(KEY_HASH) || sp.contains(KEY_LEGACY_PIN);
    }

    public static void clear(Context ctx) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .remove(KEY_HASH)
                .remove(KEY_SALT)
                .remove(KEY_LEGACY_PIN)
                .apply();
    }

    private static byte[] pbkdf2(char[] password, byte[] salt) throws Exception {
        KeySpec spec = new PBEKeySpec(password, salt, ITERATIONS, KEY_LENGTH);
        SecretKeyFactory skf = SecretKeyFactory.getInstance(getAlgorithm());
        return skf.generateSecret(spec).getEncoded();
    }

    private static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null) return false;
        if (a.length != b.length) return false;
        int diff = 0;
        for (int i = 0; i < a.length; i++) {
            diff |= a[i] ^ b[i];
        }
        return diff == 0;
    }
}