package com.example.remotebot;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.IBinder;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * কাস্টম PIN ওভারলে লক সার্ভিস।
 *
 * পরিবর্তন (আগের সংস্করণ থেকে):
 * - PIN আর সাদা টেক্সটে সংরক্ষিত হয় না — PBKDF2 (PinManager) দিয়ে যাচাই
 * - PIN কখনো Telegram-এ পাঠানো হয় না
 * - সার্ভিস চালু হওয়ার সময় realPin লোড করা বন্ধ
 */
public class LockOverlayService extends Service {
    private WindowManager wm;
    private LinearLayout root;
    private EditText pinInput;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            removeOverlay();
            stopSelf();
            return START_NOT_STICKY;
        }
        showOverlay();
        return START_STICKY;
    }

    private void showOverlay() {
        removeOverlay();
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#E6000000"));
        root.setPadding(80, 200, 80, 80);
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView title = new TextView(this);
        title.setText("🔒 RemoteBot Locked");
        title.setTextColor(Color.WHITE);
        title.setTextSize(26);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Enter PIN to unlock");
        sub.setTextColor(Color.LTGRAY);
        sub.setTextSize(16);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 20, 0, 40);
        root.addView(sub);

        pinInput = new EditText(this);
        pinInput.setHint("PIN");
        pinInput.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pinInput.setTextColor(Color.WHITE);
        pinInput.setHintTextColor(Color.GRAY);
        pinInput.setGravity(Gravity.CENTER);
        pinInput.setTextSize(24);
        pinInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        pinInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                tryUnlock();
                return true;
            }
            return false;
        });
        root.addView(pinInput);

        Button unlockBtn = new Button(this);
        unlockBtn.setText("Unlock");
        unlockBtn.setOnClickListener(v -> tryUnlock());
        root.addView(unlockBtn);

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.CENTER;

        wm.addView(root, lp);
    }

    private void tryUnlock() {
        String entered = pinInput.getText().toString().trim();
        if (!PinManager.hasPin(this)) {
            Toast.makeText(this,
                    "No PIN set. Open the app locally and set PIN first.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (PinManager.verify(this, entered)) {
            Toast.makeText(this, "Unlocked", Toast.LENGTH_SHORT).show();
            getSharedPreferences("bot_prefs", MODE_PRIVATE)
                    .edit().putBoolean("lock_overlay", false).apply();
            removeOverlay();
            stopSelf();
        } else {
            pinInput.setText("");
            Toast.makeText(this, "Wrong PIN", Toast.LENGTH_SHORT).show();
        }
    }

    private void removeOverlay() {
        if (wm != null && root != null) {
            try { wm.removeView(root); } catch (Exception ignored) {}
            root = null;
        }
    }

    @Override
    public void onDestroy() {
        removeOverlay();
        super.onDestroy();
    }
}