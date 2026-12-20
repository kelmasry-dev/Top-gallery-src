package com.khaled.gallery;

import android.content.ContentResolver;
import android.os.Looper;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.LinkedHashSet;

final class Media {
    final long id, bucketId, size, modified, added, taken, key;

    final boolean video, favorite;
    final String bucket, path;
    final Uri uri;

    private static final String[] COLUMNS = {"_id", "bucket_id", "bucket_display_name", "is_favorite",
            "_size", "date_modified", "date_added", "relative_path", "datetaken"};

    /** Older callers that do not carry a capture date: ordered by the moment the item was added. */
    Media(long id, boolean video, long bucketId, String bucket, boolean favorite, long size,
          long modified, long added, String path) {
        this(id, video, bucketId, bucket, favorite, size, modified, added, path, 0L);
    }

    Media(long id, boolean video, long bucketId, String bucket, boolean favorite, long size,
          long modified, long added, String path, long taken) {
        this.taken = taken;
        this.key = taken > 0 ? taken : added * 1000L;
        this.size = size;
        this.modified = modified;
        this.added = added;
        this.id = id;
        this.video = video;
        this.bucketId = bucketId;
        this.bucket = bucket;
        this.favorite = favorite;
        this.path = path == null ? "" : path;
        Uri base = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                         : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        uri = ContentUris.withAppendedId(base, id);
    }

    /** Newest first by the moment the photo was taken, falling back to the moment it was added. */
    static final String ORDER = "COALESCE(NULLIF(datetaken,0), date_added*1000)";

    /** -1 not asked yet, 0 the device takes the capture-date expression, 1 it does not. */
    private static volatile int orderMode = -1;

