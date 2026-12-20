package com.khaled.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.util.Size;
import android.widget.ImageView;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Background thumbnail loading with a memory cache, so scrolling stays smooth. */
final class Thumbs {
    private static final ExecutorService pool = Executors.newFixedThreadPool(4);
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<ImageView, CancellationSignal> pending = new WeakHashMap<>();
    private static final LruCache<Long, Bitmap> cache =
            new LruCache<Long, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 1024 / 6)) {
                @Override protected int sizeOf(Long k, Bitmap b) { return b.getByteCount() / 1024; }
            };

    static void load(Context c, Media m, ImageView v) {
        CancellationSignal old = pending.remove(v);
        if (old != null) old.cancel();
        v.setTag(m.id);
        Bitmap hit = cache.get(m.id);
        v.setImageBitmap(hit);
        if (hit != null) return;
        CancellationSignal signal = new CancellationSignal();
        pending.put(v, signal);
        Context app = c.getApplicationContext();
        pool.execute(() -> {
            if (signal.isCanceled()) return;
            try {
                Bitmap b = app.getContentResolver().loadThumbnail(m.uri, new Size(360, 360), signal);
                cache.put(m.id, b);
                main.post(() -> { if (Long.valueOf(m.id).equals(v.getTag())) v.setImageBitmap(b); });
            } catch (Exception ignored) { }
        });
    }
}
