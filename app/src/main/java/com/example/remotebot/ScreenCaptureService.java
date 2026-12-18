package com.example.remotebot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import androidx.core.app.NotificationCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * স্ক্রিনশট নেওয়ার ফোরগ্রাউন্ড সার্ভিস।
 *
 * বৈশিষ্ট্য:
 * - MediaProjection (আগেই consent নেওয়া ScreenCaptureActivity থেকে)
 * - VirtualDisplay + ImageReader দিয়ে এক ফ্রেম গ্র্যাব
 * - JPEG কম্প্রেশন (quality 90)
 * - sendPhoto দিয়ে Telegram-এ পাঠায়
 * - টেম্পোরারি ফাইল পরিষ্কার করে
 * - Android 14+: FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
 *
 * কখনো hidden capture নয় — MediaProjection consent সবসময় দৃশ্যমান।
 */
public class ScreenCaptureService extends Service {

    public static final String EXTRA_CHAT_ID = "chat_id";
    private static final String CHANNEL_ID = "screenshot_channel";
    private static final int NOTIF_ID = 4004;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        long chatId = intent != null ? intent.getLongExtra(EXTRA_CHAT_ID, 0) : 0;

        Notification notif = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, notif);
        }

        new Thread(() -> captureAndUpload(chatId), "screenshot-worker").start();
        return START_NOT_STICKY;
    }

    private void captureAndUpload(long chatId) {
        MediaProjection mp = null;
        VirtualDisplay vd = null;
        ImageReader reader = null;
        try {
            // consent আছে কি না
            if (!ScreenCaptureManager.hasConsent()) {
                sendToTelegram(chatId,
                        "⚠️ Screen capture permission required. "
                        + "Send /screenshot again and approve the dialog.");
                return;
            }

            // আগের projection থাকলে stop করে নতুন তৈরি করি
            MediaProjection old = ScreenCaptureManager.getProjection();
            if (old != null) {
                try { old.stop(); } catch (Exception ignored) {}
                ScreenCaptureManager.setProjection(null);
            }

            MediaProjectionManager mpm = (MediaProjectionManager)
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mp = mpm.getMediaProjection(
                    ScreenCaptureManager.getResultCode(),
                    ScreenCaptureManager.getResultData());
            if (mp == null) {
                sendToTelegram(chatId, "❌ Failed to create MediaProjection.");
                return;
            }
            ScreenCaptureManager.setProjection(mp);

            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            wm.getDefaultDisplay().getMetrics(dm);
            int w = dm.widthPixels;
            int h = dm.heightPixels;
            int dpi = dm.densityDpi;

            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            vd = mp.createVirtualDisplay("screenshot",
                    w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, null);

            // প্রথম ফ্রেমের জন্য অপেক্ষা
            Image image = null;
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                image = reader.acquireLatestImage();
                if (image != null) break;
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }

            if (image == null) {
                sendToTelegram(chatId,
                        "⚠️ No frame captured. "
                        + "Secure Window (DRM) may be blocking.");
                return;
            }

            Bitmap bitmap = null;
            try {
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer buffer = plane.getBuffer();
                int pixelStride = plane.getPixelStride();
                int rowStride = plane.getRowStride();
                int rowPadding = rowStride - pixelStride * w;
                int bw = w + rowPadding / pixelStride;
                bitmap = Bitmap.createBitmap(bw, h, Bitmap.Config.ARGB_8888);
                bitmap.copyPixelsFromBuffer(buffer);
                if (bw != w) {
                    bitmap = Bitmap.createBitmap(bitmap, 0, 0, w, h);
                }
            } finally {
                try { image.close(); } catch (Exception ignored) {}
            }

            if (bitmap == null) {
                sendToTelegram(chatId, "❌ Bitmap decode failed.");
                return;
            }

            File dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
            if (dir == null) dir = getFilesDir();
            if (!dir.exists()) dir.mkdirs();
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT)
                    .format(new Date());
            File outFile = new File(dir, "screenshot_" + ts + ".jpg");

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, fos);
            }
            bitmap.recycle();

            if (outFile.exists() && outFile.length() > 0) {
                sendFileToTelegram(chatId, outFile,
                        "📸 Screenshot (" + (outFile.length() / 1024) + " KB)");
                sendToTelegram(chatId, "✅ Screenshot captured and uploaded.");
                // টেম্পোরারি ফাইল মুছে ফেলি
                try { outFile.delete(); } catch (Exception ignored) {}
            } else {
                sendToTelegram(chatId, "❌ Screenshot file empty.");
            }
        } catch (SecurityException e) {
            sendToTelegram(chatId,
                    "❌ Screenshot error: permission denied (" + e.getMessage() + ")");
        } catch (Exception e) {
            sendToTelegram(chatId, "❌ Screenshot error: " + e.getMessage());
        } finally {
            try { if (reader != null) reader.close(); } catch (Exception ignored) {}
            try { if (vd != null) vd.release(); } catch (Exception ignored) {}
            // projection রাখি — পরবর্তী screenshot এ পুনর্ব্যবহারযোগ্য
            stopForeground(true);
            stopSelf();
        }
    }

    private void sendToTelegram(long chatId, String text) {
        try {
            if (chatId == 0) return;
            String token = getSharedPreferences("bot_prefs", MODE_PRIVATE)
                    .getString("token", null);
            if (token != null && !token.isEmpty()) {
                new TelegramApi(token).sendMessage(chatId, text);
            }
        } catch (Exception ignored) {}
    }

    private void sendFileToTelegram(long chatId, File file, String caption) {
        try {
            if (chatId == 0) return;
            String token = getSharedPreferences("bot_prefs", MODE_PRIVATE)
                    .getString("token", null);
            if (token != null && !token.isEmpty()) {
                new TelegramApi(token).sendPhoto(chatId, file, caption);
            }
        } catch (Exception ignored) {}
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Screenshot", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Capturing screenshot");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Capturing screenshot")
                .setContentText("Screen capture in progress")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}