package com.khaled.gallery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The scan while he is out of the app, owned by Android instead of by something we have to keep alive.
 *
 * Each run does one short slice of work, saves what it finished, and asks for the next slice. If the
 * process is killed the slice is still scheduled and simply runs again, and because every finished photo
 * is already on disk it carries on from where it stopped. Nothing has to stay alive for the scan to
 * continue, which is the part that kept breaking: there is no service to hold up and no thread whose end
 * stops the work. When the last slice finds nothing left it posts «تم الانتهاء».
 */
public final class ScanJob extends JobService {
    static final int ID = 71;
    private static final long SLICE_MS = 6 * 60 * 1000L;
    private static final long BACKOFF_MS = 15 * 60 * 1000L;
    private static final String CHANNEL = "scan";

    /**
     * Removes any slice Android is still holding for this app. Nothing schedules this job any more,
     * but a job scheduled by an older build is persisted: it survives updates and reboots, and it was
     * what kept a "running" scan alive with no screen behind it.
     */
    static void cancel(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            js.cancel(ID);
            Crash.log(c, "job: the background scan job was cancelled");
        } catch (Throwable t) {
            Crash.log(c, "job: could not be cancelled", t);
        }
    }

    /** Asks Android to run one slice, now or after a delay. Safe to call as often as needed. */
    static void schedule(Context c, long delayMs) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            JobInfo.Builder b = new JobInfo.Builder(ID, new ComponentName(c, ScanJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                    .setPersisted(true)
                    .setMinimumLatency(Math.max(0, delayMs));
            if (delayMs > 0) b.setOverrideDeadline(delayMs + 60 * 1000L);
            js.schedule(b.build());
            Crash.log(c, "job: asked for a slice" + (delayMs > 0 ? " in " + (delayMs / 1000) + "s" : " now"));
        } catch (Throwable t) {
            Crash.log(c, "job: could not be scheduled", t);
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        Crash.log(this, "job: slice starting");
        new Thread(() -> {
            Boolean more = null;
            boolean progress = false;
            try {
                long before = Scanner.progressMark();
                more = runSlice(this);
                progress = Scanner.progressMark() > before;
            } catch (Throwable t) {
                Crash.log(this, "job: slice threw", t);
            }
            if (more == null) {
                // There was nothing to work on, so this is not the end of a scan: say nothing.
                Crash.log(this, "job: no slice was possible, nothing announced");
                jobFinished(params, false);
                return;
            }
            Crash.log(this, "job: slice over, " + (more ? "more to do" : "the scan is complete")
                    + (progress ? "" : ", no progress"));
            if (!more) finished(this);
            // A slice that got nothing done must not spin: wait before trying again.
            if (more && !progress) {
                schedule(this, BACKOFF_MS);
                jobFinished(params, false);
            } else {
                jobFinished(params, more);
            }
        }, "scan-job").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        // Android took the slice away: stop the work cleanly and ask for another slice later.
        Crash.log(this, "job: Android stopped the slice");
        Scanner.stop = true;
        return true;
    }

    private static Boolean runSlice(Context c) {
        // Nothing in this build asks for a slice, and a leftover job must never latch the scanner
        // again: a scan starts only when he taps «ابدأ الفحص».
        Crash.log(c, "job: this job no longer scans; the app starts a scan only when he asks");
        return null;
    }

    /** The whole scan is over: say so once, and let the next open know nothing is waiting. */
    static void finished(Context c) {
        try {
            if (Scanner.indexed() == 0) {
                // Nothing was ever read, so there is no finished scan to announce.
                Crash.log(c, "job: nothing is indexed, so nothing is announced");
                return;
            }
            SharedPreferences sp = c.getSharedPreferences("scan", Context.MODE_PRIVATE);
            if (sp.getBoolean("notified", false)) return;
            sp.edit().putBoolean("notified", true).putBoolean("interrupted", false).apply();
            Crash.log(c, "job: posting the finished notification");
            notifyDone(c);
        } catch (Throwable t) {
            Crash.log(c, "job: could not post the finished notification", t);
        }
    }

    private static void notifyDone(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "الفحص", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setShowBadge(true);
                nm.createNotificationChannel(ch);
            }
            int flags = PendingIntent.FLAG_IMMUTABLE;
            PendingIntent open = PendingIntent.getActivity(c, 0,
                    new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(c, CHANNEL) : new Notification.Builder(c);
            b.setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle("تم الانتهاء")
                    .setContentText("الفحص خلص، الصور جاهزة")
                    .setAutoCancel(true)
                    .setContentIntent(open);
            nm.notify(ID, b.build());
        } catch (Throwable t) {
            Crash.log(c, "job: the notification could not be shown", t);
        }
    }
}
