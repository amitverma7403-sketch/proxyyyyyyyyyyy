package com.nodemax.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

/**
 * Brings sharing back when a phone kills the app (swiped away from recents, memory cleaner, crash), as long as the
 * person left it connected. Two independent helpers do it, because phone makers block different ones:
 * an alarm (seconds after a swipe, then every 5 minutes) and a system job (every 15 minutes, survives a reboot).
 * "Force stop" in Android settings blocks both on purpose; then the app has to be opened once.
 */
final class KeepAlive {
    static final long EVERY = 5 * 60 * 1000L;        // also notices a link that the mobile network silently dropped
    private static final long JOB = 15 * 60 * 1000L;  // the shortest Android allows

    private KeepAlive() {
    }

    static boolean wanted(Context c) {
        return c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false);
    }

    /** Starts the service, or gives the running one a nudge to check its link. */
    static boolean start(Context c) {
        if (!wanted(c)) {
            return false;
        }
        try {
            Intent i = new Intent(c, NodeService.class).setAction(NodeService.CHECK);
            if (Build.VERSION.SDK_INT >= 26) {
                c.startForegroundService(i);
            } else {
                c.startService(i);
            }
            return true;
        } catch (Throwable e) {  // Android 12+ refuses background starts unless battery use is unrestricted
            MainActivity.note(c, "background start refused: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static PendingIntent alarmIntent(Context c) {
        return PendingIntent.getBroadcast(c, 77, new Intent(c, Alarm.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void alarm(Context c, long inMs) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + inMs, alarmIntent(c));
        } catch (Throwable e) {
            MainActivity.note(c, "alarm: " + e);
        }
    }

    static void on(Context c) {
        alarm(c, EVERY);
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js.getPendingJob(78) == null) {
                js.schedule(new JobInfo.Builder(78, new ComponentName(c, Job.class)).setPeriodic(JOB).setPersisted(true).build());
            }
        } catch (Throwable e) {
            MainActivity.note(c, "job: " + e);
        }
    }

    static void off(Context c) {
        try {
            ((AlarmManager) c.getSystemService(Context.ALARM_SERVICE)).cancel(alarmIntent(c));
            ((JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE)).cancel(78);
        } catch (Throwable ignored) {
        }
    }

    public static class Alarm extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            if (wanted(c)) {
                start(c);
                alarm(c, EVERY);
            }
        }
    }

    public static class Job extends JobService {
        @Override
        public boolean onStartJob(JobParameters p) {
            if (!wanted(this)) {
                off(this);
            } else {
                start(this);
            }
            return false;
        }

        @Override
        public boolean onStopJob(JobParameters p) {
            return false;
        }
    }
}
