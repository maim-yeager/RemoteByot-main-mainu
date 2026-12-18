package com.example.remotebot;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.IBinder;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.ImageView;

public class OverlayService extends Service {
    private WindowManager wm;
    private ImageView view;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            removeView();
            stopSelf();
            return START_NOT_STICKY;
        }

        String path = intent != null ? intent.getStringExtra("path") : null;
        if (path == null) { stopSelf(); return START_NOT_STICKY; }

        removeView();
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        view = new ImageView(this);

        // BitmapFactory.decodeFile বেশি নিরাপদ — FileProvider/URI permission লাগে না
        try {
            view.setImageBitmap(BitmapFactory.decodeFile(path));
        } catch (Exception e) {
            stopSelf(); return START_NOT_STICKY;
        }

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.CENTER;
        wm.addView(view, lp);
        return START_STICKY;
    }

    private void removeView() {
        if (wm != null && view != null) {
            try { wm.removeView(view); } catch (Exception ignored) {}
            view = null;
        }
    }

    @Override
    public void onDestroy() {
        removeView();
        super.onDestroy();
    }
}