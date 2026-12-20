package com.khaled.gallery;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps the phone working on the scan while the screen is off or another app is open, and shows the
 * counter outside the app. The service does one thing only: hold the notification. The scan itself
 * runs in the app's own thread, so nothing here can take the scan down, and every callback is
 * guarded because an exception in a service takes the whole process with it.
 */
public final class ScanService extends Service {
    private static final String CHANNEL = "scan";
    private static final int ID = 51;
    private static volatile boolean running;

    static void start(Context c) {
        try {
            Crash.log(c, "service: start");
            Intent i = new Intent(c, ScanService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Throwable t) {
            Crash.log(c, "service: could not be started", t);
        }
    }

    /** Stops the service and removes its notification, for a state that must start clean. */
    static void stopAll(Context c) {
        try { c.stopService(new Intent(c, ScanService.class)); } catch (Throwable ignored) { }
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(ID);
        } catch (Throwable ignored) { }
        running = false;
        Crash.log(c, "service: stopped and its notification removed");
    }

    static void update(Context c, String counter) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            nm.notify(ID, build(c, "فحص الصور — " + counter + " · " + MainActivity.VERSION, true));
        } catch (Throwable ignored) { }
    }

    private static volatile boolean finishing;

    static void finish(Context c, String text) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(ID, build(c, "تم — " + text + " · " + MainActivity.VERSION, false));
            }
        } catch (Throwable ignored) { }
        finishing = true;
        stop(c);
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, ScanService.class)); } catch (Throwable ignored) { }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Crash.log(this, "service: onStartCommand");
            Notification first = build(this, "فحص الصور · " + MainActivity.VERSION, true);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(ID, first, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(ID, first);
            }
            running = true;
        } catch (Throwable t) {
            Crash.log(this, "service: could not go to the foreground", t);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        Crash.log(this, "service: the app was swiped out of the recent list");
        Media.exactStop = true;
        try { super.onTaskRemoved(rootIntent); } catch (Throwable ignored) { }
    }

    @Override public void onDestroy() {
        running = false;
        if (finishing) {
            Crash.log(this, "service: finished, stopped on purpose");
        } else {
            Crash.log(this, "service: the system stopped it — the scan keeps its place and carries on later");
            Media.exactStop = true;
        }
        finishing = false;
        try { stopForeground(true); } catch (Throwable ignored) { }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private static Notification build(Context c, String text, boolean ongoing) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "فحص الصور",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable ignored) { }
        int flags = PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(c, 0,
                new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(c, CHANNEL) : new Notification.Builder(c);
        b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("منظم الصور")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setOnlyAlertOnce(true)
                .setContentIntent(open);
        return b.build();
    }
}
