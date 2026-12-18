package com.example.remotebot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

public class UninstallGuardReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if ("android.intent.action.DELETE".equals(action)
                || "android.intent.action.UNINSTALL_PACKAGE".equals(action)) {
            if (intent.getData() != null
                    && context.getPackageName().equals(
                            intent.getData().getSchemeSpecificPart())) {
                boolean allowed = context.getSharedPreferences("bot_prefs",
                        Context.MODE_PRIVATE).getBoolean("allow_uninstall", false);
                if (!allowed) {
                    try {
                        Toast.makeText(context,
                                "Uninstall blocked. Send /uninstall from Telegram first.",
                                Toast.LENGTH_LONG).show();
                    } catch (Exception ignored) {}

                    // abortBroadcast() শুধু ordered broadcast-এ কাজ করে;
                    // non-ordered-এ RuntimeException throw করে — তাই try/catch + check
                    try {
                        if (isOrderedBroadcast()) {
                            abortBroadcast();
                        }
                    } catch (Exception ignored) {}
                }
            }
        }
    }
}