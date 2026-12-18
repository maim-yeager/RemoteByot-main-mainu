package com.example.remotebot;

import android.content.Intent;
import android.media.projection.MediaProjection;

/**
 * MediaProjection সেশন ধারক (static)।
 *
 * ব্যবহৃত হয়:
 * - ScreenCaptureActivity: consent নেওয়ার পর resultCode + data এখানে সংরক্ষণ করে
 * - ScreenCaptureService: screenshot নিতে projection ব্যবহার করে
 * - ScreenRecorderService: রেকর্ডিংয়ের জন্য projection ব্যবহার করে
 * - BotService: /screenshot_status এ সেশন আছে কি না দেখায়
 *
 * Android সীমাবদ্ধতা: MediaProjection টোকেন প্রসেস মৃত্যুর পর টিকে থাকে না,
 * তাই service restart হলে আবার consent নিতে হবে।
 */
public class ScreenCaptureManager {

    private static volatile MediaProjection projection;
    private static volatile int resultCode = 0;
    private static volatile Intent resultData;
    private static volatile long consentTimestamp = 0;

    /** consent সম্পন্ন হলে Activity থেকে কল করুন */
    public static synchronized void setConsent(int code, Intent data) {
        resultCode = code;
        resultData = data;
        consentTimestamp = System.currentTimeMillis();
    }

    /** MediaProjection সেট করুন (service তৈরি করার পর) */
    public static synchronized void setProjection(MediaProjection mp) {
        projection = mp;
    }

    public static MediaProjection getProjection() {
        return projection;
    }

    public static int getResultCode() {
        return resultCode;
    }

    public static Intent getResultData() {
        return resultData;
    }

    /** সেশন সক্রিয় আছে কি না */
    public static boolean hasActiveSession() {
        return projection != null;
    }

    /** consent নেওয়া হয়েছে কিন্তু projection এখনো তৈরি হয়নি */
    public static boolean hasConsent() {
        return resultData != null && resultCode != 0;
    }

    public static long getConsentTimestamp() {
        return consentTimestamp;
    }

    /** সেশন পরিষ্কার করুন */
    public static synchronized void clear() {
        try {
            if (projection != null) {
                projection.stop();
            }
        } catch (Exception ignored) {}
        projection = null;
        resultCode = 0;
        resultData = null;
        consentTimestamp = 0;
    }
}