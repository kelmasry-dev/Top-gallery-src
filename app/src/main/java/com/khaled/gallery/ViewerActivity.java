package com.khaled.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ViewerActivity extends Activity {
    static List<Media> items;
    /** Set when a photo was deleted, restored or starred, so the grid refreshes instead of going stale. */
    static boolean changed;
    /** Photos trashed or deleted here, so the grid can drop just those. */
    static final Set<Long> removed = new HashSet<>();
    private static final int DELETE = 1, FAVORITE = 2, RESTORE = 3;
    private volatile Drawable ready;
    private volatile long readyId = -1;
    private boolean trashMode;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private volatile int pos;
    private boolean favoriteTarget;
    private ZoomView image;
    private LinearLayout bar, topBar;
    private Button play, favorite, info;
    private TextView counter, stamp, error;
    private ProgressBar spinner;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (items == null || items.isEmpty()) { finish(); return; }
        trashMode = getIntent().getBooleanExtra("trash", false);
        pos = Math.min(state != null ? state.getInt("pos") : getIntent().getIntExtra("pos", 0), items.size() - 1);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        image = new ZoomView(this, new ZoomView.Listener() {
            @Override public void swipe(int step) {
                int next = pos + step;
                if (next >= 0 && next < items.size()) { pos = next; display(); }
            }
            @Override public void tap() {
                bar.setVisibility(bar.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
                topBar.setVisibility(topBar.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            }
            @Override public void up() { if (!trashMode) moveToTrash(); }
        });
        root.addView(image);

        spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(0xCCFFFFFF));
        root.addView(spinner, new FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER));

        error = Skin.text(this, "تعذر فتح الملف", Skin.T_BODY, 0xCCFFFFFF, false);
        error.setGravity(Gravity.CENTER);
        error.setVisibility(View.GONE);
        root.addView(error, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        play = Skin.pillButton(this, "▶ تشغيل", Color.WHITE, 0x59000000, v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(items.get(pos).uri, "video/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (ActivityNotFoundException e) { toast("لا يوجد مشغل فيديو"); }
        });
        root.addView(play, new FrameLayout.LayoutParams(-2, dp(46), Gravity.CENTER));

        // ---- top bar: back, position, date, favourite ----
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackground(Skin.topScrim());
        topBar.setPadding(dp(8), dp(12), dp(14), dp(18));
        Button back = new Button(this, null, android.R.attr.borderlessButtonStyle);
        back.setText("‹");
        back.setTextSize(30);
        back.setTextColor(Color.WHITE);
        back.setStateListAnimator(null);
        back.setPadding(0, 0, 0, 0);
        back.setOnClickListener(v -> finish());
        topBar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPadding(dp(6), 0, dp(6), 0);
        counter = Skin.text(this, "", Skin.T_BODY, Color.WHITE, true);
        stamp = Skin.text(this, "", Skin.T_MICRO, 0xCCFFFFFF, false);
        stamp.setPadding(0, dp(3), 0, 0);
        labels.addView(counter);
        labels.addView(stamp);
        topBar.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));

        favorite = Skin.pillButton(this, "☆", Color.WHITE, 0x40000000, v -> toggleFavorite());
        topBar.addView(favorite, new LinearLayout.LayoutParams(-2, dp(38)));
        info = Skin.pillButton(this, "ⓘ", Color.WHITE, 0x40000000, v -> smartMenu());
        topBar.addView(info, new LinearLayout.LayoutParams(-2, dp(38)));
        root.addView(topBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // ---- bottom bar: one row of actions ----
        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setBackground(Skin.round(this, Skin.DARK, 24));
        bar.setPadding(dp(6), dp(6), dp(6), dp(6));
        add(darkButton("مشاركة", v -> share()));
        if (trashMode) {
            add(darkButton("استعادة", v -> request(MediaStore.createTrashRequest(getContentResolver(),
                    Collections.singletonList(items.get(pos).uri), false), RESTORE)));
            add(darkButton("حذف نهائي", v -> request(MediaStore.createDeleteRequest(getContentResolver(),
                    Collections.singletonList(items.get(pos).uri)), DELETE)));
        } else {
            add(darkButton("🗑 سلة", v -> moveToTrash()));
        }
        FrameLayout.LayoutParams barPlace = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        barPlace.setMargins(dp(12), 0, dp(12), dp(16));
        root.addView(bar, barPlace);

        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            topBar.setPadding(dp(8) + i.left, dp(12) + i.top, dp(14) + i.right, dp(18));
            barPlace.setMargins(dp(12) + i.left, 0, dp(12) + i.right, dp(16) + i.bottom);
            bar.setLayoutParams(barPlace);
            return in;
        });
        setContentView(root);
        bars();
        display();
    }

    private void bars() {
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(0xE6000000);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getDecorView().getWindowInsetsController();
            if (c != null) {
                int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(0, light);
            }
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("pos", pos);
    }

    @Override protected void onDestroy() { loader.shutdownNow(); super.onDestroy(); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private Button darkButton(String label, View.OnClickListener l) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(Skin.T_BODY - 1);
        b.setTextColor(Color.WHITE);
        b.setStateListAnimator(null);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(l);
        return b;
    }

    private void add(View v) { bar.addView(v, new LinearLayout.LayoutParams(0, dp(46), 1)); }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private AlertDialog show(AlertDialog.Builder builder) {
        AlertDialog dialog = builder.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().getDecorView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        }
        return dialog;
    }

    private void toggleFavorite() {
        Media m = items.get(pos);
        favoriteTarget = !m.favorite;
        request(MediaStore.createFavoriteRequest(getContentResolver(),
                Collections.singletonList(m.uri), favoriteTarget), FAVORITE);
    }

    private void smartMenu() {
        show(new AlertDialog.Builder(this)
                .setItems(new String[]{"من في الصورة؟", "تفاصيل الصورة"},
                        (d, which) -> {
                            if (which == 0) who();
                            else details();
                        }));
    }

    private void display() {
        final int wanted = pos;
        Media m = items.get(wanted);
        play.setVisibility(m.video ? View.VISIBLE : View.GONE);
        info.setVisibility(m.video ? View.GONE : View.VISIBLE);
        favorite.setText(m.favorite ? "★" : "☆");
        counter.setText((wanted + 1) + " / " + items.size());
        stamp.setText(android.text.format.DateUtils.formatDateTime(this, m.modified * 1000,
                android.text.format.DateUtils.FORMAT_SHOW_DATE | android.text.format.DateUtils.FORMAT_SHOW_YEAR));
        error.setVisibility(View.GONE);
        if (readyId == m.id && ready != null) {
            present(ready);
            prepareNext(wanted);
            return;
        }
        image.show(null);
        spinner.setVisibility(View.VISIBLE);
        loader.execute(() -> {
            if (wanted != pos) return;
            try {
                Drawable d = decode(m);
                runOnUiThread(() -> {
                    if (wanted != pos || isDestroyed()) return;
                    present(d);
                    prepareNext(wanted);
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    spinner.setVisibility(View.GONE);
                    error.setVisibility(View.VISIBLE);
                });
            }
        });
    }

    private Drawable decode(Media m) throws Exception {
        if (m.video) return new BitmapDrawable(getResources(),
                getContentResolver().loadThumbnail(m.uri, new Size(1080, 1920), null));
        return ImageDecoder.decodeDrawable(ImageDecoder.createSource(getContentResolver(), m.uri),
                (decoder, info, src) -> {
                    int big = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                    if (big > 2400) decoder.setTargetSize(info.getSize().getWidth() * 2400 / big,
                            info.getSize().getHeight() * 2400 / big);
                });
    }

    private void present(Drawable d) {
        spinner.setVisibility(View.GONE);
        error.setVisibility(View.GONE);
        image.show(d);
        if (d instanceof Animatable) ((Animatable) d).start();
    }

    private void prepareNext(int from) {
        if (from + 1 >= items.size() || loader.isShutdown()) return;
        Media next = items.get(from + 1);
        if (next.id == readyId) return;
        loader.execute(() -> {
            if (from != pos) return;
            try {
                Drawable d = decode(next);
                readyId = -1;
                ready = d;
                readyId = next.id;
            } catch (Throwable ignored) { }
        });
    }

    private void details() {
        Media m = items.get(pos);
        String date = android.text.format.DateUtils.formatDateTime(this, m.modified * 1000,
                android.text.format.DateUtils.FORMAT_SHOW_DATE | android.text.format.DateUtils.FORMAT_SHOW_TIME
                        | android.text.format.DateUtils.FORMAT_SHOW_YEAR);
        show(new AlertDialog.Builder(this).setTitle("تفاصيل الصورة")
                .setMessage("الألبوم: " + m.bucket + "\nالتاريخ: " + date + "\nالحجم: "
                        + android.text.format.Formatter.formatShortFileSize(this, m.size))
                .setPositiveButton("حسناً", null));
    }

    private void who() {
        long id = items.get(pos).id;
        new Thread(() -> {
            List<String> names = Scanner.namesIn(getApplicationContext(), id);
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                show(new AlertDialog.Builder(this).setTitle("الأشخاص في الصورة")
                        .setMessage(names.isEmpty()
                                ? "لم يتم التعرف على أحد. افتح تبويب الذكاء وانتظر انتهاء الفحص."
                                : String.join("\n", names))
                        .setPositiveButton("حسناً", null));
            });
        }).start();
    }

    private void share() {
        Media m = items.get(pos);
        Intent i = new Intent(Intent.ACTION_SEND).setType(m.video ? "video/*" : "image/*")
                .putExtra(Intent.EXTRA_STREAM, m.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(ClipData.newRawUri("", m.uri));
        startActivity(Intent.createChooser(i, "مشاركة"));
    }

    private void moveToTrash() {
        request(MediaStore.createTrashRequest(getContentResolver(),
                Collections.singletonList(items.get(pos).uri), true), DELETE);
    }

    private void request(PendingIntent p, int code) {
        try { startIntentSenderForResult(p.getIntentSender(), code, null, 0, 0, 0); }
        catch (Exception e) { toast("تعذر تنفيذ العملية"); }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (result != RESULT_OK || items == null) return;
        if (code == DELETE) removed.add(items.get(pos).id);
        else changed = true;
        if (code == DELETE || code == RESTORE) {
            items.remove(pos);
            if (items.isEmpty()) { finish(); return; }
            pos = Math.min(pos, items.size() - 1);
        } else if (code == FAVORITE) {
            Media m = items.get(pos);
            items.set(pos, new Media(m.id, m.video, m.bucketId, m.bucket, favoriteTarget, m.size, m.modified, m.added, m.path));
        }
        display();
    }
}
