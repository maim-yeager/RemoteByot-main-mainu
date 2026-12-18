package com.example.remotebot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.telephony.SmsMessage;

public class SmsReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            Bundle bundle = intent.getExtras();
            if (bundle == null) return;
            Object[] pdus = (Object[]) bundle.get("pdus");
            if (pdus == null) return;
            String format = bundle.getString("format");
            StringBuilder body = new StringBuilder();
            String from = "";
            for (Object pdu : pdus) {
                SmsMessage sms = SmsMessage.createFromPdu((byte[]) pdu, format);
                if (sms == null) continue;
                from = sms.getOriginatingAddress();
                body.append(sms.getMessageBody());
            }
            String token = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
                    .getString("token", null);
            long chat = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
                    .getLong("chat", 0);
            if (token != null && chat != 0) {
                final String msg = "SMS from " + from + ":\n" + body;
                new Thread(() -> new TelegramApi(token).sendMessage(chat, msg)).start();
            }
        } catch (Exception ignored) {}
    }
}