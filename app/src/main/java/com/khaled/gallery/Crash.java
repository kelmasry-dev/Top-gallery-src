package com.khaled.gallery;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Writes down what the app was doing, a line at a time and flushed at once, so that when something
 * kills the process the next open can show exactly how far it got. Nothing leaves the phone.
 */
final class Crash {
    static final String FILE = "crash.txt";

    static synchronized void log(Context c, String what) { write(c, what + "\n"); }

    static synchronized void log(Context c, String what, Throwable t) {
        StringBuilder b = new StringBuilder(what).append('\n');
        if (t != null) {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            b.append(sw);
        }
        write(c, b.toString());
    }

    private static void write(Context c, String text) {
        try {
            File f = new File(c.getFilesDir(), FILE);
            if (f.length() > 60000) keepTheEnd(f);
            FileOutputStream out = new FileOutputStream(f, true);
            String stamp = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(new Date());
            out.write((stamp + "  " + text + "\n").getBytes("UTF-8"));
            out.flush();
            out.close();
        } catch (Throwable ignored) { }
    }

    /** A full log keeps its last part: the end is where the answer is. */
    private static void keepTheEnd(File f) {
        try {
            byte[] all = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(all);
            in.close();
            int keep = Math.min(Math.max(n, 0), 30000);
            FileOutputStream out = new FileOutputStream(f, false);
            out.write(all, Math.max(0, n - keep), keep);
            out.close();
        } catch (Throwable ignored) { }
    }

    static String read(Context c) {
        try {
            File f = new File(c.getFilesDir(), FILE);
            if (!f.exists() || f.length() == 0) return "";
            byte[] b = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(b);
            in.close();
            return n <= 0 ? "" : new String(b, 0, n, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    static void clear(Context c) {
        try { new File(c.getFilesDir(), FILE).delete(); } catch (Throwable ignored) { }
    }

    /**
     * Asks Android why the last process ended. This is the one record Java can never write itself: a
     * native crash takes the process down before any Java code runs, and a kill leaves nothing behind.
     * Android keeps both, with the signal and the tombstone, so the next open can say which it was.
     */
    static void exitReasons(Context c) {
        if (Build.VERSION.SDK_INT < 30) return;
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            java.util.List<ApplicationExitInfo> list =
                    am.getHistoricalProcessExitReasons(c.getPackageName(), 0, 5);
            if (list == null || list.isEmpty()) return;
            long seen = c.getSharedPreferences("crash", Context.MODE_PRIVATE).getLong("seen", 0L);
            long newest = seen;
            for (ApplicationExitInfo info : list) {
                long at = info.getTimestamp();
                if (at <= seen) continue;
                StringBuilder b = new StringBuilder("android says the last run ended: ")
                        .append(reasonName(info.getReason()))
                        .append(", signal ").append(info.getStatus());
                if (info.getRss() > 0) b.append(", memory ").append(info.getRss() / 1048576).append(" MB");
                b.append(", at ").append(new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT)
                        .format(new Date(at)));
                String d = info.getDescription();
                if (d != null && !d.isEmpty()) b.append(", ").append(d);
                log(c, b.toString());
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        java.io.InputStream in = info.getTraceInputStream();
                        if (in != null) {
                            byte[] all = new byte[8192];
                            int n = in.read(all);
                            in.close();
                            if (n > 0) {
                                String trace = new String(all, 0, Math.min(n, 4000), "UTF-8")
                                        .replace('\n', ' ');
                                log(c, "what Android kept from it: " + trace);
                            }
                        }
                    } catch (Throwable ignored) { }
                }
                if (at > newest) newest = at;
            }
            c.getSharedPreferences("crash", Context.MODE_PRIVATE)
                    .edit().putLong("seen", newest).apply();
        } catch (Throwable t) {
            log(c, "could not ask Android why the last run ended", t);
        }
    }

    private static String reasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_CRASH: return "the app crashed in Java";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "a native library crashed";
            case ApplicationExitInfo.REASON_ANR: return "the app stopped responding";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "Android killed it for memory";
            case ApplicationExitInfo.REASON_SIGNALED: return "Android killed it with a signal";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "Android killed it for using too much";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "it was closed on purpose";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "it was stopped";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "it closed itself";
            case ApplicationExitInfo.REASON_FREEZER: return "Android froze it";
            case ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE: return "the app was changed";
            case ApplicationExitInfo.REASON_PACKAGE_UPDATED: return "the app was updated";
            case ApplicationExitInfo.REASON_OTHER: return "another reason";
            default: return "reason " + reason;
        }
    }

    /** An uncaught exception anywhere in the process lands here before the process goes down. */
    static void install(final Context c) {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, t) -> {
            log(c.getApplicationContext(), "uncaught in " + thread.getName(), t);
            if (previous != null) previous.uncaughtException(thread, t);
        });
    }
}
