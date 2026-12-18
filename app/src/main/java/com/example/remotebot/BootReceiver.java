package com.example.remotebot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String token = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
                .getString("token", null);
        long chat = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
                .getLong("chat", 0);
        if (token != null && chat != 0) {
            Intent i = new Intent(context, BotService.class);
            i.putExtra(BotService.EXTRA_TOKEN, token);
            i.putExtra(BotService.EXTRA_CHAT, chat);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i);
            else context.startService(i);
        }
    }
}