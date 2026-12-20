package com.khaled.gallery;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.opencv.android.OpenCVLoader;
import org.opencv.android.Utils;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfDouble;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;
import org.opencv.objdetect.FaceDetectorYN;
import org.opencv.objdetect.FaceRecognizerSF;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** On-device scan: damaged files, identical copies and faces. Nothing leaves the phone. */
final class Scanner {
    private static final class Rec {
        long size, modified;
        boolean broken, blurry, banded;
        long dhash;
        float sharp;
        String hash = "";
        boolean facesDone;
        List<float[]> faces = new ArrayList<>();
    }

    /**
     * The index lives on disk and in a flat table of numbers; this only names the place the
     * scanner reads one row from, so a library of half a million photos never costs an object
     * per photo in memory.
     */
    private static final Rows records = new Rows();

    private static final class Rows {
        private ScanIndex idx;
        /**
         * The screen asks how many photos are indexed on every tick. Reading that through the
         * index's lock made the main thread wait behind the scan's writes, which is what froze the
         * app mid-scan, so the two numbers the screen needs are kept here and read without a lock.
         */
        private volatile int sizeHint;
        private volatile int faceHint;

        synchronized void open(File dir) {
            if (idx != null) return;
            ScanIndex made = new ScanIndex(dir);
            try { made.load(); } catch (Throwable ignored) { }
            idx = made;
            sizeHint = made.size();
            faceHint = made.facesWithFaces();
        }

        synchronized Rec get(long id) { return idx == null ? null : idx.get(id); }

        synchronized void put(long id, Rec r) { put(id, r, false); }

        synchronized void put(long id, Rec r, boolean resetFaces) {
            if (idx == null) return;
            idx.put(id, r, resetFaces);
            sizeHint = idx.size();
            faceHint = idx.facesWithFaces();
        }

        synchronized void putFaces(long id, boolean done, List<float[]> faces) {
            if (idx == null) return;
            idx.putFaces(id, done, faces);
            faceHint = idx.facesWithFaces();
        }

        synchronized List<float[]> facesOf(long id) {
            return idx == null ? new ArrayList<float[]>() : idx.faceList(id);
        }

        synchronized long dhash(long id) { return idx == null ? 0 : idx.dhashOf(id); }

        synchronized float sharp(long id) { return idx == null ? 0f : idx.sharpOf(id); }

        int size() { return sizeHint; }

        int facesWithFaces() { return faceHint; }

        synchronized List<Long> idsWithFaces() {
            return idx == null ? new ArrayList<Long>() : idx.idsWithFaces();
        }

        synchronized List<Long> idsWithFlag(int mask) {
            return idx == null ? new ArrayList<Long>() : idx.idsWithFlag(mask);
        }

        synchronized Map<String, List<Long>> hashGroups() {
            return idx == null ? new HashMap<String, List<Long>>() : idx.hashGroups();
        }

        synchronized void compactIfNeeded() { if (idx != null) idx.compactIfNeeded(4000); }


        synchronized void flush() { if (idx != null) idx.flush(); }
    }
    static volatile boolean running;
    /** True from the moment a scan starts until both passes are over, handover gap included. */
    static volatile boolean busy;
    static volatile boolean stop;
    static volatile int done, total;
    static volatile int facesDone, facesTotal;
    /** Faces read since the app started, so a background slice can tell it made progress. */
    static volatile int facesDoneTotal;
    /** When a background slice must stop; 0 means a scan from the screen, which runs to the end. */
    private static volatile long deadline;
    /** True when a run ended with work still waiting. */
    static volatile boolean more;
    /** Photos the previous run died on, so this run steps over them instead of dying again. */
    private static final java.util.Set<Long> suspects =
            java.util.Collections.synchronizedSet(new java.util.HashSet<Long>());
    private static Flight flight;

