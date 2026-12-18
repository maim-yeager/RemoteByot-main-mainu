package com.example.remotebot;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;

/**
 * MediaProjection consent ডায়ালগ দেখানোর Activity।
 *
 * দুটি কাজ করে:
 * 1. screenshot মোড ("mode" = "screenshot" বা ডিফল্ট) — consent নেওয়ার পর
 *    resultCode + data ScreenCaptureManager-এ সংরক্ষণ করে, Activity শেষ করে।
 *    ব্যবহারকারী পরে /screenshot দিলে ScreenCaptureService এগুলো ব্যবহার করে।
 *
 * 2. recording মোড ("mode" = "recording") — consent নেওয়ার পর সরাসরি
 *    ScreenRecorderService চালু করে (পুরনো আচরণ, backward-compatible)।
 *
 * ব্যবহারকারী Cancel চাপলে কিছুই হয় না — Telegram-এ বার্তা যায় না।
 */
public class ScreenCaptureActivity extends Activity {

    private static final int REQ_CONSENT = 100;
    private static final String PREF = "bot_prefs";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MediaProjectionManager mpm = (MediaProjectionManager)
                getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            finish();
            return;
        }
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CONSENT);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CONSENT) {
            finish();
            return;
        }

        if (resultCode == RESULT_OK && data != null) {
            // mode — recording নাকি screenshot
            String mode = getSharedPreferences(PREF, MODE_PRIVATE)
                    .getString("screen_capture_mode", "screenshot");

            if ("recording".equals(mode)) {
                startRecorder(resultCode, data);
            } else {
                // screenshot: consent সংরক্ষণ করে Activity বন্ধ
                ScreenCaptureManager.setConsent(resultCode, data);
                long chatId = getSharedPreferences(PREF, MODE_PRIVATE)
                        .getLong("pending_rec_chat", 0);
                if (chatId != 0) {
                    String token = getSharedPreferences(PREF, MODE_PRIVATE)
                            .getString("token", null);
                    if (token != null && !token.isEmpty()) {
                        new Thread(() -> {
                            try {
                                new TelegramApi(token).sendMessage(chatId,
                                        "✅ Screen capture consent granted. "
                                        + "Send /screenshot again to capture.");
                            } catch (Exception ignored) {}
                        }).start();
                    }
                }
            }
        } else {
            // বাতিল — ব্যবহারকারীকে জানাই
            long chatId = getSharedPreferences(PREF, MODE_PRIVATE)
                    .getLong("pending_rec_chat", 0);
            if (chatId != 0) {
                String token = getSharedPreferences(PREF, MODE_PRIVATE)
                        .getString("token", null);
                if (token != null && !token.isEmpty()) {
                    new Thread(() -> {
                        try {
                            new TelegramApi(token).sendMessage(chatId,
                                    "⚠️ Screen capture consent denied. "
                                    + "Screenshot/recording cannot proceed.");
                        } catch (Exception ignored) {}
                    }).start();
                }
            }
        }
        finish();
    }

    private void startRecorder(int resultCode, Intent data) {
        Intent svc = new Intent(this, ScreenRecorderService.class);
        svc.putExtra("code", resultCode);
        svc.putExtra(ScreenRecorderService.EXTRA_DATA, data);
        long chat = getSharedPreferences(PREF, MODE_PRIVATE)
                .getLong("pending_rec_chat", 0);
        int secs = getSharedPreferences(PREF, MODE_PRIVATE)
                .getInt("pending_rec_secs", 10);
        svc.putExtra(ScreenRecorderService.EXTRA_SECONDS, secs);
        java.io.File outDir = getExternalFilesDir(null);
        if (outDir == null) outDir = getFilesDir();
        if (!outDir.exists()) outDir.mkdirs();
        svc.putExtra(ScreenRecorderService.EXTRA_OUTFILE,
                new java.io.File(outDir,
                        "screen_" + System.currentTimeMillis() + ".mp4")
                        .getAbsolutePath());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }
}