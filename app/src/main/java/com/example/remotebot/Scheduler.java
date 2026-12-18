package com.example.remotebot;

import java.util.Calendar;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class Scheduler {

    private final ScheduledExecutorService exec = Executors.newScheduledThreadPool(2);

    public void scheduleAt(String hhmm, Runnable task) {
        try {
            String[] p = hhmm.split(":");
            int h = Integer.parseInt(p[0]);
            int m = Integer.parseInt(p[1]);
            Calendar now = Calendar.getInstance();
            Calendar target = Calendar.getInstance();
            target.set(Calendar.HOUR_OF_DAY, h);
            target.set(Calendar.MINUTE, m);
            target.set(Calendar.SECOND, 0);
            if (target.before(now)) target.add(Calendar.DAY_OF_MONTH, 1);
            long delay = target.getTimeInMillis() - now.getTimeInMillis();
            exec.schedule(task, delay, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {}
    }

    public void shutdown() { exec.shutdownNow(); }
}