    /**
     * One small file per worker holding the photo that worker is inside right now, written before the
     * native decoder and the native image maths touch it. A native crash takes the process down before
     * any Java code can run, so this file is the only record of which photo did it. It stays in the
     * page cache, so it survives the kill without asking the disk to flush.
     */
    private static final class Flight {
        private final java.io.RandomAccessFile[] files;
        Flight(Context c, int n) {
            files = new java.io.RandomAccessFile[n];
            for (int i = 0; i < n; i++) {
                try {
                    java.io.File f = new java.io.File(c.getFilesDir(), "flight" + i);
                    files[i] = new java.io.RandomAccessFile(f, "rw");
                    files[i].setLength(192);
                } catch (Throwable t) { files[i] = null; }
            }
        }
        void mark(int worker, Media m) {
            java.io.RandomAccessFile f = files[worker];
            if (f == null) return;
            try {
                byte[] b = (m.id + " " + m.size + " " + m.modified + " " + m.bucket).getBytes("UTF-8");
                f.seek(0);
                f.write(b);
                if (b.length < 191) {
                    f.seek(b.length);
                    f.write(new byte[191 - b.length]);
                }
            } catch (Throwable ignored) { }
        }
        void close() {
            for (java.io.RandomAccessFile f : files) {
                try { if (f != null) f.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /** Reads the photos the last run died on, and clears the markers so a clean run leaves none. */
    private static void readSuspects(Context c) {
        for (int i = 0; i < 8; i++) {
            java.io.File f = new java.io.File(c.getFilesDir(), "flight" + i);
            if (!f.exists()) continue;
            try {
                byte[] b = new byte[(int) f.length()];
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                int n = in.read(b);
                in.close();
                String line = new String(b, 0, Math.max(n, 0), "UTF-8").trim();
                if (!line.isEmpty()) {
                    String[] parts = line.split(" ");
                    suspects.add(Long.parseLong(parts[0]));
                    Crash.log(c, "scan: the last run ended while reading this file: " + line);
                }
            } catch (Throwable ignored) { }
            try { f.delete(); } catch (Throwable ignored) { }
        }
    }

    private static void clearFlight(Context c) {
        if (flight != null) { flight.close(); flight = null; }
        for (int i = 0; i < 8; i++) {
            try { new java.io.File(c.getFilesDir(), "flight" + i).delete(); } catch (Throwable ignored) { }
        }
    }
    static volatile boolean facesRunning;
    static volatile String error;
    /** The items of the last scan, so the viewer can look a photo up without loading the whole library. */
    static volatile List<Media> lastItems;
    private static volatile Runnable listener;

    static void listen(Runnable r) { listener = r; }
    private static boolean loaded;
    private static final Object MODEL = new Object(); // the face models are not thread-safe
    private static FaceDetectorYN detector;
    private static FaceRecognizerSF recognizer;

    /** A staged scan: index this slice only. The faces are read once, at the end, over everything. */
    static void indexOnly(Context c, List<Media> items, long ms) {
        deadline = System.currentTimeMillis() + Math.max(1000, ms);
        skipFaces = true;
        if (!begin(c, items, null)) {
            skipFaces = false;
            Crash.log(c, "scan: the slice was dropped, so nothing in it was indexed");
            return;
        }
        // Bounded on purpose: a worker that never clears the latch used to hold the whole walk here
        // with nothing on screen. After the budget the walk moves on and says so.
        final long until = System.currentTimeMillis() + Math.max(1000, ms) + 20000;
        while (busy) {
            if (System.currentTimeMillis() > until) {
                Crash.log(c, "scan: the slice did not finish in time, so the walk moved on");
                break;
            }
            try { Thread.sleep(150); } catch (InterruptedException e) { break; }
        }
    }

    private static volatile boolean skipFaces;

    static void start(Context context, List<Media> items, Runnable onProgress) {
        deadline = 0;
        if (!begin(context, items, onProgress))
            Crash.log(context, "scan: the scan was dropped, another scan is running");
    }

    /** One slice for the background job: it stops by itself when the time is up and says what is left. */
    static void slice(Context c, List<Media> items, long ms) {
        deadline = System.currentTimeMillis() + ms;
        if (!begin(c, items, null)) {
            Crash.log(c, "scan: the slice was dropped, another scan is running");
            return;
        }
        while (busy) {
            try { Thread.sleep(200); } catch (InterruptedException e) { break; }
        }
    }

    /** Runs one folder to the end on the calling thread, and returns only when it is done. */
    static void runNow(Context c, List<Media> items, Runnable onProgress) {
        deadline = 0;
        begin(c, items, onProgress);
        while (busy) {
            try { Thread.sleep(200); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static boolean pastDeadline() {
        long d = deadline;
        return d > 0 && System.currentTimeMillis() > d;
    }

    /** How many photos actually carry a face, so the report can say why folders are missing. */
    static int facesWithFaces() { return records.facesWithFaces(); }

    /** Reads the index from disk without scanning: a new version carries on from what is already read. */
    static int loadIndex(Context c) {
        try { ensureLoaded(c.getApplicationContext()); } catch (Throwable ignored) { }
        return records.size();
    }

    /** How many photos have a record on disk, so a finish message is only sent when there is work. */
    static int indexed() { return records.size(); }

    /**
     * Puts the scanner back to idle. Called on a cold start and by the visible reset, so a latch left
     * by a job or a killed process can never make the app claim a scan is running.
     */
    static void hardReset(Context c) {
        stop = true;
        running = false;
        busy = false;
        facesRunning = false;
        done = 0;
        total = 0;
        error = null;
        listener = null;
        Crash.log(c, "scan: the state was reset to idle on purpose");
    }

    /** How far the scan has got, used to tell a slice that worked from one that got stuck. */
    static long progressMark() { return records.size() + (long) facesDoneTotal; }

    /** True when a photo still needs indexing or a face pass has not finished. */
    private static boolean pendingWork(Context c, List<Media> items) {
        ensureLoaded(c);
        for (Media m : items) {
            Rec r = records.get(m.id);
            if (r == null || r.size != m.size || r.modified != m.modified) return true;
            if (!m.video && m.size > 0 && !fromApps(m) && !r.broken && !r.facesDone) return true;
        }
        return false;
    }

    private static boolean begin(Context context, List<Media> items, Runnable onProgress) {
        listener = onProgress;
        synchronized (Scanner.class) {
            if (running) {
                // This used to return in silence, which made a stuck latch look like a dead button.
                Crash.log(context, "scan: a scan was already running, so this request was dropped");
                return false;
            }
            running = true;
            busy = true;
            stop = false;
        }
        Context c = context.getApplicationContext();
        done = 0;
        total = items.size();
        lastItems = items;
        facesRunning = false;
        facesDone = 0;
        facesTotal = 0;
        // The executor is created inside the try: if that fails, no worker exists yet, so the state
        // this call acquired is the only thing to clear.
        ExecutorService run = null;
        try {
            run = Executors.newSingleThreadExecutor();
            run.execute(() -> {
            boolean changed = false;
            try {
                lastStartAt = System.currentTimeMillis();
                Crash.log(c, "scan: started with " + items.size() + " photos, heap " + heap());
                ensureLoaded(c);
                if (!stop) readSuspects(c);
                flight = new Flight(c, 4);
                final Map<Long, Integer> sizes = new HashMap<>();
                for (Media m : items) sizes.merge(m.size, 1, Integer::sum);
                final java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
                final java.util.concurrent.atomic.AtomicInteger fresh = new java.util.concurrent.atomic.AtomicInteger();
                final java.util.concurrent.atomic.AtomicBoolean any = new java.util.concurrent.atomic.AtomicBoolean();
                int workers = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
                List<Thread> threads = new ArrayList<>();
                for (int w = 0; w < workers; w++) {
                    final int worker = w;
                    Thread t = new Thread(() -> {
                        while (!stop && !pastDeadline()) {
                            int at = next.getAndIncrement();
                            if (at >= items.size()) break;
                            try {
                            Media m = items.get(at);
                            if (suspects.remove(m.id)) {
                                Rec bad = new Rec();
                                bad.size = m.size;
                                bad.modified = m.modified;
                                bad.broken = true;
                                records.put(m.id, bad);
                                any.set(true);
                                Crash.log(c, "scan: stepped over the file that ended the last run ("
                                        + m.bucket + ", " + m.size + " bytes)");
                            } else {
                            Rec r = records.get(m.id);
                            boolean stale = r == null || r.size != m.size || r.modified != m.modified;
                            if (stale) {
                                if (flight != null) flight.mark(worker, m);
                                r = analyse(c, m);
                            }
                            // Only files sharing a size can be identical, so only those are hashed.
                            boolean needHash = r != null && r.hash.isEmpty() && m.size > 0 && sizes.get(m.size) > 1;
                            if (needHash) r.hash = hash(c, m);
                            if (r != null && (stale || needHash)) {
                                records.put(m.id, r, stale);
                                any.set(true);
                                fresh.incrementAndGet();
                                save(c);
                            }
                            }
                            } catch (Throwable ignored) {
                                // one bad file must never take the whole app down
                            }
                            int d;
                            synchronized (Scanner.class) { d = ++done; }
                            if (d % 10 == 0) notifyListener();
                            if (d % 500 == 0) Crash.log(c, "scan: heartbeat " + d + "/" + items.size() + ", heap " + heap());
                        }
                    });
                    t.start();
                    threads.add(t);
                }
                for (Thread t : threads) t.join();
                changed = any.get();
                records.compactIfNeeded();
                running = false;
                notifyListener();
                Crash.log(c, "scan: index pass done " + done + "/" + total + ", heap " + heap());
                if (!stop && !skipFaces) facesPass(c); // the faces come after the index, so the scan ends fast
            } catch (Throwable t) {
                error = "تعذر إكمال الفحص: " + t.getClass().getSimpleName();
            } finally {
                skipFaces = false;
                if (changed) records.compactIfNeeded();
                try { records.flush(); } catch (Throwable ignored) { }
                clearFlight(c);
                Crash.log(c, "scan: index pass over, " + records.size() + " photos indexed, "
                        + facesWithFaces() + " with faces read");
                running = false;
                busy = false;
                try { more = !stop && pendingWork(c, items); } catch (Throwable ignored) { more = false; }
                Crash.log(c, "scan: run finished" + (error == null ? "" : " with " + error)
                        + ", heap " + heap());
                notifyListener();
            }
            });
        } catch (Throwable t) {
            // The submission itself failed, so no worker ever owned this run: clearing these two is
            // provably safe and cannot overlap a live scan. A run that did start is never touched here.
            synchronized (Scanner.class) {
                running = false;
                busy = false;
            }
            skipFaces = false;
            try { if (run != null) run.shutdownNow(); } catch (Throwable ignored) { }
            Crash.log(context, "scan: the run could not be submitted, so its state was cleared", t);
            return false;
        }
        // The task is in, so a worker owns this run now. Anything that fails past this line must
        // never clear that ownership: it is reported and the run keeps going.
        try {
            run.shutdown(); // the thread ends when this run does, instead of one per slice
        } catch (Throwable t) {
            Crash.log(context, "scan: the executor could not be shut down, the run keeps going", t);
        }
        return true;
    }

    /** When a run last really started, so a watchdog can tell "slow" from "never began". */
    static volatile long lastStartAt;

    /** How much memory the app is holding, so a kill for memory can be told from a crash. */
    static String heap() {
        Runtime rt = Runtime.getRuntime();
        return ((rt.totalMemory() - rt.freeMemory()) / 1048576) + " used of "
                + (rt.maxMemory() / 1048576) + " MB";
    }

    private static synchronized void ensureLoaded(Context c) {
        if (loaded) return;
        records.open(c.getFilesDir());
        loaded = true;
        Crash.log(c, ScanIndex.LOADED + " — " + records.size() + " photos, heap " + heap());
    }

    /** Names of the person folders that contain this photo. */
    static List<String> namesIn(Context c, long id) {
        ensureLoaded(c);
        List<String> names = new ArrayList<>();
        List<Media> items = lastItems;
        if (items == null || items.isEmpty()) return names;
        for (Folder f : people(c, items))
            for (Media m : f.items) if (m.id == id) { names.add(f.name); break; }
        return names;
    }

    private static void notifyListener() {
        Runnable l = listener;
        if (l != null) l.run();
    }

    private static void initModels(Context c) {
        if (recognizer != null) return;
        try {
            if (!OpenCVLoader.initLocal()) throw new IllegalStateException();
            detector = FaceDetectorYN.create(asset(c, "detect.onnx"), "", new Size(320, 320), 0.9f, 0.3f, 100);
            recognizer = FaceRecognizerSF.create(asset(c, "recognize.onnx"), "");
            error = null;
        } catch (Throwable t) {
            detector = null;
            recognizer = null;
            error = "تعذر تشغيل الوجوه (" + t.getClass().getSimpleName() + "). المكرر والتالف شغالين، والأشخاص لأ.";
        }
    }

    private static String asset(Context c, String name) throws IOException {
        File f = new File(c.getFilesDir(), name);
        File temp = new File(c.getFilesDir(), name + ".tmp");
        long min = name.startsWith("detect") ? 100000L : 1000000L;
        // A stub or half-copied model from an older build would stay here forever otherwise.
        if (f.exists() && f.length() < min) f.delete();
        if (!f.exists()) {
            try (InputStream in = c.getAssets().open(name); OutputStream out = new FileOutputStream(temp)) {
                byte[] b = new byte[65536];
                for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            }
            if (!temp.renameTo(f)) throw new IOException(name);
            if (f.length() < min) throw new IOException(name + " " + f.length());
        }
        return f.getAbsolutePath();
    }

    /** Returns null when the file could not be checked, so it is retried next time. */
    private static Rec analyse(Context c, Media m) {
        Rec r = new Rec();
        r.size = m.size;
        r.modified = m.modified;
        if (m.video) return r;
        if (m.size == 0) { r.broken = true; return r; }
        Bitmap bitmap = decode(c, m, 640); // same size as before, so old and new fingerprints stay comparable
        if (bitmap == null) { r.broken = true; return r; }
        Mat gray = new Mat(), edges = new Mat();
        Mat rgba = new Mat(), bgr = new Mat();
        Bitmap argb = null;
        try {
            argb = bitmap.getConfig() == Bitmap.Config.ARGB_8888 ? bitmap : bitmap.copy(Bitmap.Config.ARGB_8888, false);
            Utils.bitmapToMat(argb, rgba);
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR);
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY);
            Imgproc.Laplacian(gray, edges, CvType.CV_64F);
            MatOfDouble mean = new MatOfDouble(), spread = new MatOfDouble();
            Core.meanStdDev(edges, mean, spread);
            double deviation = spread.get(0, 0)[0];
            // Only shake far beyond anything a normal handheld photo shows. A photo that cannot be
            // judged confidently stays out of the folder: a missed bad photo costs nothing.
            r.blurry = deviation * deviation < 6;
            r.sharp = (float) (deviation * deviation);
            r.banded = banded(gray);
            Mat small = new Mat();
            Imgproc.resize(gray, small, new Size(9, 8), 0, 0, Imgproc.INTER_AREA);
            byte[] cells = new byte[72];
            small.get(0, 0, cells);
            small.release();
            long bits = 0;
            for (int y = 0; y < 8; y++)
                for (int x = 0; x < 8; x++)
                    bits = (bits << 1) | ((cells[y * 9 + x] & 0xFF) > (cells[y * 9 + x + 1] & 0xFF) ? 1 : 0);
            r.dhash = bits;
            mean.release();
            spread.release();
            return r;
        } catch (Throwable t) {
            return r; // keep what was measured
        } finally {
            if (argb != null && argb != bitmap) argb.recycle();
            bitmap.recycle();
            rgba.release();
            bgr.release();
            gray.release();
            edges.release();
        }
    }

    /**
     * A torn file shows up as a dead flat band across the photo. To call it damage the band has to
     * be long, perfectly flat and at the very end of the range, and the rest of the photo has to
     * carry real detail. Anything short of that is a normal photo with a wall or a sky in it.
     */
    private static boolean banded(Mat gray) {
        int rows = gray.rows(), cols = gray.cols();
        if (rows < 80 || cols < 80) return false;
        byte[] line = new byte[cols];
        int detailed = 0, run = 0, longest = 0, counted = 0;
        for (int y = rows / 10; y < rows - rows / 10; y++) {
            gray.get(y, 0, line);
            int min = 255, max = 0;
            long sum = 0;
            for (int x = 0; x < cols; x++) {
                int v = line[x] & 0xFF;
                if (v < min) min = v;
                if (v > max) max = v;
                sum += v;
            }
            counted++;
            if (max - min > 30) detailed++;
            boolean dead = max - min <= 2;
            long mean = sum / Math.max(1, cols);
            if (dead && (mean <= 3 || mean >= 252)) {
                if (++run > longest) longest = run;
            } else {
                run = 0;
            }
        }
        if (counted <= 0) return false;
        return longest >= 12 && detailed * 100 / counted >= 50;
    }

    /** Null means the bytes could not be decoded at all, which is what "broken" means. */
    private static Bitmap decode(Context c, Media m, int max) {
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(), m.uri),
                    (decoder, info, source) -> {
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        decoder.setOnPartialImageListener(e -> false);
                        int big = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                        if (big > max) decoder.setTargetSize(
                                info.getSize().getWidth() * max / big, info.getSize().getHeight() * max / big);
                    });
        } catch (ImageDecoder.DecodeException e) {
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * The heavy half: faces, newest first, one photo at a time, resumable. Screenshots and
     * social-media saves are skipped because they never form a person folder anyway.
     */
    private static void facesPass(Context c) {
        List<Media> pending = new ArrayList<>();
        List<Media> all = lastItems;
        if (all == null) return;
        for (Media m : all) {
            if (m.video || m.size == 0 || fromApps(m)) continue;
            Rec r = records.get(m.id);
            if (r == null || r.broken || r.size != m.size || r.facesDone) continue;
            pending.add(m);
        }
        pending.sort((a, b) -> Long.compare(b.modified, a.modified));
        facesTotal = pending.size();
        facesDone = 0;
        if (pending.isEmpty() || stop) return;
        facesRunning = true;
        notifyListener();
        Crash.log(c, "scan: faces pass starting, " + pending.size() + " photos to read, heap " + heap());
        try {
            initModels(c);
            Crash.log(c, "scan: face models ready, heap " + heap());
            if (detector == null || recognizer == null) return;
            int fresh = 0;
            for (Media m : pending) {
                if (stop || pastDeadline()) break;
                Rec r = records.get(m.id);
                if (r == null || r.facesDone) continue;
                boolean ok;
                try { ok = readFaces(c, m, r); } catch (Throwable t) { ok = false; }
                // A photo that was read and simply has no faces is not looked at again; one that
                // failed is retried on the next run, so nobody silently drops out of a folder.
                r.facesDone = ok;
                try { records.putFaces(m.id, r.facesDone, r.faces); } catch (Throwable ignored) { }
                synchronized (Scanner.class) { facesDone++; facesDoneTotal++; }
                fresh++;
                save(c);
                if (fresh % 5 == 0) notifyListener();
            }
            records.compactIfNeeded();
            Crash.log(c, "scan: faces pass done " + facesDone + "/" + facesTotal + ", heap " + heap());
        } catch (Throwable t) {
            error = "تعذر التعرف على الوجوه: " + t.getClass().getSimpleName();
        } finally {
            facesRunning = false;
            notifyListener();
        }
    }

    private static boolean readFaces(Context c, Media m, Rec r) {
        Bitmap bitmap = decode(c, m, 1280);
        if (bitmap == null) return false;
        Mat rgba = new Mat(), bgr = new Mat(), found = new Mat();
        Bitmap argb = null;
        try {
            argb = bitmap.getConfig() == Bitmap.Config.ARGB_8888 ? bitmap : bitmap.copy(Bitmap.Config.ARGB_8888, false);
            Utils.bitmapToMat(argb, rgba);
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR);
            synchronized (MODEL) {
                detector.setInputSize(new Size(bgr.cols(), bgr.rows()));
                detector.detect(bgr, found);
                for (int i = 0; i < found.rows(); i++) {
                    float[] width = new float[1];
                    found.get(i, 2, width);
                    if (width[0] < 64) continue; // tiny faces group badly
                    Mat aligned = new Mat(), feature = new Mat();
                    Mat row = found.row(i);
                    recognizer.alignCrop(bgr, row, aligned);
                    row.release();
                    recognizer.feature(aligned, feature);
                    float[] v = new float[(int) feature.total()];
                    feature.get(0, 0, v);
                    normalise(v);
                    r.faces.add(v);
                    aligned.release();
                    feature.release();
                }
            }
        } finally {
            if (argb != null && argb != bitmap) argb.recycle();
            bitmap.recycle();
            rgba.release();
            bgr.release();
            found.release();
        }
        return true;
    }

    private static void normalise(float[] v) {
        double sum = 0;
        for (float x : v) sum += x * x;
        float length = (float) Math.sqrt(sum);
        if (length > 0) for (int i = 0; i < v.length; i++) v[i] /= length;
    }

    private static String hash(Context c, Media m) {
        try (InputStream in = c.getContentResolver().openInputStream(m.uri)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] b = new byte[65536];
            for (int n; (n = in.read(b)) > 0; ) digest.update(b, 0, n);
            return Base64.getEncoder().encodeToString(digest.digest());
        } catch (Throwable e) {
            return "";
        }
    }

    static Folder broken(List<Media> all) {
        Folder f = new Folder("broken", "الصور التالفة");
        for (Media m : all) {
            Rec r = records.get(m.id);
            if (r != null && r.broken) f.items.add(m);
        }
        return f;
    }

    /** Broken first, then torn, then soft: one folder for everything that looks wrong. */
    static Folder bad(List<Media> all) {
        Folder f = new Folder("bad", "صور تالفة أو مهزوزة");
        List<Media> torn = new ArrayList<>(), soft = new ArrayList<>();
        for (Media m : all) {
            Rec r = records.get(m.id);
            if (r == null) continue;
            if (r.broken) f.items.add(m);
            else if (r.banded) torn.add(m);
            else if (r.blurry) soft.add(m);
        }
        f.items.addAll(torn);
        f.items.addAll(soft);
        return f;
    }

    static Folder blurry(List<Media> all) {
        Folder f = new Folder("blurry", "قد تكون مهزوزة");
        for (Media m : all) {
            Rec r = records.get(m.id);
            if (r != null && r.blurry) f.items.add(m);
        }
        return f;
    }

    /** Bursts and near-identical shots; the sharpest of each group comes first. */
    static List<List<Media>> similar(List<Media> all) {
        List<Media> list = new ArrayList<>();
        for (Media m : all) {
            Rec r = records.get(m.id);
            if (!m.video && r != null && r.dhash != 0 && !r.broken && r.size == m.size) list.add(m);
        }
        list.sort((a, b) -> Long.compare(b.added, a.added));
        int[] parent = new int[list.size()];
        for (int i = 0; i < parent.length; i++) parent[i] = i;
        for (int i = 0; i < list.size(); i++) {
            Media a = list.get(i);
            long ha = records.dhash(a.id);
            for (int j = i + 1; j < list.size() && j <= i + 30; j++) {
                Media b = list.get(j);
                if (a.added - b.added > 600) break;
                if (a.bucketId != b.bucketId) continue;
                if (Long.bitCount(ha ^ records.dhash(b.id)) <= 6) {
                    int x = i, y = j;
                    while (parent[x] != x) x = parent[x];
                    while (parent[y] != y) y = parent[y];
                    if (x != y) parent[y] = x;
                }
            }
        }
        Map<Integer, List<Media>> groups = new LinkedHashMap<>();
        for (int i = 0; i < list.size(); i++) {
            int root = i;
            while (parent[root] != root) root = parent[root];
            groups.computeIfAbsent(root, k -> new ArrayList<>()).add(list.get(i));
        }
        List<List<Media>> out = new ArrayList<>();
        for (List<Media> g : groups.values()) {
            if (g.size() < 2) continue;
            g.sort((x, y) -> {
                int c = Float.compare(records.sharp(y.id), records.sharp(x.id));
                return c != 0 ? c : Long.compare(y.size, x.size);
            });
            out.add(g);
        }
        return out;
    }

    /**
     * Identical files, grouped from the index on disk instead of from a list of photos in memory.
     * Only the ids that share a hash are read back, which is a handful next to the whole library.
     */
    static List<List<Media>> duplicatesFromIndex(Context c) {
        ensureLoaded(c);
        Map<String, List<Long>> byHash = records.hashGroups();
        List<Long> photos = new ArrayList<>(), videos = new ArrayList<>();
        int wanted = 0;
        for (List<Long> group : byHash.values()) {
            if (group.size() < 2) continue;
            wanted += group.size();
            photos.addAll(group);
        }
        if (wanted == 0) return new ArrayList<>();
        Crash.log(c, "scan: the index holds " + byHash.size() + " hashes, " + wanted
                + " photos share one, so only those are read back");
        Map<Long, Media> rows = Media.rowsById(c, photos, videos);
        List<List<Media>> out = new ArrayList<>();
        for (List<Long> group : byHash.values()) {
            if (group.size() < 2) continue;
            List<Media> items = new ArrayList<>();
            for (Long id : group) {
                Media m = rows.get(id);
                if (m != null) items.add(m);
            }
            if (items.size() > 1) {
                items.sort((a, b) -> Long.compare(a.added, b.added));
                Collections.reverse(items);
                out.add(items);
            }
        }
        return out;
    }

    /**
     * The folders that need nothing but the flags the index already holds, built without ever
     * holding the library in memory: broken first, then torn, then soft.
     */
    static Folder badFromIndex(Context c) {
        ensureLoaded(c);
        Folder f = new Folder("bad", "صور تالفة أو مهزوزة");
        List<Long> ids = records.idsWithFlag(7);
        if (ids.isEmpty()) return f;
        Crash.log(c, "scan: " + ids.size() + " photos carry a bad flag in the index");
        Map<Long, Media> rows = Media.rowsById(c, ids, new ArrayList<Long>());
        List<Media> broken = new ArrayList<>(), torn = new ArrayList<>(), soft = new ArrayList<>();
        for (Long id : ids) {
            Media m = rows.get(id);
            if (m == null) continue;
            Rec r = records.get(id);
            if (r == null) continue;
            if (r.broken) broken.add(m);
            else if (r.banded) torn.add(m);
            else if (r.blurry) soft.add(m);
        }
        f.items.addAll(broken);
        f.items.addAll(torn);
        f.items.addAll(soft);
        return f;
    }

    /** The person folders, built from the faces the index already holds. */
    static List<Folder> peopleFromIndex(Context c) {
        ensureLoaded(c);
        List<Long> ids = records.idsWithFaces();
        if (ids.isEmpty()) return new ArrayList<>();
        Crash.log(c, "scan: " + ids.size() + " photos carry a face in the index");
        Map<Long, Media> rows = Media.rowsById(c, ids, new ArrayList<Long>());
        List<Media> items = new ArrayList<>();
        for (Long id : ids) {
            Media m = rows.get(id);
            if (m != null) items.add(m);
        }
        if (items.isEmpty()) return new ArrayList<>();
        return people(c, items);
    }

    /** Groups of identical files; the first (oldest) of each group is the one kept. */
    static List<List<Media>> duplicates(List<Media> all) {
        Map<String, List<Media>> map = new LinkedHashMap<>();
        for (Media m : all) {
            Rec r = records.get(m.id);
            if (r != null && r.size == m.size && r.modified == m.modified && !r.hash.isEmpty())
                map.computeIfAbsent(r.hash, k -> new ArrayList<>()).add(m);
        }
        List<List<Media>> out = new ArrayList<>();
        for (List<Media> g : map.values())
            if (g.size() > 1) { Collections.reverse(g); out.add(g); }
        return out;
    }

    /** Screenshots and social-media saves are mostly posts, not the owner's own photos. */
    private static boolean fromApps(Media m) {
        String where = (m.path + " " + m.bucket).toLowerCase(Locale.ROOT);
        for (String word : new String[]{"pictures/people/", "screenshot", "screen shot", "screenrecord", "facebook", "messenger",
                "instagram", "tiktok", "snapchat", "twitter", "pinterest", "لقطات"})
            if (where.contains(word)) return true;
        return false;
    }

    /** One folder per person: each face joins the closest group, or starts a new one. */
    static List<Folder> people(Context c, List<Media> all) {
        final class Person {
            final float[] sum = new float[128], centre = new float[128];
            final LinkedHashSet<Media> photos = new LinkedHashSet<>();
            long anchor;
        }
        List<Person> people = new ArrayList<>();
        List<Media> order = new ArrayList<>(all);
        // A fixed order: the grid's sort must never change who ends up grouped with whom.
        order.sort((a, b) -> {
            int cmp = Long.compare(a.added, b.added);
            return cmp != 0 ? cmp : Long.compare(a.id, b.id);
        });
        for (Media m : order) {
            Rec r = records.get(m.id);
            if (r == null || fromApps(m)) continue;
            for (float[] face : records.facesOf(m.id)) {
                if (face.length != 128) continue;
                Person best = null;
                float score = 0.48f; // higher = stricter matching
                for (Person p : people) {
                    float s = 0;
                    for (int k = 0; k < 128; k++) s += p.centre[k] * face[k];
                    if (s > score) { score = s; best = p; }
                }
                if (best == null) { best = new Person(); best.anchor = m.id; people.add(best); }
                for (int k = 0; k < 128; k++) best.centre[k] = best.sum[k] += face[k];
                normalise(best.centre);
                best.photos.add(m);
            }
        }
        people.removeIf(p -> p.photos.size() < 2);
        people.sort((a, b) -> b.photos.size() - a.photos.size());
        SharedPreferences names = c.getSharedPreferences("names", Context.MODE_PRIVATE);
        List<Folder> out = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        Set<String> excluded = c.getSharedPreferences("excluded", Context.MODE_PRIVATE)
                .getStringSet("set", new HashSet<String>());
        SharedPreferences auto = c.getSharedPreferences("auto", Context.MODE_PRIVATE);
        SharedPreferences.Editor autoEdit = auto.edit();
        int counter = auto.getInt("next", 1);
        for (Person p : people) {
            String key = "p" + p.anchor;
            while (!keys.add(key)) key += "_"; // two faces first seen in the same photo
            final String groupKey = key;
            p.photos.removeIf(m -> excluded.contains(groupKey + ":" + m.id)); // "not him"
            if (p.photos.isEmpty()) continue;
            String name = names.getString(key, "");
            if (name.isEmpty()) {
                // A number is given once and kept, so "شخص 7" is the same person in every scan.
                int own = auto.getInt(key, 0);
                if (own == 0) { own = counter++; autoEdit.putInt(key, own); }
                name = "شخص " + own;
            }
            boolean named = !names.getString(key, "").isEmpty();
            Folder f = new Folder(key, name);
            f.items.addAll(p.photos);
            Collections.reverse(f.items);
            Folder same = null; // folders given the same name are merged
            if (named) for (Folder o : out) if (o.name.equals(name)) same = o;
            if (same == null) { out.add(f); continue; }
            same.keys.add(key);
            LinkedHashSet<Media> union = new LinkedHashSet<>(same.items);
            union.addAll(f.items);
            same.items.clear();
            same.items.addAll(union);
            same.items.sort((x, y) -> Long.compare(y.modified, x.modified));
        }
        autoEdit.putInt("next", counter).apply();
        return out;
    }

    /** One short append per photo already happened; this only folds the log in when it grows big. */
    private static void save(Context c) {
        try { records.compactIfNeeded(); } catch (Throwable ignored) { }
    }

    // ======================= the index on disk =======================

static final class ScanIndex {
    private static final int PHOTO_MAGIC = 0x494E4458;   // INDX
    private static final int FACE_MAGIC = 0x46414345;    // FACE
    private static final int MAX_RECORD = 1 << 20;

    private static final String BASE = "index.base";
    private static final String LOG = "index.log";
    private static final String FACES = "faces.log";
    /** Written to the crash log when the index is up, so the shipped build can be told apart. */
    static final String LOADED = "index: the disk index is in memory";

    // ---- the compact table: one slot per photo, primitives only
    private long[] ids = new long[1024];
    private long[] sizes = new long[1024];
    private long[] modifieds = new long[1024];
    private long[] dhshs = new long[1024];
    private float[] sharps = new float[1024];
    private byte[] flags = new byte[1024];       // 1 broken, 2 blurry, 4 banded, 8 facesDone
    private long[] hashes = new long[1024];      // first 8 bytes of the file hash, enough to compare
    private int count;
    private boolean sorted = true;

    /** Only the photos that really carry a face keep a list, so the rest cost nothing. */
    private final Map<Long, List<float[]>> faces = new HashMap<>();

    private final File dir;
    private int logRecords;
    private DataOutputStream logOut;
    private DataOutputStream faceOut;

    ScanIndex(File dir) { this.dir = dir; }

    int size() { return count; }
    int facesWithFaces() { return faces.size(); }
    int logRecords() { return logRecords; }
    long heapBytes() {
        return (long) count * (8 * 5 + 4 + 1) + faces.size() * 260L;
    }

    /** Reads the base and then the log over it, keeping primitives and dropping every object. */
    synchronized void load() {
        flush();
        count = 0;
        sorted = true;
        faces.clear();
        readFile(new File(dir, BASE), false);
        logRecords = 0;
        readFile(new File(dir, LOG), true);
        readFile(new File(dir, FACES), true);
        sortIfNeeded();
    }

    /** True when this photo is already read and unchanged, so the scan can skip it. */
    synchronized boolean fresh(long id, long size, long modified) {
        int at = find(id);
        if (at < 0) return false;
        return sizes[at] == size && modifieds[at] == modified;
    }

    synchronized boolean has(long id) { return find(id) >= 0; }

    synchronized long sizeOf(long id) {
        int at = find(id);
        return at < 0 ? -1 : sizes[at];
    }

    synchronized long dhashOf(long id) {
        int at = find(id);
        return at < 0 ? 0 : dhshs[at];
    }

    synchronized float sharpOf(long id) {
        int at = find(id);
        return at < 0 ? 0f : sharps[at];
    }

    synchronized boolean flagged(long id, int flag) {
        int at = find(id);
        return at >= 0 && (flags[at] & flag) != 0;
    }

    synchronized boolean facesDone(long id) {
        int at = find(id);
        return at >= 0 && (flags[at] & 8) != 0;
    }

    synchronized List<float[]> facesOf(long id) { return faces.get(id); }

    /** The faces of one photo, as a copy, so a caller can never write through to the index. */
    synchronized List<float[]> faceList(long id) {
        List<float[]> kept = faces.get(id);
        return kept == null ? new ArrayList<float[]>() : new ArrayList<>(kept);
    }

    synchronized void putFaces(long id, boolean done, List<float[]> list) {
        if (list != null && !list.isEmpty()) faces.put(id, new ArrayList<>(list));
        int at = find(id);
        if (at >= 0 && done) flags[at] |= 8;
        appendFaceFile(id, done, list);
    }

    /**
     * One row as the scanner wants it: a fresh object, so two workers can never share one.
     * The faces stay behind and are asked for only when a face is actually compared.
     */
    synchronized Rec get(long id) {
        int at = find(id);
        if (at < 0) return null;
        Rec r = new Rec();
        r.size = sizes[at];
        r.modified = modifieds[at];
        r.broken = (flags[at] & 1) != 0;
        r.blurry = (flags[at] & 2) != 0;
        r.banded = (flags[at] & 4) != 0;
        r.facesDone = (flags[at] & 8) != 0;
        r.dhash = dhshs[at];
        r.sharp = sharps[at];
        r.hash = hashes[at] == 0 ? "" : hashString(hashes[at]);
        return r;
    }

    /**
     * Writes one row: the numbers in the table, the record in the log. Never an object per photo.
     * resetFaces is set when the file itself changed, so the faces read from the old bytes go.
     */
    synchronized void put(long id, Rec r, boolean resetFaces) {
        int at = find(id);
        boolean hadFaces = at >= 0 && (flags[at] & 8) != 0;
        put(id, r.size, r.modified, r.broken, r.blurry, r.banded, r.dhash, r.sharp, r.hash);
        if (resetFaces && hadFaces) {
            at = find(id);
            if (at >= 0) flags[at] = (byte) (flags[at] & ~8);
            faces.remove(id);
            appendFaceFile(id, false, null);
        }
    }

    /** Adds or replaces one photo, in memory and on the log, without ever growing an object per row. */
    synchronized void put(long id, long size, long modified, boolean broken, boolean blurry,
                          boolean banded, long dhash, float sharp, String hash) {
        int at = find(id);
        if (at >= 0) {
            sizes[at] = size;
            modifieds[at] = size == 0 ? modified : modified;
            dhshs[at] = dhash;
            sharps[at] = sharp;
            hashes[at] = hashOf(hash);
            flags[at] = (byte) ((broken ? 1 : 0) | (blurry ? 2 : 0) | (banded ? 4 : 0)
                    | (flags[at] & 8));
        } else {
            if (count == ids.length) grow();
            ids[count] = id;
            sizes[count] = size;
            modifieds[count] = modified;
            dhshs[count] = dhash;
            sharps[count] = sharp;
            hashes[count] = hashOf(hash);
            flags[count] = (byte) ((broken ? 1 : 0) | (blurry ? 2 : 0) | (banded ? 4 : 0));
            // a scan writes in id order most of the time, so the table stays sorted without a sort
            if (count > 0 && id <= ids[count - 1]) sorted = false;
            count++;
        }
        appendPhotoFile(id, size, modified, broken, blurry, banded, dhash, sharp, hash);
        logRecords++;
    }

    private static long hashOf(String hash) {
        if (hash == null || hash.length() < 16) return 0;
        long v = 0;
        for (int i = 0; i < 16; i++) v = (v << 4) | Character.digit(hash.charAt(i), 16);
        return v;
    }

    private void grow() {
        int next = Math.max(1024, ids.length + (ids.length >> 1));
        ids = Arrays.copyOf(ids, next);
        sizes = Arrays.copyOf(sizes, next);
        modifieds = Arrays.copyOf(modifieds, next);
        dhshs = Arrays.copyOf(dhshs, next);
        sharps = Arrays.copyOf(sharps, next);
        flags = Arrays.copyOf(flags, next);
        hashes = Arrays.copyOf(hashes, next);
    }

    private void sortIfNeeded() {
        if (sorted) return;
        Integer[] order = new Integer[count];
        for (int i = 0; i < count; i++) order[i] = i;
        final long[] key = Arrays.copyOf(ids, count);
        Arrays.sort(order, (a, b) -> Long.compare(key[a], key[b]));
        long[] nIds = new long[count], nSizes = new long[count], nMod = new long[count],
                nHash = new long[count], nDh = new long[count];
        float[] nSharp = new float[count];
        byte[] nFlags = new byte[count];
        for (int i = 0; i < count; i++) {
            int from = order[i];
            nIds[i] = ids[from];
            nSizes[i] = sizes[from];
            nMod[i] = modifieds[from];
            nDh[i] = dhshs[from];
            nSharp[i] = sharps[from];
            nFlags[i] = flags[from];
            nHash[i] = hashes[from];
        }
        ids = nIds; sizes = nSizes; modifieds = nMod; dhshs = nDh; sharps = nSharp;
        flags = nFlags; hashes = nHash;
        sorted = true;
    }

    private int find(long id) {
        if (!sorted) sortIfNeeded();
        int lo = 0, hi = count - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            long v = ids[mid];
            if (v == id) return mid;
            if (v < id) lo = mid + 1; else hi = mid - 1;
        }
        return -1;
    }

    // ------------------------------------------------------------------ files

    private void appendPhotoFile(long id, long size, long modified, boolean broken, boolean blurry,
                                 boolean banded, long dhash, float sharp, String hash) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(PHOTO_MAGIC);
            out.writeLong(id);
            out.writeLong(size);
            out.writeLong(modified);
            out.writeByte((broken ? 1 : 0) | (blurry ? 2 : 0) | (banded ? 4 : 0));
            out.writeLong(dhash);
            out.writeFloat(sharp);
            out.writeUTF(hash == null ? "" : hash);
            out.flush();
            writeLog(bytes.toByteArray());
        } catch (IOException ignored) { }
    }

