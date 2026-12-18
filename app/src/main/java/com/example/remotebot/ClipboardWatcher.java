package com.example.remotebot;

import android.content.ClipboardManager;
import android.content.Context;

/**
 * ক্লিপবোর্ড পরিবর্তন পর্যবেক্ষণকারী।
 *
 * Fix: পূর্বে stop() পদ্ধতি ছিল না এবং লিসেনার রেফারেন্স সংরক্ষণ করা হতো না,
 * ফলে BotService.onDestroy()-এ লিসেনার সরানো যেত না (leak)।
 * এখন listener রেফারেন্স সংরক্ষণ করা হয় এবং stop() দিয়ে নিরাপদে সরানো যায়।
 */
public class ClipboardWatcher {

    private final ClipboardManager cm;
    private final TelegramApi api;
    private final long chatId;
    private String last = "";
    private ClipboardManager.OnPrimaryClipChangedListener listener;

    public ClipboardWatcher(Context ctx, TelegramApi api, long chatId) {
        this.cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        this.api = api;
        this.chatId = chatId;
    }

    public void start() {
        if (cm == null) return;
        if (listener != null) return;

        listener = () -> {
            try {
                if (cm.getPrimaryClip() == null) return;
                if (cm.getPrimaryClip().getItemCount() == 0) return;
                CharSequence cs = cm.getPrimaryClip().getItemAt(0).getText();
                if (cs == null) return;
                String s = cs.toString();
                if (s.equals(last) || s.isEmpty()) return;
                last = s;
                api.sendMessage(chatId, "CLIP: " + s);
            } catch (Exception ignored) {
            }
        };
        cm.addPrimaryClipChangedListener(listener);
    }

    public void stop() {
        if (cm != null && listener != null) {
            try {
                cm.removePrimaryClipChangedListener(listener);
            } catch (Exception ignored) {
            }
            listener = null;
        }
    }
}