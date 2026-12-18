package com.example.remotebot;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import androidx.core.app.NotificationCompat;

import java.io.File;

/**
 * স্ক্রিন রেকর্ডিং ফোরগ্রাউন্ড সার্ভিস।
 *
 * পরিবর্তন:
 * - ACTION_STOP সাপোর্ট যোগ (ইনলাইন কীবোর্ড /screenrec_stop এর জন্য)
 * - রেকর্ডিং চলাকালীন STOP action এলে thread interrupt করে থামিয়ে দেয়
 * - Android 14+ এ FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
 */
public class ScreenRecorderService extends Service {

    public static final String EXTRA_DATA = "data";
    public static final String EXTRA_SECONDS = "seconds";
    public static final String EXTRA_OUTFILE = "outfile";
    public static final String ACTION_STOP = "com.example.remotebot.SCREEN_REC_STOP";

    private static final String CHANNEL = "rec_channel";
    private static final int NOTIF = 2002;

    private volatile boolean stopping = false;
    private MediaRecorder activeRecorder;
    private VirtualDisplay activeVd;
    private MediaProjection activeMp;
    private Thread workerThread;

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Recorder",
                    NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // STOP action
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopping = true;
            if (workerThread != null) {
                workerThread.interrupt();
            }
            return START_NOT_STICKY;
        }

        Notification notif = new NotificationCompat.Builder(this, CHANNEL)
                .setContentTitle("Recording screen")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF, notif);
        }

        int resultCode = intent.getIntExtra("code", 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        int seconds = intent.getIntExtra(EXTRA_SECONDS, 10);
        String outPath = intent.getStringExtra(EXTRA_OUTFILE);

        stopping = false;
        workerThread = new Thread(() -> record(resultCode, data, seconds, outPath),
                "screen-recorder");
        workerThread.start();
        return START_NOT_STICKY;
    }

    private void record(int resultCode, Intent data, int seconds, String outPath) {
        MediaProjection mp = null;
        VirtualDisplay vd = null;
        MediaRecorder rec = null;
        try {
            MediaProjectionManager mpm = (MediaProjectionManager)
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mp = mpm.getMediaProjection(resultCode, data);
            activeMp = mp;

            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            wm.getDefaultDisplay().getMetrics(dm);
            int w = dm.widthPixels, h = dm.heightPixels, dpi = dm.densityDpi;

            File out = new File(outPath);
            if (out.getParentFile() != null) out.getParentFile().mkdirs();

            rec = new MediaRecorder();
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            rec.setVideoSize(w, h);
            rec.setVideoFrameRate(30);
            rec.setVideoEncodingBitRate(4_000_000);
            rec.setOutputFile(out.getAbsolutePath());
            rec.prepare();
            activeRecorder = rec;

            vd = mp.createVirtualDisplay("rec", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    rec.getSurface(), null, null);
            activeVd = vd;
            rec.start();

            long endAt = System.currentTimeMillis() + seconds * 1000L;
            while (!stopping && System.currentTimeMillis() < endAt) {
                try { Thread.sleep(200); } catch (InterruptedException e) {
                    if (stopping) break;
                }
            }

            try { rec.stop(); } catch (Exception ignored) {}

            String caption = stopping
                    ? "Screen recording (stopped early)"
                    : "Screen recording (" + seconds + "s)";
            apiSendFile(out, caption);
            apiSend(stopping ? "🛑 Screen recording stopped." :
                    "✅ Screen recording completed.");
        } catch (Exception e) {
            if (!stopping) {
                apiSend("ScreenRec error: " + e.getMessage());
            }
        } finally {
            activeRecorder = null;
            activeVd = null;
            activeMp = null;
            try { if (rec != null) rec.release(); } catch (Exception ignored) {}
            try { if (vd != null) vd.release(); } catch (Exception ignored) {}
            try { if (mp != null) mp.stop(); } catch (Exception ignored) {}
            stopForeground(true);
            stopSelf();
        }
    }

    private void apiSend(String text) {
        try {
            String token = getSharedPreferences("bot_prefs", MODE_PRIVATE)
                    .getString("token", null);
            long chat = getSharedPreferences("bot_prefs", MODE_PRIVATE).getLong("chat", 0);
            if (token != null && chat != 0) {
                new TelegramApi(token).sendMessage(chat, text);
            }
        } catch (Exception ignored) {}
    }

    private void apiSendFile(File f, String caption) {
        try {
            String token = getSharedPreferences("bot_prefs", MODE_PRIVATE)
                    .getString("token", null);
            long chat = getSharedPreferences("bot_prefs", MODE_PRIVATE).getLong("chat", 0);
            if (token != null && chat != 0 && f.exists()) {
                new TelegramApi(token).sendVideo(chat, f, caption);
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onDestroy() {
        stopping = true;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}