package com.example.remotebot;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

public class AppHideHelper {
    public static boolean hide(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            pm.setApplicationEnabledSetting(pkg,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0);
            return true;
        } catch (Exception e) { return false; }
    }

    public static boolean unhide(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            pm.setApplicationEnabledSetting(pkg,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, 0);
            return true;
        } catch (Exception e) { return false; }
    }
}