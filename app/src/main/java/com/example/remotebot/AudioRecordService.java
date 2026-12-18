package com.example.remotebot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * ফোরগ্রাউন্ড অডিও রেকর্ডিং সার্ভিস।
 *
 * বৈশিষ্ট্য:
 * - MediaRecorder (MIC + AAC, MPEG_4 container)
 * - সর্বোচ্চ 300 সেকেন্ড (AudioRecordManager.MAX_DURATION_SECONDS)
 * - স্বয়ংক্রিয় auto-stop (নির্দিষ্ট সময় শেষে)
 * - ফোরগ্রাউন্ড নোটিফিকেশন (আবশ্যক Android 8+ এ; Android 14 এ microphone FGS type)
 * - রেকর্ড শেষ হলে Telegram-এ sendAudio
 * - মাইক্রোফোন রিসোর্স সঠিকভাবে release
 * - Android 14+: FOREGROUND_SERVICE_TYPE_MICROPHONE
 *
 * কখনো secret রেকর্ডিং নয় — ফোরগ্রাউন্ড নোটিফিকেশন সব সময় দৃশ্যমান।
 */
public class AudioRecordService extends Service {

    public static final String ACTION_STOP = "com.example.remotebot.AUDIO_RECORD_STOP";

    private static final String CHANNEL_ID = "audio_record_channel";
    private static final int NOTIF_ID = 3003;

    private MediaRecorder recorder;
    private File outFile;
    private Thread timerThread;
    private volatile boolean stopping = false;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopRecordingAndUpload();
            return START_NOT_STICKY;
        }

        int seconds = intent != null ? intent.getIntExtra("seconds", 10) : 10;
        long chatId = intent != null ? intent.getLongExtra("chat_id", 0) : 0;
        if (seconds <= 0) seconds = 10;
        if (seconds > AudioRecordManager.MAX_DURATION_SECONDS) {
            seconds = AudioRecordManager.MAX_DURATION_SECONDS;
        }

        if (AudioRecordManager.isRecording()) {
            sendToTelegram(chatId, "⚠️ Recording already in progress. "
                    + "Use /record_stop first.");
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification notif = buildNotification("Recording audio...", "Tap to stop");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIF_ID, notif);
        }

        try {
            File dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC);
            if (dir == null) dir = getFilesDir();
            if (!dir.exists()) dir.mkdirs();
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT)
                    .format(new Date());
            outFile = new File(dir, "audio_" + ts + ".m4a");

            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(128000);
            recorder.setAudioSamplingRate(44100);
            recorder.setOutputFile(outFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();

            AudioRecordManager.setChatId(chatId);
            AudioRecordManager.setRecording(true, seconds, outFile.getAbsolutePath());

            sendToTelegram(chatId, "🎙️ Recording started (" + seconds + "s max). "
                    + "Use /record_stop to stop early.");

            startTimer(seconds);
        } catch (Exception e) {
            AudioRecordManager.setRecording(false, 0, null);
            sendToTelegram(chatId, "❌ Recording error: " + e.getMessage());
            releaseRecorder();
            stopForeground(true);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startTimer(int seconds) {
        final int finalSeconds = seconds;
        timerThread = new Thread(() -> {
            long endAt = System.currentTimeMillis() + finalSeconds * 1000L;
            while (!stopping && System.currentTimeMillis() < endAt) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
            }
            if (!stopping) {
                stopRecordingAndUpload();
            }
        }, "audio-timer");
        timerThread.start();
    }

    private synchronized void stopRecordingAndUpload() {
        if (stopping) return;
        stopping = true;
        if (timerThread != null) {
            try { timerThread.interrupt(); } catch (Exception ignored) {}
            timerThread = null;
        }

        long chatId = AudioRecordManager.getChatId();
        long elapsed = AudioRecordManager.getElapsedSeconds();
        String path = AudioRecordManager.getCurrentFile();

        boolean ok = false;
        try {
            if (recorder != null) {
                try { recorder.stop(); } catch (Exception ignored) {}
                ok = true;
            }
        } finally {
            releaseRecorder();
        }

        AudioRecordManager.setRecording(false, 0, null);

        if (ok && path != null) {
            File f = new File(path);
            if (f.exists() && f.length() > 0) {
                String caption = "🎙️ Audio (" + elapsed + "s, "
                        + (f.length() / 1024) + " KB)";
                sendFileToTelegram(chatId, f, caption);
                sendToTelegram(chatId, "✅ Recording completed and uploaded ("
                        + elapsed + "s).");
            } else {
                sendToTelegram(chatId,
                        "⚠️ Recording finished but file is empty or missing.");
            }
        } else {
            sendToTelegram(chatId, "⚠️ Recording stopped (no usable file).");
        }

        stopForeground(true);
        stopSelf();
    }

    private void releaseRecorder() {
        if (recorder != null) {
            try { recorder.reset(); } catch (Exception ignored) {}
            try { recorder.release(); } catch (Exception ignored) {}
            recorder = null;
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
                new TelegramApi(token).sendAudio(chatId, file, caption);
            }
        } catch (Exception ignored) {}
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Audio Recording", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Audio recording in progress");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String title, String text) {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        if (!stopping && AudioRecordManager.isRecording()) {
            stopRecordingAndUpload();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}