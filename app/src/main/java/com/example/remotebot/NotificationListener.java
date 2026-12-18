package com.example.remotebot;

import android.app.Notification;
import android.content.Context;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

public class NotificationListener extends NotificationListenerService {

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            if (sbn == null) return;
            String pkg = sbn.getPackageName();
            if (pkg.equals(getPackageName())) return;
            Notification n = sbn.getNotification();
            if (n == null) return;
            Bundle ex = n.extras;
            String title = ex.getCharSequence(Notification.EXTRA_TITLE) != null
                    ? ex.getCharSequence(Notification.EXTRA_TITLE).toString() : "";
            String text = ex.getCharSequence(Notification.EXTRA_TEXT) != null
                    ? ex.getCharSequence(Notification.EXTRA_TEXT).toString() : "";
            if (title.isEmpty() && text.isEmpty()) return;

            Context ctx = getApplicationContext();
            String token = ctx.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
                    .getString("token", null);
            long chat = ctx.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
                    .getLong("chat", 0);
            if (token != null && chat != 0) {
                final String msg = "NOTIF [" + pkg + "] " + title + ": " + text;
                new Thread(() -> new TelegramApi(token).sendMessage(chat, msg)).start();
            }
        } catch (Exception ignored) {}
    }
}