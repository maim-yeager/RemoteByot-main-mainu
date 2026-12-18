package com.example.remotebot;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

/**
 * Camera2 TorchCallback ভিত্তিক ফ্ল্যাশলাইট ম্যানেজার।
 *
 * বৈশিষ্ট্য:
 * - পিছনের ক্যামেরা পছন্দ করে (LENS_FACING_BACK)
 * - FLASH_INFO_AVAILABLE যাচাই করে
 * - TorchCallback দিয়ে প্রকৃত অবস্থা ট্র্যাক করে
 * - ON/OFF শুধু তখনই রিপোর্ট করে যখন হার্ডওয়্যার নিশ্চিত করে
 * - একাধিক ক্যামেরা থাকলে flash-সক্ষম পিছনের ক্যামেরা বেছে নেয়
 * - CameraAccessException / SecurityException গ্রেসফুলি হ্যান্ডেল করে
 *
 * ব্যবহার:
 *   FlashlightManager.init(context);   // BotService.onCreate()-এ একবার
 *   String msg = FlashlightManager.turnOn(context);
 *   String msg = FlashlightManager.turnOff(context);
 *   String msg = FlashlightManager.getStatus(context);
 *   FlashlightManager.release();       // BotService.onDestroy()-এ
 */
public class FlashlightManager {

    private static CameraManager cm;
    private static String torchCameraId;
    private static volatile boolean torchOn = false;
    private static volatile boolean callbackRegistered = false;
    private static volatile boolean available = false;
    private static volatile String unavailableReason = "not initialized";

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static final CameraManager.TorchCallback torchCallback =
            new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeUnavailable(String cameraId) {
                    if (cameraId != null && cameraId.equals(torchCameraId)) {
                        torchOn = false;
                    }
                }

                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (cameraId != null && cameraId.equals(torchCameraId)) {
                        torchOn = enabled;
                    }
                }
            };

    public static synchronized void init(Context ctx) {
        if (cm != null) return;
        try {
            cm = (CameraManager) ctx.getApplicationContext()
                    .getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                available = false;
                unavailableReason = "CameraManager unavailable";
                return;
            }
            selectTorchCamera();
            if (torchCameraId == null) {
                available = false;
                unavailableReason = "No flash-capable camera";
                return;
            }
            if (!callbackRegistered) {
                try {
                    cm.registerTorchCallback(torchCallback, mainHandler);
                    callbackRegistered = true;
                } catch (Exception e) {
                    // কিছু ডিভাইসে callback রেজিস্ট্রেশন ব্যর্থ হতে পারে
                }
            }
            available = true;
            unavailableReason = null;
        } catch (Exception e) {
            available = false;
            unavailableReason = "init error: " + e.getMessage();
        }
    }

    private static void selectTorchCamera() {
        try {
            String[] ids = cm.getCameraIdList();
            String fallback = null;
            for (String id : ids) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Boolean hasFlash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (hasFlash == null || !hasFlash) continue;
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    torchCameraId = id;
                    return;
                }
                if (fallback == null) fallback = id;
            }
            torchCameraId = fallback;
        } catch (Exception e) {
            torchCameraId = null;
        }
    }

    public static synchronized String turnOn(Context ctx) {
        if (cm == null) init(ctx);
        if (!available || torchCameraId == null) {
            return "❌ Flashlight unavailable: "
                    + (unavailableReason != null ? unavailableReason : "no flash hardware");
        }
        try {
            cm.setTorchMode(torchCameraId, true);
            long deadline = System.currentTimeMillis() + 800;
            while (System.currentTimeMillis() < deadline) {
                if (torchOn) break;
                try { Thread.sleep(40); } catch (InterruptedException ignored) {}
            }
            if (torchOn) {
                return "🔦 Flashlight ON confirmed.";
            }
            return "⚠️ Flashlight ON requested, but hardware did not confirm. "
                    + "Camera may be in use by another app.";
        } catch (CameraAccessException e) {
            return "❌ Flashlight error: camera access denied (" + e.getReason() + ")";
        } catch (SecurityException e) {
            return "❌ Flashlight error: CAMERA permission missing.";
        } catch (Exception e) {
            return "❌ Flashlight error: " + e.getMessage();
        }
    }

    public static synchronized String turnOff(Context ctx) {
        if (cm == null) init(ctx);
        if (!available || torchCameraId == null) {
            return "❌ Flashlight unavailable: "
                    + (unavailableReason != null ? unavailableReason : "no flash hardware");
        }
        try {
            cm.setTorchMode(torchCameraId, false);
            long deadline = System.currentTimeMillis() + 800;
            while (System.currentTimeMillis() < deadline) {
                if (!torchOn) break;
                try { Thread.sleep(40); } catch (InterruptedException ignored) {}
            }
            if (!torchOn) {
                return "🔦 Flashlight OFF confirmed.";
            }
            return "⚠️ Flashlight OFF requested, but hardware did not confirm.";
        } catch (CameraAccessException e) {
            return "❌ Flashlight error: camera access denied (" + e.getReason() + ")";
        } catch (SecurityException e) {
            return "❌ Flashlight error: CAMERA permission missing.";
        } catch (Exception e) {
            return "❌ Flashlight error: " + e.getMessage();
        }
    }

    public static synchronized String getStatus(Context ctx) {
        if (cm == null) init(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append("🔦 Flashlight Status\n");
        if (!available || torchCameraId == null) {
            sb.append("Available: no\n");
            sb.append("Reason: ").append(
                    unavailableReason != null ? unavailableReason : "unknown");
            return sb.toString();
        }
        sb.append("Available: yes\n");
        sb.append("State: ").append(torchOn ? "ON" : "OFF").append("\n");
        sb.append("Camera ID: ").append(torchCameraId).append("\n");
        try {
            CameraCharacteristics ch = cm.getCameraCharacteristics(torchCameraId);
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            String faceStr = "unknown";
            if (facing != null) {
                if (facing == CameraCharacteristics.LENS_FACING_BACK) faceStr = "rear";
                else if (facing == CameraCharacteristics.LENS_FACING_FRONT) faceStr = "front";
                else if (facing == CameraCharacteristics.LENS_FACING_EXTERNAL) faceStr = "external";
            }
            sb.append("Facing: ").append(faceStr).append("\n");
        } catch (Exception ignored) {}
        sb.append("SDK: ").append(Build.VERSION.SDK_INT);
        return sb.toString();
    }

    public static synchronized void release() {
        try {
            if (cm != null && callbackRegistered) {
                cm.unregisterTorchCallback(torchCallback);
            }
        } catch (Exception ignored) {}
        callbackRegistered = false;
        try {
            if (cm != null && torchCameraId != null && torchOn) {
                cm.setTorchMode(torchCameraId, false);
            }
        } catch (Exception ignored) {}
        torchOn = false;
        cm = null;
        torchCameraId = null;
        available = false;
        unavailableReason = "released";
    }

    public static boolean isOn() {
        return torchOn;
    }
}