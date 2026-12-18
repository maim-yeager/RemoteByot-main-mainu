package com.example.remotebot;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;

public class FlashLightHelper {
    private static boolean on = false;
    private static CameraManager cm;
    private static String cameraId;

    public static boolean toggle(Context ctx, boolean turnOn) {
        try {
            if (cm == null) {
                cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
                cameraId = cm.getCameraIdList()[0];
            }
            cm.setTorchMode(cameraId, turnOn);
            on = turnOn;
            return true;
        } catch (CameraAccessException e) {
            return false;
        }
    }

    public static boolean isOn() { return on; }
}