package com.example.remotebot;

import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.MediaStore;

import java.io.File;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * মিডিয়া/কল/পরিচিতি পরিবর্তন পর্যবেক্ষণকারী।
 *
 * Fix:
 * - seenImages ও seenCalls এখন Collections.synchronizedSet — একাধিক থ্রেড
 *   (ContentObserver + FileObserver + io executor) থেকে নিরাপদে অ্যাক্সেসযোগ্য।
 */
public class MediaWatcher {

    private final Context ctx;
    private final TelegramApi api;
    private final long chatId;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> seenImages = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> seenCalls = Collections.synchronizedSet(new HashSet<>());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private FileObserver fileObserver;
    private ContentObserver imgObs, callObs, contactObs;

    public MediaWatcher(Context ctx, TelegramApi api, long chatId) {
        this.ctx = ctx;
        this.api = api;
        this.chatId = chatId;
    }

    public void start() {
        seedImageIds();
        seedCallIds();

        imgObs = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                checkNewImages();
            }
        };
        ctx.getContentResolver().registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, imgObs);

        callObs = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                checkNewCalls();
            }
        };
        ctx.getContentResolver().registerContentObserver(
                CallLog.Calls.CONTENT_URI, true, callObs);

        contactObs = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                io.submit(() -> api.sendMessage(chatId, "[contacts changed]"));
            }
        };
        ctx.getContentResolver().registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI, true, contactObs);

        File dcim = new File(android.os.Environment.getExternalStorageDirectory(),
                "DCIM/Camera");
        if (dcim.exists()) {
            fileObserver = new FileObserver(dcim.getAbsolutePath(),
                    FileObserver.CREATE | FileObserver.CLOSE_WRITE) {
                @Override
                public void onEvent(int event, String path) {
                    if (path == null) return;
                    File f = new File(dcim, path);
                    if (f.exists() && isImage(path)) {
                        handler.postDelayed(() -> pushImage(f), 500);
                    }
                }
            };
            fileObserver.startWatching();
        }
    }

    private boolean isImage(String name) {
        String l = name.toLowerCase();
        return l.endsWith(".jpg") || l.endsWith(".jpeg") || l.endsWith(".png")
                || l.endsWith(".webp") || l.endsWith(".heic");
    }

    private void seedImageIds() {
        try (Cursor c = ctx.getContentResolver().query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Images.Media._ID}, null, null, null)) {
            if (c != null) while (c.moveToNext()) seenImages.add(c.getString(0));
        } catch (Exception ignored) {
        }
    }

    private void seedCallIds() {
        try (Cursor c = ctx.getContentResolver().query(
                CallLog.Calls.CONTENT_URI, new String[]{CallLog.Calls._ID},
                null, null, CallLog.Calls.DATE + " DESC LIMIT 200")) {
            if (c != null) while (c.moveToNext()) seenCalls.add(c.getString(0));
        } catch (Exception ignored) {
        }
    }

    private void checkNewImages() {
        io.submit(() -> {
            try (Cursor c = ctx.getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Images.Media._ID,
                            MediaStore.Images.Media.DATA},
                    null, null, MediaStore.Images.Media.DATE_ADDED + " DESC LIMIT 20")) {
                if (c == null) return;
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    String path = c.getString(1);
                    if (id == null) continue;
                    if (!seenImages.contains(id)) {
                        seenImages.add(id);
                        File f = new File(path);
                        if (f.exists()) {
                            api.sendPhoto(chatId, f, "New photo: " + f.getName());
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void pushImage(File f) {
        io.submit(() -> {
            try {
                api.sendPhoto(chatId, f, "New photo: " + f.getName());
            } catch (Exception ignored) {
            }
        });
    }

    private void checkNewCalls() {
        io.submit(() -> {
            try (Cursor c = ctx.getContentResolver().query(
                    CallLog.Calls.CONTENT_URI,
                    new String[]{CallLog.Calls._ID, CallLog.Calls.NUMBER,
                            CallLog.Calls.TYPE, CallLog.Calls.DURATION,
                            CallLog.Calls.DATE},
                    null, null, CallLog.Calls.DATE + " DESC LIMIT 10")) {
                if (c == null) return;
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    if (id == null) continue;
                    if (!seenCalls.contains(id)) {
                        seenCalls.add(id);
                        String num = c.getString(1);
                        int type = c.getInt(2);
                        long dur = c.getLong(3);
                        String label = type == CallLog.Calls.INCOMING_TYPE ? "IN"
                                : type == CallLog.Calls.OUTGOING_TYPE ? "OUT" : "MISSED";
                        api.sendMessage(chatId,
                                "Call " + label + ": " + num + " (" + dur + "s)");
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }

    public void stop() {
        try {
            if (fileObserver != null) fileObserver.stopWatching();
        } catch (Exception ignored) {
        }
        try {
            if (imgObs != null) ctx.getContentResolver().unregisterContentObserver(imgObs);
        } catch (Exception ignored) {
        }
        try {
            if (callObs != null) ctx.getContentResolver().unregisterContentObserver(callObs);
        } catch (Exception ignored) {
        }
        try {
            if (contactObs != null) ctx.getContentResolver().unregisterContentObserver(contactObs);
        } catch (Exception ignored) {
        }
        io.shutdownNow();
    }
}