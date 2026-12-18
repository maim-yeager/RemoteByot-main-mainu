package com.example.remotebot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityEvent;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class AppBlockService extends AccessibilityService {

    public static volatile boolean enabled = false;
    private static final Set<String> blocked =
            Collections.synchronizedSet(new HashSet<String>());

    public static void add(String pkg) {
        if (pkg != null && !pkg.isEmpty()) blocked.add(pkg);
    }

    public static void remove(String pkg) {
        if (pkg != null) blocked.remove(pkg);
    }

    public static Set<String> list() {
        return new HashSet<>(blocked);
    }

    public static void clear() {
        blocked.clear();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!enabled) return;
        if (event == null) return;
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;

        CharSequence pkgName = event.getPackageName();
        if (pkgName == null) return;
        String pkg = pkgName.toString();

        if (blocked.contains(pkg)) {
            performGlobalAction(GLOBAL_ACTION_HOME);
        }
    }

    @Override
    public void onInterrupt() {
        // nothing
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            setServiceInfo(info);
        }
    }
}