package com.example.remotebot;

/**
 * অডিও রেকর্ডিংয়ের স্থির অবস্থা ধারক।
 *
 * ব্যবহৃত হয়:
 * - AudioRecordService থেকে (রেকর্ডিং শুরু/শেষ হলে আপডেট করে)
 * - BotService থেকে (/record_status ও /record_stop এর জন্য পড়ে)
 *
 * Thread-safe: সব মেথড synchronized।
 */
public class AudioRecordManager {

    public static final int MAX_DURATION_SECONDS = 300; // 5 মিনিট

    private static volatile boolean recording = false;
    private static volatile long startMillis = 0;
    private static volatile int targetDuration = 0;
    private static volatile String currentFile = null;
    private static volatile long chatId = 0;

    public static synchronized void setRecording(boolean rec, int durationSec, String file) {
        recording = rec;
        if (rec) {
            startMillis = System.currentTimeMillis();
            targetDuration = durationSec;
            currentFile = file;
        } else {
            startMillis = 0;
            targetDuration = 0;
            currentFile = null;
        }
    }

    public static synchronized void setChatId(long id) {
        chatId = id;
    }

    public static long getChatId() {
        return chatId;
    }

    public static boolean isRecording() {
        return recording;
    }

    public static int getTargetDuration() {
        return targetDuration;
    }

    public static String getCurrentFile() {
        return currentFile;
    }

    public static long getElapsedSeconds() {
        if (!recording || startMillis == 0) return 0;
        return (System.currentTimeMillis() - startMillis) / 1000L;
    }

    public static long getRemainingSeconds() {
        if (!recording || targetDuration <= 0) return 0;
        long rem = targetDuration - getElapsedSeconds();
        return Math.max(0, rem);
    }
}