    private void appendFaceFile(long id, boolean done, List<float[]> list) {
        try {
            int n = list == null ? 0 : list.size();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(64 + n * 520);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(FACE_MAGIC);
            out.writeLong(id);
            out.writeBoolean(done);
            out.writeInt(n);
            for (int i = 0; i < n; i++) {
                float[] face = list.get(i);
                out.writeInt(face.length);
                for (float v : face) out.writeFloat(v);
            }
            out.flush();
            writeFaceLog(bytes.toByteArray());
        } catch (IOException ignored) { }
    }

    private DataOutputStream stream(File file) throws IOException {
        return new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file, true), 1 << 16));
    }

    private void writeLog(byte[] payload) throws IOException {
        if (logOut == null) logOut = stream(new File(dir, LOG));
        logOut.writeInt(payload.length);
        logOut.write(payload);
    }

    private void writeFaceLog(byte[] payload) throws IOException {
        if (faceOut == null) faceOut = stream(new File(dir, FACES));
        faceOut.writeInt(payload.length);
        faceOut.write(payload);
    }

    /** Pushes what is still buffered to disk; called before a load, a compact or a stop. */
    synchronized void flush() {
        try { if (logOut != null) { logOut.flush(); logOut.close(); logOut = null; } } catch (IOException ignored) { }
        try { if (faceOut != null) { faceOut.flush(); faceOut.close(); faceOut = null; } } catch (IOException ignored) { }
    }

    private void readFile(File file, boolean log) {
        if (!file.exists()) return;
        DataInputStream in = null;
        try {
            in = new DataInputStream(new FileInputStream(file));
            while (true) {
                int length;
                try { length = in.readInt(); } catch (IOException end) { return; }
                if (length <= 0 || length > MAX_RECORD) return;
                byte[] payload = new byte[length];
                int got = 0;
                while (got < length) {
                    int n = in.read(payload, got, length - got);
                    if (n <= 0) return;
                    got += n;
                }
                decode(payload);
            }
        } catch (IOException ignored) {
        } finally {
            if (in != null) { try { in.close(); } catch (IOException ignored) { } }
        }
    }

    private void decode(byte[] payload) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
            int magic = in.readInt();
            if (magic == PHOTO_MAGIC) {
                long id = in.readLong();
                long size = in.readLong();
                long modified = in.readLong();
                int f = in.readByte();
                long dhash = in.readLong();
                float sharp = in.readFloat();
                String hash = in.readUTF();
                int at = find(id);
                if (at >= 0) {
                    sizes[at] = size;
                    modifieds[at] = modified;
                    dhshs[at] = dhash;
                    sharps[at] = sharp;
                    hashes[at] = hashOf(hash);
                    flags[at] = (byte) ((f & 7) | (flags[at] & 8));
                } else {
                    if (count == ids.length) grow();
                    ids[count] = id;
                    sizes[count] = size;
                    modifieds[count] = modified;
                    dhshs[count] = dhash;
                    sharps[count] = sharp;
                    hashes[count] = hashOf(hash);
                    flags[count] = (byte) (f & 7);
                    if (count > 0 && id <= ids[count - 1]) sorted = false;
                    count++;
                }
            } else if (magic == FACE_MAGIC) {
                long id = in.readLong();
                boolean done = in.readBoolean();
                int n = in.readInt();
                List<float[]> list = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    int len = in.readInt();
                    float[] face = new float[len];
                    for (int j = 0; j < len; j++) face[j] = in.readFloat();
                    list.add(face);
                }
                // The last face record for a photo wins, so a photo read again with no face now
                // must not keep the old one, nor its "done" mark.
                if (!list.isEmpty()) faces.put(id, list); else faces.remove(id);
                int at = find(id);
                if (at >= 0) {
                    if (done) flags[at] |= 8; else flags[at] &= ~8;
                }
            }
        } catch (IOException ignored) { }
    }

    /** The ids whose flags carry any of these bits. Ids only, no objects. */
    synchronized List<Long> idsWithFlag(int mask) {
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < count; i++) if ((flags[i] & mask) != 0) out.add(ids[i]);
        return out;
    }

    /** The photos whose faces were read, so the person folders can be built without the library. */
    synchronized List<Long> idsWithFaces() {
        List<Long> out = new ArrayList<>(faces.size());
        for (Long id : faces.keySet()) out.add(id);
        return out;
    }

    /** Every photo that carries a hash, grouped by that hash. Ids only, no objects. */
    synchronized Map<String, List<Long>> hashGroups() {
        Map<String, List<Long>> out = new HashMap<>();
        for (int i = 0; i < count; i++) {
            if (hashes[i] == 0) continue;
            String key = hashString(hashes[i]);
            List<Long> group = out.get(key);
            if (group == null) { group = new ArrayList<>(); out.put(key, group); }
            group.add(ids[i]);
        }
        return out;
    }

    /** Folds the log into the base once it gets long, so loading stays quick. */
    synchronized void compactIfNeeded(int limit) {
        // Folding after a fixed count would rewrite half a million rows over and over; tying the
        // gate to the table size keeps the whole scan linear instead.
        if (logRecords < Math.max(limit, count >> 1)) return;
        flush();
        File base = new File(dir, BASE);
        File log = new File(dir, LOG);
        File temp = new File(dir, BASE + ".tmp");
        DataOutputStream out = null;
        try {
            out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(temp), 1 << 16));
            for (int i = 0; i < count; i++) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
                DataOutputStream one = new DataOutputStream(bytes);
                one.writeInt(PHOTO_MAGIC);
                one.writeLong(ids[i]);
                one.writeLong(sizes[i]);
                one.writeLong(modifieds[i]);
                one.writeByte(flags[i] & 7);
                one.writeLong(dhshs[i]);
                one.writeFloat(sharps[i]);
                one.writeUTF(hashString(hashes[i]));
                one.flush();
                byte[] payload = bytes.toByteArray();
                out.writeInt(payload.length);
                out.write(payload);
            }
            out.flush();
            out.close();
            out = null;
            if (!temp.renameTo(base)) {
                // a straight replace when rename is refused
                java.io.FileInputStream in = new java.io.FileInputStream(temp);
                FileOutputStream raw = new FileOutputStream(base);
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) raw.write(buf, 0, n);
                in.close();
                raw.close();
                temp.delete();
            }
            log.delete();
            logRecords = 0;
        } catch (IOException ignored) {
        } finally {
            if (out != null) { try { out.close(); } catch (IOException ignored) { } }
        }
    }

    private static String hashString(long v) {
        StringBuilder b = new StringBuilder(16);
        for (int i = 15; i >= 0; i--) b.append(Character.forDigit((int) ((v >>> (i * 4)) & 0xF), 16));
        return b.toString();
    }
}
}
