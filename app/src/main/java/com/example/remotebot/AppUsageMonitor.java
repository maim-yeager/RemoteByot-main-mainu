package com.example.remotebot;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;

public class AppUsageMonitor {
    private final Context ctx;
    private final TelegramApi api;
    private final long chatId;
    private final UsageStatsManager usm;
    private long lastTime = 0;
    private String lastPkg = "";
    private Thread thread;
    private volatile boolean running = true;

    public AppUsageMonitor(Context ctx, TelegramApi api, long chatId) {
        this.ctx = ctx;
        this.api = api;
        this.chatId = chatId;
        this.usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
    }

    public void start() {
        thread = new Thread(() -> {
            while (running) {
                try {
                    if (usm == null) {
                        Thread.sleep(5000);
                        continue;
                    }
                    if (lastTime == 0) lastTime = System.currentTimeMillis() - 5000;
                    long now = System.currentTimeMillis();
                    UsageEvents events = usm.queryEvents(lastTime, now);
                    UsageEvents.Event ev = new UsageEvents.Event();
                    while (events != null && events.hasNextEvent()) {
                        events.getNextEvent(ev);
                        int type = ev.getEventType();
                        if (type == UsageEvents.Event.MOVE_TO_FOREGROUND
                                || type == UsageEvents.Event.MOVE_TO_BACKGROUND) {
                            String pkg = ev.getPackageName();
                            // hardcoded "com.example.remotebot" এর বদলে ctx.getPackageName()
                            if (pkg != null && !pkg.equals(ctx.getPackageName())) {
                                long t = ev.getTimeStamp();
                                String icon = type == UsageEvents.Event.MOVE_TO_FOREGROUND
                                        ? "▶️ OPEN" : "⏹️ CLOSE";
                                String label = appLabel(pkg);
                                if (!pkg.equals(lastPkg) || t - lastTime > 3000) {
                                    api.sendMessage(chatId,
                                            icon + " " + label + "\n(" + pkg + ")");
                                }
                                lastPkg = pkg;
                            }
                        }
                        lastTime = ev.getTimeStamp();
                    }
                } catch (Exception ignored) {}

                // sleep ট্রাই-এর বাইরে — exception হলেও sleep হবে, busy loop হবে না
                try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
            }
        }, "app-usage-monitor");
        thread.start();
    }

    private String appLabel(String pkg) {
        try {
            return ctx.getPackageManager().getApplicationLabel(
                    ctx.getPackageManager().getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) { return pkg; }
    }

    public void stop() { running = false; }
}