    /** Ask the provider once whether it accepts the capture-date expression; if not, keep the old order. */
    private static int orderMode(Context c) {
        if (orderMode >= 0) return orderMode;
        int mode = 1;
        Cursor q = null;
        try {
            Bundle a = new Bundle();
            a.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, ORDER + " > 0");
            a.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, ORDER + " DESC");
            a.putInt(ContentResolver.QUERY_ARG_LIMIT, 1);
            q = c.getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{"_id"}, a, null);
            if (q != null) mode = 0;
        } catch (Throwable ignored) {
            mode = 1;
        } finally {
            if (q != null) q.close();
        }
        orderMode = mode;
        return mode;
    }

    private static String orderBy(Context c) { return orderMode(c) == 0 ? ORDER : "date_added"; }
    /** One page of results, plus where the next page starts. */
    static final class Page {
        final List<Media> items;
        final long added, id;
        final boolean full;
        Page(List<Media> items, long added, long id, boolean full) {
            this.items = items;
            this.added = added;
            this.id = id;
            this.full = full;
        }
    }

    /** The next page of photos, newest first. afterId below zero starts from the newest. */
    static Page images(Context c, long bucketId, boolean favorites, long afterAdded, long afterId, int limit) {
        return page(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, bucketId, favorites,
                afterAdded, afterId, limit);
    }

    /** The next page of videos, newest first. */
    static Page videos(Context c, long bucketId, boolean favorites, long afterAdded, long afterId, int limit) {
        return page(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, bucketId, favorites,
                afterAdded, afterId, limit);
    }

    /**
     * Pages by key instead of by offset: each page is an index range starting after the last row,
     * so page 500 costs the same as page 1 and the table is never sorted as a whole.
     */
    private static Page page(Context c, Uri base, boolean video, long bucketId, boolean favorites,
                             long afterAdded, long afterId, int limit) {
        try {
            return page(c, base, video, bucketId, favorites, afterAdded, afterId, limit, orderMode(c) == 0);
        } catch (Throwable t) {
            // This device refuses the capture-date order: remember that and go back to the old one.
            if (orderMode(c) != 0) return new Page(new ArrayList<Media>(), afterAdded, afterId, false);
            orderMode = 1;
            try {
                return page(c, base, video, bucketId, favorites, afterAdded, afterId, limit, false);
            } catch (Throwable again) {
                return new Page(new ArrayList<Media>(), afterAdded, afterId, false);
            }
        }
    }

    private static Page page(Context c, Uri base, boolean video, long bucketId, boolean favorites,
                             long afterAdded, long afterId, int limit, boolean capture) {
        List<Media> out = new ArrayList<>();
        StringBuilder selection = new StringBuilder("_id > 0");
        List<String> args = new ArrayList<>();
        if (favorites) selection.append(" AND is_favorite = 1");
        if (bucketId >= 0) {
            selection.append(" AND bucket_id = ?");
            args.add(String.valueOf(bucketId));
        }
        if (afterId >= 0) {
            final String k = capture ? ORDER : "date_added";
            selection.append(" AND (" + k + " < ? OR (" + k + " = ? AND _id < ?))");
            args.add(String.valueOf(afterAdded));
            args.add(String.valueOf(afterAdded));
            args.add(String.valueOf(afterId));
        }
        Cursor q = null;
        try {
            Bundle a = new Bundle();
            a.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection.toString());
            a.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args.toArray(new String[0]));
            a.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                    (capture ? ORDER : "date_added") + " DESC, _id DESC");
            a.putInt(ContentResolver.QUERY_ARG_LIMIT, limit);
            q = noTrash(c, base, COLUMNS, a);
            if (q == null) return new Page(out, afterAdded, afterId, false);
            while (q.moveToNext()) out.add(row(q, video));
        } finally {
            if (q != null) q.close();
        }
        Media last = out.isEmpty() ? null : out.get(out.size() - 1);
        return new Page(out, last == null ? afterAdded : (capture ? last.key : last.added),
                last == null ? afterId : last.id, out.size() >= limit);
    }

    /** Everything in one album. Used by the scan, which needs the whole album. */
    /**
     * The ids of one album, and nothing else. A scan walks an album a slice at a time, so it needs
     * the ids long before it needs the rows: keeping the whole album as objects is what it avoids.
     */
    /** How many ids the album walk has read so far, so the screen can say what it is doing. */
    static volatile int idsRead;
    /** Whether an album's ids are being read right now. */
    static volatile boolean idsReading;

    static List<long[]> bucketIds(Context c, long bucketId) {
        warnIfMain(c, "reading one album's ids");
        final long t0 = System.currentTimeMillis();
        List<long[]> out = new ArrayList<>();
        idsRead = 0;
        idsReading = true;
        try {
            for (Uri base : new Uri[]{MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI}) {
                boolean video = base.equals(MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
                Cursor q = null;
                try {
                    // No sort order on purpose. A scan walks these ids in whatever order the provider
                    // hands them over, and asking MediaStore to sort half a million rows by date is
                    // the one part of this that can sit there for minutes on a big album.
                    q = c.getContentResolver().query(base, new String[]{"_id"}, "bucket_id = ?",
                            new String[]{String.valueOf(bucketId)}, null);
                    if (q != null) while (q.moveToNext()) {
                        out.add(new long[]{q.getLong(0), video ? 1 : 0});
                        idsRead++;
                    }
                } catch (Throwable t) {
                    Crash.log(c, "media: the ids of one album failed", t);
                } finally {
                    if (q != null) q.close();
                }
            }
        } finally {
            idsReading = false;
        }
        Crash.log(c, "media: album " + bucketId + " gave " + out.size() + " ids in "
                + (System.currentTimeMillis() - t0) + " ms");
        return out;
    }

    static List<Media> bucketAll(Context c, long bucketId) {
        warnIfMain(c, "reading one album");
        List<Media> out = new ArrayList<>();
        every(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, bucketId, out);
        every(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, bucketId, out);
        out.sort((a, b) -> Long.compare(b.key, a.key));
        return out;
    }

    private static void every(Context c, Uri base, boolean video, long bucketId, List<Media> out) {
        Cursor q = null;
        try {
            Bundle a = new Bundle();
            a.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "bucket_id = ?");
            a.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{String.valueOf(bucketId)});
            a.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, orderBy(c) + " DESC");
            q = noTrash(c, base, COLUMNS, a);
            if (q == null) return;
            while (q.moveToNext()) out.add(row(q, video));
        } finally {
            if (q != null) q.close();
        }
    }

    /** Every album name, without counting or loading anything: the system groups the rows for us. */
    /**
     * A media query on the main thread is an ANR in the making. It writes a line naming itself, so
     * the next freeze is answered from the log instead of guessed at.
     */
    private static void warnIfMain(Context c, String what) {
        try {
            if (Looper.myLooper() == Looper.getMainLooper())
                Crash.log(c, "media: " + what + " ran on the main thread — this is what freezes the app");
        } catch (Throwable ignored) { }
    }

    static List<Folder> albums(Context c) {
        warnIfMain(c, "the album list");
        Map<Long, Folder> map = new LinkedHashMap<>();
        collect(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, map);
        collect(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, map);
        List<Folder> out = new ArrayList<>(map.values());
        Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
        return out;
    }

    private static void collect(Context c, Uri base, Map<Long, Folder> map) {
        Cursor q = null;
        try {
            Bundle a = new Bundle();
            a.putString(ContentResolver.QUERY_ARG_SQL_GROUP_BY, "bucket_id");
            q = c.getContentResolver().query(base, new String[]{"bucket_id", "bucket_display_name"}, a, null);
            if (q == null) return;
            while (q.moveToNext()) put(map, q.getLong(0), q.getString(1));
        } catch (Throwable grouped) {
            if (q != null) { q.close(); q = null; }
            try {
                q = c.getContentResolver().query(base, new String[]{"bucket_id", "bucket_display_name"},
                        null, null, null);
                if (q == null) return;
                while (q.moveToNext()) put(map, q.getLong(0), q.getString(1));
            } catch (Throwable failed) { throw new IllegalStateException(failed); }
        } finally {
            if (q != null) q.close();
        }
    }

    private static void put(Map<Long, Folder> map, long bucketId, String name) {
        if (map.containsKey(bucketId)) return;
        map.put(bucketId, new Folder("a" + bucketId, name == null ? "الذاكرة" : name));
    }

    /** How many items one album holds. Asked only for the albums on screen. */
    static int albumCount(Context c, long bucketId) {
        warnIfMain(c, "counting one album");
        final int photos = count(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, bucketId);
        final int videos = count(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, bucketId);
        if (photos > 0 || videos > 0) return photos + videos;
        if (photos < 0 || videos < 0) return -1;
        // Both aggregates answered zero. A provider can answer 0, or return no row at all, for an
        // album whose rows the grid shows perfectly well; a false zero made the album look empty
        // and stopped the scan before it read a single photo. One bounded row check, with the
        // grid's own query, says which of the two it is.
        if (hasItems(c, bucketId)) {
            Crash.log(c, "media: the count said 0 for an album that has rows, so it stays unknown");
            return -1;
        }
        return 0;
    }

    /**
     * Whether one album still has a row to read. Bounded on purpose: the same plain _id query the
     * album grid runs, stopped at its first row, so a wrong count never costs a second full pass.
     */
    static boolean hasItems(Context c, long bucketId) {
        for (Uri base : new Uri[]{MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI}) {
            Cursor q = null;
            try {
                q = c.getContentResolver().query(base, new String[]{"_id"}, "bucket_id = ?",
                        new String[]{String.valueOf(bucketId)}, orderBy(c) + " DESC");
                if (q != null && q.moveToFirst()) return true;
            } catch (Throwable t) {
                Crash.log(c, "media: checking one album failed", t);
            } finally {
                if (q != null) q.close();
            }
        }
        return false;
    }

    private static int count(Context c, Uri base, long bucketId) {
        Cursor q = null;
        try {
            q = c.getContentResolver().query(base, new String[]{"COUNT(*)"}, "bucket_id = ?",
                    new String[]{String.valueOf(bucketId)}, null);
            if (q == null || !q.moveToFirst()) return -1;   // no answer, not an empty album
            return q.getInt(0);
        } catch (Throwable t) {
            Crash.log(c, "media: counting one album failed", t);
            return -1;
        } finally {
            if (q != null) q.close();
        }
    }

    /** The newest item of an album, used as its cover. Asked only for the albums on screen. */
    static Media albumCover(Context c, long bucketId) {
        Media cover = newest(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, bucketId);
        return cover != null ? cover : newest(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, bucketId);
    }

    private static Media newest(Context c, Uri base, boolean video, long bucketId) {
        Cursor q = null;
        try {
            Bundle a = new Bundle();
            a.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "bucket_id = ?");
            a.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{String.valueOf(bucketId)});
            a.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, orderBy(c) + " DESC");
            a.putInt(ContentResolver.QUERY_ARG_LIMIT, 1);
            q = c.getContentResolver().query(base, COLUMNS, a, null);
            if (q != null && q.moveToNext()) return row(q, video);
        } catch (Throwable ignored) {
        } finally {
            if (q != null) q.close();
        }
        return null;
    }

    /** The folder an album lives in, so moving a photo there keeps it beside its neighbours. */
    static String albumPath(Context c, long bucketId) {
        String path = pathOf(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, bucketId);
        return path != null ? path : pathOf(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, bucketId);
    }

    private static String pathOf(Context c, Uri base, long bucketId) {
        Cursor q = null;
        try {
            Bundle a = new Bundle();
            a.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "bucket_id = ?");
            a.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{String.valueOf(bucketId)});
            a.putInt(ContentResolver.QUERY_ARG_LIMIT, 1);
            q = c.getContentResolver().query(base, new String[]{"relative_path"}, a, null);
            if (q != null && q.moveToNext()) return q.getString(0);
        } catch (Throwable ignored) {
        } finally {
            if (q != null) q.close();
        }
        return null;
    }

    /** The date column to sort and filter by, in milliseconds, whatever the device accepts. */
    private static String keyExpr(Context c) { return orderMode(c) == 0 ? ORDER : "date_added*1000"; }

    /** The largest items in the library, biggest first. One page per type, then merged. */
    static List<Media> biggest(Context c, int limit) {
        List<Media> out = new ArrayList<>();
        big(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, limit, out);
        big(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, limit, out);
        out.sort((a, b) -> Long.compare(b.size, a.size));
        if (out.size() > limit) return new ArrayList<>(out.subList(0, limit));
        return out;
    }

    private static void big(Context c, Uri base, boolean video, int limit, List<Media> out) {
        Cursor q = null;
        try {
            Bundle a = new Bundle();
            a.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "_size DESC");
            a.putInt(ContentResolver.QUERY_ARG_LIMIT, limit);
            q = noTrash(c, base, COLUMNS, a);
            if (q == null) return;
            while (q.moveToNext()) out.add(row(q, video));
        } finally {
            if (q != null) q.close();
        }
    }

    /** Everything taken between two instants, newest first. */
    /**
     * Every item with a date, newest first: id, the moment in ms, and whether it is a video. Read once
     * and kept for the session, so a month picker or a date search never waits on the library again.
     */
    // three primitive arrays instead of an object per photo: 530k items cost about 9 MB
    private static long[] dateIds = new long[0];
    private static long[] dateStamps = new long[0];
    private static byte[] dateVideo = new byte[0];
    private static int dateCount;
    private static long dateIndexAt;

    /** Growable primitive storage, so a big library never becomes an object per photo. */
    private static final class PrimitiveBuf {
        long[] ids = new long[4096], stamps = new long[4096];
        byte[] videos = new byte[4096];
        int count;
        void add(long id, long stamp, boolean video) {
            if (count == ids.length) {
                int next = ids.length + (ids.length >> 1);
                ids = java.util.Arrays.copyOf(ids, next);
                stamps = java.util.Arrays.copyOf(stamps, next);
                videos = java.util.Arrays.copyOf(videos, next);
            }
            ids[count] = id;
            stamps[count] = stamp;
            videos[count] = (byte) (video ? 1 : 0);
            count++;
        }
    }

    private static synchronized void buildDates(Context c) {
        long now = System.currentTimeMillis();
        if (dateCount > 0 && now - dateIndexAt < 10 * 60 * 1000L) return;
        PrimitiveBuf buf = new PrimitiveBuf();
        collectDates(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, buf);
        collectDates(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, buf);
        dateIds = buf.ids;
        dateStamps = buf.stamps;
        dateVideo = buf.videos;
        dateCount = buf.count;
        dateIndexAt = now;
        Crash.log(c, "media: " + dateCount + " items with a known date");
    }

    private static void collectDates(Context c, Uri base, boolean video, PrimitiveBuf out) {
        Cursor q = null;
        try {
            q = c.getContentResolver().query(base, new String[]{"_id", "date_added", "datetaken"},
                    null, null, null);
            if (q == null) return;
            while (q.moveToNext()) {
                long ms = q.getLong(2) > 0 ? q.getLong(2) : q.getLong(1) * 1000L;
                if (ms <= 0) continue;
                out.add(q.getLong(0), ms, video);
            }
        } catch (Throwable t) {
            Crash.log(c, "media: reading the dates failed", t);
        } finally {
            if (q != null) q.close();
        }
    }

    /** One month that holds something: its key, a readable name, how many, and a row for the cover. */
    static final class Month {
        final String key, label;
        final int count;
        final Media cover;
        Month(String key, String label, int count, Media cover) {
            this.key = key; this.label = label; this.count = count; this.cover = cover;
        }
    }

    private static String monthKey(long ms, java.util.Calendar cal) {
        cal.setTimeInMillis(ms);
        return String.format(java.util.Locale.US, "%04d-%02d",
                cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1);
    }

    /** The months of the library, newest first, counted from the library itself. */
    static List<Month> months(Context c) {
        buildDates(c);
        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, Long> newest = new LinkedHashMap<>();
        java.util.Calendar cal = java.util.Calendar.getInstance();
        for (int i = 0; i < dateCount; i++) {
            String key = monthKey(dateStamps[i], cal);
            int[] had = counts.get(key);
            if (had == null) {
                counts.put(key, new int[]{1});
                newest.put(key, dateStamps[i]);
            } else had[0]++;
        }
        List<String> keys = new ArrayList<>(counts.keySet());
        Collections.sort(keys, Collections.reverseOrder());
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("MMMM yyyy", new java.util.Locale("ar"));
        List<Month> out = new ArrayList<>();
        for (String key : keys) {
            int[] v = counts.get(key);
            String label = key;
            try { label = fmt.format(new java.util.Date(newest.get(key))); } catch (Throwable ignored) { }
            out.add(new Month(key, label, v[0], null));
        }
        Crash.log(c, "media: " + out.size() + " months hold something");
        return out;
    }

    /** The items of one month, keyed "2026-12": filtered here, never by a date expression in SQL. */
    static List<Media> monthItems(Context c, String key) {
        buildDates(c);
        List<Long> photos = new ArrayList<>(), videos = new ArrayList<>();
        java.util.Calendar cal = java.util.Calendar.getInstance();
        for (int i = 0; i < dateCount; i++) {
            if (!monthKey(dateStamps[i], cal).equals(key)) continue;
            if (dateVideo[i] == 1) videos.add(dateIds[i]); else photos.add(dateIds[i]);
        }
        Map<Long, Media> rows = rowsById(c, photos, videos);
        List<Media> out = new ArrayList<>();
        for (Long id : photos) { Media m = rows.get(id); if (m != null) out.add(m); }
        for (Long id : videos) { Media m = rows.get(id); if (m != null) out.add(m); }
        out.sort((a, b) -> Long.compare(b.key, a.key));
        Crash.log(c, "media: month " + key + " holds " + out.size() + " items");
        return out;
    }

    /** Everything between two moments, filtered here rather than by a date expression in the query. */
    static List<Media> inRange(Context c, long fromMs, long toMs) {
        buildDates(c);
        List<Long> photos = new ArrayList<>(), videos = new ArrayList<>();
        for (int i = 0; i < dateCount; i++) {
            if (dateStamps[i] < fromMs || dateStamps[i] >= toMs) continue;
            if (dateVideo[i] == 1) videos.add(dateIds[i]); else photos.add(dateIds[i]);
        }
        Map<Long, Media> rows = rowsById(c, photos, videos);
        List<Media> out = new ArrayList<>();
        for (Long id : photos) { Media m = rows.get(id); if (m != null) out.add(m); }
        for (Long id : videos) { Media m = rows.get(id); if (m != null) out.add(m); }
        out.sort((a, b) -> Long.compare(b.key, a.key));
        return out;
    }

    static List<Media> byDate(Context c, long fromMs, long toMs, int limit) {
        List<Media> all = inRange(c, fromMs, toMs);
        if (all.size() <= limit) return all;
        return new ArrayList<>(all.subList(0, limit));
    }

    private static void span(Context c, Uri base, boolean video, long fromMs, long toMs, int limit,
                             List<Media> out) {
        Cursor q = null;
        try {
            final String k = keyExpr(c);
            Bundle a = new Bundle();
            a.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, k + " >= ? AND " + k + " < ?");
            a.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                    new String[]{String.valueOf(fromMs), String.valueOf(toMs)});
            a.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, k + " DESC");
            a.putInt(ContentResolver.QUERY_ARG_LIMIT, limit);
            q = noTrash(c, base, COLUMNS, a);
            if (q == null) return;
            while (q.moveToNext()) out.add(row(q, video));
        } finally {
            if (q != null) q.close();
        }
    }

    /** Bucket ids whose folder path contains one of these pieces: the camera, WhatsApp, and so on. */
    static Set<Long> bucketsByPath(Context c, String... pieces) {
        final Set<Long> ids = new LinkedHashSet<>();
        final Uri[] tables = {MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI};
        for (Uri base : tables) {
            for (String piece : pieces) {
                Cursor q = null;
                try {
                    Bundle a = new Bundle();
                    a.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "relative_path LIKE ?");
                    a.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                            new String[]{"%" + piece + "%"});
                    a.putString(ContentResolver.QUERY_ARG_SQL_GROUP_BY, "bucket_id");
                    q = c.getContentResolver().query(base, new String[]{"bucket_id", "relative_path"}, a, null);
                    if (q == null) continue;
                    while (q.moveToNext()) {
                        final String path = q.getString(1);
                        if (path == null) continue;
                        if (path.toLowerCase(Locale.ROOT).contains(piece)) ids.add(q.getLong(0));
                    }
                } catch (Throwable ignored) {
                    // a device that refuses the grouped form simply finds nothing here
                } finally {
                    if (q != null) q.close();
                }
            }
        }
        return ids;
    }

    /**
     * Groups of files that are the same size and the same bytes. Size first, then a hash of the whole
     * file, so a look-alike photo is never touched. Each group is sorted oldest first: [0] stays.
     */
    /** Set to stop the comparison; the counters below feed the progress line on screen. */
    static volatile boolean exactStop;
    static volatile int exactDone, exactTotal;
    /** True while a comparison is actually running, whoever started it. Cleared in a finally. */
    static volatile boolean exactBusy;

    static List<List<Media>> exactGroups(Context c, int maxSizes, int maxFiles, long maxBytes) {
        final List<List<Media>> out = new ArrayList<>();
        int hashed = 0;
        long bytes = 0;
        exactDone = 0;
        exactStop = false;
        List<Long> sizes = repeatedSizes(c, maxSizes);
        exactTotal = sizes.size();
        int groups = 0;
        for (long size : sizes) {
            if (exactStop || hashed >= maxFiles || bytes >= maxBytes) break;
            final List<Media> same = bySize(c, size);
            exactDone = ++groups;
            if (same.size() < 2) continue;
            final Map<String, List<Media>> byHash = new LinkedHashMap<>();
            for (Media m : same) {
                if (exactStop || hashed >= maxFiles || bytes >= maxBytes) break;
                final String h = hash(c, m);
                hashed++;
                bytes += m.size;
                if (h == null) continue;
                List<Media> group = byHash.get(h);
                if (group == null) { group = new ArrayList<>(); byHash.put(h, group); }
                group.add(m);
            }
            for (List<Media> group : byHash.values()) {
                if (group.size() < 2) continue;
                group.sort((a, b) -> a.key != b.key ? Long.compare(b.key, a.key) : Long.compare(a.id, b.id));
                out.add(group);
            }
        }
        return out;
    }

    /** What the scan should look at: some albums, a date range, one kind of file, and a mode. */
    static final class Filter {
        final Set<Long> albums = new HashSet<>();
        long fromMs, toMs;
        int type;   // 0 everything, 1 photos, 2 videos
        int mode;   // 0 everything, 1 duplicates only, 2 broken only

        boolean any() { return !albums.isEmpty() || fromMs > 0 || toMs > 0 || type != 0 || mode != 0; }

        String summary() {
            List<String> bits = new ArrayList<>();
            if (!albums.isEmpty()) bits.add(albums.size() + " ألبوم");
            if (fromMs > 0 || toMs > 0) bits.add("تاريخ محدد");
            if (type == 1) bits.add("صور");
            if (type == 2) bits.add("فيديو");
            if (mode == 1) bits.add("المكرر بس");
            if (mode == 2) bits.add("التالف بس");
            return bits.isEmpty() ? "كل المكتبة" : join(bits);
        }

        private static String join(List<String> bits) {
            StringBuilder b = new StringBuilder();
            for (String s : bits) { if (b.length() > 0) b.append(" · "); b.append(s); }
            return b.toString();
        }
    }

    /** The where clause of a filter, with its arguments, as plain columns only. */
    private static String filterWhere(Filter f, List<String> args) {
        StringBuilder sel = new StringBuilder("_id > 0");
        if (!f.albums.isEmpty()) {
            // Bound as arguments, not pasted in: a negative or very large bucket id can never be
            // read as something else, and the provider gets the exact value the album carries.
            sel.append(" AND bucket_id IN (");
            int i = 0;
            for (Long id : f.albums) {
                if (i++ > 0) sel.append(',');
                sel.append('?');
                args.add(String.valueOf(id));
            }
            sel.append(')');
        }
        if (f.fromMs > 0) { sel.append(" AND date_added >= ?"); args.add(String.valueOf(f.fromMs / 1000L)); }
        if (f.toMs > 0) { sel.append(" AND date_added < ?"); args.add(String.valueOf(f.toMs / 1000L)); }
        return sel.toString();
    }

    private static Uri[] filterTables(Filter f) {
        if (f.type == 1) return new Uri[]{MediaStore.Images.Media.EXTERNAL_CONTENT_URI};
        if (f.type == 2) return new Uri[]{MediaStore.Video.Media.EXTERNAL_CONTENT_URI};
        return new Uri[]{MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI};
    }

    /** How many files the filter lets through, counted with the very same where clause. */
    static int countFiltered(Context c, Filter f) {
        warnIfMain(c, "counting the filter");
        int total = 0;
        for (Uri base : filterTables(f)) {
            List<String> args = new ArrayList<>();
            String sel = filterWhere(f, args);
            Cursor q = null;
            try {
                q = c.getContentResolver().query(base, new String[]{"_id"}, sel, args.toArray(new String[0]), null);
                int n = q != null ? q.getCount() : -1;
                if (n < 0) Crash.log(c, "media: the count came back with no cursor for " + base);
                if (n == 0 && !f.albums.isEmpty())
                    Crash.log(c, "media: the filter found nothing in " + base
                            + " — where [" + sel + "], args " + args);
                if (n > 0) total += n;
            } catch (Throwable t) {
                Crash.log(c, "media: counting the filter failed", t);
            } finally {
                if (q != null) q.close();
            }
        }
        return total;
    }

    /**
     * The rows the filter lets through, read with the very same where clause, the very same tables
     * and the very same arguments the counter uses. The number in the dialog and the photos the
     * scan reads can therefore never disagree again.
     */
    static List<Media> filteredRows(Context c, Filter f) {
        warnIfMain(c, "reading the filter rows");
        List<Media> out = new ArrayList<>();
        for (Uri base : filterTables(f)) {
            boolean video = base.equals(MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
            List<String> args = new ArrayList<>();
            String sel = filterWhere(f, args);
            Cursor q = null;
            try {
                q = c.getContentResolver().query(base, COLUMNS, sel, args.toArray(new String[0]),
                        "date_added DESC");
                if (q == null) {
                    Crash.log(c, "media: the filter rows came back with no cursor for " + base);
                    continue;
                }
                int n = 0;
                while (q.moveToNext()) { out.add(row(q, video)); n++; }
                Crash.log(c, "media: the filter rows read " + n + " from " + base
                        + " — where [" + sel + "], args " + args);
            } catch (Throwable t) {
                Crash.log(c, "media: reading the filter rows failed for " + base
                        + " — where [" + sel + "], args " + args, t);
            } finally {
                if (q != null) q.close();
            }
        }
        return out;
    }

    /** The ids the filter lets through, and whether each is a video. Read in pages, never all rows. */
    static List<long[]> filteredIds(Context c, Filter f) {
        warnIfMain(c, "reading the filter ids");
        List<long[]> out = new ArrayList<>();
        int failed = 0;
        for (Uri base : filterTables(f)) {
            boolean video = base.equals(MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
            List<String> args = new ArrayList<>();
            String sel = filterWhere(f, args);
            Cursor q = null;
            try {
                q = c.getContentResolver().query(base, new String[]{"_id"}, sel, args.toArray(new String[0]), null);
                if (q == null) {
                    failed++;
                    Crash.log(c, "media: the filter ids came back with no cursor for " + base);
                    continue;
                }
                while (q.moveToNext()) out.add(new long[]{q.getLong(0), video ? 1 : 0});
            } catch (Throwable t) {
                failed++;
                Crash.log(c, "media: reading the filter ids failed for " + base
                        + " — where [" + sel + "], args " + args, t);
            } finally {
                if (q != null) q.close();
            }
        }
        // A filter that could not be read is not an empty filter: say so instead of answering zero,
        // so the scan reports a failure rather than telling him there is nothing to read.
        if (failed > 0 && out.isEmpty()) {
            Crash.log(c, "media: the filter could not be read at all, so it has no answer");
            return null;
        }
        if (failed > 0) Crash.log(c, "media: part of the filter could not be read, " + out.size() + " ids");
        return out;
    }

    /** The sizes that more than one of these files shares, so a filtered comparison only looks there. */
    static List<Long> repeatedSizesOf(Context c, List<long[]> ids) {
        Map<Long, Integer> seen = new HashMap<>();
        int read = 0;
        for (int from = 0; from < ids.size(); from += 400) {
            int to = Math.min(from + 400, ids.size());
            List<Long> photos = new ArrayList<>(), videos = new ArrayList<>();
            for (int i = from; i < to; i++) {
                if (ids.get(i)[1] == 1) videos.add(ids.get(i)[0]); else photos.add(ids.get(i)[0]);
            }
            Map<Long, Media> rows = rowsById(c, photos, videos);
            for (Media m : rows.values()) {
                if (m.size <= 0) continue;
                Integer had = seen.get(m.size);
                seen.put(m.size, had == null ? 1 : had + 1);
                read++;
            }
        }
        lastFilesRead = read;
        List<long[]> found = new ArrayList<>();
        for (Map.Entry<Long, Integer> e : seen.entrySet())
            if (e.getValue() > 1) found.add(new long[]{e.getKey(), e.getValue()});
        found.sort((a, b) -> Long.compare(b[1], a[1]));
        List<Long> sizes = new ArrayList<>();
        for (long[] row : found) { if (sizes.size() >= 5000) break; sizes.add(row[0]); }
        return sizes;
    }

    /** Files that cannot be opened, are empty, or whose bytes do not match their extension. */
    static List<Media> brokenOf(Context c, List<long[]> ids, int[] progress) {
        List<Media> broken = new ArrayList<>();
        int done = 0;
        for (int from = 0; from < ids.size(); from += 400) {
            int to = Math.min(from + 400, ids.size());
            List<Long> photos = new ArrayList<>(), videos = new ArrayList<>();
            for (int i = from; i < to; i++) {
                if (ids.get(i)[1] == 1) videos.add(ids.get(i)[0]); else photos.add(ids.get(i)[0]);
            }
            Map<Long, Media> rows = rowsById(c, photos, videos);
            for (Media m : rows.values()) {
                done++;
                if (progress != null) progress[0] = done;
                if (m.size <= 0) { broken.add(m); continue; }
                if (wrongBytes(c, m)) broken.add(m);
            }
        }
        return broken;
    }

    /** True when the first bytes of the file are not what its name says they are. */
    private static boolean wrongBytes(Context c, Media m) {
        String path = m.path == null ? "" : m.path.toLowerCase(Locale.ROOT);
        int dot = path.lastIndexOf('.');
        String ext = dot < 0 ? "" : path.substring(dot + 1);
        if (ext.isEmpty()) return false;
        InputStream in = null;
        try {
            in = c.getContentResolver().openInputStream(m.uri);
            if (in == null) return true;
            byte[] head = new byte[12];
            int n = in.read(head);
            if (n <= 0) return true;
            boolean jpeg = (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8;
            boolean png = n > 3 && (head[0] & 0xFF) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G';
            boolean gif = n > 2 && head[0] == 'G' && head[1] == 'I' && head[2] == 'F';
            boolean webp = n > 11 && head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
                    && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P';
            boolean mp4 = n > 11 && head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p';
            if (ext.equals("jpg") || ext.equals("jpeg")) return !(jpeg || png || webp);
            if (ext.equals("png")) return !(png || jpeg);
            if (ext.equals("gif")) return !gif;
            if (ext.equals("webp")) return !(webp || jpeg || png);
            if (ext.equals("mp4") || ext.equals("m4v")) return !(mp4 || webp);
            return false;
        } catch (Throwable t) {
            return true;
        } finally {
            if (in != null) { try { in.close(); } catch (Throwable ignored) { } }
        }
    }

    /** How many files the last size pass actually read, so a silent provider is visible on screen. */
    static volatile int lastFilesRead;

    /**
     * Sizes that more than one file has, most crowded first. Every file's size is read once and
     * counted here: no grouped query, no index and nothing that can quietly come back empty.
     */
    private static List<Long> repeatedSizes(Context c, int max) {
        final Map<Long, Integer> seen = new HashMap<>();
        int files = 0;
        files += countSizes(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, seen);
        files += countSizes(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, seen);
        lastFilesRead = files;
        Crash.log(c, "media: read " + files + " files, " + seen.size() + " different sizes");
        final List<long[]> found = new ArrayList<>();
        for (Map.Entry<Long, Integer> e : seen.entrySet())
            if (e.getValue() > 1) found.add(new long[]{e.getKey(), e.getValue()});
        found.sort((a, b) -> Long.compare(b[1], a[1]));
        final List<Long> sizes = new ArrayList<>();
        for (long[] row : found) {
            if (sizes.size() >= max) break;
            sizes.add(row[0]);
        }
        return sizes;
    }

    private static int countSizes(Context c, Uri base, Map<Long, Integer> seen) {
        int n = readSizes(c, base, "_size > 0", seen);
        // A provider that mishandles the selection must not look like an empty library.
        if (n == 0) n = readSizes(c, base, null, seen);
        return n;
    }

    private static int readSizes(Context c, Uri base, String selection, Map<Long, Integer> seen) {
        int n = 0;
        Cursor q = null;
        try {
            q = c.getContentResolver().query(base, new String[]{"_id", "_size"}, selection, null, null);
            if (q == null) return 0;
            while (q.moveToNext()) {
                long size = q.getLong(1);
                if (size <= 0) continue;
                Integer had = seen.get(size);
                seen.put(size, had == null ? 1 : had + 1);
                n++;
            }
        } catch (Throwable t) {
            Crash.log(c, "media: reading the sizes failed", t);
        } finally {
            if (q != null) q.close();
        }
        return n;
    }

    private static List<Media> bySize(Context c, long size) {
        final List<Media> out = new ArrayList<>();
        each(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, size, out);
        each(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, size, out);
        return out;
    }

    private static void each(Context c, Uri base, boolean video, long size, List<Media> out) {
        Cursor q = null;
        try {
            String[] args = {String.valueOf(size)};
            try {
                q = c.getContentResolver().query(base, COLUMNS, "_size = ? AND is_trashed = 0", args, null);
            } catch (Throwable noTrashColumn) {
                q = c.getContentResolver().query(base, COLUMNS, "_size = ?", args, null);
            }
            if (q == null) return;
            while (q.moveToNext()) out.add(row(q, video));
        } catch (Throwable t) {
            Crash.log(c, "media: the files of one size failed", t);
        } finally {
            if (q != null) q.close();
        }
    }

    /** MD5 of the whole file, or null when it cannot be read. */
    private static String hash(Context c, Media m) {
        InputStream in = null;
        try {
            in = c.getContentResolver().openInputStream(m.uri);
            if (in == null) return null;
            final MessageDigest md = MessageDigest.getInstance("MD5");
            final byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            final StringBuilder hex = new StringBuilder();
            for (byte b : md.digest()) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) { try { in.close(); } catch (Throwable ignored) { } }
        }
    }

    /** Items currently in the system trash (kept 30 days by Android), newest first. */
    static List<Media> loadTrash(Context c) {
        List<Media> out = new ArrayList<>();
        read(c, false, out, true);
        read(c, true, out, true);
        out.sort((a, b) -> Long.compare(b.key, a.key));
        return out;
    }

    private static void read(Context c, boolean video, List<Media> out, boolean trashed) {
        Uri base = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                         : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        Cursor cursor;
        if (trashed) {
            Bundle args = new Bundle();
            args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY);
            cursor = c.getContentResolver().query(base, COLUMNS, args, null);
        } else {
            cursor = c.getContentResolver().query(base, COLUMNS, null, null, null);
        }
        try (Cursor q = cursor) {
            if (q == null) throw new IllegalStateException("MediaStore");
            while (q.moveToNext()) out.add(row(q, video));
        }
    }

    /** Same query, but a photo sitting in the trash never comes back to the grid. */
    private static Cursor noTrash(Context c, Uri base, String[] projection, Bundle args) {
        try {
            args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_EXCLUDE);
            return c.getContentResolver().query(base, projection, args, null);
        } catch (Throwable t) {
            args.remove(MediaStore.QUERY_ARG_MATCH_TRASHED);
            try {
                return c.getContentResolver().query(base, projection, args, null);
            } catch (Throwable again) {
                return null;
            }
        }
    }

    private static Media row(Cursor q, boolean video) {
        String name = q.getString(2);
        return new Media(q.getLong(0), video, q.getLong(1), name == null ? "الذاكرة" : name,
                q.getInt(3) == 1, q.getLong(4), q.getLong(5), q.getLong(6), q.getString(7), q.getLong(8));
    }

    /** Only the photos of one album: no videos, so a photo count is a photo count. */
    static List<Media> imagesIn(Context c, long bucketId) {
        List<Media> out = new ArrayList<>();
        every(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, bucketId, out);
        out.sort((a, b) -> Long.compare(b.key, a.key));
        return out;
    }

    /** Only the albums that hold photos. A folder of videos is not offered at all. */
    static List<Folder> photoAlbums(Context c) {
        warnIfMain(c, "the album list for the filter");
        Map<Long, Folder> map = new LinkedHashMap<>();
        collect(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, map);
        List<Folder> out = new ArrayList<>(map.values());
        Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
        return out;
    }

    /** How many photos one album holds, videos not counted. */
    static int photoCount(Context c, long bucketId) {
        return count(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, bucketId);
    }

    /**
     * How many photos every album holds, counted in one pass over the bucket column. One query,
     * no GROUP BY and no COUNT(*), so nothing about the provider can make it come back empty.
     */
    static Map<String, Integer> photoAlbumCounts(Context c) {
        Map<String, Integer> out = new LinkedHashMap<>();
        Cursor q = null;
        try {
            q = c.getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{"bucket_id"}, null, null, null);
            if (q == null) return out;
            while (q.moveToNext()) {
                String key = "a" + q.getLong(0);
                Integer n = out.get(key);
                out.put(key, n == null ? 1 : n + 1);
            }
        } catch (Throwable ignored) {
        } finally {
            if (q != null) q.close();
        }
        return out;
    }

    /** A page of one kind of media, chosen by a where clause instead of by album. */
    static Page smart(Context c, String kind, long afterAdded, long afterId, int limit) {
        if ("video".equals(kind))
            return pageExtra(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, "", new String[0],
                    afterAdded, afterId, limit);
        if ("recording".equals(kind))
            return pageExtra(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true,
                    "(relative_path LIKE ? OR bucket_display_name LIKE ? OR relative_path LIKE ?)",
                    new String[]{"%ecord%", "%تسجيل%", "%Screen record%"}, afterAdded, afterId, limit);
        if ("screens".equals(kind))
            return pageExtra(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false,
                    "(relative_path LIKE ? OR bucket_display_name LIKE ? OR relative_path LIKE ?)",
                    new String[]{"%creenshot%", "%لقطات%", "%Screenshots%"}, afterAdded, afterId, limit);
        return pageExtra(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false,
                "(relative_path LIKE ? OR relative_path LIKE ? OR relative_path LIKE ? OR relative_path LIKE ?)",
                new String[]{"%Download%", "%Telegram%", "%WhatsApp%", "%Saved%"}, afterAdded, afterId, limit);
    }

    /** The same paging as an album, plus one where clause, so a smart folder pages like a bucket. */
    private static Page pageExtra(Context c, Uri base, boolean video, String where, String[] whereArgs,
                                  long afterAdded, long afterId, int limit) {
        List<Media> out = new ArrayList<>();
        boolean capture = orderMode(c) == 0;
        String key = capture ? ORDER : "date_added";
        StringBuilder selection = new StringBuilder("_id > 0");
        List<String> args = new ArrayList<>();
        if (where != null && !where.isEmpty()) {
            selection.append(" AND ").append(where);
            for (String a : whereArgs) args.add(a);
        }
        if (afterId >= 0) {
            selection.append(" AND (").append(key).append(" < ? OR (").append(key).append(" = ? AND _id < ?))");
            args.add(String.valueOf(afterAdded));
            args.add(String.valueOf(afterAdded));
            args.add(String.valueOf(afterId));
        }
        Cursor q = null;
        try {
            Bundle a = new Bundle();
            a.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection.toString());
            a.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args.toArray(new String[0]));
            a.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, key + " DESC, _id DESC");
            a.putInt(ContentResolver.QUERY_ARG_LIMIT, limit);
            q = noTrash(c, base, COLUMNS, a);
            if (q == null) return new Page(out, afterAdded, afterId, false);
            while (q.moveToNext()) out.add(row(q, video));
        } catch (Throwable t) {
            return new Page(out, afterAdded, afterId, false);
        } finally {
            if (q != null) q.close();
        }
        Media last = out.isEmpty() ? null : out.get(out.size() - 1);
        return new Page(out, last == null ? afterAdded : (capture ? last.key : last.added),
                last == null ? afterId : last.id, out.size() >= limit);
    }

    /** How many items one of the smart folders holds, counted by the same where clause it pages with. */
    static int smartCount(Context c, String kind) {
        warnIfMain(c, "counting a smart folder");
        try {
            if ("video".equals(kind))
                return countWhere(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "", new String[0]);
            if ("recording".equals(kind))
                return countWhere(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        "(relative_path LIKE ? OR bucket_display_name LIKE ? OR relative_path LIKE ?)",
                        new String[]{"%ecord%", "%تسجيل%", "%Screen record%"});
            if ("screens".equals(kind))
                return countWhere(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        "(relative_path LIKE ? OR bucket_display_name LIKE ? OR relative_path LIKE ?)",
                        new String[]{"%creenshot%", "%لقطات%", "%Screenshots%"});
            return countWhere(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "(relative_path LIKE ? OR relative_path LIKE ? OR relative_path LIKE ? OR relative_path LIKE ?)",
                    new String[]{"%Download%", "%Telegram%", "%WhatsApp%", "%Saved%"});
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int countWhere(Context c, Uri base, String where, String[] whereArgs) {
        Cursor q = null;
        try {
            q = c.getContentResolver().query(base, new String[]{"_id"},
                    (where == null || where.isEmpty()) ? null : where, whereArgs, null);
            if (q == null) return -1;
            return q.getCount();
        } catch (Throwable t) {
            return -1;
        } finally {
            if (q != null) q.close();
        }
    }

    /**
     * The items of one smart folder. The ids come from the same plain query the counter uses, then
     * the rows are read by id: two simple steps, neither of which depends on a fussy projection.
     */
    static List<Media> smartList(Context c, String kind, int cap) {
        boolean video = "video".equals(kind) || "recording".equals(kind);
        Uri base = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                         : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        List<Long> ids = new ArrayList<>();
        Cursor q = null;
        try {
            q = c.getContentResolver().query(base, new String[]{"_id"}, smartWhere(kind),
                    smartArgs(kind), "date_added DESC");
            if (q == null) return new ArrayList<>();
            while (q.moveToNext() && ids.size() < cap) ids.add(q.getLong(0));
        } catch (Throwable t) {
            Crash.log(c, "media: the " + kind + " id query failed", t);
            return new ArrayList<>();
        } finally {
            if (q != null) q.close();
        }
        List<Media> out = new ArrayList<>();
        if (ids.isEmpty()) return out;
        // Read the rows in small groups: a five thousand id IN(...) is a huge statement for the provider.
        for (int from = 0; from < ids.size(); from += 400) {
            int to = Math.min(from + 400, ids.size());
            StringBuilder in = new StringBuilder();
            for (int i = from; i < to; i++) {
                if (i > from) in.append(',');
                in.append(ids.get(i));
            }
            Cursor rows = null;
            try {
                rows = c.getContentResolver().query(base, COLUMNS, "_id IN (" + in + ")", null, null);
                if (rows != null) while (rows.moveToNext()) out.add(row(rows, video));
            } catch (Throwable t) {
                Crash.log(c, "media: the " + kind + " row query failed", t);
            } finally {
                if (rows != null) rows.close();
            }
        }
        return out;
    }

    private static String smartWhere(String kind) {
        if ("video".equals(kind)) return null;
        if ("recording".equals(kind) || "screens".equals(kind))
            return "(relative_path LIKE ? OR bucket_display_name LIKE ? OR relative_path LIKE ?)";
        return "(relative_path LIKE ? OR relative_path LIKE ? OR relative_path LIKE ? OR relative_path LIKE ?)";
    }

    private static String[] smartArgs(String kind) {
        if ("video".equals(kind)) return null;
        if ("recording".equals(kind)) return new String[]{"%ecord%", "%تسجيل%", "%Screen record%"};
        if ("screens".equals(kind)) return new String[]{"%creenshot%", "%لقطات%", "%Screenshots%"};
        return new String[]{"%Download%", "%Telegram%", "%WhatsApp%", "%Saved%"};
    }

    /** Where a resumable comparison reports to. Nothing is held in memory between groups. */
    interface Sink {
        void group(List<Media> group);
        void next(int index);
        void done();
    }

    /** The sizes that more than one file shares: the only candidates for an exact copy. */
    static List<Long> exactSizes(Context c, int max) { return repeatedSizes(c, max); }

    /**
     * Hashes the candidate files one group at a time and hands over the real matches. It never keeps
     * a bitmap or a whole library list: one size group in, its ids out, then the next.
     */
    static void exactGroupsFrom(Context c, List<Long> sizes, int from, Sink sink) {
        for (int i = from; i < sizes.size(); i++) {
            if (exactStop) return;
            exactDone = i + 1;
            long size = sizes.get(i);
            List<Media> same = bySize(c, size);
            if (same.size() < 2) { sink.next(i + 1); continue; }
            Map<String, List<Media>> byHash = new LinkedHashMap<>();
            for (Media m : same) {
                if (exactStop) return;
                String h = hash(c, m);
                if (h != null) byHash.computeIfAbsent(h, k -> new ArrayList<>()).add(m);
                Thread.yield();
            }
            for (List<Media> group : byHash.values()) {
                if (group.size() > 1) sink.group(group);
            }
            sink.next(i + 1);
        }
        sink.done();
    }

    /**
     * The rows for ids that came from two different tables. Ids are read in small groups: a five
     * thousand id IN(...) is a huge statement for the provider, and the photo and video tables have
     * their own id spaces, so each table is asked separately.
     */
    /** How many ids the row read has got through, and how many it was asked for. */
    static volatile int rowsRead, rowsWant;

    static Map<Long, Media> rowsById(Context c, List<Long> imageIds, List<Long> videoIds) {
        warnIfMain(c, "reading rows by id");
        Map<Long, Media> out = new HashMap<>();
        rowsWant = (imageIds == null ? 0 : imageIds.size()) + (videoIds == null ? 0 : videoIds.size());
        rowsRead = 0;
        readIds(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, imageIds, out);
        readIds(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, videoIds, out);
        return out;
    }

    private static void readIds(Context c, Uri base, boolean video, List<Long> ids, Map<Long, Media> out) {
        if (ids == null || ids.isEmpty()) return;
        // 800 ids to a query instead of 400: half the round trips to the provider for the same rows.
        for (int from = 0; from < ids.size(); from += 800) {
            int to = Math.min(from + 800, ids.size());
            StringBuilder in = new StringBuilder();
            for (int i = from; i < to; i++) {
                if (i > from) in.append(',');
                in.append(ids.get(i));
            }
            Cursor q = null;
            try {
                q = c.getContentResolver().query(base, COLUMNS, "_id IN (" + in + ")", null, null);
                if (q != null) while (q.moveToNext()) { Media m = row(q, video); out.put(m.id, m); }
            } catch (Throwable t) {
                Crash.log(c, "media: rows for " + (video ? "videos" : "photos") + " failed", t);
            } finally {
                if (q != null) q.close();
            }
            rowsRead += to - from;
        }
    }

    /** Every id of one smart folder, newest first, from the same plain query its counter uses. */
    static List<Long> smartIds(Context c, String kind) {
        warnIfMain(c, "reading a smart folder");
        boolean video = "video".equals(kind) || "recording".equals(kind);
        Uri base = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                         : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        List<Long> ids = new ArrayList<>();
        Cursor q = null;
        try {
            q = c.getContentResolver().query(base, new String[]{"_id"}, smartWhere(kind),
                    smartArgs(kind), "date_added DESC");
            if (q == null) return ids;
            while (q.moveToNext()) ids.add(q.getLong(0));
        } catch (Throwable t) {
            Crash.log(c, "media: the " + kind + " id list failed", t);
        } finally {
            if (q != null) q.close();
        }
        return ids;
    }

    /**
     * A comparison that only looks at the files the filter let through: their sizes are counted from
     * the id list itself, then each size group is hashed on its own. Nothing but the ids is held.
     */
    static void exactGroupsIn(Context c, List<long[]> ids, Sink sink) {
        Map<Long, List<Long>> bySize = new LinkedHashMap<>();
        int read = 0;
        for (int from = 0; from < ids.size(); from += 400) {
            int to = Math.min(from + 400, ids.size());
            List<Long> photos = new ArrayList<>(), videos = new ArrayList<>();
            for (int i = from; i < to; i++) {
                if (ids.get(i)[1] == 1) videos.add(ids.get(i)[0]); else photos.add(ids.get(i)[0]);
            }
            Map<Long, Media> rows = rowsById(c, photos, videos);
            for (Media m : rows.values()) {
                read++;
                if (m.size <= 0) continue;
                List<Long> group = bySize.get(m.size);
                if (group == null) { group = new ArrayList<>(); bySize.put(m.size, group); }
                group.add(m.id);
            }
            Thread.yield();
        }
        lastFilesRead = read;
        exactDone = 0;
        exactTotal = bySize.size();
        int index = 0;
        for (Map.Entry<Long, List<Long>> e : bySize.entrySet()) {
            if (exactStop) return;
            exactDone = ++index;
            List<Long> same = e.getValue();
            if (same.size() < 2) { sink.next(index); continue; }
            Map<String, List<Media>> byHash = new LinkedHashMap<>();
            for (int i = 0; i < same.size(); i += 400) {
                int to = Math.min(i + 400, same.size());
                List<Long> slice = same.subList(i, to);
                Map<Long, Media> rows = rowsById(c, slice, new ArrayList<Long>());
                for (Long id : slice) {
                    Media m = rows.get(id);
                    if (m == null) continue;
                    if (exactStop) return;
                    String h = hash(c, m);
                    if (h != null) byHash.computeIfAbsent(h, k -> new ArrayList<>()).add(m);
                    Thread.yield();
                }
            }
            for (List<Media> group : byHash.values()) if (group.size() > 1) sink.group(group);
            sink.next(index);
        }
        sink.done();
    }

    /** The rows for a set of ids, so a finished comparison can be shown again after a restart. */
    static List<Media> byIds(Context c, List<Long> ids) {
        List<Media> out = new ArrayList<>();
        if (ids == null || ids.isEmpty()) return out;
        Map<Long, Media> rows = rowsById(c, ids, new ArrayList<Long>());
        for (Long id : ids) { Media m = rows.get(id); if (m != null) out.add(m); }
        return out;
    }
}
