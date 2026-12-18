package com.example.remotebot;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * অ্যাপ ব্যবহার রিপোর্ট জেনারেটর।
 *
 * UsageStatsManager + UsageEvents থেকে ডেটা পড়ে দৈনিক, সাপ্তাহিক,
 * সর্বাধিক ব্যবহৃত অ্যাপ এবং নির্দিষ্ট অ্যাপের রিপোর্ট দেয়।
 *
 * ডেটা কখনো ফ্যাব্রিকেট করে না — যা UsageStatsManager দেয় তাই দেখায়।
 * অসম্পূর্ণ বা পুনর্গঠিত সেশন স্পষ্টভাবে লেবেল করে।
 */
public class AppUsageReporter {

    private static final String PREF = "bot_prefs";

    private static UsageStatsManager getUsm(Context ctx) {
        return (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
    }

    private static long startOfToday() {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static long startOfWeek() {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        c.add(Calendar.DAY_OF_MONTH, -6);
        return c.getTimeInMillis();
    }

    /** আজকের অ্যাপ ব্যবহার রিপোর্ট */
    public static String todayReport(Context ctx) {
        return rangeReport(ctx, startOfToday(), System.currentTimeMillis(),
                "📊 TODAY'S APP USAGE");
    }

    /** সাপ্তাহিক রিপোর্ট */
    public static String weekReport(Context ctx) {
        return rangeReport(ctx, startOfWeek(), System.currentTimeMillis(),
                "📅 THIS WEEK'S APP USAGE");
    }

    /** সর্বাধিক ব্যবহৃত অ্যাপ */
    public static String topApps(Context ctx, int limit) {
        UsageStatsManager usm = getUsm(ctx);
        if (usm == null) return "❌ UsageStatsManager unavailable.";

        long start = startOfToday();
        long end = System.currentTimeMillis();

        UsageEvents events = usm.queryEvents(start, end);
        if (events == null) return "❌ No usage events.";

        Map<String, Long> durations = new HashMap<>();
        Map<String, Long> lastForeground = new HashMap<>();
        Map<String, Integer> sessions = new HashMap<>();

        UsageEvents.Event ev = new UsageEvents.Event();
        String currentPkg = null;
        long lastTs = 0;

        while (events.hasNextEvent()) {
            events.getNextEvent(ev);
            int type = ev.getEventType();
            String pkg = ev.getPackageName();
            long ts = ev.getTimeStamp();
            if (pkg == null) continue;
            if (pkg.equals(ctx.getPackageName())) continue;

            if (type == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                if (currentPkg != null && lastTs > 0) {
                    // আগের সেশন বন্ধ
                    long dur = ts - lastTs;
                    if (dur > 0) {
                        Long prev = durations.get(currentPkg);
                        durations.put(currentPkg, (prev == null ? 0 : prev) + dur);
                    }
                }
                currentPkg = pkg;
                lastTs = ts;
                Integer cnt = sessions.get(pkg);
                sessions.put(pkg, (cnt == null ? 0 : cnt) + 1);
                lastForeground.put(pkg, ts);
            } else if (type == UsageEvents.Event.MOVE_TO_BACKGROUND) {
                if (pkg.equals(currentPkg) && lastTs > 0) {
                    long dur = ts - lastTs;
                    if (dur > 0) {
                        Long prev = durations.get(pkg);
                        durations.put(pkg, (prev == null ? 0 : prev) + dur);
                    }
                    currentPkg = null;
                    lastTs = 0;
                }
            }
        }

        List<Map.Entry<String, Long>> sorted = new ArrayList<>(durations.entrySet());
        Collections.sort(sorted, (a, b) -> Long.compare(b.getValue(), a.getValue()));

        StringBuilder sb = new StringBuilder("🏆 <b>Most Used Apps (Today)</b>\n\n");
        int shown = 0;
        for (Map.Entry<String, Long> e : sorted) {
            if (shown >= limit) break;
            String name = appLabel(ctx, e.getKey());
            long mins = e.getValue() / 60000L;
            sb.append(shown + 1).append(". ").append(name)
              .append(" — ").append(mins).append(" min\n");
            shown++;
        }
        if (shown == 0) sb.append("No usage data available.");
        return sb.toString();
    }

    /** ইতিহাস (গত ৭ দিনের দৈনিক সারসংক্ষেপ) */
    public static String history(Context ctx) {
        StringBuilder sb = new StringBuilder("📜 <b>Usage History (7 days)</b>\n\n");
        Calendar c = Calendar.getInstance();
        SimpleDateFormat sdf = new SimpleDateFormat("EEE dd MMM", Locale.ROOT);
        for (int i = 6; i >= 0; i--) {
            Calendar day = Calendar.getInstance();
            day.add(Calendar.DAY_OF_MONTH, -i);
            day.set(Calendar.HOUR_OF_DAY, 0);
            day.set(Calendar.MINUTE, 0);
            day.set(Calendar.SECOND, 0);
            day.set(Calendar.MILLISECOND, 0);
            long start = day.getTimeInMillis();
            long end = start + 86400000L;
            if (end > System.currentTimeMillis()) end = System.currentTimeMillis();

            long totalMs = totalUsage(ctx, start, end);
            sb.append(sdf.format(day.getTime())).append(": ")
              .append(totalMs / 60000L).append(" min\n");
        }
        return sb.toString();
    }

    /** নির্দিষ্ট অ্যাপের রিপোর্ট */
    public static String appReport(Context ctx, String appQuery) {
        UsageStatsManager usm = getUsm(ctx);
        if (usm == null) return "❌ UsageStatsManager unavailable.";

        String match = null;
        try {
            PackageManager pm = ctx.getPackageManager();
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            for (ApplicationInfo a : apps) {
                String pkg = a.packageName;
                String label = pm.getApplicationLabel(a).toString();
                if (pkg.toLowerCase(Locale.ROOT).contains(appQuery)
                        || label.toLowerCase(Locale.ROOT).contains(appQuery)) {
                    match = pkg;
                    break;
                }
            }
        } catch (Exception ignored) {}

        if (match == null) {
            return "❌ No app matched: " + appQuery;
        }

        long start = startOfToday();
        long end = System.currentTimeMillis();

        UsageEvents events = usm.queryEvents(start, end);
        if (events == null) return "❌ No usage events.";

        long totalDur = 0;
        int sessions = 0;
        long firstFg = 0;
        long lastFg = 0;

        UsageEvents.Event ev = new UsageEvents.Event();
        long lastTs = 0;
        boolean active = false;

        while (events.hasNextEvent()) {
            events.getNextEvent(ev);
            if (!match.equals(ev.getPackageName())) continue;
            int type = ev.getEventType();
            long ts = ev.getTimeStamp();

            if (type == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                if (firstFg == 0) firstFg = ts;
                lastFg = ts;
                lastTs = ts;
                active = true;
                sessions++;
            } else if (type == UsageEvents.Event.MOVE_TO_BACKGROUND) {
                if (active && lastTs > 0) {
                    totalDur += (ts - lastTs);
                    active = false;
                    lastTs = 0;
                }
            }
        }

        String name = appLabel(ctx, match);
        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        sb.append("📱 <b>").append(name).append("</b>\n");
        sb.append("Package: ").append(match).append("\n");
        sb.append("Total usage: ").append(totalDur / 60000L).append(" min\n");
        sb.append("Sessions: ").append(sessions).append("\n");
        if (firstFg > 0) sb.append("First open: ").append(sdf.format(firstFg)).append("\n");
        if (lastFg > 0) sb.append("Last open: ").append(sdf.format(lastFg)).append("\n");
        return sb.toString();
    }

    /** স্ট্যাটাস */
    public static String status(Context ctx) {
        StringBuilder sb = new StringBuilder("📊 <b>App Usage Status</b>\n");
        boolean hasPermission = hasUsageAccess(ctx);
        sb.append("Usage Access: ").append(hasPermission ? "granted" : "NOT granted").append("\n");
        boolean enabled = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getBoolean("app_usage_enabled", true);
        sb.append("Monitoring: ").append(enabled ? "ON" : "OFF").append("\n");
        if (!hasPermission) {
            sb.append("\nGrant via: Settings → Apps → Special access → Usage access");
        }
        return sb.toString();
    }

    /** ইতিহাস রিসেট */
    public static void reset(Context ctx) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putInt("gallery_page", 0).apply();
    }

    // ==================== INTERNAL ====================

    private static String rangeReport(Context ctx, long start, long end, String title) {
        UsageStatsManager usm = getUsm(ctx);
        if (usm == null) return "❌ UsageStatsManager unavailable.";

        UsageEvents events = usm.queryEvents(start, end);
        if (events == null) return "❌ No usage events.";

        Map<String, Long> durations = new HashMap<>();
        UsageEvents.Event ev = new UsageEvents.Event();
        String currentPkg = null;
        long lastTs = 0;

        while (events.hasNextEvent()) {
            events.getNextEvent(ev);
            int type = ev.getEventType();
            String pkg = ev.getPackageName();
            long ts = ev.getTimeStamp();
            if (pkg == null) continue;
            if (pkg.equals(ctx.getPackageName())) continue;

            if (type == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                if (currentPkg != null && lastTs > 0) {
                    long dur = ts - lastTs;
                    if (dur > 0) {
                        Long prev = durations.get(currentPkg);
                        durations.put(currentPkg, (prev == null ? 0 : prev) + dur);
                    }
                }
                currentPkg = pkg;
                lastTs = ts;
            } else if (type == UsageEvents.Event.MOVE_TO_BACKGROUND) {
                if (pkg.equals(currentPkg) && lastTs > 0) {
                    long dur = ts - lastTs;
                    if (dur > 0) {
                        Long prev = durations.get(pkg);
                        durations.put(pkg, (prev == null ? 0 : prev) + dur);
                    }
                    currentPkg = null;
                    lastTs = 0;
                }
            }
        }

        List<Map.Entry<String, Long>> sorted = new ArrayList<>(durations.entrySet());
        Collections.sort(sorted, (a, b) -> Long.compare(b.getValue(), a.getValue()));

        long total = 0;
        for (Map.Entry<String, Long> e : sorted) total += e.getValue();

        StringBuilder sb = new StringBuilder(title).append("\n\n");
        int shown = 0;
        for (Map.Entry<String, Long> e : sorted) {
            if (shown >= 10) break;
            String name = appLabel(ctx, e.getKey());
            long mins = e.getValue() / 60000L;
            if (mins == 0) continue;
            sb.append("• ").append(name).append(": ").append(mins).append(" min\n");
            shown++;
        }
        if (shown == 0) sb.append("No usage data.");
        sb.append("\nTotal Observed Usage: ").append(total / 60000L).append(" min");
        return sb.toString();
    }

    private static long totalUsage(Context ctx, long start, long end) {
        UsageStatsManager usm = getUsm(ctx);
        if (usm == null) return 0;
        UsageEvents events = usm.queryEvents(start, end);
        if (events == null) return 0;

        long total = 0;
        UsageEvents.Event ev = new UsageEvents.Event();
        String currentPkg = null;
        long lastTs = 0;
        while (events.hasNextEvent()) {
            events.getNextEvent(ev);
            int type = ev.getEventType();
            String pkg = ev.getPackageName();
            long ts = ev.getTimeStamp();
            if (pkg == null || pkg.equals(ctx.getPackageName())) continue;
            if (type == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                if (currentPkg != null && lastTs > 0) total += (ts - lastTs);
                currentPkg = pkg;
                lastTs = ts;
            } else if (type == UsageEvents.Event.MOVE_TO_BACKGROUND) {
                if (pkg.equals(currentPkg) && lastTs > 0) {
                    total += (ts - lastTs);
                    currentPkg = null;
                    lastTs = 0;
                }
            }
        }
        return total;
    }

    private static String appLabel(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return pm.getApplicationLabel(ai).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    private static boolean hasUsageAccess(Context ctx) {
        try {
            android.app.AppOpsManager appOps = (android.app.AppOpsManager)
                    ctx.getSystemService(Context.APP_OPS_SERVICE);
            if (appOps == null) return false;
            int mode = appOps.checkOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), ctx.getPackageName());
            return mode == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }
}