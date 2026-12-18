package com.example.remotebot;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;

/**
 * ফুল-স্ক্রিন কাস্টম লক UI।
 *
 * বৈশিষ্ট্য:
 * - ইমার্সিভ স্টিকি মোড (স্ট্যাটাস বার ও নেভিগেশন বার লুকানো)
 * - ব্যাক বাটন ব্লকড
 * - PBKDF2 PIN যাচাইকরণ (PinManager.verify)
 * - 5 বার ভুল → 60 সেকেন্ড লকআউট (ScreenLockManager)
 * - 60 সেকেন্ডের কাউন্টডাউন টেক্সট
 * - সঠিক PIN দিলে Activity শেষ + ScreenLockManager.setLocked(false)
 *
 * Telegram থেকে কখনো unlock করা যায় না — শুধু এই Activity-তে PIN দিয়ে।
 * Telegram /screen_unlock শুধু একটি বার্তা পাঠায়, PIN যাচাই এই Activity-তে হয় না।
 */
public class ScreenLockActivity extends Activity {

    private EditText pinInput;
    private Button unlockBtn;
    private TextView statusText;
    private TextView countdownText;
    private Handler handler;
    private Runnable countdownRunnable;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // ফুল-স্ক্রিন + স্ক্রিন জাগান
        getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        setContentView(R.layout.activity_screen_lock);

        pinInput = findViewById(R.id.pin_input);
        unlockBtn = findViewById(R.id.btn_unlock);
        statusText = findViewById(R.id.status_text);
        countdownText = findViewById(R.id.countdown_text);

        unlockBtn.setOnClickListener(v -> tryUnlock());

        handler = new Handler(Looper.getMainLooper());
        updateLockoutState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateLockoutState();
    }

    private void tryUnlock() {
        // lockout চলছে?
        long remaining = ScreenLockManager.getLockoutRemaining(this);
        if (remaining > 0) {
            statusText.setText("🔒 Locked out. Wait " + (remaining / 1000) + "s.");
            return;
        }

        String entered = pinInput.getText().toString().trim();
        if (entered.isEmpty()) {
            statusText.setText("Enter PIN");
            return;
        }

        if (!PinManager.hasPin(this)) {
            statusText.setText("No PIN set. Set PIN locally in the app first.");
            return;
        }

        if (PinManager.verify(this, entered)) {
            // সফল
            ScreenLockManager.clearFailedAttempts(this);
            ScreenLockManager.setLocked(this, false);
            statusText.setText("✅ Unlocked");
            pinInput.setText("");
            // Activity বন্ধ
            finishAndRemoveTask();
        } else {
            // ব্যর্থ
            pinInput.setText("");
            long lockout = ScreenLockManager.recordFailedAttempt(this);
            if (lockout > 0) {
                statusText.setText("❌ Too many attempts. Locked out for 60s.");
                updateLockoutState();
            } else {
                int attempts = ScreenLockManager.getAttempts(this);
                int remaining2 = ScreenLockManager.getMaxAttempts() - attempts;
                statusText.setText("❌ Wrong PIN. " + remaining2 + " attempt(s) left.");
            }
        }
    }

    private void updateLockoutState() {
        long remaining = ScreenLockManager.getLockoutRemaining(this);
        if (remaining > 0) {
            pinInput.setEnabled(false);
            unlockBtn.setEnabled(false);
            countdownText.setVisibility(View.VISIBLE);
            startCountdown();
        } else {
            pinInput.setEnabled(true);
            unlockBtn.setEnabled(true);
            countdownText.setVisibility(View.GONE);
            stopCountdown();
        }
    }

    private void startCountdown() {
        stopCountdown();
        countdownRunnable = new Runnable() {
            @Override
            public void run() {
                long remaining = ScreenLockManager.getLockoutRemaining(
                        ScreenLockActivity.this);
                if (remaining <= 0) {
                    countdownText.setVisibility(View.GONE);
                    pinInput.setEnabled(true);
                    unlockBtn.setEnabled(true);
                    statusText.setText("Try again.");
                    return;
                }
                long secs = (remaining + 999) / 1000;
                countdownText.setText("⏳ Locked out: " + secs + "s");
                handler.postDelayed(this, 500);
            }
        };
        handler.post(countdownRunnable);
    }

    private void stopCountdown() {
        if (handler != null && countdownRunnable != null) {
            handler.removeCallbacks(countdownRunnable);
        }
    }

    @Override
    public void onBackPressed() {
        // ব্যাক বাটন ব্লক — লক Activity থেকে বের হওয়া যাবে না
        // (কিছুই করি না)
    }

    @Override
    protected void onDestroy() {
        stopCountdown();
        super.onDestroy();
    }
}