package com.example.remotebot;

import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

/**
 * স্ক্রিন ON / OFF / STATUS হেল্পার।
 *
 * বৈশিষ্ট্য:
 * - screenOn(): SCREEN_BRIGHT_WAKE_LOCK + ACQUIRE_CAUSES_WAKEUP
 *   (টাইমআউট 5 সেকেন্ড, leak প্রতিরোধে finally-তে release)
 *   জোর করে lock screen বাইপাস করে না — শুধু স্ক্রিন জাগায়।
 * - screenOff(): DevicePolicyManager.lockNow() (Device Admin সক্রিয় থাকলে)
 *   না থাকলে ব্যর্থতার বার্তা দেয় (কোনো fallback নেই)।
 * - screenStatus(): ইন্টারঅ্যাক্টিভ, কীগার্ড, ডিভাইস অ্যাডমিন অবস্থা।
 *
 * Android compatibility:
 * - WakeLock API সব সংস্করণে উপলব্ধ (API 1+)
 * - lockNow() API 8+ (সব minSdk 24+ এ উপলব্ধ)
 * - KeyguardManager.isKeyguardLocked() API 16+
 * - PowerManager.isInteractive() API 20+
 * - Settings.canDrawOverlays() API 23+ (M+)
 */
public class ScreenControlHelper {

    private static final long WAKE_TIMEOUT_MS = 5000L;

    @SuppressWarnings("deprecation")
    public static String screenOn(Context ctx) {
        PowerManager pm = (PowerManager) ctx.getApplicationContext()
                .getSystemService(Context.POWER_SERVICE);
        if (pm == null) return "❌ PowerManager unavailable";

        PowerManager.WakeLock wl = null;
        try {
            int flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP
                    | PowerManager.ON_AFTER_RELEASE;
            wl = pm.newWakeLock(flags, "RemoteBot:screenOn");
            wl.acquire(WAKE_TIMEOUT_MS);
            boolean interactive = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH)
                    ? pm.isInteractive() : pm.isScreenOn();
            if (interactive) {
                return "✅ Screen is ON (not unlocked).";
            }
            return "⚠️ Screen wake requested, but screen did not turn on. "
                    + "May be blocked by system or battery policy.";
        } catch (SecurityException e) {
            return "❌ Screen ON error: permission missing (" + e.getMessage() + ")";
        } catch (Exception e) {
            return "❌ Screen ON error: " + e.getMessage();
        } finally {
            if (wl != null && wl.isHeld()) {
                try { wl.release(); } catch (Exception ignored) {}
            }
        }
    }

    public static String screenOff(Context ctx) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager)
                    ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm == null) return "❌ DevicePolicyManager unavailable";

            ComponentName admin = new ComponentName(ctx, AdminReceiver.class);
            if (!dpm.isAdminActive(admin)) {
                return "❌ Device Admin is not active. "
                        + "Enable it locally in app before using /screen_off.";
            }
            dpm.lockNow();
            return "🔒 Screen locked.";
        } catch (SecurityException e) {
            return "❌ Screen OFF error: " + e.getMessage();
        } catch (Exception e) {
            return "❌ Screen OFF error: " + e.getMessage();
        }
    }

    public static String screenStatus(Context ctx) {
        StringBuilder sb = new StringBuilder("🖥️ Screen Status\n");
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            boolean interactive = false;
            if (pm != null) {
                interactive = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH)
                        ? pm.isInteractive() : pm.isScreenOn();
            }
            sb.append("Interactive: ").append(interactive ? "yes (ON)" : "no (OFF)").append("\n");

            KeyguardManager km = (KeyguardManager)
                    ctx.getSystemService(Context.KEYGUARD_SERVICE);
            boolean locked = km != null && km.isKeyguardLocked();
            sb.append("Keyguard: ").append(locked ? "locked" : "unlocked").append("\n");

            DevicePolicyManager dpm = (DevicePolicyManager)
                    ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = new ComponentName(ctx, AdminReceiver.class);
            boolean adminActive = dpm != null && dpm.isAdminActive(admin);
            sb.append("Device Admin: ").append(adminActive ? "active" : "not active").append("\n");

            boolean overlayPerm;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                overlayPerm = Settings.canDrawOverlays(ctx);
            } else {
                overlayPerm = true;
            }
            sb.append("Overlay permission: ").append(overlayPerm ? "yes" : "no").append("\n");
            sb.append("SDK: ").append(Build.VERSION.SDK_INT);
        } catch (Exception e) {
            sb.append("Error: ").append(e.getMessage());
        }
        return sb.toString();
    }
}