package com.example.remotebot;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * ফুল-স্ক্রিন কাস্টম লকের অবস্থা + রেট লিমিটিং ম্যানেজার।
 *
 * বৈশিষ্ট্য:
 * - লক অবস্থা সংরক্ষণ (reboot এর পরও টিকে থাকে)
 * - ভুল PIN চেষ্টা গণনা
 * - 5 বার ভুল → 60 সেকেন্ড লকআউট
 * - লকআউট শেষ হলে স্বয়ংক্রিয় রিসেট
 *
 * Thread-safe: সব মেথড synchronized।
 */
public class ScreenLockManager {

    private static final String PREF = "bot_prefs";
    private static final String KEY_LOCKED = "screen_lock_active";
    private static final String KEY_ATTEMPTS = "screen_lock_attempts";
    private static final String KEY_LOCKOUT_UNTIL = "screen_lock_lockout_until";

    private static final int MAX_ATTEMPTS = 5;
    private static final long LOCKOUT_DURATION_MS = 60_000L; // 60 সেকেন্ড

    public static synchronized void setLocked(Context ctx, boolean locked) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        sp.edit().putBoolean(KEY_LOCKED, locked).apply();
        if (!locked) {
            // লক খুললে attempts ও lockout রিসেট
            sp.edit()
                    .putInt(KEY_ATTEMPTS, 0)
                    .putLong(KEY_LOCKOUT_UNTIL, 0)
                    .apply();
        }
    }

    public static boolean isLocked(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getBoolean(KEY_LOCKED, false);
    }

    /** বর্তমানে lockout চলছে কি না */
    public static long getLockoutRemaining(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        long until = sp.getLong(KEY_LOCKOUT_UNTIL, 0);
        long now = System.currentTimeMillis();
        if (until <= now) return 0;
        return until - now;
    }

    public static int getAttempts(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getInt(KEY_ATTEMPTS, 0);
    }

    /**
     * একটি ভুল চেষ্টা রেকর্ড করুন।
     * @return লকআউট সক্রিয় হলে বাকি সময় (ms), নাহলে 0
     */
    public static synchronized long recordFailedAttempt(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        int attempts = sp.getInt(KEY_ATTEMPTS, 0) + 1;
        long lockoutUntil = 0;
        if (attempts >= MAX_ATTEMPTS) {
            lockoutUntil = System.currentTimeMillis() + LOCKOUT_DURATION_MS;
            sp.edit()
                    .putInt(KEY_ATTEMPTS, 0) // লকআউটের পর attempts রিসেট
                    .putLong(KEY_LOCKOUT_UNTIL, lockoutUntil)
                    .apply();
        } else {
            sp.edit().putInt(KEY_ATTEMPTS, attempts).apply();
        }
        return lockoutUntil > 0 ? LOCKOUT_DURATION_MS : 0;
    }

    public static synchronized void clearFailedAttempts(Context ctx) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putInt(KEY_ATTEMPTS, 0)
                .putLong(KEY_LOCKOUT_UNTIL, 0)
                .apply();
    }

    public static int getMaxAttempts() {
        return MAX_ATTEMPTS;
    }

    public static long getLockoutDurationMs() {
        return LOCKOUT_DURATION_MS;
    }
}