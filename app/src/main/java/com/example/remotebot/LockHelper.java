package com.example.remotebot;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;

public class LockHelper {

    public static boolean lock(Context ctx) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager)
                    ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = new ComponentName(ctx, AdminReceiver.class);
            if (dpm != null && dpm.isAdminActive(admin)) {
                dpm.lockNow();
                return true;
            }
            return false;
        } catch (Exception e) { return false; }
    }
}