package com.khaled.gallery;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.database.Cursor;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.RelativeSizeSpan;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.*;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    /** The one place the version is written. The APK name is taken from this same line. */
    static final String VERSION = "الإصدار 4.57";
    private static final int ALL = 0, ALBUMS = 1, FAVORITES = 2, DISCOVER = 3;
    /** Small enough that a page lands instantly, even on a very large library. */
    private static final int PAGE = 120;
    private static final int REQ_TRASH = 10, REQ_CLEAN = 11, REQ_PURGE = 13, REQ_RESTORE = 14, REQ_MOVE = 15;
    /** How many photos one system write request carries. Bigger batches freeze the confirmation sheet. */
    private static final int MOVE_CHUNK = 1500;
    private int opChunk = 1500;
    private static final long SLOW = 45000;

    private int BG = Skin.BG, CARD = Skin.SURFACE, INK = Skin.INK, MUTED = Skin.MUTED,
            ACCENT = Skin.ACCENT, SOFT = Skin.ACCENT_SOFT, LINE = Skin.LINE;

    /** Reads the chosen theme and takes its colours, before any view is built. */
    private void takePalette() {
        Skin.init(this);
        BG = Skin.BG; CARD = Skin.SURFACE; INK = Skin.INK; MUTED = Skin.MUTED;
        ACCENT = Skin.ACCENT; SOFT = Skin.ACCENT_SOFT; LINE = Skin.LINE;
    }

    private void loadFilter() {
        SharedPreferences sp = getSharedPreferences("filter", MODE_PRIVATE);
        filter.albums.clear();
        for (String id : sp.getStringSet("albums", new HashSet<String>())) {
            try { filter.albums.add(Long.parseLong(id)); } catch (Throwable ignored) { }
        }
        filter.fromMs = sp.getLong("from", 0);
        filter.toMs = sp.getLong("to", 0);
        filter.type = sp.getInt("type", 0);
        filter.mode = sp.getInt("mode", 0);
    }

    /** The real number of photos on the phone, so the smart tab never shows a stale zero. */
    private int libraryCount = -1;
    private int libraryAll = -1;
    private boolean libraryCountAsked;

    /** What the filter is, in one string, so a count can be kept until the filter changes. */
    private String filterSignature() {
        return filter.albums + "|" + filter.fromMs + "|" + filter.toMs + "|" + filter.type
                + "|" + filter.mode;
    }

    private void askLibraryCount() {
        if (libraryCountAsked) return;
        libraryCountAsked = true;
        final String sig = filterSignature();
        SharedPreferences saved = getSharedPreferences("filter", MODE_PRIVATE);
        if (sig.equals(saved.getString("libSig", ""))) {
            int kept = saved.getInt("libCount", -1);
            if (kept >= 0) {
                // Counting nine hundred thousand photos again on every open is what froze the app.
                libraryCount = kept;
                libraryAll = saved.getInt("libAll", -1);
                Crash.log(this, "app: the library count was kept from before, " + kept
                        + " of " + libraryAll + " photos, no query this time");
                return;
            }
        }
        loader.execute(() -> {
            int n, all;
            try {
                n = Media.countFiltered(getApplicationContext(), filter);
                all = Media.countFiltered(getApplicationContext(), new Media.Filter());
                Crash.log(this, "app: the filter (" + filter.summary() + ") matches " + n
                        + " of " + all + " photos, album ids " + filter.albums);
            } catch (Throwable t) {
                n = -1;
                all = -1;
                Crash.log(this, "app: the library count could not be read", t);
            }
            final int found = n;
            final int every = all;
            runOnUiThread(() -> {
                libraryCount = found;
                libraryAll = every;
                if (found >= 0) {
                    try {
                        getSharedPreferences("filter", MODE_PRIVATE).edit()
                                .putString("libSig", sig)
                                .putInt("libCount", found)
                                .putInt("libAll", every)
                                .apply();
                    } catch (Throwable ignored) { }
                }
                if (isDestroyed()) return;
                if (tab == DISCOVER && openKey == null)
                    showState(showingFolders() ? folders.isEmpty() : shown.isEmpty());
            });
        });
    }

    private void saveFilter() {
        Set<String> ids = new HashSet<>();
        for (Long id : filter.albums) ids.add(String.valueOf(id));
        getSharedPreferences("filter", MODE_PRIVATE).edit()
                .putStringSet("albums", ids)
                .putLong("from", filter.fromMs)
                .putLong("to", filter.toMs)
                .putInt("type", filter.type)
                .putInt("mode", filter.mode)
                .apply();
        libraryCount = -1;
        libraryCountAsked = false;
    }

    private String filterKindName() {
        return filter.type == 1 ? "صور" : filter.type == 2 ? "فيديو" : "الكل";
    }

    private String filterModeName() {
        return filter.mode == 1 ? "المكرر بس" : filter.mode == 2 ? "التالف بس" : "الكل";
    }

    private String day(long ms) {
        return android.text.format.DateUtils.formatDateTime(this, ms,
                android.text.format.DateUtils.FORMAT_SHOW_DATE | android.text.format.DateUtils.FORMAT_SHOW_YEAR);
    }

    private void countNow(final TextView label) {
        label.setText("بحسب العدد…");
        final Media.Filter copy = new Media.Filter();
        copy.albums.addAll(filter.albums);
        copy.fromMs = filter.fromMs; copy.toMs = filter.toMs;
        copy.type = filter.type; copy.mode = filter.mode;
        loader.execute(() -> {
            final int got = Media.countFiltered(getApplicationContext(), copy);
            final int all = Media.countFiltered(getApplicationContext(), new Media.Filter());
            runOnUiThread(() -> label.setText("هتفحص " + got + " من أصل " + all));
        });
    }

    private void pickFilterDate(final boolean from, final Runnable relabel) {
        final Calendar cal = Calendar.getInstance();
        new DatePickerDialog(dialogContext(), (view, y, m, d) -> {
            Calendar pick = Calendar.getInstance();
            pick.clear();
            pick.set(y, m, d, 0, 0, 0);
            long ms = pick.getTimeInMillis();
            if (from) filter.fromMs = ms;
            else {
                pick.add(Calendar.DAY_OF_MONTH, 1);
                filter.toMs = pick.getTimeInMillis();
            }
            relabel.run();
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show();
    }

    /**
     * The album picker used to read every album on the main thread, which on a library of almost
     * nine hundred thousand photos is an ANR, not a slow dialog. The list is read in the background
     * with a "reading" dialog in front, and the picker opens when the list is in hand.
     */
    private void albumFilterDialog(final Runnable after, final Runnable relabel) {
        final AlertDialog busy = new AlertDialog.Builder(dialogContext())
                .setTitle("بقرا الألبومات…")
                .setMessage("لحظات، المكتبة كبيرة.")
                .setCancelable(false)
                .create();
        busy.show();
        loader.execute(() -> {
            List<Folder> got;
            try { got = Media.photoAlbums(MainActivity.this); }
            catch (Throwable t) {
                got = new ArrayList<>();
                Crash.log(MainActivity.this, "app: reading the album list for the filter failed", t);
            }
            final List<Folder> albums = got;
            runOnUiThread(() -> {
                try { busy.dismiss(); } catch (Throwable ignored) { }
                if (isDestroyed()) return;
                if (albums.isEmpty()) {
                    Crash.log(this, "app: the filter found no album to choose from");
                    toast("مفيش ألبومات للاختيار — جرّب تاني");
                    return;
                }
                showAlbumChooser(albums, after, relabel);
            });
        });
    }

    private void showAlbumChooser(final List<Folder> albums, final Runnable after,
                                  final Runnable relabel) {
        final String[] names = new String[albums.size()];
        final boolean[] checked = new boolean[albums.size()];
        for (int i = 0; i < albums.size(); i++) {
            Folder f = albums.get(i);
            long id = bucketOf(f);
            names[i] = f.name;
            checked[i] = filter.albums.contains(id);
        }
        show(new AlertDialog.Builder(dialogContext())
                .setTitle("ألبومات الفحص")
                .setMultiChoiceItems(names, checked, (d, which, isChecked) -> {
                    long id = bucketOf(albums.get(which));
                    if (isChecked) filter.albums.add(id); else filter.albums.remove(id);
                    relabel.run();
                })
                .setPositiveButton("تم", (d, w) -> after.run())
                .setNeutralButton("الكل", (d, w) -> { filter.albums.clear(); relabel.run(); })
                .setNegativeButton("إلغاء", null));
    }

    /** The filter, with the number it lets through, before anything is read. */
    private void filterDialog() {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(6));
        final TextView count = Skin.text(this, "بحسب العدد…", Skin.T_BODY, MUTED, false);
        box.addView(count);
        final TextView albumsLabel = Skin.softButton(this, "", null);
        final TextView fromLabel = Skin.softButton(this, "", null);
        final TextView toLabel = Skin.softButton(this, "", null);
        final TextView typeLabel = Skin.softButton(this, "", null);
        final TextView modeLabel = Skin.softButton(this, "", null);
        LinearLayout.LayoutParams row = new LinearLayout.LayoutParams(-1, dp(42));
        row.topMargin = dp(8);
        box.addView(albumsLabel, row);
        box.addView(fromLabel, row);
        box.addView(toLabel, row);
        box.addView(typeLabel, row);
        box.addView(modeLabel, row);

        new AlertDialog.Builder(dialogContext())
                .setTitle("فلتر الفحص")
                .setView(box)
                .setPositiveButton("تم", (d, w) -> { saveFilter(); refresh(false); })
                .setNeutralButton("امسح الفلتر", (d, w) -> {
                    filter.albums.clear(); filter.fromMs = 0; filter.toMs = 0; filter.type = 0; filter.mode = 0;
                    saveFilter(); refresh(false);
                })
                .setNegativeButton("إلغاء", null)
                .show();

        final Runnable relabel = new Runnable() {
            @Override public void run() {
                albumsLabel.setText("الألبومات: " + (filter.albums.isEmpty() ? "الكل" : filter.albums.size() + " ألبوم"));
                fromLabel.setText("من: " + (filter.fromMs == 0 ? "البداية" : day(filter.fromMs)));
                toLabel.setText("إلى: " + (filter.toMs == 0 ? "النهاية" : day(filter.toMs - 1)));
                typeLabel.setText("النوع: " + filterKindName());
                modeLabel.setText("الوضع: " + filterModeName());
                countNow(count);
            }
        };
        relabel.run();

        albumsLabel.setOnClickListener(v -> albumFilterDialog(relabel, relabel));
        fromLabel.setOnClickListener(v -> pickFilterDate(true, relabel));
        toLabel.setOnClickListener(v -> pickFilterDate(false, relabel));
        typeLabel.setOnClickListener(v -> { filter.type = (filter.type + 1) % 3; relabel.run(); });
        modeLabel.setOnClickListener(v -> { filter.mode = (filter.mode + 1) % 3; relabel.run(); });
    }

    /** The window edges and the dialogs follow the same palette as the views. */
    private void applyWindowTheme() {
        try {
            android.view.Window w = getWindow();
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(BG));
            w.setStatusBarColor(CARD);
            w.setNavigationBarColor(CARD);
            android.view.View decor = w.getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (Skin.NIGHT) {
                flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        } catch (Throwable t) {
            Crash.log(this, "app: the window colours could not be set", t);
        }
    }

    /** Every dialog is built on this context, so it is dark when the app is dark. */
    private Context dialogContext() {
        int theme = Skin.NIGHT ? android.R.style.Theme_Material_Dialog_Alert
                               : android.R.style.Theme_Material_Light_Dialog_Alert;
        return new android.view.ContextThemeWrapper(this, theme);
    }

    private TextView deletePick, movePick;
    private final List<Media> shown = new ArrayList<>();
    private final List<Folder> folders = new ArrayList<>();
    private List<Media> extras = new ArrayList<>();
    private final List<Media> trash = new ArrayList<>();
    private final List<Media> scanItems = new ArrayList<>();
    private final Set<Long> selected = new LinkedHashSet<>();
    private final Map<String, Media> covers = new HashMap<>();
    private final Map<String, Integer> counts = new HashMap<>();
    private final Set<String> asked = new HashSet<>();    private final Button[] tabs = new Button[4];
    private final BaseAdapter adapter = new Adapter();
    private final ExecutorService loader = Executors.newFixedThreadPool(4);

    /** One paged stream. Photos and videos page separately and are merged by date. */
    private static final class Feed {
        final List<Media> buffer = new ArrayList<>();
        long added = -1, id = -1;
        boolean more = true;
        void reset() { buffer.clear(); added = -1; id = -1; more = true; }
    }

    private Feed photos = new Feed(), clips = new Feed();
    private volatile String step = "";

    private int tab = ALL;
    private String openKey = null;
    private Folder current;
    private Button action;
    private LinearLayout topBar, pickBar, navBar, emptyBox, progressCard;
    private GridView grid;
    private TextView title, count, date, emptyIcon, emptyTitle, emptyBody, progressTitle, progressDetail, action2;
    private Button emptyAction;
    private TextView progressLog, stopMove;
    private ProgressBar progressBar;
    private boolean selecting, albumsLoading, pageBusy, countTried, discoverBusy, slowWarn;
    private String loadError;
    private long lastLoad;
    private long pageBucket = -1;
    private String smartKind;
    private final List<Long> smartIds = new ArrayList<>();
    private int smartPos;
    private boolean smartLoading;
    private boolean pageFavorites, more;
    private static List<Folder> albumCache;
    private List<Media> pending = new ArrayList<>();

    /**
     * One move, held outside the screen so it keeps running when he leaves it.
     * Photos are handed to Android in chunks, and each chunk is written to disk right after
     * its own confirmation, so no single request ever carries thousands of files.
     */
    private static final class MoveJob {
        static final Handler UI = new Handler(Looper.getMainLooper());
        static final ExecutorService worker = Executors.newSingleThreadExecutor();
        static final Object LOCK = new Object();
        static final List<Media> waiting = new ArrayList<>();
        static final List<Media> batch = new ArrayList<>();
        static WeakReference<MainActivity> host = new WeakReference<>(null);
        static String album = "", path = "";
        static int total, moved, failed, chunk = MOVE_CHUNK, batchDone;
        static final StringBuilder log = new StringBuilder();
        /** Per-photo destination, used when one move sends photos to many folders at once. */
        static final Map<Long, String> targets = new HashMap<>();
        static volatile boolean active, writing, cancelled, awaitingHost;
    }

    @Override protected void onCreate(Bundle state) {
        takePalette();          // the choice is read before any view exists
        super.onCreate(state);
        Crash.install(getApplicationContext());
        Crash.exitReasons(this);
        final String previous = Crash.read(this);
        Crash.log(this, "app: opened, heap " + Scanner.heap());
        try {
            applyWindowTheme();
            resetScanState("cold start");   // nothing from a previous life may look like a running scan
            loadFilter();
            buildUi(state);
            synchronized (MoveJob.LOCK) {
                if (MoveJob.active && !MoveJob.awaitingHost && MoveJob.batch.isEmpty()) {
                    MoveJob.active = false;
                    MoveJob.cancelled = false;
                    hideProgress();
                    Crash.log(this, "app: a move that was cut off is cleared");
                }
            }
            if (!previous.isEmpty()) showLastCrash(previous);
            // A scan that ended with the app gone carries on by itself, from what it already read.
            if (getSharedPreferences("scan", MODE_PRIVATE).getBoolean("interrupted", false)) {
                grid.postDelayed(() -> {
                    if (isDestroyed() || Scanner.running || Scanner.facesRunning) return;
                    int indexed = Scanner.indexed();
                    toast(indexed > 0
                            ? "بكمّل من الفهرس — " + indexed + " صورة اتقرت قبل كده"
                            : "الفحص اللي كان شغال اتقطع قبل ما يقرا حاجة — هيبدأ من الأول");
                    resumeScan();
                }, 2500);
            }
        } catch (Throwable t) {
            startupError(t);
        }
    }

    /** Last resort: show what broke and save it, so the app opens instead of closing by itself. */
    private void startupError(Throwable t) {
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            final String text = sw.toString();
            try {
                java.io.FileOutputStream out = openFileOutput("crash.txt", MODE_PRIVATE);
                out.write((VERSION + "\n" + text).getBytes("UTF-8"));
                out.close();
            } catch (Throwable ignored) { }
            ScrollView scroll = new ScrollView(this);
            TextView view = new TextView(this);
            view.setText("التطبيق واجه مشكلة وهو بيفتح. ابعت الصورة دي:\n\n" + text);
            view.setTextSize(11);
            view.setTextIsSelectable(true);
            view.setPadding(dp(12), dp(64), dp(12), dp(12));
            scroll.addView(view);
            setContentView(scroll);
        } catch (Throwable ignored) { }
    }

    /** If the last run ended badly, show what was written down before it went. */
    private void showLastCrash(String text) {
        if (text == null || text.isEmpty()) return;
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(10);
        view.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(view);
        show(new AlertDialog.Builder(dialogContext()).setTitle("آخر مرة وقف فيها التطبيق")
                .setView(scroll)
                .setPositiveButton("مسح", (d, w) -> Crash.clear(this))
                .setNeutralButton("إعادة ضبط حالة الفحص", (d, w) -> {
                    resetScanState("he asked for a reset");
                    toast("حالة الفحص رجعت لصفر — دوس «ابدأ الفحص»");
                    refresh(true);
                })
                .setNegativeButton("سيبها", null));
    }

    /** The normal screen. Anything thrown in here is caught above and shown, not fatal. */
    private void buildUi(Bundle state) {
        bars();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        // ---- top bar: title, live count, subtitle, and one action when it is needed ----
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setBackgroundColor(CARD);
        topBar.setElevation(dp(3));
        topBar.setPadding(dp(16), dp(14), dp(16), dp(10));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        title = Skin.text(this, "", Skin.T_TITLE, INK, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView versionTag = Skin.text(this, VERSION, Skin.T_CAPTION, MUTED, false);
        versionTag.setPadding(0, 0, dp(8), 0);
        titleRow.addView(versionTag);
        count = Skin.chip(this, "", ACCENT, SOFT);
        count.setVisibility(View.GONE);
        titleRow.addView(count);
        topBar.addView(titleRow);

        date = Skin.text(this, "", Skin.T_CAPTION, MUTED, false);
        date.setPadding(0, dp(4), 0, 0);
        topBar.addView(date);
        action = Skin.softButton(this, "", null);
        LinearLayout.LayoutParams actionSize = new LinearLayout.LayoutParams(-1, dp(44));
        actionSize.topMargin = dp(10);
        action.setVisibility(View.GONE);
        topBar.addView(action, actionSize);
        action2 = Skin.softButton(this, "", null);
        LinearLayout.LayoutParams action2Size = new LinearLayout.LayoutParams(-1, dp(42));
        action2Size.topMargin = dp(8);
        action2.setVisibility(View.GONE);
        topBar.addView(action2, action2Size);
        scanLogTitle = Skin.text(this, "آخر أحداث الفحص", Skin.T_CAPTION, INK, true);
        scanLogTitle.setPadding(0, dp(10), 0, 0);
        scanLogTitle.setVisibility(View.GONE);
        topBar.addView(scanLogTitle);
        scanLogView = Skin.text(this, "", Skin.T_CAPTION, MUTED, false);
        scanLogView.setPadding(0, dp(8), 0, 0);
        scanLogView.setLineSpacing(dp(2), 1f);
        scanLogView.setVisibility(View.GONE);
        topBar.addView(scanLogView);
        root.addView(topBar);

        // ---- selection bar: replaces the action area while photos are picked ----
        pickBar = new LinearLayout(this);
        pickBar.setOrientation(LinearLayout.HORIZONTAL);
        pickBar.setGravity(Gravity.CENTER_VERTICAL);
        pickBar.setBackgroundColor(CARD);
        pickBar.setVisibility(View.GONE);
        pickBar.setPadding(dp(6), dp(2), dp(6), dp(6));
        deletePick = Skin.pill(this, "حذف", Skin.DANGER, Skin.DANGER_SOFT,
                v -> { if (inTrash()) purge(picked()); else trashSelection(); });
        movePick = Skin.pill(this, "نقل", ACCENT, SOFT,
                v -> { if (inTrash()) restoreSelection(); else moveSelection(); });
        pickBar.addView(deletePick, cell());
        pickBar.addView(movePick, cell());
        pickBar.addView(Skin.pill(this, "مشاركة", INK, Skin.SURFACE_ALT, v -> shareSelection()), cell());
        pickBar.addView(Skin.pill(this, "الكل", INK, Skin.SURFACE_ALT, v -> selectAll()), cell());
        pickBar.addView(Skin.pill(this, "المزيد", INK, Skin.SURFACE_ALT, v -> moreMenu()), cell());
        pickBar.addView(Skin.pill(this, "إلغاء", MUTED, Skin.SURFACE_ALT, v -> endSelection()), cell());
        root.addView(pickBar);

        // ---- the grid, its empty state and the move progress card ----
        FrameLayout body = new FrameLayout(this);
        grid = new GridView(this);
        grid.setBackgroundColor(BG);
        grid.setFastScrollEnabled(true);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        grid.setClipToPadding(false);
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> {
            if (selecting) { toggle(pos); return; }
            if (showingFolders()) {
                final String key = folders.get(pos).key;
                if (key.startsWith("m:")) { openMonth(key.substring(2)); return; }
                if ("vault".equals(key)) { openVault(); return; }
                current = folders.get(pos);
                openKey = current.key;
                refresh(true);
            } else {
                ViewerActivity.items = new ArrayList<>(shown);
                startActivity(new Intent(this, ViewerActivity.class).putExtra("pos", pos)
                        .putExtra("trash", "trash".equals(openKey)));
            }
        });
        grid.setOnItemLongClickListener((p, v, pos, id) -> {
            if (monthsMode) return true;
            if (!showingFolders()) {
                if (selecting) selectRange(pos); else startSelection(pos);
                return true;
            }
            folderMenu(folders.get(pos));
            return true;
        });
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView v, int state) {
                boolean idle = state == AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
                Thumbs.paused = !idle;
                if (idle) adapter.notifyDataSetChanged();
            }
            @Override public void onScroll(AbsListView v, int first, int visible, int total) {
                showDate(first);
                if (!showingFolders() && total > 0 && first + visible >= total - 20) loadMore();
            }
        });
        body.addView(grid);

        emptyBox = new LinearLayout(this);
        emptyBox.setOrientation(LinearLayout.VERTICAL);
        emptyBox.setGravity(Gravity.CENTER);
        emptyBox.setPadding(dp(34), dp(24), dp(34), dp(24));
        emptyBox.setVisibility(View.GONE);
        emptyIcon = Skin.text(this, "", 40, MUTED, false);
        emptyIcon.setGravity(Gravity.CENTER);
        emptyBox.addView(emptyIcon);
        emptyTitle = Skin.text(this, "", Skin.T_SECTION + 1, INK, true);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyTitle.setPadding(0, dp(12), 0, 0);
        emptyBox.addView(emptyTitle);
        emptyBody = Skin.text(this, "", Skin.T_BODY - 1, MUTED, false);
        emptyBody.setGravity(Gravity.CENTER);
        emptyBody.setLineSpacing(dp(3), 1f);
        emptyBody.setPadding(0, dp(7), 0, 0);
        emptyBox.addView(emptyBody);
        emptyAction = Skin.softButton(this, "", null);
        emptyAction.setVisibility(View.GONE);
        LinearLayout.LayoutParams emptyActionSize = new LinearLayout.LayoutParams(-2, dp(42));
        emptyActionSize.topMargin = dp(18);
        emptyActionSize.gravity = Gravity.CENTER_HORIZONTAL;
        emptyBox.addView(emptyAction, emptyActionSize);
        body.addView(emptyBox);

        progressCard = new LinearLayout(this);
        progressCard.setOrientation(LinearLayout.VERTICAL);
        progressCard.setBackground(Skin.round(this, CARD, Skin.R_CARD));
        progressCard.setElevation(dp(16));
        progressCard.setPadding(dp(18), dp(16), dp(18), dp(14));
        progressCard.setVisibility(View.GONE);
        progressTitle = Skin.text(this, "جارٍ النقل", Skin.T_BODY, INK, true);
        progressCard.addView(progressTitle);
        progressDetail = Skin.text(this, "", Skin.T_CAPTION, MUTED, false);
        progressDetail.setPadding(0, dp(5), 0, dp(12));
        progressCard.addView(progressDetail);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(SOFT));
        progressCard.addView(progressBar, new LinearLayout.LayoutParams(-1, dp(6)));
        progressLog = Skin.text(this, "", Skin.T_MICRO, MUTED, false);
        progressLog.setTypeface(Typeface.MONOSPACE);
        progressLog.setPadding(0, dp(10), 0, 0);
        progressLog.setMaxLines(8);
        progressCard.addView(progressLog);
        stopMove = Skin.pill(this, "إيقاف النقل", Skin.DANGER, Skin.DANGER_SOFT, v -> {
            MoveJob.cancelled = true;
            updateProgress();
        });
        LinearLayout.LayoutParams stopSize = new LinearLayout.LayoutParams(-1, dp(40));
        stopSize.topMargin = dp(14);
        progressCard.addView(stopMove, stopSize);
        FrameLayout.LayoutParams cardPlace = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        cardPlace.setMargins(dp(30), 0, dp(30), 0);
        body.addView(progressCard, cardPlace);
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));

        // ---- bottom navigation ----
        root.addView(Skin.hairline(this));
        navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setBackgroundColor(CARD);
        navBar.setElevation(dp(10));
        navBar.setPadding(dp(6), dp(6), dp(6), dp(6));
        String[] names = {"الصور", "الألبومات", "المفضلة", "الذكاء"};
        for (int i = 0; i < 4; i++) {
            final int n = i;
            tabs[i] = new Button(this, null, android.R.attr.borderlessButtonStyle);
            tabs[i].setText(names[i]);
            tabs[i].setAllCaps(false);
            tabs[i].setTextSize(Skin.T_MICRO);
            tabs[i].setStateListAnimator(null);
            tabs[i].setPadding(0, dp(9), 0, dp(7));
            tabs[i].setGravity(Gravity.CENTER);
            tabs[i].setOnClickListener(v -> {
                if (tab == n && openKey == null) return;
                tab = n;
                openKey = null;
                current = null;
                endSelection();
                refresh(true);
                if (allowed()) loadTrash();
            });
            LinearLayout.LayoutParams tabSize = new LinearLayout.LayoutParams(0, dp(58), 1);
            tabSize.setMargins(dp(3), 0, dp(3), 0);
            navBar.addView(tabs[i], tabSize);
        }
        root.addView(navBar);

        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            topBar.setPadding(dp(16) + i.left, dp(14) + i.top, dp(16) + i.right, dp(10));
            navBar.setPadding(dp(6) + i.left, dp(6), dp(6) + i.right, dp(6) + i.bottom);
            return in;
        });
        setContentView(root);
        loadVault();
        lastLoad = System.currentTimeMillis();
        refresh(false);
        if (!allowed()) ask();
        else { loadTrash(); grid.postDelayed(this::autoScan, 1500); }
    }

    @Override protected void onPause() {
        if (Scanner.running || Scanner.facesRunning) {
            getSharedPreferences("scan", MODE_PRIVATE).edit().putBoolean("interrupted", true).apply();
        }
        resumed = false; // each return gets one attempt to pick the scan up again
        super.onPause();
    }

    /** The scan was cut short when he left: pick it up where it stopped, not from the beginning. */
    private void resumeScan() {
        if (Scanner.running || Scanner.facesRunning || resumed) return;
        if (!getSharedPreferences("scan", MODE_PRIVATE).getBoolean("interrupted", false)) return;
        resumed = true;
        scan(true);
    }

    private boolean resumed;

    /** The system tells us when memory is getting tight, so a kill for memory is not a mystery. */
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            Crash.log(this, "app: memory pressure " + level + trimName(level) + ", heap " + Scanner.heap());
            // The comparison stops by itself before the system has to kill us. Where it reached is
            // already on disk, so «كمّل» picks it up from there.
            if (exactRunning && level >= TRIM_MEMORY_RUNNING_CRITICAL) {
                stopWhy = "الذاكرة ضاقت";
                Media.exactStop = true;
                scanEvent("الذاكرة ضاقت — هيوقف ويحفظ مكانه");
            }
        }
    }

    private static String trimName(int level) {
        switch (level) {
            case TRIM_MEMORY_UI_HIDDEN: return " (the screen is no longer showing the app)";
            case TRIM_MEMORY_RUNNING_CRITICAL: return " (critical, the app is next to be killed)";
            case TRIM_MEMORY_RUNNING_LOW: return " (running low)";
            case TRIM_MEMORY_BACKGROUND: return " (app is in the background)";
            case TRIM_MEMORY_COMPLETE: return " (app is at the end of the list)";
            default: return "";
        }
    }

    @Override protected void onStop() {
        Crash.log(this, "app: off screen" + (isFinishing() ? ", the app finished itself" : ""));
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (exactRunning && Media.exactBusy) {
            Crash.log(this, "exact: the screen closed, the comparison carries on in the background");
            scanEvent("الشاشة اتقفلت — الفحص بيكمل في الخلفية");
        }
        Crash.log(this, "app: destroyed" + (isFinishing() ? ", finished on purpose" : ""));
        if (MoveJob.host.get() == this) MoveJob.host = new WeakReference<>(null);
        super.onDestroy();
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        Crash.log(this, "app: the system says memory is low, heap " + Scanner.heap());
    }

    @Override protected void onResume() {
        super.onResume();
        if (!ViewerActivity.removed.isEmpty()) {
            Set<Long> gone = new HashSet<>(ViewerActivity.removed);
            ViewerActivity.removed.clear();
            forget(gone);
        }
        if (ViewerActivity.changed) {
            ViewerActivity.changed = false;
            reload();
        }
        try {
            attachMove();
            attachScan();
            resumeScan();
        } catch (Throwable ignored) { }
    }

    private boolean scanWasRunning;

    /** Comes back to a scan that kept running while he was in another app. */
    private void attachScan() {
        if (Scanner.running || Scanner.facesRunning) {
            scanWasRunning = true;
            Scanner.listen(this::scanTicked);
            updateTitle();
        } else if (scanWasRunning) {
            scanWasRunning = false;
            Scanner.listen(null);
            updateTitle();
            if (Scanner.error != null) toast(Scanner.error);
            if (!selecting && (tab == DISCOVER || (tab == ALBUMS && openKey == null))) refresh(false);
        }
    }

    private void scanTicked() {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            if (!Scanner.running) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Scanner.running || Scanner.facesRunning) { updateTitle(); return; }
            scanWasRunning = false;
            resumed = false;
            Crash.log(this, "app: scan finished, nothing left running, heap " + Scanner.heap());
            getSharedPreferences("scan", MODE_PRIVATE).edit().putBoolean("interrupted", false).apply();
            if (Scanner.error != null) toast(Scanner.error);
            if ((tab == DISCOVER || (tab == ALBUMS && openKey == null)) && !selecting) refresh(false);
        });
    }

    /** One prompt, once, so the scan can show its notification while it runs in the background. */
    private void askNotifications() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        SharedPreferences sp = getSharedPreferences("scan", MODE_PRIVATE);
        if (sp.getBoolean("askedNotifications", false)) return;
        sp.edit().putBoolean("askedNotifications", true).apply();
        try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 91); }
        catch (Throwable ignored) { }
    }

    /** Comes back to a move that kept running while he was away. */
    private void attachMove() {
        MoveJob.host = new WeakReference<>(this);
        if (!MoveJob.active) { hideProgress(); return; }
        showProgress();
        if (MoveJob.awaitingHost && !MoveJob.writing) {
            MoveJob.awaitingHost = false;
            requestChunk();
        }
    }

    private void bars() {
        getWindow().setStatusBarColor(Skin.SURFACE);
        getWindow().setNavigationBarColor(Skin.SURFACE);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getDecorView().getWindowInsetsController();
            if (c != null) {
                int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(Skin.NIGHT ? 0 : light, light);
            }
        } else if (!Skin.NIGHT) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
    }

    private boolean allowed() {
        if (Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)) return true;
        if (Build.VERSION.SDK_INT >= 33) return granted(Manifest.permission.READ_MEDIA_IMAGES);
        return granted(Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private boolean granted(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    private void ask() {
        String[] p;
        if (Build.VERSION.SDK_INT >= 34) p = new String[]{Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED};
        else if (Build.VERSION.SDK_INT >= 33) p = new String[]{Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO};
        else p = new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
        requestPermissions(p, 1);
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) { reload(); }

    /** Starts the screen over from the first page. Never reads the whole library. */
    private void reload() {
        lastLoad = System.currentTimeMillis();
        loadError = null;
        albumsLoading = false;
        albumCache = null;
        covers.clear();
        counts.clear();
        asked.clear();
        refresh(false);
        loadTrash();
    }

    private boolean fullAccess() {
        if (Build.VERSION.SDK_INT >= 33) return granted(Manifest.permission.READ_MEDIA_IMAGES);
        return granted(Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private void openSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null)));
    }

    /** Explains an empty screen in words, with the one action that fixes it. */
    private void showState(boolean none) {
        if (none) {
            String icon = "🖼", heading = "لا توجد صور", body = "لم يجد التطبيق صورًا في هذا المكان.";
            String button = null;
            Runnable go = null;
            if (!fullAccess()) {
                icon = "🔒";
                heading = allowed() ? "التطبيق شايف صور مختارة بس" : "لا يوجد إذن للصور";
                body = "الفحص محتاج يشوف كل الصور. من الإعدادات اختار «السماح بالكل» ورجع.";
                button = "فتح الإعدادات";
                go = this::openSettings;
            } else if (loadError != null) {
                icon = "⚠️";
                heading = "تعذر التحميل";
                body = loadError;
                button = "إعادة المحاولة";
                go = this::reload;
            } else if (albumsLoading) {
                icon = "🗂";
                heading = "جارٍ تحميل الألبومات";
                body = "لحظات من فضلك...";
            } else if (discoverBusy) {
                icon = "✨";
                heading = "جارٍ تجهيز الفحص";
                body = "لحظات من فضلك...";
            } else if (pageBusy && slowWarn) {
                icon = "⏳";
                heading = "جارٍ تحميل الصور";
                body = "التحميل بياخد وقت أطول من المعتاد. لو وقف تمامًا اضغط إعادة المحاولة.";
                button = "إعادة المحاولة";
                go = this::reload;
            } else if (pageBusy) {
                icon = "🖼";
                heading = "جارٍ تحميل الصور";
                body = "لحظات من فضلك...";
            } else if (tab == DISCOVER && Scanner.running && ourScan) {
                icon = "✨";
                heading = "جارٍ الفحص";
                body = Scanner.done + " من " + Scanner.total + " صورة";
            } else if (tab == DISCOVER && Scanner.error != null) {
                icon = "⚠️";
                heading = "الفحص متوقف";
                body = Scanner.error;
            } else if (inTrash()) {
                icon = "🗑";
                heading = "السلة فاضية";
                body = "الصور المحذوفة تظهر هنا قبل الحذف النهائي.";
            } else if ("xexact".equals(openKey) && exactRunning) {
                icon = "🔍";
                heading = "بيتفحص دلوقتي";
                body = Media.exactTotal <= 0
                        ? "بيجهّز قائمة الملفات اللي ليها نفس الحجم…"
                        : "خلّص " + Media.exactDone + " من " + Media.exactTotal
                        + " مجموعة. بيدوّر على ملفات بنفس الحجم ونفس البصمة، ملف ملف.";
                button = "إيقاف";
                go = () -> { stopWhy = "إنت وقفته"; Media.exactStop = true; scanEvent("طُلب الإيقاف"); };
            } else if ("xexact".equals(openKey) && savedLoading) {
                icon = "📂";
                heading = "بيقرا نتيجة الفحص الأخير";
                body = "لحظات…";
            } else if ("xexact".equals(openKey) && exactStopped) {
                icon = "⏸";
                heading = "الفحص وقف";
                body = "وقف عند " + Media.exactDone + " من " + Media.exactTotal
                        + " مجموعة، ولقى " + exactFound + " صورة مكررة لحد دلوقتي."
                        + " «كمّل» بيكمّل من نفس المكان، و«ابدأ من الأول» بيمسح المكان ويبدأ جديد.";
                button = "كمّل";
                go = () -> loadExact(MODE_RESUME);
            } else if ("xexact".equals(openKey) && exactFinished && exactItems.isEmpty()) {
                icon = "✅";
                heading = "مفيش مكرر بالضبط";
                body = "المقارنة خلصت على " + Media.exactTotal + " مجموعة، مفيش ملفين متطابقين.";
                button = "افحص تاني";
                go = () -> loadExact(MODE_FRESH);
            } else if ("xbroken".equals(openKey)) {
                icon = "⚠️";
                heading = "مفيش ملفات تالفة";
                body = "كل الملفات في الفلتر ده بتتفتح وسليمة.";
            } else if ("xdate".equals(openKey) && monthsMode && months.isEmpty()) {
                icon = "📅";
                heading = "مفيش صور بتاريخ معروف";
                body = "المكتبة مارجعتش أي ملف له تاريخ.";
                button = "إعادة المحاولة";
                go = () -> { months.clear(); loadDate(); };
            } else if ("xdate".equals(openKey) && dateMonth != null && shown.isEmpty()) {
                icon = "📅";
                heading = "مفيش صور في الشهر ده";
                body = "جرّب شهر تاني.";
                button = "رجوع للشهور";
                go = () -> { dateMonth = null; refresh(true); };
            } else if (!showingFolders() && openKey != null) {
                icon = "🗂";
                heading = "مفيش عناصر في الفولدر ده";
                body = "الفولدر ده رجع صفر عنصر. جرّب فولدر تاني أو ارجع للألبومات.";
                button = "رجوع";
                go = () -> { openKey = null; current = null; refresh(false); };
            } else if (tab == ALBUMS) {
                icon = "🗂";
                heading = "لا توجد ألبومات";
                body = "لم يجد التطبيق أي مجلد صور على هذا الجهاز.";
            } else if (tab == FAVORITES) {
                icon = "★";
                heading = "لا توجد مفضلة";
                body = "افتح أي صورة واضغط النجمة لتظهر هنا.";
            } else if (tab == DISCOVER && filter.any()) {
                icon = "🔎";
                boolean measured = libraryCount == 0 && libraryAll > 0;
                heading = measured ? "مفيش صور في الفلتر ده" : "لسه مفيش فحص";
                body = measured
                        ? "الفلتر الحالي (" + filter.summary() + ") مطابق لصفر صورة "
                          + "من أصل " + libraryAll + " صورة في المكتبة.\nغيّر الفلتر أو امسحه."
                        : "الفلتر الحالي (" + filter.summary() + ") متسجل، ولسه مافيش فحص بيه."
                          + "\nلو مش متأكد إنه صح، امسحه وافحص المكتبة كلها.";
                button = "امسح الفلتر وابدأ الفحص";
                go = () -> { clearFilter(); scan(false); };
            } else if (tab == DISCOVER) {
                icon = "✨";
                heading = "لسه مفيش فحص";
                body = (libraryCount > 0
                        ? "صورك في المكتبة (" + libraryCount + " صورة) زي ما هي، والتطبيق شايفها — "
                          + "بس لسه مافحصهاش، فالتبويب ده فاضي."
                        : "صورك في المكتبة زي ما هي، بس التطبيق لسه مافحصهاش، فالتبويب ده فاضي.")
                        + "\nالفحص بيدوّر على التالف والمكرر والوجوه، والنتيجة بتتخزن على الجهاز.";
                button = "ابدأ الفحص";
                go = () -> scan(false);
            }
            int files = showingFolders() ? folders.size() : shown.size();
            String counted;
            if (tab == DISCOVER && openKey == null && files == 0) {
                askLibraryCount();
                counted = libraryCount < 0
                        ? "… عنصر"
                        : libraryCount + " صورة في المكتبة · لسه مفيش فحص";
            } else {
                counted = files + " عنصر";
            }
            if (body != null && !body.isEmpty()) body = body + "\n\n";
            body = (body == null ? "" : body) + VERSION + " · " + counted;
            showEmpty(icon, heading, body, button, go);
        } else {
            emptyBox.setVisibility(View.GONE);
        }
        scanButtons();
        limitedBanner();
    }

    /**
     * The second button under the action bar: the way back to a scan on this screen, whatever state
     * the screen is in. Nothing else shows it.
     */
    private void scanButtons() {
        if (action2 == null) return;
        boolean here = "xexact".equals(openKey);
        if (scanLogView != null) scanLogView.setVisibility(here ? View.VISIBLE : View.GONE);
        if (scanLogTitle != null) scanLogTitle.setVisibility(here ? View.VISIBLE : View.GONE);
        if (!here) { action2.setVisibility(View.GONE); return; }
        // One button that is always here, whatever the scan is doing.
        action2.setText(exactRunning ? "إيقاف وفحص من الأول" : "افحص من الأول");
        action2.setOnClickListener(v -> {
            if (exactRunning || Media.exactBusy) {
                freshAfterStop = true;
                Media.exactStop = true;
                scanEvent("طُلب فحص من الأول — هيقف الحالي ويبدأ");
                showState(true);
                return;
            }
            loadExact(MODE_FRESH);
        });
        action2.setVisibility(View.VISIBLE);
    }

    private java.io.File scanLogFile() { return new java.io.File(getFilesDir(), "scanlog.txt"); }

    private void appendScanLog(String line) {
        java.io.FileOutputStream out = null;
        try {
            out = new java.io.FileOutputStream(scanLogFile(), true);
            out.write((line + "\n").getBytes("UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) { }
        }
    }

    private List<String> readScanLog(int max) {
        List<String> out = new ArrayList<>();
        java.io.BufferedReader r = null;
        try {
            if (!scanLogFile().exists()) return out;
            r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(scanLogFile())));
            String l;
            while ((l = r.readLine()) != null) {
                out.add(l);
                if (out.size() > max) out.remove(0);
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) { }
        }
        return out;
    }

    /** Puts what the file already holds on the screen, so a scan that ran without the app is visible. */
    private void seedScanLog() {
        if (!scanLog.isEmpty()) return;
        for (String line : readScanLog(5)) scanLog.addLast(line);
        if (scanLogView == null) return;
        StringBuilder all = new StringBuilder();
        for (String line : scanLog) {
            if (all.length() > 0) all.append('\n');
            all.append(line);
        }
        scanLogView.setText(all.toString());
    }

    /** The last few things the scan did, on the screen itself, so nothing has to be guessed. */
    private void scanEvent(String what) {
        String at = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date());
        String line = at + "  " + what;
        scanLog.addLast(line);
        while (scanLog.size() > 5) scanLog.removeFirst();
        appendScanLog(line);
        if (scanLogView == null) return;
        StringBuilder all = new StringBuilder();
        for (String row : scanLog) {
            if (all.length() > 0) all.append('\n');
            all.append(row);
        }
        scanLogView.setText(all.toString());
        boolean here = "xexact".equals(openKey);
        scanLogView.setVisibility(here ? View.VISIBLE : View.GONE);
        if (scanLogTitle != null) scanLogTitle.setVisibility(here ? View.VISIBLE : View.GONE);
    }

    private void showEmpty(String icon, String heading, String body, String button, Runnable go) {
        emptyIcon.setText(icon);
        emptyTitle.setText(heading);
        emptyBody.setText(body == null ? "" : body);
        emptyBody.setVisibility(body == null || body.isEmpty() ? View.GONE : View.VISIBLE);
        if (button == null || go == null) {
            emptyAction.setVisibility(View.GONE);
            emptyAction.setOnClickListener(null);
        } else {
            emptyAction.setText(button);
            emptyAction.setVisibility(View.VISIBLE);
            emptyAction.setOnClickListener(v -> go.run());
        }
        emptyBox.setVisibility(View.VISIBLE);
    }

    /** Only part of the library is visible: one quiet line that leads to the full permission. */
    private void limitedBanner() {
        if (!allowed() || fullAccess() || selecting || tab != ALL || openKey != null) return;
        action.setVisibility(View.VISIBLE);
        action.setText("تظهر صور مختارة فقط · اضغط للسماح بالكل");
        action.setOnClickListener(v -> openSettings());
    }

    private boolean showingFolders() {
        if (monthsMode) return true;
        return (tab == ALBUMS || tab == DISCOVER) && openKey == null;
    }

    /** Rebuilds the current screen. Only the first page is fetched here. */
    private void refresh(boolean toTop) {
        endSelection();
        shown.clear();
        folders.clear();
        extras = new ArrayList<>();
        photos = new Feed();
        clips = new Feed();
        pageBucket = -1;
        smartKind = null;
        monthsMode = false;
        pageFavorites = false;
        more = false;
        pageBusy = false;
        countTried = false;
        loadError = null;
        slowWarn = false;
        action.setVisibility(View.GONE);

        if (showingFolders()) {
            if (tab == ALBUMS) buildAlbums();
            else buildDiscover();
        } else {
            openCurrent();
        }
        if (tab == DISCOVER && !showingFolders() && "dups".equals(openKey)) fillExtras();
        if ("dups".equals(openKey) && !extras.isEmpty() && !Scanner.running) {
            action.setVisibility(View.VISIBLE);
            action.setText("حذف النسخ الزائدة (" + extras.size() + ") مع إبقاء نسخة");
            action.setOnClickListener(v -> cleanDuplicates());
        }
        if ("similar".equals(openKey)) fillSimilar();
        if ("xbig".equals(openKey)) loadBig();
        if ("xdate".equals(openKey)) loadDate();
        if ("xexact".equals(openKey)) loadExact(MODE_AUTO);
        if (tab == ALBUMS && openKey == null) {
            action.setVisibility(View.VISIBLE);
            action.setText(query.isEmpty() ? "🔍 بحث في الألبومات والأشخاص" : "بحث: " + query + "  (اضغط للتغيير)");
            action.setOnClickListener(v -> searchDialog());
        }
        if (tab == DISCOVER && openKey == null && filter.any()) {
            action.setVisibility(View.VISIBLE);
            boolean nothing = showingFolders() ? folders.isEmpty() : shown.isEmpty();
            action.setText(nothing
                    ? "مفيش صور في الفلتر ده — غيّر الفلتر أو امسحه"
                    : "الفلتر: " + filter.summary() + " — اضغط للتغيير");
            action.setOnClickListener(v -> filterDialog());
        } else if (tab == DISCOVER && openKey == null) {
            action.setVisibility(View.VISIBLE);
            if (scanItems.isEmpty() && !Scanner.running) {
                action.setText("ابدأ الفحص");
                action.setOnClickListener(v -> scan(false));
            } else {
                action.setText("الفحص والألبومات");
                action.setOnClickListener(v -> discoverMenu());
            }
        }
        for (int i = 0; i < 4; i++) styleTab(i, i == tab);
        columns();
        adapter.notifyDataSetChanged();
        if (toTop) grid.setSelection(0);
        updateTitle();
        showEmptyTrashButton();
        showDate(toTop ? 0 : grid.getFirstVisiblePosition());
        showState(showingFolders() ? folders.isEmpty() : shown.isEmpty());
    }

    private void styleTab(int i, boolean active) {
        int color = active ? ACCENT : MUTED;
        tabs[i].setTextColor(color);
        tabs[i].setTypeface(Typeface.create(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL));
        NavIcon icon = new NavIcon(i, color, getResources().getDisplayMetrics().density);
        icon.setBounds(0, 0, dp(22), dp(22));
        tabs[i].setCompoundDrawables(null, icon, null, null);
        tabs[i].setCompoundDrawablePadding(dp(5));
        tabs[i].setBackground(active ? Skin.round(this, SOFT, 18) : Skin.round(this, Color.TRANSPARENT, 18));
    }

    /** Sets up the open folder: albums page from the system, the rest is already in memory. */
    private void openCurrent() {
        Folder f = current;
        if (f == null) {
            pageFavorites = tab == FAVORITES;
            more = true;
            loadMore();
            return;
        }
        if ("s:selfie".equals(f.key) || "s:edited".equals(f.key)) {
            final boolean selfie = "s:selfie".equals(f.key);
            final Set<Long> ids = selfie ? selfieIds : editedIds;
            if (!exifDone && ids.isEmpty()) {
                showProgress();
                loader.execute(() -> {
                    try {
                        if (scanItems.isEmpty()) {
                            SharedPreferences sp = getSharedPreferences("scan", MODE_PRIVATE);
                            Set<String> keys = new HashSet<>(sp.getStringSet("buckets", new HashSet<String>()));
                            if (keys.isEmpty()) {
                                Set<String> every = new HashSet<>();
                                for (Folder a : Media.albums(getApplicationContext())) every.add(a.key.substring(1));
                                keys = every;
                            }
                            List<Media> items = readChosenAlbums(keys);
                            scanItems.clear();
                            scanItems.addAll(items);
                        }
                        readTags();
                    } catch (Throwable ignored) { }
                    runOnUiThread(() -> {
                        hideProgress();
                        if (isDestroyed()) return;
                        openCurrent();
                    });
                });
                return;
            }
            shown.clear();
            for (Media m : scanItems) if (ids.contains(m.id)) shown.add(m);
            shown.sort((a, b) -> Long.compare(b.key, a.key));
            more = false;
            if (shown.isEmpty()) toast(selfie ? "مفيش صور سيلفي واضحة في مكتبتك" : "مفيش صور معدّلة واضحة");
            return;
        }
        if (f.key.startsWith("s:")) {
            openSmart(f.key.substring(2));
            return;
        }
        if ("trash".equals(f.key)) {
            shown.addAll(trash);
            more = false;
            return;
        }
        if ("xbroken".equals(f.key)) { shown.addAll(brokenItems); more = false; return; }
        if ("xbig".equals(f.key)) { shown.addAll(bigItems); more = false; return; }
        if ("xdate".equals(f.key)) { shown.addAll(dateItems); more = false; return; }
        if ("xexact".equals(f.key)) { shown.addAll(exactItems); more = false; return; }
        if (f.key.startsWith("a")) {
            try {
                pageBucket = Long.parseLong(f.key.substring(1));
                more = true;
                loadMore();
                return;
            } catch (NumberFormatException ignored) {
                pageBucket = -1;
            }
        }
        shown.addAll(f.items);
        if (!"vault".equals(f.key) && !hidden.isEmpty()) shown.removeIf(m -> hidden.contains(m.id));
        more = false;
    }

    private static String smartName(String kind) {
        if ("video".equals(kind)) return "الفيديوهات";
        if ("screens".equals(kind)) return "لقطات الشاشة";
        if ("recording".equals(kind)) return "تسجيلات الشاشة";
        if ("saved".equals(kind)) return "المحفوظة";
        if ("selfie".equals(kind)) return "السيلفي";
        if ("edited".equals(kind)) return "المعدّلة";
        return "الفولدر";
    }

    /**
     * A smart folder reads its ids once (a light _id query), then the rows in groups of four hundred
     * as he scrolls. The tile's number and the items on screen come from the same list, so they agree,
     * and nothing waits for the whole folder before the first picture appears.
     */
    private void openSmart(final String kind) {
        more = false;
        smartKind = kind;
        smartIds.clear();
        smartPos = 0;
        smartLoading = false;
        showProgress();
        loader.execute(() -> {
            final List<Long> ids = Media.smartIds(getApplicationContext(), kind);
            runOnUiThread(() -> {
                hideProgress();
                if (isDestroyed() || !kind.equals(smartKind)) return;
                smartIds.clear();
                smartIds.addAll(ids);
                smartPos = 0;
                shown.clear();
                counts.put("s:" + kind, ids.size());
                more = !ids.isEmpty();
                Crash.log(this, "app: smart folder " + kind + " has " + ids.size() + " items");
                adapter.notifyDataSetChanged();
                updateTitle();
                showState(shown.isEmpty());
                if (ids.isEmpty()) toast("مفيش عناصر في فولدر " + smartName(kind));
                smartPage();
            });
        });
    }

    /** The next four hundred rows of the open smart folder. */
    private void smartPage() {
        if (smartLoading) return;
        if (smartPos >= smartIds.size()) { more = false; return; }
        final String kind = smartKind;
        if (kind == null) return;
        final int from = smartPos, to = Math.min(from + 400, smartIds.size());
        final List<Long> slice = new ArrayList<>(smartIds.subList(from, to));
        final boolean video = "video".equals(kind) || "recording".equals(kind);
        smartLoading = true;
        loader.execute(() -> {
            final Map<Long, Media> rows = Media.rowsById(getApplicationContext(),
                    video ? new ArrayList<Long>() : slice,
                    video ? slice : new ArrayList<Long>());
            runOnUiThread(() -> {
                smartLoading = false;
                if (isDestroyed() || !kind.equals(smartKind)) return;
                for (Long id : slice) {
                    Media m = rows.get(id);
                    if (m != null) shown.add(m);
                }
                smartPos = to;
                more = to < smartIds.size();
                adapter.notifyDataSetChanged();
                updateTitle();
                showState(shown.isEmpty());
            });
        });
    }

    /** Fetches the next page of photos and of videos, then merges them into the grid. */
    private void loadMore() {
        if (smartKind != null) { smartPage(); return; }
        if (pageBusy || !more) return;
        if (photos.buffer.isEmpty() && !photos.more && clips.buffer.isEmpty() && !clips.more) return;
        pageBusy = true;
        step = "بدء";
        final Feed photos = this.photos, clips = this.clips;
        grid.postDelayed(() -> {
            if (pageBusy && photos == this.photos) slow();
        }, SLOW);
        final long bucket = pageBucket;
        final boolean favorites = pageFavorites;
        new Thread(() -> {
            String failure = null;
            try {
                step = "قراءة الصور";
                if (smartKind != null) {
                    Media.Page page = Media.smart(getApplicationContext(), smartKind,
                            photos.added, photos.id, PAGE);
                    photos.buffer.addAll(page.items);
                    photos.added = page.added;
                    photos.id = page.id;
                    photos.more = page.full;
                    clips.more = false;
                } else if (photos.buffer.isEmpty() && photos.more) {
                    Media.Page page = Media.images(getApplicationContext(), bucket, favorites,
                            photos.added, photos.id, PAGE);
                    photos.buffer.addAll(page.items);
                    photos.added = page.added;
                    photos.id = page.id;
                    photos.more = page.full;
                }
                step = "قراءة الفيديو";
                if (clips.buffer.isEmpty() && clips.more) {
                    Media.Page page = Media.videos(getApplicationContext(), bucket, favorites,
                            clips.added, clips.id, PAGE);
                    clips.buffer.addAll(page.items);
                    clips.added = page.added;
                    clips.id = page.id;
                    clips.more = page.full;
                }
            } catch (Throwable t) {
                failure = t.toString();
            }
            final String message = failure;
            runOnUiThread(() -> {
                if (isDestroyed() || photos != this.photos) return;
                pageBusy = false;
                loadError = null;
                if (message != null) {
                    loadError = message;
                    more = false;
                    showState(shown.isEmpty());
                    return;
                }
                slowWarn = false;
                drain();
                adapter.notifyDataSetChanged();
                updateTitle();
                showState(shown.isEmpty());
            });
        }).start();
    }

    private void slow() {
        if (!pageBusy) return;
        slowWarn = true;
        showState(showingFolders() ? folders.isEmpty() : shown.isEmpty());
    }

    /** Merges the two ordered buffers into the grid, newest first. */
    private void drain() {
        while (true) {
            Media a = photos.buffer.isEmpty() ? null : photos.buffer.get(0);
            Media b = clips.buffer.isEmpty() ? null : clips.buffer.get(0);
            if (a == null && b == null) break;
            if (a == null) shown.add(clips.buffer.remove(0));
            else if (b == null) shown.add(photos.buffer.remove(0));
            else if (a.key >= b.key) shown.add(photos.buffer.remove(0));
            else shown.add(clips.buffer.remove(0));
        }
        if (!hidden.isEmpty()) shown.removeIf(m -> hidden.contains(m.id));
        more = photos.more || clips.more;
    }

    private void loadTrash() {
        loader.execute(() -> {
            List<Media> got;
            try { got = Media.loadTrash(getApplicationContext()); }
            catch (Throwable t) { got = new ArrayList<>(); }
            final List<Media> result = got;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                trash.clear();
                trash.addAll(result);
                if (showingFolders()) {
                    showTrashFolder();
                    adapter.notifyDataSetChanged();
                    updateTitle();
                    showState(folders.isEmpty());
                }
                if ("trash".equals(openKey)) {
                    shown.clear();
                    shown.addAll(trash);
                    if (!hidden.isEmpty()) shown.removeIf(m -> hidden.contains(m.id));
                    more = false;
                    adapter.notifyDataSetChanged();
                    updateTitle();
                    showState(shown.isEmpty());
                    showEmptyTrashButton();
                }
            });
        });
    }

    private boolean inTrash() { return "trash".equals(openKey); }

    private void showTrashFolder() {
        for (Iterator<Folder> it = folders.iterator(); it.hasNext(); )
            if ("trash".equals(it.next().key)) it.remove();
        if (trash.isEmpty()) return;
        Folder bin = new Folder("trash", "🗑 سلة المحذوفات");
        bin.items.addAll(trash);
        covers.remove("trash");
        counts.remove("trash");
        folders.add(0, bin);
    }

    private void showEmptyTrashButton() {
        if (!inTrash() || selecting) return;
        action.setVisibility(shown.isEmpty() ? View.GONE : View.VISIBLE);
        action.setText("إفراغ السلة (حذف نهائي)");
        action.setOnClickListener(v -> purge(new ArrayList<>(shown)));
    }

    private final List<Media> opQueue = new ArrayList<>();
    private int opCode;
    private int opSeq;
    private boolean opAnswered;
    private static final int REQ_UNTRASH = 17;
    private final List<Media> restorePending = new ArrayList<>();
    private final List<Media> restoreQueue = new ArrayList<>();
    private int restoreOk, restoreBad;
    private final List<Media> restoreLeft = new ArrayList<>();

    // the three new screens
    private final List<Media> bigItems = new ArrayList<>();
    private final Media.Filter filter = new Media.Filter();
    private final List<Media> brokenItems = new ArrayList<>();
    private boolean corruptRunning;

    private final List<Media.Month> months = new ArrayList<>();
    private boolean monthsMode;
    private String dateMonth;
    private final List<Media> dateItems = new ArrayList<>();
    private final List<Media> exactItems = new ArrayList<>();
    private final List<Media> exactExtras = new ArrayList<>();
    private String dateLabel = "";
    private int anchor = -1;
    private String restoreWhy = "";

    /** Permanent deletion of the given photos, all of them, 200 per system confirmation. */
    private void purge(List<Media> list) {
        if (list.isEmpty()) return;
        final List<Media> all = new ArrayList<>(list);
        show(new AlertDialog.Builder(dialogContext()).setTitle("حذف نهائي")
                .setMessage("سيتم حذف " + all.size() + " عنصر نهائياً ولا يمكن التراجع.")
                .setPositiveButton("حذف", (d, w) -> startOp(REQ_PURGE, all))
                .setNegativeButton("إلغاء", null));
    }

    /** Runs delete / trash / restore on every photo given, one confirmation per slice of 200. */
    private void startOp(int code, List<Media> list) {
        if (list.isEmpty()) return;
        opQueue.clear();
        opQueue.addAll(list);
        opCode = code;
        nextOp();
    }

    private void nextOp() {
        if (opQueue.isEmpty()) return;
        pending = new ArrayList<>(opQueue.subList(0, Math.min(opQueue.size(), opChunk)));
        opQueue.subList(0, pending.size()).clear();
        final List<Media> batch = new ArrayList<>(pending);
        List<Uri> uris = new ArrayList<>();
        for (Media m : batch) uris.add(m.uri);
        final int seq = ++opSeq;
        opAnswered = false;
        try {
            android.app.PendingIntent request = opCode == REQ_PURGE
                    ? MediaStore.createDeleteRequest(getContentResolver(), uris)
                    : MediaStore.createTrashRequest(getContentResolver(), uris, opCode == REQ_TRASH);
            startIntentSenderForResult(request.getIntentSender(), opCode, null, 0, 0, 0);
            // The system can drop the request and never answer: check the files ourselves.
            getWindow().getDecorView().postDelayed(() -> {
                if (seq == opSeq && !opAnswered) settle(opCode, batch, "بدون تأكيد من النظام");
            }, 20000);
        } catch (Throwable e) {
            opAnswered = true;
            if (opChunk > 100) { // the request was too big for the system: halve it and go on
                opChunk = Math.max(100, opChunk / 2);
                opQueue.addAll(0, batch);
                nextOp();
                return;
            }
            opQueue.clear();
            toast("تعذر التنفيذ: " + e.getClass().getSimpleName());
        }
    }

    /** Asks the device what really happened to these photos, then says that instead of a guess. */
    private void settle(final int code, final List<Media> batch, final String how) {
        if (batch.isEmpty()) { if (opQueue.isEmpty()) endSelection(); return; }
        loader.execute(() -> {
            final List<Long> gone = new ArrayList<>();
            int here = 0;
            for (Media m : batch) {
                if (present(m.uri)) here++; else gone.add(m.id);
            }
            final int still = here;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (gone.isEmpty()) {
                    toast("لم يُحذف شيء: " + batch.size() + " لسه على الجهاز (" + how + ")");
                } else if (gone.size() == batch.size()) {
                    toast("تم حذف " + batch.size() + " (" + how + ")");
                } else {
                    toast("تم حذف " + gone.size() + " · فشل " + still + " (" + how + ")");
                }
                if (!gone.isEmpty()) forget(new HashSet<>(gone));
                if (still == 0 && !opQueue.isEmpty()) {
                    MoveJob.UI.postDelayed(this::nextOp, 300);
                } else {
                    opQueue.clear();
                    pending = new ArrayList<>();
                    endSelection();
                }
            });
        });
    }

    /**
     * Takes the photos out of the trash. Only one call is allowed to do that: the system's own
     * untrash request, where MediaProvider moves the file back under its own identity. Clearing
     * IS_TRASHED ourselves is refused on Android 13+ because is_trashed is a placement column:
     * the provider reads that update as a file move by us and answers IllegalArgumentException.
     */
    private void restore(final List<Media> batch) {
        restorePending.clear();
        restoreQueue.clear();
        restoreOk = 0;
        restoreBad = 0;
        restoreWhy = "";
        restoreLeft.clear();
        loader.execute(() -> {
            final Set<String> inTrash = trashIds();
            final List<Media> stuck = new ArrayList<>();
            int ok = 0;
            for (Media m : batch) {
                if (!inTrash.isEmpty() && !inTrash.contains(m.uri.toString())) ok++;
                else stuck.add(m);
            }
            final int done = ok;
            if (stuck.isEmpty()) { runOnUiThread(() -> finishRestore(done, 0, null)); return; }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                restoreOk = done;
                restoreQueue.addAll(stuck);
                nextRestoreChunk();
            });
        });
    }

    /** One untrash request per 200 photos; the system shows its own confirmation for each. */
    private void nextRestoreChunk() {
        restorePending.clear();
        final int take = Math.min(restoreQueue.size(), 200);
        restorePending.addAll(restoreQueue.subList(0, take));
        restoreQueue.subList(0, take).clear();
        final List<Uri> uris = new ArrayList<>();
        for (Media m : restorePending) uris.add(m.uri);
        try {
            startIntentSenderForResult(
                    MediaStore.createTrashRequest(getContentResolver(), uris, false).getIntentSender(),
                    REQ_UNTRASH, null, 0, 0, 0);
        } catch (Throwable e) {
            finishRestore(restoreOk, restorePending.size() + restoreQueue.size(),
                    e.getClass().getSimpleName());
        }
    }

    /** The system answered the untrash request: read the trash list again and say what happened. */
    private void applyRestore(final boolean granted) {
        if (restorePending.isEmpty() && restoreQueue.isEmpty()) { finishRestore(restoreOk, 0, null); return; }
        if (!granted) {
            finishRestore(restoreOk, restorePending.size() + restoreQueue.size(), "رفضت الموافقة");
            return;
        }
        final List<Media> list = new ArrayList<>(restorePending);
        restorePending.clear();
        loader.execute(() -> {
            Set<String> after = new HashSet<>();
            final List<Media> left = new ArrayList<>();
            for (int attempt = 0; attempt < 8; attempt++) { // the provider moves the file: give it a moment
                after = trashIds();
                left.clear();
                for (Media m : list) if (after.contains(m.uri.toString())) left.add(m);
                if (left.isEmpty()) break;
                try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            }
            int ok = 0;
            for (Media m : list) if (!after.contains(m.uri.toString())) ok++;
            final String why = left.isEmpty() ? "" : explain(left);
            final int good = ok, bad = left.size();
            final List<Media> stayed = new ArrayList<>(left);
            runOnUiThread(() -> {
                restoreOk += good;
                restoreBad += bad;
                restoreLeft.addAll(stayed);
                if (!why.isEmpty()) restoreWhy = why;
                if (restoreQueue.isEmpty()) finishRestore(restoreOk, restoreBad, null);
                else nextRestoreChunk();
            });
        });
    }

    /** Groups what is still in the trash by the reason its own row shows. */
    private String explain(final List<Media> left) {
        final Map<String, Integer> kinds = new LinkedHashMap<>();
        for (Media m : left) {
            final String k = whyLeft(m);
            final Integer n = kinds.get(k);
            kinds.put(k, n == null ? 1 : n + 1);
        }
        final StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Integer> e : kinds.entrySet()) {
            if (b.length() > 0) b.append(" · ");
            b.append(e.getValue()).append(" ").append(e.getKey());
        }
        return b.toString();
    }

    /** The one fact about this row that explains why the system kept it in the trash. */
    private String whyLeft(Media m) {
        Cursor q = null;
        try {
            q = getContentResolver().query(m.uri, new String[]{
                    MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                    MediaStore.MediaColumns.DATE_EXPIRES,
                    MediaStore.MediaColumns.IS_PENDING,
                    MediaStore.MediaColumns.DATA}, null, null, null);
            if (q == null || !q.moveToNext()) return "صف مش موجود";
            final String owner = q.getString(0);
            final long expires = q.getLong(1);
            final int pending = q.getInt(2);
            final String data = q.getString(3);
            if (expires > 0 && expires < System.currentTimeMillis() / 1000) return "منتهي الصلاحية";
            if (pending == 1) return "معلّق";
            if (owner != null && !owner.isEmpty() && !owner.equals(getPackageName())) return "ملك " + owner;
            if (data == null || data.isEmpty()) return "بلا مسار";
            if (!new java.io.File(data).exists()) return "ملفه مش موجود";
            return "سبب مش معروف";
        } catch (Throwable t) {
            return t.getClass().getSimpleName();
        } finally {
            if (q != null) q.close();
        }
    }

    private void finishRestore(int back, int failed, String why) {
        int total = back + failed;
        String text;
        if (failed == 0) text = "تم إرجاع " + back;
        else if (back == 0) text = "لم تُرجع " + total + (why == null ? "" : " (" + why + ")");
        else text = "تم إرجاع " + back + " · فشل " + failed + " من " + total
                + (why == null ? "" : " (" + why + ")");
        toast(text);
        if (failed > 0 && !restoreWhy.isEmpty()) {
            show(new AlertDialog.Builder(dialogContext()).setTitle("اللي فضي في المهملات")
                    .setMessage(restoreWhy)
                    .setPositiveButton("حسناً", null));
        }
        if (failed > 0 && !restoreLeft.isEmpty()) offerCopyRestore(new ArrayList<>(restoreLeft));
        restoreLeft.clear();
        restoreWhy = "";
        restoreBad = 0;
        restoreQueue.clear();
        restorePending.clear();
        opQueue.clear();
        pending = new ArrayList<>();
        endSelection();
        reload();
    }

    // ---- last resort: copy the bytes out of the trash into a file this app owns ----

    private static final String COPY_FOLDER = Environment.DIRECTORY_PICTURES + "/Restored/";

    /** Offered when the system leaves photos in the trash: read the bytes, write a new file. */
    private void offerCopyRestore(final List<Media> list) {
        if (list.isEmpty() || isFinishing()) return;
        show(new AlertDialog.Builder(dialogContext()).setTitle("إرجاع بالنسخ")
                .setMessage(list.size() + " صورة النظام رفض يخرجها من المهملات. أنسخهم كملفات جديدة؟ "
                        + "نفس الاسم ونفس المجلد وتاريخ التصوير، والأصل يفضل في المهملات لحد ما تفضيها.")
                .setPositiveButton("انسخهم", (d, w) -> copyRestore(list))
                .setNegativeButton("لا", null));
    }

    /** No permission dialog in this path: the app creates the file, so nothing can refuse it. */
    private void copyRestore(final List<Media> list) {
        toast("جارٍ النسخ: " + list.size());
        loader.execute(() -> {
            int ok = 0, bad = 0;
            String why = null;
            for (Media m : list) {
                String err = copyOne(m, false);
                if (err != null) err = copyOne(m, true); // second try into Pictures/Restored
                if (err == null) ok++;
                else { bad++; if (why == null) why = err; }
            }
            final int o = ok, b = bad;
            final String w = why;
            runOnUiThread(() -> {
                toast("اتنسخ " + o + (b > 0 ? " · فشل " + b + (w == null ? "" : " (" + w + ")") : ""));
                reload();
            });
        });
    }

    /** One photo: same name, same folder, same capture date, a brand new row this app owns. */
    private String copyOne(Media m, boolean otherFolder) {
        ContentResolver r = getContentResolver();
        String name = null, mime = null, folder = null;
        long taken = 0, added = 0;
        Cursor q = null;
        try {
            q = r.query(m.uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED},
                    null, null, null);
            if (q != null && q.moveToNext()) {
                name = q.getString(0);
                mime = q.getString(1);
                folder = q.getString(2);
                taken = q.getLong(3);
                added = q.getLong(4);
            }
        } catch (Throwable t) {
            if (q == null) return t.getClass().getSimpleName();
        } finally {
            if (q != null) q.close();
        }
        if (taken <= 0) taken = added * 1000L; // no capture date: keep it where it used to sit
        if (name == null || name.isEmpty()) {
            name = (m.video ? "video-" : "photo-") + m.id + (m.video ? ".mp4" : ".jpg");
        }
        if (mime == null) mime = m.video ? "video/mp4" : "image/jpeg";
        if (otherFolder || folder == null || folder.isEmpty()) folder = COPY_FOLDER;
        final Uri table = m.video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                                  : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
        if (taken > 0) v.put(MediaStore.MediaColumns.DATE_TAKEN, taken);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri out = null;
        try {
            out = r.insert(table, v);
            if (out == null) throw new IllegalStateException("insert فاضي");
            long copied = 0;
            InputStream in = r.openInputStream(m.uri);
            if (in == null) throw new IOException("فتح الأصل فشل");
            OutputStream os = r.openOutputStream(out);
            if (os == null) { in.close(); throw new IOException("فتح الجديد فشل"); }
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) { os.write(buf, 0, n); copied += n; }
            } finally {
                in.close();
                os.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            r.update(out, done, null, null);
            long size = sizeOf(out);
            if (size <= 0 || size != copied) throw new IOException("الحجم " + size + " مش " + copied);
            return null;
        } catch (Throwable t) {
            if (out != null) { try { r.delete(out, null, null); } catch (Throwable ignored) { } }
            return t.getClass().getSimpleName();
        }
    }

    private long sizeOf(Uri uri) {
        Cursor q = null;
        try {
            q = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.SIZE}, null, null, null);
            return q != null && q.moveToNext() ? q.getLong(0) : -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            if (q != null) q.close();
        }
    }

    /** Uris currently sitting in the system trash, straight from MediaStore. Keyed by uri, not by
     * _id, because the images and the videos tables number their rows independently. */
    private Set<String> trashIds() {
        Set<String> ids = new HashSet<>();
        try {
            for (Media m : Media.loadTrash(getApplicationContext())) ids.add(m.uri.toString());
        } catch (Throwable ignored) {
        }
        return ids;
    }

    /** Is this photo still in the gallery right now? A trashed photo is not. */
    private boolean present(Uri uri) {
        Cursor q = null;
        try {
            q = getContentResolver().query(uri, new String[]{"_id"}, null, null, null);
            return q != null && q.moveToNext();
        } catch (Throwable t) {
            return true; // cannot tell, so never claim it was deleted
        } finally {
            if (q != null) q.close();
        }
    }

    private void restoreSelection() {
        final List<Media> list = picked();
        if (!list.isEmpty()) restore(list);
    }

    /** Removes photos from everything on screen without reading the library again. */
    private void forget(Set<Long> ids) {
        dropIds(shown, ids);
        dropIds(scanItems, ids);
        dropIds(trash, ids);
        for (Folder f : folders) dropIds(f.items, ids);
        if (current != null) dropIds(current.items, ids);
        // The album list is rebuilt from the provider after every delete, whether the folders are on
        // screen or we are inside one album: a stale cache is what left the folders tab empty.
        albumCache = null;
        covers.clear();
        counts.clear();
        asked.clear();
        if (tab == ALBUMS || showingFolders()) {
            refresh(false);
        } else {
            adapter.notifyDataSetChanged();
            updateTitle();
            showState(shown.isEmpty());
            showEmptyTrashButton();
        }
        getWindow().getDecorView().removeCallbacks(trashReload);
        getWindow().getDecorView().postDelayed(trashReload, 600); // once, after a burst of deletes
    }

    private final Runnable trashReload = this::loadTrash;

    // ---- albums: names first, counts and covers only for what is on screen ----

    private int albumWaits;

    private void ensureAlbums(Runnable then) {
        if (albumCache != null) { then.run(); return; }
        if (albumsLoading) {
            // Diagnostics only. The latch is never dropped from here: a read that is still in flight
            // or a callback already queued owns it, and clearing it would let two of them run.
            if (++albumWaits == 21) {
                Crash.log(this, "app: the album list has not come back after " + albumWaits
                        + " waits — nothing was reset, the latch is still owned");
                toast("قراءة الألبومات بطيئة لسه — مستني");
            }
            getWindow().getDecorView().postDelayed(() -> ensureAlbums(then), 500);
            return;
        }
        albumWaits = 0;
        albumsLoading = true;
        grid.postDelayed(() -> {
            if (albumsLoading && albumCache == null) { step = "قراءة الألبومات"; slow(); }
        }, SLOW);
        new Thread(() -> {
            List<Folder> got = null;
            String failure = null;
            try { got = Media.albums(getApplicationContext()); }
            catch (Throwable t) { failure = t.toString(); }
            final List<Folder> result = got;
            final String message = failure;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                albumsLoading = false;
                loadError = message;
                if (result == null) {
                    Crash.log(this, "app: the album list could not be read: " + message);
                    toast("تعذر قراءة الألبومات — " + (message == null ? "خطأ غير معروف" : message));
                    showState(folders.isEmpty());
                    return;
                }
                albumCache = result;
                then.run();
            });
        }).start();
    }

    // ---- search, private vault, merge people, "not him", similar photos ----

    private static final String SEP = "\u0001";
    private String query = "";
    private final Set<Long> hidden = new HashSet<>();
    private List<Media> similarExtras = new ArrayList<>();

    private void loadVault() {
        hidden.clear();
        for (String line : getSharedPreferences("vault", MODE_PRIVATE).getStringSet("items", new HashSet<String>())) {
            try { hidden.add(Long.parseLong(line.substring(0, line.indexOf(SEP)))); }
            catch (RuntimeException ignored) { }
        }
    }

    private List<Media> vaultItems() {
        List<Media> out = new ArrayList<>();
        for (String line : getSharedPreferences("vault", MODE_PRIVATE).getStringSet("items", new HashSet<String>())) {
            String[] p = line.split(SEP, -1);
            if (p.length < 9) continue;
            try {
                out.add(new Media(Long.parseLong(p[0]), "1".equals(p[1]), Long.parseLong(p[2]), p[3],
                        "1".equals(p[4]), Long.parseLong(p[5]), Long.parseLong(p[6]), Long.parseLong(p[7]), p[8], 0L));
            } catch (RuntimeException ignored) { }
        }
        out.sort((a, b) -> Long.compare(b.added, a.added));
        return out;
    }

    private void addVault() {
        counts.put("vault", hidden.size());
        folders.add(0, new Folder("vault", "🔒 الخزنة"));
    }

    private void openVault() {
        unlock(() -> {
            Folder v = new Folder("vault", "🔒 الخزنة");
            v.items.addAll(vaultItems());
            current = v;
            openKey = "vault";
            refresh(true);
        });
    }

    private void unlock(final Runnable ok) {
        try {
            android.hardware.biometrics.BiometricPrompt prompt =
                    new android.hardware.biometrics.BiometricPrompt.Builder(this)
                            .setTitle("الخزنة")
                            .setAllowedAuthenticators(
                                    android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
                                            | android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                            .build();
            prompt.authenticate(new CancellationSignal(), getMainExecutor(),
                    new android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                        @Override public void onAuthenticationSucceeded(
                                android.hardware.biometrics.BiometricPrompt.AuthenticationResult r) { ok.run(); }
                        @Override public void onAuthenticationError(int code, CharSequence message) {
                            toast(String.valueOf(message));
                        }
                    });
        } catch (Throwable t) {
            toast("القفل غير متاح: " + t.getClass().getSimpleName());
        }
    }

    private void hide(List<Media> list) {
        SharedPreferences sp = getSharedPreferences("vault", MODE_PRIVATE);
        Set<String> set = new HashSet<>(sp.getStringSet("items", new HashSet<String>()));
        Set<Long> ids = new HashSet<>();
        for (Media m : list) {
            set.add(m.id + SEP + (m.video ? "1" : "0") + SEP + m.bucketId + SEP + m.bucket.replace(SEP, " ") + SEP
                    + (m.favorite ? "1" : "0") + SEP + m.size + SEP + m.modified + SEP + m.added + SEP
                    + m.path.replace(SEP, " "));
            ids.add(m.id);
        }
        if (!sp.edit().putStringSet("items", set).commit()) {
            toast("تعذر الإخفاء: لم يُحفظ شيء");
            return;
        }
        hidden.addAll(ids);
        endSelection();
        forget(ids);
        toast("تم الإخفاء من هذا التطبيق فقط (" + ids.size() + ")");
    }

    private void unhide(List<Media> list) {
        final Set<Long> ids = new HashSet<>();
        for (Media m : list) ids.add(m.id);
        SharedPreferences sp = getSharedPreferences("vault", MODE_PRIVATE);
        Set<String> set = new HashSet<>(sp.getStringSet("items", new HashSet<String>()));
        set.removeIf(line -> {
            try { return ids.contains(Long.parseLong(line.substring(0, line.indexOf(SEP)))); }
            catch (RuntimeException e) { return false; }
        });
        sp.edit().putStringSet("items", set).apply();
        hidden.removeAll(ids);
        dropIds(shown, ids);
        if (current != null) dropIds(current.items, ids);
        albumCache = null;
        endSelection();
        adapter.notifyDataSetChanged();
        updateTitle();
        showState(shown.isEmpty());
        toast("تم الإرجاع (" + ids.size() + ")");
    }

    private void moreMenu() {
        final List<Media> list = picked();
        if (list.isEmpty()) { toast("لم يتم تحديد أي صورة"); return; }
        final boolean inVault = "vault".equals(openKey);
        final boolean person = current != null && current.key.startsWith("p");
        final List<String> labels = new ArrayList<>();
        labels.add(inVault ? "إرجاع من الخزنة" : "🔒 إخفاء في الخزنة");
        if (person) labels.add("ليس هو (إزالة من هذا الشخص)");
        show(new AlertDialog.Builder(dialogContext()).setTitle(list.size() + " محدد")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    if (which == 0) { if (inVault) unhide(list); else hide(list); }
                    else excludeFromPerson(list);
                })
                .setNegativeButton("إلغاء", null));
    }

    private void excludeFromPerson(List<Media> list) {
        if (current == null) return;
        SharedPreferences sp = getSharedPreferences("excluded", MODE_PRIVATE);
        Set<String> set = new HashSet<>(sp.getStringSet("set", new HashSet<String>()));
        Set<Long> ids = new HashSet<>();
        for (Media m : list) {
            ids.add(m.id);
            for (String k : current.keys) set.add(k + ":" + m.id);
        }
        sp.edit().putStringSet("set", set).apply();
        dropIds(shown, ids);
        dropIds(current.items, ids);
        endSelection();
        adapter.notifyDataSetChanged();
        updateTitle();
        showState(shown.isEmpty());
        toast("تمت الإزالة من هذا الشخص");
    }

    /** Long press on a folder: name it, merge it, or move everything inside it into an album. */
    private void folderMenu(final Folder f) {
        final boolean person = f.key != null && f.key.startsWith("p");
        final List<String> items = new ArrayList<>();
        if (person) { items.add("تسمية"); items.add("دمج مع شخص آخر"); }
        items.add("نقل كل اللي في الفولدر لألبوم");
        show(new AlertDialog.Builder(dialogContext()).setTitle(f.name)
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    if (person && which == 0) rename(f);
                    else if (person && which == 1) mergeInto(f);
                    else moveListToAlbum(new ArrayList<>(f.items));
                })
                .setNegativeButton("إلغاء", null));
    }

    private void mergeInto(final Folder f) {
        final List<Folder> others = new ArrayList<>();
        for (Folder g : folders) if (g != f && g.key.startsWith("p") && others.size() < 60) others.add(g);
        if (others.isEmpty()) { toast("لا يوجد أشخاص آخرون"); return; }
        String[] labels = new String[others.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = others.get(i).name + " (" + others.get(i).items.size() + ")";
        show(new AlertDialog.Builder(dialogContext()).setTitle("دمج " + f.name + " مع…")
                .setItems(labels, (d, which) -> {
                    Folder target = others.get(which);
                    SharedPreferences.Editor edit = getSharedPreferences("names", MODE_PRIVATE).edit();
                    for (String k : f.keys) edit.putString(k, target.name);
                    for (String k : target.keys) edit.putString(k, target.name);
                    edit.apply();
                    refresh(false);
                })
                .setNegativeButton("إلغاء", null));
    }

    private void searchDialog() {
        final EditText input = new EditText(this);
        input.setText(query);
        input.setHint("اسم ألبوم أو شخص");
        show(new AlertDialog.Builder(dialogContext()).setTitle("بحث").setView(input)
                .setPositiveButton("بحث", (d, w) -> { query = input.getText().toString().trim(); refresh(false); })
                .setNeutralButton("مسح", (d, w) -> { query = ""; refresh(false); })
                .setNegativeButton("إلغاء", null));
    }

    private void applyQuery() {
        if (query.isEmpty()) return;
        final String q = query.toLowerCase(Locale.ROOT);
        folders.removeIf(f -> !f.name.toLowerCase(Locale.ROOT).contains(q));
    }

    private void fillSimilar() {
        final List<Media> items = scanItems.isEmpty() ? null : new ArrayList<>(scanItems);
        final List<List<Media>> kept = new ArrayList<>(stagedSimilar);
        loader.execute(() -> {
            List<Media> extra = new ArrayList<>();
            List<List<Media>> groups = items == null ? kept : Scanner.similar(items);
            for (List<Media> g : groups) extra.addAll(g.subList(1, g.size()));
            final List<Media> found = extra;
            runOnUiThread(() -> {
                similarExtras = found;
                if ("similar".equals(openKey) && !found.isEmpty() && !Scanner.running && !selecting) {
                    action.setVisibility(View.VISIBLE);
                    action.setText("حذف المتشابهة مع إبقاء الأوضح (" + found.size() + ")");
                    action.setOnClickListener(v -> purge(new ArrayList<>(similarExtras)));
                }
            });
        });
    }

    private boolean autoTried;

    /** Runs the (incremental) scan by itself once per launch, on the albums already chosen. */
    private void autoScan() {
        // It used to start a scan by itself as soon as the smart tab was shown. That read as the app
        // being busy with something he never asked for, and it looked exactly like a stuck scan.
        // Nothing starts now until he taps «ابدأ الفحص».
        autoTried = true;
    }

    /** People folders sit with the albums, built from what the scan already knows. */
    /** The three new screens sit at the top of the albums tab, next to the trash. */
    /** The four smart folders: nothing is decoded, each one is a where clause on the library. */
    private void addSmart() {
        for (Iterator<Folder> it = folders.iterator(); it.hasNext(); )
            if (it.next().key.startsWith("s:")) it.remove();
        folders.add(0, new Folder("s:saved", "⬇ المحفوظة"));
        folders.add(0, new Folder("s:recording", "⏺ تسجيلات الشاشة"));
        folders.add(0, new Folder("s:screens", "📱 لقطات الشاشة"));
        folders.add(0, new Folder("s:video", "🎬 الفيديوهات"));
        folders.add(0, new Folder("s:edited", "✏ المعدّلة"));
        folders.add(0, new Folder("s:selfie", "🤳 السيلفي"));
        prefetchSmartCounts();
    }

    /** The four query folders get their number straight away, so the tile never shows a stale zero. */
    private void prefetchSmartCounts() {
        if (smartCountsAsked) return;
        smartCountsAsked = true;
        loader.execute(() -> {
            final Map<String, Integer> got = new LinkedHashMap<>();
            for (String kind : new String[]{"video", "screens", "recording", "saved"}) {
                int n;
                try { n = Media.smartCount(getApplicationContext(), kind); }
                catch (Throwable t) { n = -1; }
                got.put("s:" + kind, n);
                Crash.log(this, "app: count " + kind + " = " + n);
            }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                counts.putAll(got);
                adapter.notifyDataSetChanged();
            });
        });
    }

    private boolean smartCountsAsked;

    private void addScreens() {
        for (Iterator<Folder> it = folders.iterator(); it.hasNext(); )
            if (it.next().key.startsWith("x")) it.remove();
        folders.add(0, new Folder("xexact", "🧬 المكرر بالضبط"));
        folders.add(0, new Folder("xdate", "🔎 بحث بتاريخ"));
        folders.add(0, new Folder("xbig", "📦 أكبر الملفات"));
    }

    private boolean peopleLoading;

    /** Grouping every face against every person is heavy: it runs in the background, never on the screen. */
    private void addPeople() {
        if (peopleLoading) return;
        if (scanItems.isEmpty() && Scanner.indexed() == 0) return;
        peopleLoading = true;
        final List<Media> items = scanItems.isEmpty() ? null : new ArrayList<>(scanItems);
        loader.execute(() -> {
            final List<Folder> people = items == null
                    ? Scanner.peopleFromIndex(MainActivity.this)
                    : Scanner.people(MainActivity.this, items);
            runOnUiThread(() -> {
                peopleLoading = false;
                if (isDestroyed() || people.isEmpty()) return;
                if (tab != ALBUMS || openKey != null) return;
                folders.addAll(0, people);
                adapter.notifyDataSetChanged();
                updateTitle();
            });
        });
    }

    private void buildAlbums() {
        autoScan();
        if (albumCache != null) {
            folders.addAll(albumCache);
            addSmart();
            addScreens();
            addPeople();
            addVault();
            showTrashFolder();
            applyQuery();
            return;
        }
        ensureAlbums(() -> {
            if (tab != ALBUMS) return;
            folders.clear();
            if (albumCache != null) folders.addAll(albumCache);
            addScreens();
            addPeople();
            addVault();
            showTrashFolder();
            applyQuery();
            if (openKey == null) {
                adapter.notifyDataSetChanged();
                updateTitle();
                showState(folders.isEmpty());
            }
        });
    }

    private void askCover(final Folder f) {
        if (f.key.startsWith("m:")) return;
        if (!asked.add("c" + f.key)) return;
        final long bucket = bucketOf(f);
        if (bucket < 0) return;
        loader.execute(() -> {
            final Media cover = Media.albumCover(getApplicationContext(), bucket);
            runOnUiThread(() -> {
                covers.put(f.key, cover);
                adapter.notifyDataSetChanged();
            });
        });
    }

    private void askCount(final Folder f) {
        if (f.key.startsWith("m:")) return;
        if (!asked.add("n" + f.key)) return;
        final String key = f.key;
        if (key.startsWith("s:")) {
            final String kind = key.substring(2);
            loader.execute(() -> {
                int n;
                if ("selfie".equals(kind)) n = exifDone ? selfieIds.size() : -1;
                else if ("edited".equals(kind)) n = exifDone ? editedIds.size() : -1;
                else n = Media.smartCount(getApplicationContext(), kind);
                final int found = n;
                runOnUiThread(() -> {
                    counts.put(key, found);
                    adapter.notifyDataSetChanged();
                });
            });
            return;
        }
        final long bucket = bucketOf(f);
        if (bucket < 0) {
            // Not an album: its size is only known once it is opened, so it never claims to be empty.
            counts.put(key, -2);
            return;
        }
        loader.execute(() -> {
            final int n = Media.albumCount(getApplicationContext(), bucket);
            runOnUiThread(() -> {
                counts.put(f.key, n);
                adapter.notifyDataSetChanged();
            });
        });
    }

    private static long bucketOf(Folder f) {
        try { return Long.parseLong(f.key.substring(1)); } catch (RuntimeException e) { return -1; }
    }

    // ---- discover: nothing loads until he asks for a scan ----

    private void discoverMenu() {
        SharedPreferences sp = getSharedPreferences("scan", MODE_PRIVATE);
        final boolean chosen = sp.contains("buckets") || sp.getBoolean("all", false);
        final List<String> items = new ArrayList<>();
        items.add("ابدأ الفحص");
        items.add("فحص سريع (كاميرا · واتساب · شاشات · تنزيلات)");
        items.add("اختيار الألبومات للفحص");
        items.add("نقل كل شخص إلى ألبوم حقيقي");
        items.add("حذف الفولدرات الفاضية");
        items.add("المظهر: " + themeName());
        if (Scanner.running) items.add("إيقاف الفحص");
        show(new AlertDialog.Builder(dialogContext()).setTitle("✨ الذكاء")
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    String pick = items.get(which);
                    if (which == 0) {
                        if (chosen) scan(); else chooseAlbums();
                    } else if (which == 1) {
                        quickScan();
                    } else if (which == 2) {
                        chooseAlbums();
                    } else if (which == 3) {
                        movePeople();
                    } else if (which == 4) {
                        emptyFolders();
                    } else if ("المظهر".equals(pick.split(":")[0])) {
                        themeDialog();
                    } else {
                        Scanner.stop = true;
                        toast("سيتم إيقاف الفحص");
                    }
                })
                .setNegativeButton("إلغاء", null));
    }

    // ------------------------------------------------------------ empty folders

    private static final int REQ_EMPTY_TREE = 78;
    /** True when the chooser should open with everything ticked; toggled by "إلغاء التحديد". */
    private boolean emptyTickAll = true;

    /**
     * A folder with no media rows does not exist as far as MediaStore is concerned, so an empty
     * folder can only be found by walking a folder the user picks. Nothing is deleted without that
     * pick, and nothing with a single file in it is ever offered.
     */
    private void emptyFolders() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_EMPTY_TREE);
        } catch (Throwable t) {
            Crash.log(this, "app: the folder picker could not open", t);
            toast("مش قادر أفتح اختيار المجلد على الجهاز ده");
        }
    }

    private void findEmptyFolders(final Uri tree) {
        toast("بيدوّر على الفولدرات الفاضية…");
        loader.execute(() -> {
            final List<Uri> dirs = new ArrayList<>();
            final List<String> labels = new ArrayList<>();
            try {
                String rootId = DocumentsContract.getTreeDocumentId(tree);
                walkForEmpty(tree, rootId, "", dirs, labels, 0);
            } catch (Throwable t) {
                Crash.log(this, "app: walking the picked folder failed", t);
            }
            Crash.log(this, "app: the walk found " + dirs.size() + " empty folders");
            final List<Uri> found = dirs;
            final List<String> names = labels;
            runOnUiThread(() -> showEmptyChooser(found, names));
        });
    }

    /**
     * Returns how many files sit under this folder, so a parent is only empty when everything under
     * it is. Children are added before their parent, which is the order a delete needs.
     */
    private int walkForEmpty(Uri tree, String docId, String path, List<Uri> dirs,
                             List<String> labels, int depth) {
        if (depth > 12) return 1; // too deep to judge: never call it empty
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        List<String> childIds = new ArrayList<>(), childNames = new ArrayList<>();
        int files = 0;
        Cursor q = null;
        try {
            q = getContentResolver().query(children, new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null);
            if (q == null) return 1;
            while (q.moveToNext()) {
                String id = q.getString(0), name = q.getString(1), mime = q.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    childIds.add(id);
                    childNames.add(name == null ? "?" : name);
                } else {
                    files++;
                }
            }
        } catch (Throwable t) {
            Crash.log(this, "app: reading a folder failed: " + path, t);
            return 1;
        } finally {
            if (q != null) q.close();
        }
        int inner = 0;
        for (int i = 0; i < childIds.size(); i++) {
            inner += walkForEmpty(tree, childIds.get(i), path + "/" + childNames.get(i),
                    dirs, labels, depth + 1);
        }
        int total = files + inner;
        if (total == 0 && depth > 0) {
            dirs.add(DocumentsContract.buildDocumentUriUsingTree(tree, docId));
            labels.add(path);
        }
        return total;
    }

    private void showEmptyChooser(final List<Uri> dirs, final List<String> labels) {
        if (dirs.isEmpty()) {
            toast("مفيش فولدرات فاضية في المكان ده");
            return;
        }
        final boolean[] checked = new boolean[dirs.size()];
        Arrays.fill(checked, emptyTickAll);
        String[] shown = new String[dirs.size()];
        for (int i = 0; i < dirs.size(); i++) shown[i] = labels.get(i) + "  ·  0 ملف";
        new AlertDialog.Builder(dialogContext())
                .setTitle("فولدرات فاضية (" + dirs.size() + ")")
                .setMultiChoiceItems(shown, checked, (d, w, isChecked) -> checked[w] = isChecked)
                .setPositiveButton("احذف المحدد", (d, w) -> confirmEmptyDelete(dirs, labels, checked))
                .setNeutralButton(emptyTickAll ? "إلغاء التحديد" : "تحديد الكل", (d, w) -> {
                    emptyTickAll = !emptyTickAll;
                    showEmptyChooser(dirs, labels);
                })
                .setNegativeButton("إغلاق", null)
                .show();
    }

    private void confirmEmptyDelete(final List<Uri> dirs, final List<String> labels,
                                    final boolean[] checked) {
        int picked = 0;
        for (boolean b : checked) if (b) picked++;
        if (picked == 0) { toast("مفيش حاجة محددة"); return; }
        final int count = picked;
        show(new AlertDialog.Builder(dialogContext())
                .setTitle("حذف " + count + " فولدر")
                .setMessage("هيتحذف " + count + " فولدر فاضي نهائيًا. الفولدرات اللي فيها أي ملف مش هتظهر هنا أصلًا.")
                .setPositiveButton("احذف", (d, w) -> deleteEmpty(dirs, labels, checked))
                .setNegativeButton("إلغاء", null));
    }

    private void deleteEmpty(final List<Uri> dirs, final List<String> labels, final boolean[] checked) {
        loader.execute(() -> {
            int ok = 0, refused = 0;
            for (int i = 0; i < dirs.size(); i++) {
                if (!checked[i]) continue;
                try {
                    if (DocumentsContract.deleteDocument(getContentResolver(), dirs.get(i))) {
                        ok++;
                        Crash.log(this, "app: deleted the empty folder " + labels.get(i));
                    } else {
                        refused++;
                        Crash.log(this, "app: Android refused to delete " + labels.get(i));
                    }
                } catch (Throwable t) {
                    refused++;
                    Crash.log(this, "app: deleting " + labels.get(i) + " failed", t);
                }
            }
            final int done = ok, bad = refused;
            runOnUiThread(() -> toast(bad == 0
                    ? "اتحذف " + done + " فولدر فاضي"
                    : "اتحذف " + done + " وفشل " + bad + " — أندرويد رفض الحذف"));
        });
    }

    /**
     * Moves every recognised person's photos into Pictures/People/<name>. A photo showing several
     * people goes to the first (largest) group only, so nothing is copied or duplicated.
     */
    private void movePeople() {
        if (Scanner.running) { toast("انتظر انتهاء الفحص أولاً"); return; }
        // The scan no longer keeps the library in memory, so the person folders come from the index.
        final List<Folder> people = scanItems.isEmpty()
                ? Scanner.peopleFromIndex(this)
                : Scanner.people(this, new ArrayList<>(scanItems));
        if (people.isEmpty()) { toast("لا توجد نتائج فحص بعد — افحص الأول"); return; }
        final Map<Long, String> targets = new LinkedHashMap<>();
        final List<Media> list = new ArrayList<>();
        final Set<String> names = new LinkedHashSet<>();
        for (Folder f : people) {
            String clean = f.name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            if (clean.isEmpty()) clean = "شخص";
            String path = Environment.DIRECTORY_PICTURES + "/People/" + clean + "/";
            for (Media m : f.items) {
                if (targets.containsKey(m.id)) continue;
                targets.put(m.id, path);
                list.add(m);
                names.add(clean);
            }
        }
        if (list.isEmpty()) { toast("لا يوجد أشخاص للنقل"); return; }
        show(new AlertDialog.Builder(dialogContext()).setTitle("نقل الأشخاص")
                .setMessage("سيتم نقل " + list.size() + " صورة إلى " + names.size()
                        + " ألبوم داخل Pictures/People، ألبوم لكل شخص.\n\n"
                        + "سمّ المجلدات أولاً بالضغط المطول لتظهر بأسمائها.\n"
                        + "الصورة اللي فيها أكتر من شخص تروح لأول مجموعة فقط.")
                .setPositiveButton("نقل", (d, w) -> startMove(list, "الأشخاص",
                        Environment.DIRECTORY_PICTURES + "/People/", targets))
                .setNegativeButton("إلغاء", null));
    }

    private void buildDiscover() {
        autoScan();
        if (scanItems.isEmpty() && Scanner.indexed() > 0) { buildDiscoverFromIndex(); return; }
        if (scanItems.isEmpty()) { restoreThenDiscover(); return; }
        final List<Media> items = new ArrayList<>(scanItems);
        discoverBusy = true;
        loader.execute(() -> {
            final List<Folder> out = new ArrayList<>();
            List<Media> extra = new ArrayList<>();
            Folder bad = Scanner.bad(items);
            if (!bad.items.isEmpty()) out.add(bad);
            Folder dups = new Folder("dups", "الصور المكررة");
            for (List<Media> group : Scanner.duplicates(items)) {
                dups.items.addAll(group);
                extra.addAll(group.subList(1, group.size()));
            }
            if (!dups.items.isEmpty()) out.add(dups);
            Folder sim = new Folder("similar", "صور متشابهة");
            for (List<Media> g : Scanner.similar(items)) sim.items.addAll(g);
            if (!sim.items.isEmpty()) out.add(sim);
            out.addAll(Scanner.people(MainActivity.this, items));
            Crash.log(MainActivity.this, "app: folders built from " + items.size() + " photos, "
                    + Scanner.indexed() + " indexed, " + Scanner.facesWithFaces() + " with faces, "
                    + out.size() + " folders");
            final List<Folder> built = out;
            final List<Media> extraItems = extra;
            runOnUiThread(() -> {
                discoverBusy = false;
                if (isDestroyed() || tab != DISCOVER) return;
                folders.clear();
                folders.addAll(built);
                showTrashFolder();
                extras = extraItems;
                if (openKey == null) {
                    adapter.notifyDataSetChanged();
                    updateTitle();
                    showState(folders.isEmpty());
                } else if (built.isEmpty() && !Scanner.running && !Scanner.facesRunning) {
                    // Nothing to show and nothing running: say so instead of leaving a bare screen.
                    toast("الفحص ما لقاش حاجة في الألبوم ده");
                }
            });
        });
    }

    /**
     * The smart folders straight from the index on disk: the broken files and the identical copies,
     * read back only for the photos that actually carry a flag or a shared hash.
     */
    private void buildDiscoverFromIndex() {
        if (discoverBusy) return;
        discoverBusy = true;
        final int indexed = Scanner.indexed();
        loader.execute(() -> {
            final List<Folder> out = new ArrayList<>();
            List<Media> extra = new ArrayList<>();
            try {
                Folder bad = Scanner.badFromIndex(MainActivity.this);
                if (!bad.items.isEmpty()) out.add(bad);
                Folder dups = new Folder("dups", "الصور المكررة");
                for (List<Media> group : Scanner.duplicatesFromIndex(MainActivity.this)) {
                    dups.items.addAll(group);
                    extra.addAll(group.subList(1, group.size()));
                }
                if (!dups.items.isEmpty()) out.add(dups);
                Folder sim = new Folder("similar", "صور متشابهة");
                for (List<Media> g : new ArrayList<>(stagedSimilar)) sim.items.addAll(g);
                if (!sim.items.isEmpty()) out.add(sim);
                out.addAll(Scanner.peopleFromIndex(MainActivity.this));
                Crash.log(this, "app: folders built from the index, " + indexed + " photos, "
                        + out.size() + " folders");
            } catch (Throwable t) {
                Crash.log(this, "app: building the folders from the index failed", t);
            }
            final List<Media> extraItems = extra;
            runOnUiThread(() -> {
                discoverBusy = false;
                if (isDestroyed() || tab != DISCOVER) return;
                folders.clear();
                folders.addAll(out);
                showTrashFolder();
                extras = extraItems;
                if (openKey == null) {
                    adapter.notifyDataSetChanged();
                    updateTitle();
                    showState(folders.isEmpty());
                }
            });
        });
    }

    private boolean restoring, restoreTried;
    private final Set<Long> selfieIds = new HashSet<>();
    private final Set<Long> editedIds = new HashSet<>();
    private volatile boolean exifDone;

    /** Reads the EXIF header of every scanned photo once and remembers selfies and edited copies. */
    private void readTags() {
        if (exifDone) return;
        java.io.File store = new java.io.File(getFilesDir(), "tags.idx");
        if (store.exists()) {
            java.io.BufferedReader r = null;
            try {
                r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(store)));
                String line;
                while ((line = r.readLine()) != null) {
                    int sp = line.indexOf(' ');
                    if (sp < 0) continue;
                    try {
                        long id = Long.parseLong(line.substring(0, sp));
                        if (line.substring(sp + 1).trim().startsWith("s")) selfieIds.add(id);
                        else editedIds.add(id);
                    } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) {
            } finally {
                try { if (r != null) r.close(); } catch (Throwable ignored) { }
            }
            exifDone = true;
            return;
        }
        final List<Media> items = new ArrayList<>(scanItems);
        final java.util.concurrent.atomic.AtomicInteger cursor = new java.util.concurrent.atomic.AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            Thread t = new Thread(() -> {
                int at;
                while ((at = cursor.getAndIncrement()) < items.size()) {
                    Media m = items.get(at);
                    if (m.video) continue;
                    String verdict = tagsOf(m);
                    if (verdict == null) continue;
                    synchronized (selfieIds) {
                        if (verdict.startsWith("s")) selfieIds.add(m.id); else editedIds.add(m.id);
                    }
                }
            });
            t.start();
            threads.add(t);
        }
        for (Thread t : threads) { try { t.join(); } catch (InterruptedException ignored) { } }
        java.io.BufferedWriter out = null;
        try {
            out = new java.io.BufferedWriter(new java.io.OutputStreamWriter(new java.io.FileOutputStream(store)));
            synchronized (selfieIds) {
                for (Long id : selfieIds) out.write(id + " s\n");
                for (Long id : editedIds) out.write(id + " e\n");
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) { }
        }
        exifDone = true;
        Crash.log(this, "app: tags read, " + selfieIds.size() + " selfie, " + editedIds.size() + " edited");
    }

    /** "s" for a selfie, "e" for an edited copy, null when the photo says nothing about itself. */
    private String tagsOf(Media m) {
        String where = (m.path + " " + m.bucket).toLowerCase(java.util.Locale.ROOT);
        boolean editedPath = where.contains("edited") || where.contains("snapseed") || where.contains("lightroom")
                || where.contains("picsart") || where.contains("photoeditor") || where.contains("pixlr")
                || where.contains("معدل");
        boolean selfiePath = where.contains("selfie") || where.contains("سيلفي") || where.contains("front");
        try {
            InputStream in = getContentResolver().openInputStream(m.uri);
            if (in != null) {
                android.media.ExifInterface exif;
                try { exif = new android.media.ExifInterface(in); } finally { in.close(); }
                String all = (safe(exif.getAttribute("LensModel")) + " "
                        + safe(exif.getAttribute(android.media.ExifInterface.TAG_MODEL)) + " "
                        + safe(exif.getAttribute(android.media.ExifInterface.TAG_USER_COMMENT)))
                        .toLowerCase(java.util.Locale.ROOT);
                String software = safe(exif.getAttribute(android.media.ExifInterface.TAG_SOFTWARE))
                        .toLowerCase(java.util.Locale.ROOT);
                if (all.contains("front") || all.contains("selfie") || all.contains("أمام") || all.contains("user facing"))
                    return "s";
                if (!software.isEmpty() && !software.matches(".*(samsung|android|google|camera|one ui|exynos|qualcomm).*"))
                    return "e";
            }
        } catch (Throwable ignored) { }
        if (selfiePath) return "s";
        if (editedPath) return "e";
        return null;
    }

    private static String safe(String v) { return v == null ? "" : v; }

    /**
     * A new version over the old one keeps the index on disk. If nothing is in memory, read the same
     * albums again and build the folders from what is already indexed, instead of scanning 800k again.
     */
    private void restoreThenDiscover() {
        if (restoring || restoreTried) return;
        restoring = true;
        restoreTried = true;
        loader.execute(() -> {
            int indexed = 0;
            List<Media> items = new ArrayList<>();
            try {
                indexed = Scanner.loadIndex(getApplicationContext());
                if (indexed > 0) {
                    // The index already knows the photos. Reading every album again to rebuild the
                    // screen put almost nine hundred thousand rows back in memory, so the smart tab
                    // is built straight from the index instead.
                    Crash.log(this, "app: the index holds " + indexed
                            + " photos, so the smart tab is built from it, not from a library read");
                }
            } catch (Throwable t) {
                Crash.log(this, "app: reading the saved index failed", t);
            }
            final List<Media> got = items;
            final int found = indexed;
            runOnUiThread(() -> {
                restoring = false;
                if (isDestroyed()) return;
                if (found > 0) { buildDiscoverFromIndex(); return; }
                if (got.isEmpty()) {
                    Crash.log(this, "app: nothing to restore, the index had " + found
                            + " photos and the albums came back empty");
                    toast("لسه مفيش فحص محفوظ — ابدأ الفحص");
                    showState(showingFolders() ? folders.isEmpty() : shown.isEmpty());
                    return;
                }
                scanItems.clear();
                scanItems.addAll(got);
                Crash.log(this, "app: continued from the saved index, " + found + " photos indexed");
                toast("كمّلت من الفهرس المحفوظ — مش محتاج فحص تاني");
                buildDiscover();
            });
        });
    }

    private String themeName() {
        int mode = getSharedPreferences("ui", MODE_PRIVATE).getInt("theme", 0);
        return mode == 1 ? "فاتح" : mode == 2 ? "غامق" : "تلقائي (زي النظام)";
    }

    /** Auto follows the phone, and the choice is remembered and applied at once. */
    private void themeDialog() {
        final String[] labels = {"تلقائي (زي النظام)", "فاتح", "غامق"};
        int mode = getSharedPreferences("ui", MODE_PRIVATE).getInt("theme", 0);
        String now = Skin.NIGHT ? "غامق" : "فاتح";
        String saved = mode == 1 ? "فاتح" : mode == 2 ? "غامق" : "تلقائي (زي النظام)";
        show(new AlertDialog.Builder(dialogContext()).setTitle("المظهر")
                .setMessage("المظهر الحالي: " + now + "\nالقيمة المحفوظة: " + saved)
                .setSingleChoiceItems(labels, mode, (d, which) -> {
                    getSharedPreferences("ui", MODE_PRIVATE).edit().putInt("theme", which).apply();
                    d.dismiss();
                    recreate();
                })
                .setNegativeButton("إلغاء", null));
    }

    private void fillExtras() {
        final List<Media> items = scanItems.isEmpty() ? null : new ArrayList<>(scanItems);
        loader.execute(() -> {
            List<Media> extra = new ArrayList<>();
            List<List<Media>> groups = items == null
                    ? Scanner.duplicatesFromIndex(MainActivity.this)
                    : Scanner.duplicates(items);
            for (List<Media> group : groups) extra.addAll(group.subList(1, group.size()));
            final List<Media> found = extra;
            runOnUiThread(() -> {
                extras = found;
                if ("dups".equals(openKey) && !extras.isEmpty() && !Scanner.running) {
                    action.setVisibility(View.VISIBLE);
                    action.setText("انقل " + extras.size() + " نسخة زائدة إلى مجلد المكرر (نسخة تفضل مكانها)");
                    action.setOnClickListener(v -> cleanDuplicates());
                }
            });
        });
    }

    private void scan() { scan(false); }

    /** Broken files only: empty, unreadable, or bytes that do not match the extension. */
    private void runCorrupt() {
        if (corruptRunning) return;
        corruptRunning = true;
        toast("بيدوّر على الملفات التالفة…");
        loader.execute(() -> {
            List<Media> got;
            boolean unread = false;
            try {
                List<long[]> ids = Media.filteredIds(MainActivity.this, filter);
                if (ids == null) {
                    unread = true;
                    got = new ArrayList<>();
                } else {
                    got = Media.brokenOf(MainActivity.this, ids, null);
                }
            } catch (Throwable t) {
                unread = true;
                got = new ArrayList<>();
            }
            final List<Media> found = got;
            final boolean filterUnread = unread;
            runOnUiThread(() -> {
                corruptRunning = false;
                if (isDestroyed()) return;
                if (filterUnread) toast("الفلتر ما اتقراش — جرّب تاني");
                brokenItems.clear();
                brokenItems.addAll(found);
                current = new Folder("xbroken", "⚠️ التالف");
                openKey = "xbroken";
                refresh(true);
                toast(found.isEmpty() ? "مفيش ملفات تالفة في الفلتر ده" : "لقيت " + found.size() + " ملف تالف");
            });
        });
    }

    private void scan(boolean quiet) {
        if (filter.mode == 2) {
            Crash.log(this, "app: the filter says broken only, so the broken check runs instead of a scan");
            runCorrupt();
            return;
        }
        if (!allowed()) { needFullAccess(); return; }
        if (Scanner.running && !ourScan) {
            Crash.log(this, "app: a latch from a scan this screen did not start was cleared before the tap");
            resetScanState("a scan that was not ours was holding it");
        } else if (Scanner.running) {
            Crash.log(this, "app: the scan request was refused because our own scan is still running");
            toast(scanStateText());
            return;
        }
        SharedPreferences sp = getSharedPreferences("scan", MODE_PRIVATE);
        Set<String> chosen = sp.getStringSet("buckets", new HashSet<String>());
        if (sp.getBoolean("all", false)) {
            // every album on the phone, read fresh each time so new folders are included
            ensureAlbums(() -> {
                Set<String> every = new HashSet<>();
                if (albumCache != null) for (Folder a : albumCache) every.add(a.key.substring(1));
                runScan(every, quiet);
            });
            return;
        }
        if (chosen.isEmpty()) {
            Crash.log(this, "app: no album was chosen and all is off, so the album picker opened instead");
            chooseAlbums();
            return;
        }
        runScan(new HashSet<>(chosen), quiet);
    }

    private boolean scanStarting;

    /**
     * Where the scan actually is. It used to be one boolean, which could not tell "being prepared"
     * from "stuck forever", so a scan that never started looked identical to one that was running.
     */
    private static final int S_IDLE = 0, S_PREPARING = 1, S_RUNNING = 2, S_FINISHED = 3, S_FAILED = 4;
    /** True only for a scan this screen started in this process. Anything else is not ours. */
    private volatile boolean ourScan;
    private volatile int scanState = S_IDLE;
    private volatile String scanStateWhy = "";
    /** Which step of the walk is running: reading ids, reading rows, or indexing a slice. */
    private volatile String stagedStage = "";

    private static String stateName(int s) {
        switch (s) {
            case S_PREPARING: return "preparing";
            case S_RUNNING: return "running";
            case S_FINISHED: return "finished";
            case S_FAILED: return "failed";
            default: return "idle";
        }
    }

    private void setScanState(int s, String why) {
        scanState = s;
        scanStateWhy = why == null ? "" : why;
        scanStarting = (s == S_PREPARING);
        Crash.log(this, "app: scan state -> " + stateName(s)
                + (scanStateWhy.isEmpty() ? "" : " (" + scanStateWhy + ")"));
        runOnUiThread(this::updateTitle);
    }

    /**
     * Puts everything back to idle: no background job, no service, no notification, no latch, no
     * cursor. This is what runs on a cold start, and what the visible reset button runs.
     */
    private void resetScanState(String why) {
        try { ScanJob.cancel(this); } catch (Throwable ignored) { }
        try { ScanService.stopAll(this); } catch (Throwable ignored) { }
        try { Scanner.hardReset(this); } catch (Throwable ignored) { }
        ourScan = false;
        stagedRunning = false;
        stagedDone = 0;
        stagedIndexed = 0;
        stagedMore = false;
        stagedStage = "";
        stagedFolder = "";
        try { getSharedPreferences("scan", MODE_PRIVATE).edit().remove("cursor").apply(); } catch (Throwable ignored) { }
        scanState = S_IDLE;
        scanStateWhy = why == null ? "" : why;
        scanStarting = false;
        Crash.log(this, "app: the scan state was reset to idle (" + scanStateWhy + ")");
        runOnUiThread(() -> { if (title != null) updateTitle(); });
    }

    /** What the scan is doing, in words, for the snackbar and the status line. */
    private String scanStateText() {
        switch (scanState) {
            case S_PREPARING:
                return "بجهّز الفحص" + (Media.idsRead > 0 ? " · قرأت " + Media.idsRead + " عنوان" : "")
                        + (stagedFolder.isEmpty() ? "" : " · " + stagedFolder);
            case S_RUNNING: {
                String where = stagedFolder.isEmpty() ? "" : " · " + stagedFolder;
                if ("ids".equals(stagedStage))
                    return "بقرا عناوين " + (stagedFolder.isEmpty() ? "الألبومات" : stagedFolder)
                            + " · " + Media.idsRead + " عنوان";
                if ("rows".equals(stagedStage))
                    return "بقرا الصور " + Media.rowsRead + " من " + Media.rowsWant + where;
                int done = Math.min(stagedTotal, stagedDone + Scanner.done);
                return "بفهرس " + done + " من " + stagedTotal + where;
            }
            case S_FINISHED: return "الفحص خلص";
            case S_FAILED: return "الفحص ما كمّلش" + (scanStateWhy.isEmpty() ? "" : " · " + scanStateWhy);
            default: return "مفيش فحص شغال";
        }
    }

    /**
     * The scan of 4.17, on top of the index of 4.50: one album at a time, twenty thousand photos at
     * most in memory, a counter that ticks on a timer instead of on every photo, and the smart
     * folders built from the index at the end. Nothing the size of the library is ever held.
     */
    private void runScan(final Set<String> buckets, boolean quiet) {
        if (Scanner.running && !ourScan) {
            // A latch nobody on this screen owns: a leftover job, or a process that died mid-scan.
            // Clear it instead of refusing the tap.
            Crash.log(this, "app: a scan this screen did not start was holding the latch, so it was cleared");
            resetScanState("a scan that was not ours was holding it");
        }
        if (Scanner.running && ourScan) { toast(scanStateText()); return; }
        synchronized (this) {
            if (scanState == S_PREPARING || scanState == S_RUNNING) {
                // Say where it is, not just "already preparing": a dead end with no reason is what
                // made this look frozen.
                Crash.log(this, "app: a scan request came in while the state was " + stateName(scanState));
                toast(scanStateText());
                return;
            }
            setScanState(S_PREPARING, "asked for");
        }
        if (!fullAccess()) { setScanState(S_FAILED, "the app can only see chosen photos"); needFullAccess(); return; }
        if (buckets.isEmpty() && !filter.any()) {
            Crash.log(this, "app: the scan had no album to read, so it did not start");
            setScanState(S_FAILED, "no album was chosen");
            showEmptyScan(EMPTY_NO_ALBUM);
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (!quiet) toast("جارٍ تجهيز الفحص...");
        armScanWatchdog(buckets, quiet);
        loader.execute(() -> {
            try {
                walkAndScan(buckets);
            } catch (Throwable t) {
                Crash.log(this, "app: the scan stopped", t);
                stagedRunning = false;
                setScanState(S_FAILED, t.getClass().getSimpleName());
                runOnUiThread(() -> {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    showScanProblem("الفحص وقف",
                            "حصل خطأ (" + t.getClass().getSimpleName() + ") قبل ما الفحص يقرا صور.\n\n"
                                    + "الفحص مش شغال دلوقتي، وتقدر تجرب تاني.",
                            "app: said the scan stopped with a reason");
                });
            }
        });
    }

    private long scanRequestedAt;

    /**
     * Three seconds after a scan is asked for, if it has not really started, this writes down every
     * latch and what is still alive. It is diagnostics only: nothing is reset and nothing is retried
     * while a walk or a scan could still be running, because a second scan would race the index.
     * The one latch it clears is one that is provably stale, meaning nothing is running anywhere.
     */
    private void armScanWatchdog(final Set<String> buckets, final boolean quiet) {
        scanRequestedAt = System.currentTimeMillis();
        final android.os.Handler ui = new android.os.Handler(getMainLooper());
        ui.postDelayed(() -> {
            if (isDestroyed()) return;
            if (Scanner.lastStartAt >= scanRequestedAt) return; // it started, just slowly
            final boolean walkAlive = stagedRunning;
            final boolean scannerAlive = Scanner.running || Scanner.busy;
            Crash.log(this, "app: the scan never started — running=" + Scanner.running
                    + " busy=" + Scanner.busy + " scanStarting=" + scanStarting
                    + " albumsLoading=" + albumsLoading + " walk=" + walkAlive
                    + " walked=" + stagedDone + " — diagnostics only, nothing was reset");
            // Nothing is cleared here, not even a latch that looks stale: a queued callback or an
            // in-flight query can still own it, and clearing it could start a second scan over the
            // same index. The state above is the whole point of this check.
            toast(walkAlive || scannerAlive
                    ? "الفحص بيتجهز لسه — استنى شوية"
                    : "الفحص ما بدأش — الحالة اتسجلت في اللوج");
        }, 3000);
        // Twelve seconds in, if the scan has not read one photo, say what it is waiting on and give
        // him a way out. It never clears the state by itself: only his tap does.
        ui.postDelayed(() -> {
            if (isDestroyed()) return;
            if (scanState != S_PREPARING && !(scanState == S_RUNNING && stagedDone == 0)) return;
            if (stagedDone > 0 || Scanner.done > 0) return;
            final int readIds = Media.idsRead;
            final int rowsRead = Media.rowsRead, rowsWant = Media.rowsWant;
            final String stage = stagedStage;
            final String where = stagedFolder.isEmpty() ? "الألبومات المختارة" : stagedFolder;
            final String step = "ids".equals(stage) ? "بقرا عناوين " + where
                    : "rows".equals(stage) ? "بقرا صور " + where + " · " + rowsRead + " من " + rowsWant
                    : "index".equals(stage) ? "بفهرس " + where + " · " + (stagedDone + Scanner.done) + " من " + stagedTotal
                    : "لسه بيبدأ";
            Crash.log(this, "app: nothing read after 12s — state=" + stateName(scanState)
                    + " stage=" + stage + " idsRead=" + readIds + " rows=" + rowsRead + "/" + rowsWant
                    + " indexed=" + (stagedDone + Scanner.done) + " reading=" + Media.idsReading
                    + " albumsLoading=" + albumsLoading + " scanner=" + Scanner.running
                    + "/" + Scanner.busy + " walk=" + stagedRunning);
            show(new AlertDialog.Builder(dialogContext())
                    .setTitle("الفحص لسه مكملش أول جزء")
                    .setMessage("دلوقتي: " + step + "\n\n"
                            + (readIds > 0 ? "قرأ " + readIds + " عنوان من الألبومات\n" : "")
                            + "الفحص شغال لكن ببطء على الجزء ده. سيب الشاشة مفتوحة شوية، "
                            + "أو اقفله وجرب تختار ألبوم واحد بس.")
                    .setPositiveButton("استنى", null)
                    .setNegativeButton("اقفل الفحص", (d, w) -> {
                        Scanner.stop = true;
                        stagedRunning = false;
                        setScanState(S_FAILED, "cancelled while preparing");
                        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        toast("الفحص اتقفل — تقدر تبدأ من جديد");
                    }));
        }, 12000);
    }

    /** How many photos one pass holds at most. An album bigger than this is walked in slices. */
    private static final int SCAN_SLICE = 1000;
    /** How many photos one tap of «ابدأ الفحص» reads before it stops and offers to continue. */
    private static final int CHUNK = 25000;
    private volatile boolean stagedMore;
    /** The counter ticks on a timer, not on every photo: 4.17 did the same. */
    private static final long TICK_MS = 700;

    private volatile boolean stagedRunning;
    /** Similar shots, kept from each slice as it is indexed: the index alone cannot rebuild these. */
    private final List<List<Media>> stagedSimilar = new ArrayList<>();
    private volatile int stagedDone, stagedTotal, stagedIndexed;
    private volatile String stagedFolder = "";

    /**
     * Walks the filter, or the chosen albums one by one. Each album is read as ids, cut into slices,
     * and each slice is read, indexed and dropped before the next one starts.
     */
    private void walkAndScan(Set<String> buckets) {
        List<long[]> ids = null;
        List<Long> albums = new ArrayList<>();
        startScanTicker();
        Crash.log(this, "app: the scan is counting " + (filter.any()
                ? "the filter (" + filter.summary() + ")"
                : buckets.size() + " albums") + ", heap " + Scanner.heap());
        if (filter.any()) {
            ids = Media.filteredIds(this, filter);
            if (ids == null) {
                // The filter query itself failed. That is not an empty filter and it is not a reason
                // to fall back to the albums: say it failed and stop here.
                Crash.log(this, "app: the filter query failed, so the scan did not start — nothing was widened");
                stagedRunning = false;
                setScanState(S_FAILED, "the filter query failed");
                runOnUiThread(() -> {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    showScanProblem("الفلتر ما اتقراش",
                            "الموبايل رفض استعلام الفلتر (" + filter.summary() + ")، فمفيش نتيجة أقراها.\n\n"
                                    + "ده مش معناه إن مفيش صور — معناه إن القراءة نفسها فشلت. جرّب تاني، أو امسح الفلتر.",
                            "app: said the filter could not be read");
                });
                return;
            }
            stagedTotal = ids.size();
            Crash.log(this, "app: the scan walks the filter (" + filter.summary() + "), "
                    + stagedTotal + " photos, " + SCAN_SLICE + " a slice");
        } else {
            for (String k : buckets) {
                try { albums.add(Long.parseLong(k)); } catch (Throwable ignored) { }
            }
            int total = 0;
            for (Long b : albums) {
                int n = Media.albumCount(this, b);
                if (n > 0) total += n;   // -1 is "no answer", not an empty album
            }
            stagedTotal = total;
            Crash.log(this, "app: the scan walks " + albums.size() + " albums, " + total + " photos");
        }
        if (stagedTotal <= 0 && !anyAlbumHasRows(albums)) {
            Crash.log(this, "app: the scan found nothing to read, so it said so");
            stagedRunning = false;
            setScanState(S_FAILED, "nothing to read");
            final boolean byFilter = ids != null;
            runOnUiThread(() -> {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                showEmptyScan(byFilter ? EMPTY_FILTER : EMPTY_ALBUMS);
            });
            return;
        }
        stagedDone = 0;
        stagedIndexed = 0;
        stagedFolder = "";
        stagedSimilar.clear();
        stagedRunning = true;
        ourScan = true;
        setScanState(S_RUNNING, stagedTotal + " photos to read");
        try { ScanService.start(this); } catch (Throwable ignored) { }

        // One tap does one bounded chunk and remembers where it stopped, so a 455,000 photo library
        // never has to be swallowed in a single silent run. The next tap continues from the cursor.
        final SharedPreferences sp = getSharedPreferences("scan", MODE_PRIVATE);
        final String cursor = sp.getString("cursor", "");
        long cursorAlbum = -1;
        int cursorAt = 0;
        if (cursor != null && cursor.contains(":")) {
            try {
                String[] parts = cursor.split(":");
                cursorAlbum = Long.parseLong(parts[0]);
                cursorAt = Math.max(0, Integer.parseInt(parts[1]));
            } catch (Throwable ignored) { }
        }
        final int budget = CHUNK;
        final boolean hadCursor = cursorAlbum != -1 || cursorAt > 0;
        int processed = 0;
        int stagedWalked = 0;
        Crash.log(this, "app: this run reads at most " + budget + " photos, cursor " + cursor);
        if (ids != null) {
            int startAt = Math.min(cursorAt, ids.size());
            for (int from = startAt; from < ids.size() && !Scanner.stop && processed < budget; from += SCAN_SLICE) {
                int to = Math.min(from + SCAN_SLICE, ids.size());
                scanSlice(ids, from, to);
                stagedDone = to;
                processed += to - from;
                sp.edit().putString("cursor", (-1L) + ":" + to).apply();
            }
        } else {
            for (Long bucket : albums) {
                if (Scanner.stop || processed >= budget) break;
                stagedFolder = albumNameOf(bucket);   // named before the read, so the screen says what it is reading
                stagedStage = "ids";
                List<long[]> albumIds = Media.bucketIds(this, bucket);
                stagedWalked += albumIds.size();
                if (stagedTotal < stagedWalked) stagedTotal = stagedWalked;   // the count was short
                Crash.log(this, "app: album " + bucket + " holds " + albumIds.size() + " files");
                final int startAt = bucket == cursorAlbum ? Math.min(cursorAt, albumIds.size()) : 0;
                if (startAt > 0) Crash.log(this, "app: continuing album " + bucket + " from " + startAt);
                for (int from = startAt; from < albumIds.size() && !Scanner.stop && processed < budget; from += SCAN_SLICE) {
                    int to = Math.min(from + SCAN_SLICE, albumIds.size());
                    scanSlice(albumIds, from, to);
                    stagedDone += to - from;
                    processed += to - from;
                    sp.edit().putString("cursor", bucket + ":" + to).apply();
                }
                albumIds.clear();
            }
        }
        // The cursor only survives while there is work left.
        final boolean more = processed >= budget && !Scanner.stop;
        if (!more) sp.edit().remove("cursor").apply();
        stagedMore = more;
        Crash.log(this, "app: this run read " + processed + " photos, more left: " + more);

        final int done = stagedDone;
        final int read = stagedIndexed;
        // The albums' real sizes come from their ids as they are walked, so a wrong count can no
        // longer make a finished scan claim it stopped early.
        final int total = ids != null ? stagedTotal : Math.max(stagedWalked, done);
        stagedRunning = false;
        stagedFolder = "";
        ourScan = false;
        setScanState(read > 0 || more ? S_FINISHED : S_FAILED,
                more ? "a chunk is done, more is left"
                        : read > 0 ? read + " of " + total + " read" : "no row came back");
        Crash.log(this, "app: the scan walked " + done + " of " + total + " photos, read " + read
                + " rows, heap " + Scanner.heap());
        runOnUiThread(() -> {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            // Walking the ids is not the same as reading their rows: say what was read, so a run
            // whose row lookup came back empty never announces a finished scan.
            // Three different outcomes, kept apart: all of it read, part of it read, or none of it
            // read. Only the first one is a finished scan, and the number said is the rows read.
            if (more) {
                toast("قرا " + read + " صورة في الدفعة دي — دوس «ابدأ الفحص» يكمّل من هنا");
            } else if (read > 0 && hadCursor) {
                toast("خلص الفحص كله — آخر دفعة قرأت " + read + " صورة");
            } else if (read > 0 && read >= total) {
                toast("خلص الفحص: " + read + " صورة — النتيجة محفوظة على الجهاز");
            } else if (read > 0) {
                toast("الفحص قرا " + read + " من " + total + " صورة — الباقي ما اتقراش");
            } else if (done > 0) {
                // The ids were walked but their rows never came back: say that on screen, because an
                // empty result screen looks exactly like a scan that found nothing.
                showScanProblem("الفحص ما قراش ولا صورة",
                        "مشيت " + done + " عنوان صورة، لكن قراءة الصور نفسها رجعت فاضية.\n\n"
                                + "ده عطل في القراءة مش مكتبة فاضية. جرّب تاني، ولو حصل تاني ابعتلي اللوج.",
                        "app: said the rows never came back");
            } else {
                toast("الفحص وقف عند " + done + " من " + total);
            }
            try { ScanService.finish(MainActivity.this, read + " من " + total + " صورة"); }
            catch (Throwable ignored) { }
            buildDiscover();
        });
    }

    /** Whether any chosen album still has a row to read, asked with the grid's own query. */
    private boolean anyAlbumHasRows(List<Long> albums) {
        for (Long b : albums) {
            if (Media.hasItems(this, b)) {
                Crash.log(this, "app: the count said 0 but album " + b + " has rows, so the scan starts");
                return true;
            }
        }
        return false;
    }

    /** One slice: its rows, indexed, then dropped. */
    private void scanSlice(List<long[]> ids, int from, int to) {
        List<Long> photos = new ArrayList<>(), videos = new ArrayList<>();
        for (int i = from; i < to; i++) {
            if (ids.get(i)[1] == 1) videos.add(ids.get(i)[0]); else photos.add(ids.get(i)[0]);
        }
        stagedStage = "rows";
        final long t0 = System.currentTimeMillis();
        Map<Long, Media> rows = Media.rowsById(this, photos, videos);
        List<Media> slice = new ArrayList<>(rows.values());
        stagedIndexed += slice.size();
        final long rowsMs = System.currentTimeMillis() - t0;
        Crash.log(this, "app: slice " + from + "-" + to + ", " + slice.size() + " photos in " + rowsMs
                + " ms, heap " + Scanner.heap());
        stagedStage = "index";
        Scanner.indexOnly(this, slice, 20000);
        try {
            for (List<Media> group : Scanner.similar(slice)) stagedSimilar.add(new ArrayList<>(group));
        } catch (Throwable t) {
            Crash.log(this, "app: the similar groups of a slice failed", t);
        }
        slice.clear();
        rows.clear();
    }

    /** The counter of 4.17: a timer, the album counts as the denominator, the scan's own count on top. */
    private void startScanTicker() {
        final android.os.Handler ui = new android.os.Handler(getMainLooper());
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!stagedRunning && scanState != S_PREPARING && scanState != S_RUNNING) return;
                int done = Math.min(stagedTotal, stagedDone + Scanner.done);
                String line = stagedDone == 0 && Scanner.done == 0
                        ? scanStateText()
                        : done + " من " + stagedTotal + " صورة";
                if (!stagedFolder.isEmpty() && line.indexOf(stagedFolder) < 0) line += " · " + stagedFolder;
                try { ScanService.update(MainActivity.this, line); } catch (Throwable ignored) { }
                updateTitle();
                ui.postDelayed(this, TICK_MS);
            }
        }, TICK_MS);
    }

    private String albumNameOf(long bucket) {
        try {
            if (albumCache != null) {
                for (Folder f : albumCache) if (bucketOf(f) == bucket) return f.name;
            }
        } catch (Throwable ignored) { }
        return "";
    }

    

    

    

    /**
     * The files the filter lets through, read with the counter's own query. Before this the scan
     * asked for the ids and then asked again for their rows, so a break in either half looked
     * like "the filter matches nothing" while the dialog was showing a number.
     */
    private List<Media> readFiltered() {
        List<Media> out = new ArrayList<>();
        try {
            out = Media.filteredRows(this, filter);
            Crash.log(this, "app: the filter read back " + out.size() + " photos, the same query "
                    + "the dialog counts with (" + filter.summary() + ")");
        } catch (Throwable t) {
            Crash.log(this, "app: reading the filter failed", t);
        }
        return out;
    }

    /**
     * The photos of the chosen albums. If the saved album ids no longer match this phone, the albums
     * are found again by name, so a rebuilt gallery cannot leave the scan with nothing to read.
     */
    private List<Media> readChosenAlbums(Set<String> keys) {
        List<Media> found = new ArrayList<>();
        for (String key : keys) {
            try { found.addAll(Media.bucketAll(getApplicationContext(), Long.parseLong(key))); }
            catch (Throwable ignored) { }
        }
        if (!found.isEmpty()) return found;
        Set<String> names = getSharedPreferences("scan", MODE_PRIVATE)
                .getStringSet("bucketNames", new HashSet<String>());
        if (names.isEmpty()) return found;
        Crash.log(this, "app: the saved albums hold nothing, looking them up by name: " + names.size());
        try {
            for (Folder a : Media.albums(getApplicationContext())) {
                if (!names.contains(a.name)) continue;
                try { found.addAll(Media.bucketAll(getApplicationContext(), Long.parseLong(a.key.substring(1)))); }
                catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        return found;
    }

    /** «اختيار صور» is not enough for a scan: it would find almost nothing and look like a broken app. */
    private void needFullAccess() {
        Crash.log(this, "app: the scan did not start, the app can only see chosen photos");
        show(new AlertDialog.Builder(dialogContext())
                .setTitle("محتاج السماح بالكل")
                .setMessage("التطبيق مسموح له يشوف صور مختارة بس، فمش هيلاقي الألبومات.\n\nمن الإعدادات اختار «السماح بالكل»، وبعدها ابدأ الفحص.")
                .setPositiveButton("فتح الإعدادات", (d, w) -> openSettings())
                .setNegativeButton("بعدين", null));
    }

    /** Drops the filter and shows the whole library again, so an empty filter is one tap to undo. */
    private void clearFilter() {
        filter.albums.clear();
        filter.fromMs = 0;
        filter.toMs = 0;
        filter.type = 0;
        filter.mode = 0;
        saveFilter();
        refresh(true);
    }

    /** No album was chosen at all: the scan never started, and that is not the same as an empty album. */
    private static final int EMPTY_NO_ALBUM = 0;
    /** The filter's own query answered with zero rows. */
    private static final int EMPTY_FILTER = 1;
    /** The chosen albums were asked for their rows and answered with nothing. */
    private static final int EMPTY_ALBUMS = 2;

    /** Said out loud, so a scan can never end with an empty screen and no explanation. */
    private void showEmptyScan(int why) {
        if (isDestroyed()) return;
        if (why == EMPTY_FILTER) {
            show(new AlertDialog.Builder(dialogContext())
                    .setTitle("مفيش صور في الفلتر ده")
                    .setMessage("الفلتر الحالي (" + filter.summary() + ") مطابق لصفر صورة، "
                            + "فالفحص مش هيقرا حاجة.\n\nغيّر الفلتر أو امسحه.")
                    .setPositiveButton("امسح الفلتر وابدأ الفحص", (d, w) -> {
                        clearFilter();
                        scan(false);
                    })
                    .setNeutralButton("تغيير الفلتر", (d, w) -> filterDialog())
                    .setNegativeButton("إغلاق", null));
            return;
        }
        if (why == EMPTY_NO_ALBUM) {
            show(new AlertDialog.Builder(dialogContext())
                    .setTitle("مفيش ألبوم مختار")
                    .setMessage("الفحص محتاج ألبوم واحد على الأقل، ومفيش ألبوم متحدد دلوقتي.\n\n"
                            + "اختار الألبومات، أو ابدأ بـ«كل الألبومات».")
                    .setPositiveButton("اختيار الألبومات", (d, w) -> chooseAlbums())
                    .setNegativeButton("إغلاق", null));
            return;
        }
        show(new AlertDialog.Builder(dialogContext())
                .setTitle("الألبومات دي فاضية")
                .setMessage("سألت الموبايل عن صور الألبومات المختارة، ورد إنها فاضية — "
                        + "دي إجابة، مش عطل.\n\nاختار ألبومات تانية، أو ابدأ بـ«كل الألبومات».")
                .setPositiveButton("اختيار الألبومات", (d, w) -> chooseAlbums())
                .setNegativeButton("إغلاق", null));
    }

    /** A scan that could not read is not a scan that found nothing: it gets its own words on screen. */
    private void showScanProblem(String title, String message, String logLine) {
        if (isDestroyed()) return;
        Crash.log(this, logLine);
        show(new AlertDialog.Builder(dialogContext())
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("جرّب تاني", (d, w) -> scan(false))
                .setNegativeButton("إغلاق", null));
    }

    private void chooseAlbums() {
        ensureAlbums(() -> {
            if (albumCache == null || albumCache.isEmpty()) { toast("لا توجد ألبومات"); return; }
            final List<Folder> all = albumCache;
            final List<Folder> shown = new ArrayList<>(all);
            final SharedPreferences sp = getSharedPreferences("scan", MODE_PRIVATE);
            final Set<String> chosen = new HashSet<>();
            for (Folder f : all) {
                if (sp.getStringSet("buckets", new HashSet<String>()).contains(f.key.substring(1)))
                    chosen.add(f.key);
            }

            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            EditText search = new EditText(this);
            search.setHint("دوّر على اسم ألبوم");
            search.setSingleLine(true);
            box.addView(search);
            ListView list = new ListView(this);
            box.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
            final AlbumAdapter adapter = new AlbumAdapter(shown, chosen);
            list.setAdapter(adapter);

            AlertDialog.Builder b = new AlertDialog.Builder(dialogContext()).setTitle("اختر الألبومات للفحص").setView(box);
            b.setPositiveButton("فحص", (d, w) -> {
                Set<String> out = new HashSet<>();
                Set<String> names = new HashSet<>();
                for (Folder f : all) {
                    if (!chosen.contains(f.key)) continue;
                    out.add(f.key.substring(1));
                    names.add(f.name);
                }
                if (out.isEmpty()) { toast("اختر ألبومًا واحدًا على الأقل"); return; }
                sp.edit().putStringSet("buckets", out).putStringSet("bucketNames", names)
                        .putBoolean("all", false).apply();
                Scanner.stop = true;
                getWindow().getDecorView().postDelayed(() -> scan(), 1500);
            });
            b.setNegativeButton("إلغاء", null);
            b.setNeutralButton("تحديد الكل", null);
            AlertDialog dlg = b.create();
            dlg.setOnShowListener(x -> {
                final Button allButton = dlg.getButton(AlertDialog.BUTTON_NEUTRAL);
                albumRefresh = () -> {
                    allButton.setText(chosen.size() >= all.size() ? "إلغاء الكل" : "تحديد الكل");
                    adapter.notifyDataSetChanged();
                };
                allButton.setOnClickListener(v -> {
                    if (chosen.size() >= all.size()) chosen.clear();
                    else for (Folder f : all) chosen.add(f.key);
                    albumRefresh.run();
                });
                albumRefresh.run();
                search.addTextChangedListener(new android.text.TextWatcher() {
                    public void beforeTextChanged(CharSequence s2, int a, int b2, int c) { }
                    public void onTextChanged(CharSequence s2, int a, int b2, int c) { }
                    public void afterTextChanged(android.text.Editable e) {
                        String q = e.toString().trim().toLowerCase();
                        shown.clear();
                        for (Folder f : all)
                            if (q.isEmpty() || (f.name != null && f.name.toLowerCase().contains(q)))
                                shown.add(f);
                        adapter.notifyDataSetChanged();
                    }
                });
            });
            dlg.show();
        });
    }

    /** Where the album dialog keeps its select-all label honest. */
    private Runnable albumRefresh;

    /** One album per row: the name on one side, its count on the other, a box to tick it. */
    private final class AlbumAdapter extends BaseAdapter {
        private final List<Folder> rows;
        private final Set<String> chosen;

        AlbumAdapter(List<Folder> rows, Set<String> chosen) {
            this.rows = rows;
            this.chosen = chosen;
        }

        public int getCount() { return rows.size(); }
        public Object getItem(int i) { return rows.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int i, View reuse, ViewGroup parent) {
            LinearLayout row;
            if (reuse instanceof LinearLayout) {
                row = (LinearLayout) reuse;
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(14), dp(9), dp(14), dp(9));
                CheckBox cb = new CheckBox(MainActivity.this);
                cb.setClickable(false);
                cb.setFocusable(false);
                cb.setTag("cb");
                row.addView(cb);
                TextView name = new TextView(MainActivity.this);
                name.setTextSize(16);
                name.setTag("name");
                name.setPadding(dp(8), 0, dp(8), 0);
                row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
                TextView count = new TextView(MainActivity.this);
                count.setTextSize(13);
                count.setTag("count");
                row.addView(count);
            }
            final Folder f = rows.get(i);
            ((CheckBox) row.findViewWithTag("cb")).setChecked(chosen.contains(f.key));
            ((TextView) row.findViewWithTag("name")).setText(f.name == null ? "ألبوم" : f.name);
            Integer n = counts.get(f.key);
            ((TextView) row.findViewWithTag("count")).setText(n == null ? "" : String.valueOf(n));
            row.setOnClickListener(v -> {
                if (chosen.contains(f.key)) chosen.remove(f.key); else chosen.add(f.key);
                if (albumRefresh != null) albumRefresh.run();
            });
            return row;
        }
    }

    // ---- the three new screens: biggest files, search by date, exact duplicates ----

    private static String size(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f", bytes / 1073741824.0) + " جيجا";
        if (bytes >= 1024L * 1024) return Math.round(bytes / 1048576.0) + " ميجا";
        if (bytes >= 1024) return Math.round(bytes / 1024.0) + " كيلو";
        return bytes + " بايت";
    }

    private void loadBig() {
        if (!bigItems.isEmpty()) { showBig(); return; }
        toast("جارٍ حساب أكبر الملفات…");
        loader.execute(() -> {
            List<Media> got;
            try { got = Media.biggest(getApplicationContext(), 100); } catch (Throwable t) { got = new ArrayList<>(); }
            final List<Media> result = got;
            runOnUiThread(() -> {
                if (isDestroyed() || !"xbig".equals(openKey)) return;
                bigItems.clear();
                bigItems.addAll(result);
                showBig();
            });
        });
    }

    private void showBig() {
        shown.clear();
        shown.addAll(bigItems);
        more = false;
        long total = 0;
        for (Media m : bigItems) total += m.size;
        action.setVisibility(bigItems.isEmpty() ? View.GONE : View.VISIBLE);
        action.setText(bigItems.size() + " ملف · " + size(total) + " · اضغط مطولاً للتحديد");
        action.setOnClickListener(null);
        adapter.notifyDataSetChanged();
        updateTitle();
        showState(shown.isEmpty());
    }

    private void loadDate() {
        if (dateMonth != null) { showMonth(); return; }
        if (!months.isEmpty()) { showMonths(); return; }
        showProgress();
        loader.execute(() -> {
            List<Media.Month> got;
            try { got = Media.months(getApplicationContext()); }
            catch (Throwable t) { got = new ArrayList<>(); }
            final List<Media.Month> result = got;
            runOnUiThread(() -> {
                hideProgress();
                if (isDestroyed() || !"xdate".equals(openKey)) return;
                months.clear();
                months.addAll(result);
                showMonths();
            });
        });
    }

    /** The months themselves, as tiles with their counts, built from the library. */
    private void showMonths() {
        monthsMode = true;
        dateMonth = null;
        shown.clear();
        more = false;
        folders.clear();
        for (Media.Month m : months) {
            Folder f = new Folder("m:" + m.key, m.label);
            if (m.cover != null) { f.items.add(m.cover); covers.put(f.key, m.cover); }
            folders.add(f);
            counts.put(f.key, m.count);
        }
        action.setVisibility(View.VISIBLE);
        action.setText(months.isEmpty() ? "مفيش صور بتاريخ معروف"
                : months.size() + " شهر · اضغط على شهر تشوف صوره");
        action.setOnClickListener(months.isEmpty() ? null : v -> dateDialog());
        adapter.notifyDataSetChanged();
        updateTitle();
        title.setText("بحث بتاريخ");
        showState(folders.isEmpty());
    }

    private void openMonth(String key) {
        Media.Month found = null;
        for (Media.Month m : months) if (m.key.equals(key)) found = m;
        dateLabel = found == null ? key : found.label;
        dateMonth = key;
        refresh(true);
    }

    /** The items of one month. */
    private void showMonth() {
        monthsMode = false;
        final String key = dateMonth;
        showProgress();
        loader.execute(() -> {
            List<Media> got;
            try { got = Media.monthItems(getApplicationContext(), key); }
            catch (Throwable t) { got = new ArrayList<>(); }
            final List<Media> result = got;
            runOnUiThread(() -> {
                hideProgress();
                if (isDestroyed() || !"xdate".equals(openKey) || !key.equals(dateMonth)) return;
                dateItems.clear();
                dateItems.addAll(result);
                shown.clear();
                shown.addAll(result);
                more = false;
                action.setVisibility(View.VISIBLE);
                action.setText("رجوع للشهور · " + dateLabel + " · " + result.size() + " صورة");
                action.setOnClickListener(v -> { dateMonth = null; refresh(true); });
                adapter.notifyDataSetChanged();
                updateTitle();
                title.setText("بحث بتاريخ · " + dateLabel);
                showState(shown.isEmpty());
            });
        });
    }

    private boolean exactRunning;
    private boolean exactStopped, exactFinished, savedLoading;
    private int exactFound;
    private boolean freshAfterStop;
    private String stopWhy = "";
    private TextView scanLogView, scanLogTitle;
    private final java.util.Deque<String> scanLog = new java.util.ArrayDeque<>();

    private java.io.File dupsFile() { return new java.io.File(getFilesDir(), "dups.idx"); }

    private void appendDupLine(String line) {
        java.io.FileOutputStream out = null;
        try {
            out = new java.io.FileOutputStream(dupsFile(), true);
            out.write((line + "\n").getBytes("UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) { }
        }
    }

    private List<Long> readDupIds() {
        List<Long> ids = new ArrayList<>();
        java.io.BufferedReader r = null;
        try {
            java.io.File f = dupsFile();
            if (!f.exists()) return ids;
            r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(f)));
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.startsWith("G ")) continue;
                for (String part : line.substring(2).split(",")) {
                    try { ids.add(Long.parseLong(part.trim())); } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) { }
        }
        return ids;
    }

    /** One line of the comparison file: the copies of one file, split by which table they live in. */
    private static final class DupGroup {
        final List<Long> photos = new ArrayList<>(), videos = new ArrayList<>();
        int size() { return photos.size() + videos.size(); }
    }

    /** The duplicate groups as the scan wrote them: G i12,i15,v99. */
    private List<DupGroup> readDupGroups() {
        List<DupGroup> groups = new ArrayList<>();
        java.io.BufferedReader r = null;
        try {
            java.io.File f = dupsFile();
            if (!f.exists()) return groups;
            r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(f)));
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.startsWith("G ")) continue;
                DupGroup g = new DupGroup();
                for (String part : line.substring(2).split(",")) {
                    String t = part.trim();
                    if (t.isEmpty()) continue;
                    boolean video = t.charAt(0) == 'v';
                    if (video || t.charAt(0) == 'i') t = t.substring(1);
                    try {
                        long id = Long.parseLong(t);
                        if (video) g.videos.add(id); else g.photos.add(id);
                    } catch (Throwable ignored) { }
                }
                if (g.size() > 1) groups.add(g);
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) { }
        }
        return groups;
    }

    /**
     * The rows of every duplicate group, oldest first, and the extra copies after the first of each
     * group: the first one is the one that stays.
     */
    private void fillFromDisk() {
        final List<DupGroup> groups = readDupGroups();
        List<Long> photos = new ArrayList<>(), videos = new ArrayList<>();
        for (DupGroup g : groups) { photos.addAll(g.photos); videos.addAll(g.videos); }
        Map<Long, Media> byId = new HashMap<>();
        try { byId = Media.rowsById(getApplicationContext(), photos, videos); } catch (Throwable ignored) { }
        List<Media> ordered = new ArrayList<>(), extras = new ArrayList<>();
        for (DupGroup g : groups) {
            List<Media> one = new ArrayList<>();
            for (Long id : g.photos) { Media m = byId.get(id); if (m != null) one.add(m); }
            for (Long id : g.videos) { Media m = byId.get(id); if (m != null) one.add(m); }
            one.sort((a, b) -> Long.compare(a.key, b.key));
            ordered.addAll(one);
            if (one.size() > 1) extras.addAll(one.subList(1, one.size()));
        }
        exactItems.clear();
        exactItems.addAll(ordered);
        exactExtras.clear();
        exactExtras.addAll(extras);
    }

    /**
     * Exact copies: same size, then the same fingerprint of the whole file, streamed. Every finished
     * group goes to disk at once and the place it reached is saved, so a kill costs nothing.
     */
    /** 0: whatever the saved state says. 1: throw the old place away and start from zero. 2: keep the place. */
    private static final int MODE_AUTO = 0, MODE_FRESH = 1, MODE_RESUME = 2;

    private void loadExact() { loadExact(MODE_AUTO); }

    private void loadExact(int mode) {
        final SharedPreferences sp = getSharedPreferences("scan", MODE_PRIVATE);
        final boolean done = sp.getBoolean("exactDone", false);
        seedScanLog();
        scanEvent("الشاشة اتفتحت" + (mode == MODE_FRESH ? " · فحص من الأول" : mode == MODE_RESUME ? " · كمّل" : ""));
        if (mode == MODE_AUTO && exactItems.isEmpty() && !exactRunning && !Media.exactBusy && done) {
            Crash.log(this, "exact: the last scan had finished, reading its rows instead of scanning again");
            scanEvent("فيه نتيجة قديمة — بعرضها");
            loadSavedDups();
            return;
        }
        if (exactRunning || Media.exactBusy) {
            Crash.log(this, "exact: a scan is already running, watching it instead of starting another");
            scanEvent("فيه فحص شغال — براقبه");
            exactRunning = true;
            attachPoller();
            showState(true);
            return;
        }
        if (mode == MODE_FRESH) {
            Crash.log(this, "exact: starting from zero because a new scan was asked for");
            dupsFile().delete();
            sp.edit().putInt("exactNext", 0).putInt("exactTotal", 0).putBoolean("exactDone", false).apply();
            exactFound = 0;
        } else if (mode == MODE_AUTO && !done) {
            int at = sp.getInt("exactNext", 0);
            Crash.log(this, "exact: the last scan was cut short, carrying on from where it stopped");
            scanEvent("كمّل من المجموعة " + (at + 1) + " — كان وقف عندها");
        }
        exactRunning = true;
        Media.exactBusy = true;
        exactStopped = false;
        exactFinished = false;
        savedLoading = false;
        stopWhy = "";
        freshAfterStop = false;
        exactItems.clear();
        exactExtras.clear();
        Media.exactStop = false;
        Media.exactDone = 0;
        Media.exactTotal = 0;
        action.setVisibility(View.GONE);
        showState(true);
        ScanService.start(this);
        startTicker();
        final Context app = getApplicationContext();
        final boolean onlyFiltered = filter.any();
        loader.execute(() -> {
            try {
                if (onlyFiltered) {
                    final List<long[]> ids = Media.filteredIds(app, filter);
                    if (ids == null) {
                        Crash.log(app, "app: the filter query failed for the exact pass, nothing was widened");
                        runOnUiThread(() -> scanEvent("الفلتر ما اتقراش — جرّب تاني"));
                        return;
                    }
                    final int read = ids.size();
                    runOnUiThread(() -> scanEvent("الفلتر: " + filter.summary() + " · " + read + " ملف"));
                    Media.exactGroupsIn(app, ids, sinkFor(app));
                    return;
                }
                final List<Long> sizes = Media.exactSizes(app, 5000);
                Media.exactTotal = sizes.size();
                final int read = Media.lastFilesRead;
                runOnUiThread(() -> scanEvent("لقيت " + sizes.size() + " مجموعة · قرأت " + read + " ملف"));
                int at = sp.getInt("exactNext", 0);
                if (at < 0 || at > sizes.size()) at = 0;
                final int from = at;
                sp.edit().putInt("exactTotal", sizes.size()).apply();
                Crash.log(this, "exact: scan started with " + sizes.size() + " size groups from " + from);
                runOnUiThread(() -> scanEvent(sizes.isEmpty()
                        ? "مفيش ملفين بنفس الحجم — خلص فورًا"
                        : "الفحص بدأ من المجموعة " + (from + 1) + " من " + sizes.size()));
                Media.exactGroupsFrom(app, sizes, from, new Media.Sink() {
                    public void group(List<Media> group) {
                        StringBuilder line = new StringBuilder("G ");
                        for (int i = 0; i < group.size(); i++) {
                            if (i > 0) line.append(',');
                            Media m = group.get(i);
                            line.append(m.video ? "v" : "i").append(m.id);
                        }
                        appendDupLine(line.toString());
                    }
                    public void next(int index) {
                        sp.edit().putInt("exactNext", index)
                                .putLong("exactAt", System.currentTimeMillis()).apply();
                        // the notification keeps counting even with the app off screen
                        ScanService.update(app, "بيتفحص… " + Media.exactDone + " من " + Media.exactTotal + " مجموعة");
                    }
                    public void done() { sp.edit().putBoolean("exactDone", true).apply(); }
                });
            } catch (Throwable t) {
                Crash.log(this, "app: the comparison stopped", t);
                runOnUiThread(() -> scanEvent("الفحص وقف: مشكلة في القراءة"));
            } finally {
                Media.exactBusy = false;
            }
            finishScan(Media.exactStop);
        });
    }

    /** Where the comparison writes its groups and its place, used by both the full and the filtered run. */
    private Media.Sink sinkFor(final Context app) {
        final SharedPreferences sp = getSharedPreferences("scan", MODE_PRIVATE);
        return new Media.Sink() {
            public void group(List<Media> group) {
                StringBuilder line = new StringBuilder("G ");
                for (int i = 0; i < group.size(); i++) {
                    if (i > 0) line.append(',');
                    Media m = group.get(i);
                    line.append(m.video ? "v" : "i").append(m.id);
                }
                appendDupLine(line.toString());
            }
            public void next(int index) {
                sp.edit().putInt("exactNext", index)
                        .putLong("exactAt", System.currentTimeMillis()).apply();
                ScanService.update(app, "بيتفحص… " + Media.exactDone + " من " + Media.exactTotal + " مجموعة");
            }
            public void done() { sp.edit().putBoolean("exactDone", true).apply(); }
        };
    }

    /** The progress line, so the screen never sits silent while the scan runs. */
    private void startTicker() {
        final android.os.Handler ui = new android.os.Handler(getMainLooper());
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!exactRunning) return;
                String line = "بيتفحص… " + Media.exactDone + " من " + Media.exactTotal + " مجموعة";
                if (shown.isEmpty()) showState(true);
                ScanService.update(MainActivity.this, line);
                ui.postDelayed(this, 700);
            }
        }, 700);
    }

    /**
     * A scan left running by a screen that went away: watch it from here until it lands, then show
     * what it wrote, so the screen never stays blank.
     */
    private void attachPoller() {
        final android.os.Handler ui = new android.os.Handler(getMainLooper());
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!exactRunning) return;
                if (Media.exactBusy) {
                    if (shown.isEmpty()) showState(true);
                    ui.postDelayed(this, 800);
                } else {
                    exactRunning = false;
                    finishScan(Media.exactStop);
                }
            }
        }, 800);
    }

    /** What a finished scan left on disk, without scanning again. */
    private void loadSavedDups() {
        savedLoading = true;
        exactFinished = true;
        exactStopped = false;
        action.setVisibility(View.GONE);
        showState(true);
        loader.execute(() -> {
            fillFromDisk();
            final int rows = exactItems.size();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                savedLoading = false;
                exactFound = rows;
                Crash.log(this, "exact: read " + rows + " rows from the last finished scan");
                if ("xexact".equals(openKey)) {
                    if (rows == 0) showState(true); else showExact();
                }
            });
        });
    }

    /** Reads what the scan wrote and puts it on the screen, whichever path got here. */
    private void finishScan(final boolean stopped) {
        fillFromDisk();
        final int rows = exactItems.size();
        runOnUiThread(() -> {
            exactRunning = false;
            Media.exactBusy = false;
            if (isDestroyed()) return;
            savedLoading = false;
            exactStopped = stopped;
            exactFinished = !stopped;
            exactFound = rows;
            if (stopped) {
                exactItems.clear();
                exactExtras.clear();
            }
            Crash.log(this, "exact: finished, stopped=" + stopped + ", rows=" + rows);
            scanEvent(stopped ? "الفحص وقف" + (stopWhy.isEmpty() ? "" : ": " + stopWhy)
                              : "الفحص خلص · " + rows + " صورة مكررة");
            final boolean again = freshAfterStop;
            freshAfterStop = false;
            if (stopped) {
                action.setVisibility(View.GONE);
                showState(true);
            } else {
                ScanService.finish(this, "خلصت المقارنة · " + rows + " صورة مكررة");
                if (rows == 0) toast("مفيش صور مكررة — المقارنة خلصت");
            }
            if ("xexact".equals(openKey)) {
                if (stopped || rows == 0) showState(true); else showExact();
            }
            if (again) loadExact(MODE_FRESH);
        });
    }

    private void showExact() {
        shown.clear();
        shown.addAll(exactItems);
        more = false;
        if (exactItems.isEmpty()) {
            action.setVisibility(View.GONE);
            toast("لا يوجد مكرر بالضبط");
        } else {
            long save = 0;
            for (Media m : exactExtras) save += m.size;
            action.setVisibility(View.VISIBLE);
            action.setText("انقل " + exactExtras.size() + " نسخة زائدة إلى مجلد المكرر · يوفّر " + size(save));
            action.setOnClickListener(v -> moveDuplicates(new ArrayList<>(exactExtras)));
        }
        adapter.notifyDataSetChanged();
        updateTitle();
        showState(shown.isEmpty());
        if (exactFinished && !exactItems.isEmpty()) {
            int groups = getSharedPreferences("scan", MODE_PRIVATE).getInt("exactTotal", Media.exactTotal);
            date.setText("خلص قبل كده · فحص " + groups + " مجموعة · " + exactItems.size() + " صورة مكررة");
        }
    }

    private boolean datePrompted;

    /** The months of the last two years, newest first: pick one and see its photos. */
    private void monthDialog() {
        final java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.DAY_OF_MONTH, 1);
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        final int count = 24;
        final String[] labels = new String[count];
        final long[] from = new long[count], to = new long[count];
        final java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("MMMM yyyy", new java.util.Locale("ar"));
        for (int i = 0; i < count; i++) {
            long end = cal.getTimeInMillis();
            cal.add(java.util.Calendar.MONTH, -1);
            long start = cal.getTimeInMillis();
            from[i] = start;
            to[i] = end;
            labels[i] = fmt.format(new java.util.Date(start));
        }
        show(new AlertDialog.Builder(dialogContext()).setTitle("صور شهر…")
                .setItems(labels, (d, which) -> runDate(from[which], to[which], labels[which]))
                .setNeutralButton("بحث بالكتابة", (d, w) -> dateDialog())
                .setNegativeButton("إلغاء", null));
    }

    private void dateDialog() {
        final EditText input = new EditText(this);
        input.setHint("مثال: ٥ أكتوبر أو 2025-10-05 أو 5 أكتوبر 2024");
        show(new AlertDialog.Builder(dialogContext()).setTitle("بحث بتاريخ").setView(input)
                .setPositiveButton("بحث", (d, w) -> {
                    long[] span = parseDay(input.getText().toString().trim());
                    if (span == null) { toast("لم أفهم التاريخ، جرّب: ٥ أكتوبر"); return; }
                    runDate(span[0], span[1], input.getText().toString().trim());
                })
                .setNeutralButton("تقويم", (d, w) -> pickRange())
                .setNegativeButton("إلغاء", null));
    }

    private void pickRange() {
        final Calendar cal = Calendar.getInstance();
        final DatePickerDialog first = new DatePickerDialog(dialogContext(), null,
                cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH));
        first.setTitle("من");
        first.setOnDateSetListener((view, y, m, d) -> {
            final Calendar from = Calendar.getInstance();
            from.set(y, m, d, 0, 0, 0);
            from.set(Calendar.MILLISECOND, 0);
            final DatePickerDialog second = new DatePickerDialog(dialogContext(), null, y, m, d);
            second.setTitle("إلى");
            second.setOnDateSetListener((v2, y2, m2, d2) -> {
                final Calendar to = Calendar.getInstance();
                to.set(y2, m2, d2, 0, 0, 0);
                to.set(Calendar.MILLISECOND, 0);
                to.add(Calendar.DAY_OF_MONTH, 1);
                runDate(from.getTimeInMillis(), to.getTimeInMillis(),
                        "من " + d + "/" + (m + 1) + " إلى " + d2 + "/" + (m2 + 1));
            });
            second.show();
        });
        first.show();
    }

    private void runDate(final long from, final long to, final String label) {
        dateLabel = label;
        toast("جارٍ البحث…");
        loader.execute(() -> {
            List<Media> got;
            try { got = Media.byDate(getApplicationContext(), from, to, 3000); }
            catch (Throwable t) { got = new ArrayList<>(); }
            final List<Media> result = got;
            runOnUiThread(() -> {
                if (isDestroyed() || !"xdate".equals(openKey)) return;
                dateItems.clear();
                dateItems.addAll(result);
                loadDate();
            });
        });
    }

    /** Understands "٥ أكتوبر", "5 اكتوبر 2024", "2025-10-05", "5/10/2025" and "أكتوبر". */
    private long[] parseDay(String text) {
        if (text.isEmpty()) return null;
        final StringBuilder latin = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            final char ch = text.charAt(i);
            if (ch >= 0x0660 && ch <= 0x0669) latin.append((char) ('0' + (ch - 0x0660)));
            else if (ch >= 0x06F0 && ch <= 0x06F9) latin.append((char) ('0' + (ch - 0x06F0)));
            else latin.append(ch);
        }
        final String clean = latin.toString().trim();
        final Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);

        final java.util.regex.Matcher iso =
                java.util.regex.Pattern.compile("(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})").matcher(clean);
        if (iso.find()) {
            cal.set(Integer.parseInt(iso.group(1)), Integer.parseInt(iso.group(2)) - 1, Integer.parseInt(iso.group(3)));
            return day(cal);
        }
        final java.util.regex.Matcher dmy =
                java.util.regex.Pattern.compile("(\\d{1,2})[-/](\\d{1,2})[-/](\\d{4})").matcher(clean);
        if (dmy.find()) {
            cal.set(Integer.parseInt(dmy.group(3)), Integer.parseInt(dmy.group(2)) - 1, Integer.parseInt(dmy.group(1)));
            return day(cal);
        }
        final String[] words = clean.split("[\\s,،]+");
        int day = -1, month = -1, year = -1;
        for (String w : words) {
            if (w.isEmpty()) continue;
            if (w.matches("\\d{1,4}")) {
                final int n = Integer.parseInt(w);
                if (n > 31) year = n;
                else if (day < 0) day = n;
                else if (year < 0) year = n;
            } else {
                final int m = monthOf(w);
                if (m >= 0) month = m;
            }
        }
        if (month < 0) return null;
        if (year < 0) {
            year = cal.get(Calendar.YEAR);
            if (day > 0) {
                final Calendar probe = (Calendar) cal.clone();
                probe.set(year, month, day);
                if (probe.getTimeInMillis() > System.currentTimeMillis() + 86400000L) year--;
            }
        }
        if (day < 0) {
            cal.set(year, month, 1);
            final long from = cal.getTimeInMillis();
            cal.add(Calendar.MONTH, 1);
            return new long[]{from, cal.getTimeInMillis()};
        }
        cal.set(year, month, day);
        return day(cal);
    }

    private static long[] day(Calendar cal) {
        final long from = cal.getTimeInMillis();
        final Calendar next = (Calendar) cal.clone();
        next.add(Calendar.DAY_OF_MONTH, 1);
        return new long[]{from, next.getTimeInMillis()};
    }

    private static int monthOf(String word) {
        final String w = word.replace("أ", "ا").replace("إ", "ا").replace("آ", "ا").replace("ى", "ي").trim();
        final String[] names = {"يناير", "فبراير", "مارس", "ابريل", "مايو", "يونيو", "يوليو",
                "اغسطس", "سبتمبر", "اكتوبر", "نوفمبر", "ديسمبر"};
        for (int i = 0; i < names.length; i++) if (names[i].equals(w)) return i;
        final String[] alt = {"january", "february", "march", "april", "may", "june", "july",
                "august", "september", "october", "november", "december"};
        for (int i = 0; i < alt.length; i++) if (alt[i].equalsIgnoreCase(w)) return i;
        return -1;
    }

    /** Four ready albums, so he never picks folders by hand. */
    private void quickScan() {
        final String[] labels = {"📷 الكاميرا", "💬 واتساب", "📸 الشاشات", "⬇ التنزيلات", "كل الألبومات", "اختيار يدوي"};
        final String[] pieces = {"dcim/camera", "com.whatsapp", "screenshot", "download"};
        show(new AlertDialog.Builder(dialogContext()).setTitle("فحص سريع")
                .setItems(labels, (d, which) -> {
                    final SharedPreferences sp = getSharedPreferences("scan", MODE_PRIVATE);
                    if (which == 4) {
                        sp.edit().putBoolean("all", true).apply();
                        Scanner.stop = true;
                        getWindow().getDecorView().postDelayed(() -> scan(), 1500);
                        return;
                    }
                    if (which == 5) { chooseAlbums(); return; }
                    toast("جارٍ البحث عن " + labels[which]);
                    loader.execute(() -> {
                        Set<Long> ids;
                        try { ids = Media.bucketsByPath(getApplicationContext(), pieces[which]); }
                        catch (Throwable t) { ids = new HashSet<>(); }
                        final Set<Long> found = ids;
                        runOnUiThread(() -> {
                            if (isDestroyed()) return;
                            if (found.isEmpty()) { toast("لم أجد ألبوم " + labels[which]); return; }
                            Set<String> out = new HashSet<>();
                            for (Long id : found) out.add(String.valueOf(id));
                            sp.edit().putStringSet("buckets", out).putBoolean("all", false).apply();
                            Scanner.stop = true;
                            getWindow().getDecorView().postDelayed(() -> scan(), 1500);
                            toast(found.size() + " ألبوم للفحص");
                        });
                    });
                })
                .setNegativeButton("إلغاء", null));
    }

    private void cleanDuplicates() {
        moveDuplicates(new ArrayList<>(extras));
    }

    /** One copy stays where it is; the extra ones move to Pictures/Duplicates. Nothing is deleted. */
    private void moveDuplicates(final List<Media> list) {
        if (list.isEmpty()) return;
        show(new AlertDialog.Builder(dialogContext()).setTitle("المكرر")
                .setMessage("تنسخ نسخة واحدة في مكانها الأصلي، وتنقل " + list.size()
                        + " نسخة زائدة إلى مجلد Pictures/Duplicates.\n\n"
                        + "ما فيش حذف خالص: أنت اللي تحذف من هناك لما تراجعهم.")
                .setPositiveButton("انقل", (d, w) ->
                        startMove(list, "المكرر", Environment.DIRECTORY_PICTURES + "/Duplicates/"))
                .setNegativeButton("إلغاء", null));
    }

    // ---- selecting several photos ----

    private void startSelection(int pos) {
        selecting = true;
        anchor = pos;
        selected.clear();
        if (pos >= 0 && pos < shown.size()) selected.add(shown.get(pos).id);
        deletePick.setText(inTrash() ? "حذف نهائي" : "حذف");
        movePick.setText(inTrash() ? "استعادة" : "نقل");
        keepScroll(() -> {
            pickBar.setVisibility(View.VISIBLE);
            action.setVisibility(View.GONE);
            adapter.notifyDataSetChanged();
        });
        updateTitle();
    }

    /** The selection bar changes the height of the grid; this keeps the photos where they were. */
    private void keepScroll(Runnable change) {
        final int pos = grid.getFirstVisiblePosition();
        final View first = grid.getChildAt(0);
        final int top = first == null ? 0 : first.getTop();
        change.run();
        grid.post(() -> grid.setSelectionFromTop(pos, top));
    }

    private void toggle(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        long id = shown.get(pos).id;
        if (!selected.remove(id)) selected.add(id);
        anchor = pos;
        if (selected.isEmpty()) { endSelection(); return; }
        adapter.notifyDataSetChanged();
        updateTitle();
    }

    private void selectAll() {
        if (!more || pageBusy) {
            for (Media m : shown) selected.add(m.id);
            adapter.notifyDataSetChanged();
            updateTitle();
            return;
        }
        toast("جارٍ تحديد الكل...");
        pageBusy = true;
        final Feed photos = this.photos, clips = this.clips;
        final long bucket = pageBucket;
        final boolean favorites = pageFavorites;
        new Thread(() -> {
            List<Media> rest = new ArrayList<>(photos.buffer);
            rest.addAll(clips.buffer);
            photos.buffer.clear();
            clips.buffer.clear();
            String failure = null;
            try {
                while (photos.more) {
                    Media.Page page = Media.images(getApplicationContext(), bucket, favorites,
                            photos.added, photos.id, 1000);
                    rest.addAll(page.items);
                    photos.added = page.added;
                    photos.id = page.id;
                    photos.more = page.full;
                }
                while (clips.more) {
                    Media.Page page = Media.videos(getApplicationContext(), bucket, favorites,
                            clips.added, clips.id, 1000);
                    rest.addAll(page.items);
                    clips.added = page.added;
                    clips.id = page.id;
                    clips.more = page.full;
                }
            } catch (Throwable t) {
                failure = t.toString();
            }
            rest.sort((a, b) -> a.key != b.key ? Long.compare(b.key, a.key) : Long.compare(b.id, a.id));
            final String message = failure;
            runOnUiThread(() -> {
                pageBusy = false;
                if (isDestroyed() || photos != this.photos) return;
                shown.addAll(rest);
                if (!hidden.isEmpty()) shown.removeIf(m -> hidden.contains(m.id));
                more = photos.more || clips.more;
                if (message != null) toast("تعذر تحميل الباقي: " + message);
                for (Media m : shown) selected.add(m.id);
                adapter.notifyDataSetChanged();
                updateTitle();
            });
        }).start();
    }

    /** Everything between the first tap and this one, so fifty photos are one long press. */
    private void selectRange(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        if (anchor < 0 || anchor >= shown.size()) { toggle(pos); return; }
        final int a = Math.min(anchor, pos), b = Math.max(anchor, pos);
        for (int i = a; i <= b; i++) selected.add(shown.get(i).id);
        adapter.notifyDataSetChanged();
        updateTitle();
    }

    private void endSelection() {
        if (!selecting && selected.isEmpty()) return;
        selecting = false;
        anchor = -1;
        selected.clear();
        keepScroll(() -> {
            if (pickBar != null) pickBar.setVisibility(View.GONE);
            adapter.notifyDataSetChanged();
        });
        updateTitle();
        showEmptyTrashButton();
    }

    private List<Media> picked() {
        List<Media> out = new ArrayList<>();
        for (Media m : shown) if (selected.contains(m.id)) out.add(m.uri == null ? null : m);
        out.removeIf(Objects::isNull);
        return out;
    }

    private void trashSelection() {
        List<Media> picked = picked();
        if (picked.isEmpty()) { toast("لم يتم تحديد أي صورة"); return; }
        startOp(REQ_TRASH, picked);
    }

    private void shareSelection() {
        List<Media> picked = picked();
        if (picked.isEmpty()) return;
        ArrayList<Uri> uris = new ArrayList<>();
        boolean video = false, image = false;
        for (Media m : picked) {
            uris.add(m.uri);
            if (m.video) video = true; else image = true;
        }
        Intent send = new Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType(video && image ? "*/*" : video ? "video/*" : "image/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ClipData clip = null;
        for (Uri u : uris) {
            if (clip == null) clip = ClipData.newRawUri("", u);
            else clip.addItem(new ClipData.Item(u));
        }
        send.setClipData(clip);
        startActivity(Intent.createChooser(send, "مشاركة"));
    }

    // ---- moving photos into another album ----

    private void moveSelection() {
        final List<Media> picked = picked();
        if (picked.isEmpty()) { toast("لم يتم تحديد أي صورة"); return; }
        moveListToAlbum(picked);
    }

    private void moveListToAlbum(final List<Media> picked) {
        if (picked == null || picked.isEmpty()) { toast("مفيش صور تتنقل"); return; }
        ensureAlbums(() -> {
            List<Folder> albums = albumCache == null ? new ArrayList<>() : albumCache;
            final List<String> names = new ArrayList<>();
            for (Folder f : albums) names.add(f.name);
            names.add("➕ ألبوم جديد...");
            show(new AlertDialog.Builder(dialogContext()).setTitle("نقل " + picked.size() + " إلى ألبوم")
                    .setItems(names.toArray(new String[0]), (d, which) -> {
                        if (which == names.size() - 1) newAlbum(picked);
                        else moveTo(picked, albums.get(which));
                    })
                    .setNegativeButton("إلغاء", null));
        });
    }

    private void newAlbum(final List<Media> picked) {
        EditText input = new EditText(this);
        input.setHint("اسم الألبوم");
        show(new AlertDialog.Builder(dialogContext()).setTitle("ألبوم جديد").setView(input)
                .setPositiveButton("نقل", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) { toast("اكتب اسم الألبوم"); return; }
                    startMove(picked, name, Environment.DIRECTORY_PICTURES + "/" + name + "/");
                })
                .setNegativeButton("إلغاء", null));
    }

    private void moveTo(final List<Media> picked, final Folder album) {
        final long bucket = bucketOf(album);
        if (bucket < 0) return;
        loader.execute(() -> {
            final String path = Media.albumPath(getApplicationContext(), bucket);
            runOnUiThread(() -> startMove(picked, album.name, path));
        });
    }

    // ---- the move itself: one confirmation per chunk, writes on a worker, progress on screen ----

    private void startMove(List<Media> picked, String album, String path) { startMove(picked, album, path, null); }

    private void startMove(List<Media> picked, String album, String path, Map<Long, String> targets) {
        if (picked == null || picked.isEmpty()) return;
        synchronized (MoveJob.LOCK) {
            if (MoveJob.active) { toast("في عملية نقل شغالة بالفعل"); return; }
            MoveJob.targets.clear();
            if (targets != null) MoveJob.targets.putAll(targets);
            MoveJob.waiting.clear();
            MoveJob.waiting.addAll(picked);
            MoveJob.batch.clear();
            MoveJob.album = album == null ? "" : album;
            MoveJob.path = path == null ? "" : path;
            MoveJob.total = picked.size();
            MoveJob.moved = 0;
            MoveJob.failed = 0;
            MoveJob.batchDone = 0;
            MoveJob.chunk = MOVE_CHUNK;
            MoveJob.cancelled = false;
            MoveJob.writing = false;
            MoveJob.awaitingHost = false;
            MoveJob.active = true;
            ScanService.start(getApplicationContext());
            scanEvent("النقل بدأ — " + MoveJob.total + " صورة");
        }
        MoveJob.host = new WeakReference<>(this);
        synchronized (MoveJob.log) { MoveJob.log.setLength(0); }
        endSelection();
        showProgress();
        log("بدأ: " + MoveJob.total + " صورة");
        log("المسار: " + moveTarget());
        requestChunk();
    }

    /** Asks Android for write access to the next chunk; the writes run when that returns. */
    private void requestChunk() {
        if (!MoveJob.active) return;
        if (MoveJob.cancelled) { finishMove(true); return; }
        final List<Uri> uris = new ArrayList<>();
        synchronized (MoveJob.LOCK) {
            MoveJob.batch.clear();
            int take = Math.min(MoveJob.chunk, MoveJob.waiting.size());
            List<Media> part = MoveJob.waiting.subList(0, take);
            MoveJob.batch.addAll(part);
            for (Media m : part) uris.add(m.uri);
            part.clear();
        }
        if (uris.isEmpty()) { finishMove(false); return; }
        showProgress();
        log("طلب تأكيد: " + uris.size() + " صورة (تم " + (MoveJob.moved + MoveJob.failed) + ")");
        if (Build.VERSION.SDK_INT < 30) { applyBatch(); return; }
        try {
            startIntentSenderForResult(MediaStore.createWriteRequest(getContentResolver(), uris)
                    .getIntentSender(), REQ_MOVE, null, 0, 0, 0);
        } catch (Exception e) {
            if (MoveJob.chunk > 100) { // too big for one request: halve it and ask again
                synchronized (MoveJob.LOCK) { MoveJob.waiting.addAll(0, MoveJob.batch); MoveJob.batch.clear(); }
                MoveJob.chunk = Math.max(100, MoveJob.chunk / 2);
                log("تقليل الدفعة إلى " + MoveJob.chunk);
                requestChunk();
                return;
            }
            failMove(e.getClass().getSimpleName());
        }
    }

    /** Writes RELATIVE_PATH for the chunk Android just allowed, off the main thread. */
    private void applyBatch() {
        if (MoveJob.cancelled) { finishMove(true); return; }
        final List<Media> items;
        synchronized (MoveJob.LOCK) { items = new ArrayList<>(MoveJob.batch); }
        if (items.isEmpty()) { requestChunk(); return; }
        final String target = moveTarget();
        final Context app = getApplicationContext();
        MoveJob.writing = true;
        MoveJob.batchDone = 0;
        updateProgress();
        MoveJob.worker.execute(() -> {
            int ok = 0, bad = 0;
            List<Long> movedIds = new ArrayList<>();
            for (int from = 0; from < items.size(); from += 25) {
                if (MoveJob.cancelled) break;
                List<Media> part = items.subList(from, Math.min(items.size(), from + 25));
                ArrayList<android.content.ContentProviderOperation> ops = new ArrayList<>();
                for (Media m : part) ops.add(android.content.ContentProviderOperation.newUpdate(m.uri)
                        .withValue(MediaStore.MediaColumns.RELATIVE_PATH, targetOf(m, target)).build());
                try {
                    app.getContentResolver().applyBatch(MediaStore.AUTHORITY, ops);
                    ok += part.size();
                    for (Media m : part) movedIds.add(m.id);
                } catch (Throwable batch) {
                    final String why = batch.getClass().getSimpleName();
                    MoveJob.UI.post(() -> log("دفعة فشلت (" + why + ")، جارٍ المحاولة فردياً"));
                    for (Media m : part) { // fall back to one by one for this slice only
                        try {
                            ContentValues values = new ContentValues();
                            values.put(MediaStore.MediaColumns.RELATIVE_PATH, targetOf(m, target));
                            if (app.getContentResolver().update(m.uri, values, null, null) > 0) {
                                ok++;
                                movedIds.add(m.id);
                            } else bad++;
                        } catch (Throwable ignored) { bad++; }
                    }
                }
                MoveJob.batchDone = ok + bad;
                MoveJob.UI.post(() -> tickProgress());
            }
            final int good = ok, broken = bad;
            final List<Long> ids = new ArrayList<>(movedIds);
            MoveJob.UI.post(() -> {
                synchronized (MoveJob.LOCK) {
                    MoveJob.moved += good;
                    MoveJob.failed += broken;
                    MoveJob.batchDone = 0;
                    MoveJob.batch.clear();
                }
                MoveJob.writing = false;
                MainActivity host = MoveJob.host.get();
                if (host == null || host.isDestroyed()) {
                    MoveJob.awaitingHost = true;
                    return;
                }
                host.onBatchDone(ids);
            });
        });
    }

    private void onBatchDone(List<Long> movedIds) {
        if (!movedIds.isEmpty()) removeFromScreen(new HashSet<>(movedIds));
        if (!MoveJob.active) return;
        updateProgress();
        if (MoveJob.cancelled) { finishMove(true); return; }
        // let the system sheet close before asking for the next chunk
        MoveJob.UI.postDelayed(this::requestChunk, 120);
    }

    /** Drops moved photos from the grid as they go, so the list never reloads mid-move. */
    private void removeFromScreen(Set<Long> ids) {
        dropIds(shown, ids);
        dropIds(scanItems, ids);
        for (Folder f : folders) dropIds(f.items, ids);
        if (current != null) dropIds(current.items, ids);
        adapter.notifyDataSetChanged();
        updateTitle();
    }

    /** Stops the move and says why, instead of retrying forever behind a frozen screen. */
    private void failMove(String why) {
        synchronized (MoveJob.LOCK) {
            MoveJob.active = false;
            MoveJob.writing = false;
            MoveJob.batchDone = 0;
            MoveJob.waiting.clear();
            MoveJob.batch.clear();
        }
        hideProgress();
        toast("تعذر النقل: " + why);
    }

    private static String targetOf(Media m, String fallback) {
        String t;
        synchronized (MoveJob.LOCK) { t = MoveJob.targets.get(m.id); }
        return t == null ? fallback : t;
    }

    private static String moveTarget() {
        String p = MoveJob.path;
        if (p == null || p.isEmpty()) {
            String album = MoveJob.album == null || MoveJob.album.isEmpty() ? "Gallery" : MoveJob.album;
            p = Environment.DIRECTORY_PICTURES + "/" + album + "/";
        }
        if (!p.endsWith("/")) p = p + "/";
        return p;
    }

    /** Writes one line onto the progress card, so a stall is visible on screen instead of silent. */
    private void log(String line) {
        synchronized (MoveJob.log) {
            if (MoveJob.log.length() > 0) MoveJob.log.append('\n');
            MoveJob.log.append(line);
            if (MoveJob.log.length() > 500) MoveJob.log.delete(0, MoveJob.log.length() - 500);
        }
        if (progressLog != null) progressLog.setText(MoveJob.log.toString());
    }

    private void showProgress() {
        if (progressCard == null) return;
        progressCard.setVisibility(View.VISIBLE);
        progressCard.bringToFront();
        updateProgress();
    }

    private void hideProgress() {
        if (progressCard != null) progressCard.setVisibility(View.GONE);
    }

    private static void tickProgress() {
        MainActivity host = MoveJob.host.get();
        if (host != null && !host.isDestroyed()) host.updateProgress();
    }

    private void updateProgress() {
        if (progressBar == null) return;
        int total = Math.max(1, MoveJob.total);
        int done = MoveJob.moved + MoveJob.batchDone;
        ScanService.update(getApplicationContext(), "نقل الصور… " + done + " من " + total);
        progressBar.setProgress((int) Math.min(1000, done * 1000L / total));
        String name = MoveJob.album == null || MoveJob.album.isEmpty() ? "ألبوم آخر" : MoveJob.album;
        progressTitle.setText(MoveJob.cancelled ? "جارٍ الإيقاف..." : "جارٍ النقل إلى " + name);
        String detail;
        if (MoveJob.writing) {
            detail = "تم " + done + " من " + MoveJob.total;
        } else {
            detail = "بانتظار تأكيد أندرويد · " + done + " من " + MoveJob.total;
        }
        if (MoveJob.failed > 0) detail += " · تعذر " + MoveJob.failed;
        progressDetail.setText(detail);
    }

    private void finishMove(boolean stopped) {
        int moved, failed;
        ScanService.finish(getApplicationContext(), stopped ? "النقل اتوقف" : "خلص النقل");
        synchronized (MoveJob.LOCK) {
            MoveJob.active = false;
            MoveJob.writing = false;
            MoveJob.batchDone = 0;
            moved = MoveJob.moved;
            failed = MoveJob.failed;
            MoveJob.waiting.clear();
            MoveJob.batch.clear();
            MoveJob.cancelled = false;
        }
        if (failed > 0) {
            progressTitle.setText("تقرير النقل");
            progressDetail.setText("تم " + moved + " · تعذر " + failed);
            stopMove.setText("إغلاق");
            stopMove.setOnClickListener(v -> hideProgress());
            progressCard.setVisibility(View.VISIBLE);
            log("انتهى: تم " + moved + " · تعذر " + failed + (stopped ? " · أوقفته" : ""));
        } else {
            hideProgress();
        }
        // folder covers and counts are refreshed once, here, after the whole move
        covers.clear();
        counts.clear();
        asked.clear();
        albumCache = null;
        if (showingFolders()) refresh(false);
        else {
            adapter.notifyDataSetChanged();
            updateTitle();
            showState(shown.isEmpty());
        }
        loadTrash();
        String name = MoveJob.album == null || MoveJob.album.isEmpty() ? "الألبوم" : MoveJob.album;
        if (moved == 0 && failed == 0) { toast("لم يتم نقل أي صورة"); return; }
        if (failed == 0) { toast("تم نقل " + moved + " إلى " + name); return; }
        String message = "تم نقل " + moved + " صورة إلى " + name + ".\nتعذر نقل " + failed + " صورة."
                + (stopped ? "\nأوقفت الباقي." : "");
        show(new AlertDialog.Builder(dialogContext()).setTitle("نتيجة النقل").setMessage(message)
                .setPositiveButton("حسناً", null));
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (code == REQ_EMPTY_TREE) {
            if (result != RESULT_OK || data == null || data.getData() == null) {
                toast("لازم تختار مجلد الأول عشان أدوّر جواه");
                return;
            }
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Throwable ignored) { }
            findEmptyFolders(tree);
            return;
        }
        if (code == REQ_MOVE) {
            log("نتيجة النظام: " + (result == RESULT_OK ? "OK" : "CANCELED") + " (" + result + ")");
            if (result == RESULT_OK) applyBatch();
            else { MoveJob.cancelled = true; finishMove(true); }
            return;
        }
        if (code == REQ_UNTRASH) {
            opAnswered = true;
            applyRestore(result == RESULT_OK);
            return;
        }
        if (code != REQ_TRASH && code != REQ_CLEAN && code != REQ_PURGE && code != REQ_RESTORE) {
            super.onActivityResult(code, result, data);
            return;
        }
        opAnswered = true;
        if (result != RESULT_OK) { opQueue.clear(); toast("أُلغيت العملية (" + result + ")"); return; }
        final List<Media> batch = code == REQ_CLEAN ? new ArrayList<>(extras) : new ArrayList<>(pending);
        if (code == REQ_CLEAN) extras = new ArrayList<>();
        settle(code, batch, "النظام رجّع موافقة");
    }

    private static void dropIds(List<Media> list, Set<Long> ids) {
        if (ids.isEmpty() || list.isEmpty()) return;
        list.removeIf(m -> ids.contains(m.id)); // one pass, not one shift per photo
    }

    private void updateTitle() {
        String name;
        if (selecting) name = "محدد";
        else if (tab == ALL) name = "الصور";
        else if (tab == ALBUMS) name = "الألبومات";
        else if (tab == FAVORITES) name = "المفضلة";
        else name = "الذكاء";
        if (current != null && !showingFolders()) name = current.name;
        if (tab == DISCOVER && (stagedRunning || scanState == S_PREPARING || scanState == S_RUNNING))
            name = "الذكاء · " + (stagedDone == 0 && Scanner.done == 0
                    ? (scanState == S_PREPARING ? "بجهّز" : "بيفحص")
                            + (Media.idsRead > 0 ? " " + Media.idsRead + " عنوان" : "")
                    : Math.min(stagedTotal, stagedDone + Scanner.done) + "/" + stagedTotal)
                    + (stagedRunning && !stagedStage.isEmpty() && !"ids".equals(stagedStage)
                            ? " · " + ("rows".equals(stagedStage) ? "بقرا " + Media.rowsRead : "بفهرس") : "");
        else if (tab == DISCOVER && Scanner.running) name = "الذكاء · " + Scanner.done + "/" + Scanner.total;
        title.setText(name);
        int n = showingFolders() ? folders.size() : shown.size();
        int badge = selecting ? selected.size() : n;
        if (badge > 0) {
            count.setVisibility(View.VISIBLE);
            count.setText(String.valueOf(badge));
        } else {
            count.setVisibility(View.GONE);
        }
        if (selecting) {
            date.setText("اختر الصور ثم استخدم الشريط بالأعلى");
            date.setVisibility(View.VISIBLE);
        }
    }

    private void showDate(int first) {
        if (selecting) return;
        boolean show = !showingFolders() && first >= 0 && first < shown.size() && !"dups".equals(openKey)
                && (openKey == null || !openKey.startsWith("x"));
        date.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        String value = android.text.format.DateUtils.formatDateTime(this, shown.get(first).modified * 1000,
                android.text.format.DateUtils.FORMAT_SHOW_DATE | android.text.format.DateUtils.FORMAT_SHOW_YEAR);
        if (!value.contentEquals(date.getText())) date.setText(value);
    }

    private void rename(Folder f) {
        EditText input = new EditText(this);
        input.setHint("اسم الشخص (نفس الاسم يدمج المجلدين)");
        show(new AlertDialog.Builder(dialogContext()).setTitle("تسمية المجلد").setView(input)
                .setPositiveButton("حفظ", (d, w) -> {
                    SharedPreferences.Editor edit = getSharedPreferences("names", MODE_PRIVATE).edit();
                    for (String key : f.keys) edit.putString(key, input.getText().toString().trim());
                    edit.apply();
                    refresh(false);
                })
                .setNegativeButton("إلغاء", null));
    }

    private int columnCount() {
        int width = getResources().getConfiguration().screenWidthDp;
        return Math.max(2, width / (showingFolders() ? 124 : 92));
    }

    private void columns() {
        int gap = dp(showingFolders() ? 12 : 4);
        int pad = dp(showingFolders() ? 12 : 8);
        grid.setHorizontalSpacing(gap);
        grid.setVerticalSpacing(gap);
        grid.setPadding(pad, pad, pad, pad);
        grid.setNumColumns(columnCount());
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        columns();
        adapter.notifyDataSetChanged();
    }

    @Override public void onBackPressed() {
        if (selecting) { endSelection(); return; }
        if (openKey != null) { openKey = null; current = null; refresh(true); return; }
        super.onBackPressed();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private LinearLayout.LayoutParams cell() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(42), 1);
        p.setMargins(dp(3), 0, dp(3), 0);
        return p;
    }

    /** Dialogs read right to left too, even on a phone set to another language. */
    private AlertDialog show(AlertDialog.Builder builder) {
        AlertDialog dialog = builder.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().getDecorView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        }
        return dialog;
    }

    private android.graphics.drawable.Drawable round(int color, int radius) {
        return Skin.round(this, color, radius);
    }

    /** A square, rounded tile with a cover, a label, a small badge and a selection ring. */
    private static final class Square extends FrameLayout {
        final ImageView image;
        final TextView label;
        final TextView badge;
        final TextView mark;
        final View ring;
        float radius;

        Square(Activity a) {
            super(a);
            setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View v, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radius);
                }
            });
            setClipToOutline(true);

            image = new ImageView(a);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundColor(Skin.SURFACE_ALT);
            addView(image, new FrameLayout.LayoutParams(-1, -1));

            label = new TextView(a);
            label.setTextColor(Color.WHITE);
            label.setTextSize(Skin.T_CAPTION + 1);
            label.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            label.setPadding(Skin.dp(a, 10), Skin.dp(a, 26), Skin.dp(a, 10), Skin.dp(a, 10));
            label.setBackground(Skin.scrim());
            label.setVisibility(View.GONE);
            addView(label, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

            badge = new TextView(a);
            badge.setTextColor(Color.WHITE);
            badge.setTextSize(Skin.T_MICRO);
            badge.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            badge.setPadding(Skin.dp(a, 7), Skin.dp(a, 2), Skin.dp(a, 7), Skin.dp(a, 2));
            badge.setBackground(Skin.round(a, 0xB3000000, 9));
            badge.setVisibility(View.GONE);
            FrameLayout.LayoutParams badgePlace = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
            badgePlace.setMargins(Skin.dp(a, 6), 0, 0, Skin.dp(a, 6));
            addView(badge, badgePlace);

            mark = new TextView(a);
            mark.setTextColor(Color.WHITE);
            mark.setTextSize(Skin.T_BODY);
            mark.setGravity(Gravity.CENTER);
            mark.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            mark.setBackground(Skin.round(a, Skin.ACCENT, 13));
            mark.setVisibility(View.GONE);
            FrameLayout.LayoutParams markPlace = new FrameLayout.LayoutParams(Skin.dp(a, 24), Skin.dp(a, 24),
                    Gravity.TOP | Gravity.START);
            markPlace.setMargins(0, Skin.dp(a, 6), Skin.dp(a, 6), 0);
            addView(mark, markPlace);

            ring = new View(a);
            ring.setVisibility(View.GONE);
            addView(ring, new FrameLayout.LayoutParams(-1, -1));
        }

        @Override protected void onMeasure(int w, int h) { super.onMeasure(w, w); }
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return showingFolders() ? folders.size() : shown.size(); }
        @Override public Object getItem(int i) { return i; }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View old, ViewGroup parent) {
            Square s = (Square) old;
            if (s == null) s = new Square(MainActivity.this);
            boolean tile = showingFolders();
            float radius = dp(tile ? Skin.R_FOLDER : Skin.R_TILE);
            if (s.radius != radius) {
                s.radius = radius;
                s.ring.setBackground(Skin.stroke(MainActivity.this, ACCENT, 2.5f, tile ? Skin.R_FOLDER : Skin.R_TILE));
                s.invalidateOutline();
            }
            Media m;
            boolean picked = false;
            if (tile) {
                Folder f = folders.get(i);
                m = covers.get(f.key);
                if (m == null && !f.items.isEmpty()) m = f.items.get(0);
                if (m == null) askCover(f);
                Integer n = counts.get(f.key);
                if (n == null) { askCount(f); n = f.items.size(); }
                s.label.setVisibility(View.VISIBLE);
                s.label.setText(folderLabel(f.name, n));
                s.badge.setVisibility(View.GONE);
            } else {
                m = shown.get(i);
                picked = selecting && selected.contains(m.id);
                s.label.setVisibility(View.GONE);
                String info = m.video ? "▶ فيديو" : "";
                if (m.favorite) info = info.isEmpty() ? "★" : info + " · ★";
                s.badge.setText(info);
                s.badge.setVisibility(info.isEmpty() ? View.GONE : View.VISIBLE);
            }
            s.mark.setVisibility(picked ? View.VISIBLE : View.GONE);
            s.mark.setText(picked ? "✓" : "");
            s.ring.setVisibility(picked ? View.VISIBLE : View.GONE);
            s.image.setAlpha(picked ? 0.82f : 1f);
            Thumbs.load(MainActivity.this, m, s.image);
            return s;
        }
    }

    /** Album name on one line, how many it holds on the next. */
    private CharSequence folderLabel(String name, int n) {
        SpannableString styled = new SpannableString(name + "\n" + (n < 0 ? "…" : n) + " عنصر");
        styled.setSpan(new RelativeSizeSpan(0.84f), name.length() + 1, styled.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return styled;
    }

    /** Background thumbnail loading with a memory cache, so scrolling stays smooth. */
    private static final class Thumbs {
        private static final ExecutorService pool = Executors.newFixedThreadPool(4);
        private static final Handler main = new Handler(Looper.getMainLooper());
        private static final java.util.WeakHashMap<ImageView, CancellationSignal> pending =
                new java.util.WeakHashMap<>();
        private static final Size SIZE = new Size(256, 256);
        /** An eighth of the heap, never more than 48 MB, so thumbnails cannot crowd out the rest. */
        private static final LruCache<Long, Bitmap> cache =
                new LruCache<Long, Bitmap>((int) Math.min(Runtime.getRuntime().maxMemory() / 1024 / 8, 48 * 1024)) {
                    @Override protected int sizeOf(Long k, Bitmap b) { return b.getByteCount() / 1024; }
                };
        /** While the grid is flinging, decoding would only compete with the scroll. */
        static volatile boolean paused;

        static void load(Context c, Media m, ImageView v) {
            if (m == null) {
                v.setTag(null);
                v.setImageBitmap(null);
                return;
            }
            CancellationSignal old = pending.remove(v);
            if (old != null) old.cancel();
            v.setTag(m.id);
            Bitmap hit = cache.get(m.id);
            v.setImageBitmap(hit);
            if (hit != null || paused) return;
            CancellationSignal signal = new CancellationSignal();
            pending.put(v, signal);
            Context app = c.getApplicationContext();
            pool.execute(() -> {
                if (signal.isCanceled()) return;
                try {
                    Bitmap b = app.getContentResolver().loadThumbnail(m.uri, SIZE, signal);
                    cache.put(m.id, b);
                    main.post(() -> { if (Long.valueOf(m.id).equals(v.getTag())) v.setImageBitmap(b); });
                } catch (Exception ignored) { }
            });
        }
    }

    /** Simple line icons drawn in code, so no image files are needed. */
    private static final class NavIcon extends android.graphics.drawable.Drawable {
        private final int type;
        private final float density;
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        NavIcon(int type, int color, float density) {
            this.type = type;
            this.density = density;
            paint.setColor(color);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(1.7f);
            paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        }

        @Override public void draw(android.graphics.Canvas c) {
            c.save();
            c.scale(density * 22 / 24f, density * 22 / 24f);
            android.graphics.Path p = new android.graphics.Path();
            if (type == 0) {
                c.drawRoundRect(3, 4, 21, 20, 4, 4, paint);
                c.drawCircle(9, 9.5f, 1.6f, paint);
                p.moveTo(5, 18); p.lineTo(13, 11.5f); p.lineTo(20, 17.5f);
            } else if (type == 1) {
                c.drawRoundRect(3, 8, 21, 21, 3, 3, paint);
                p.moveTo(5, 5); p.lineTo(19, 5);
                p.moveTo(7.5f, 2); p.lineTo(16.5f, 2);
            } else if (type == 2) {
                p.moveTo(12, 20);
                p.cubicTo(-2, 11, 5, 0, 12, 7.5f);
                p.cubicTo(19, 0, 26, 11, 12, 20);
            } else {
                p.moveTo(10, 3); p.quadTo(11, 11, 18, 12); p.quadTo(11, 13, 10, 21);
                p.quadTo(9, 13, 2, 12); p.quadTo(9, 11, 10, 3); p.close();
                p.moveTo(19, 2); p.lineTo(19, 8);
                p.moveTo(16, 5); p.lineTo(22, 5);
            }
            c.drawPath(p, paint);
            c.restore();
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter f) { paint.setColorFilter(f); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }
}

/**
 * The app's visual language: one palette, one type scale, one set of shapes.
 * Every screen builds its widgets from here so the whole app reads as one product.
 */
final class Skin {
    // palette
    /** Dark or light: chosen by the owner (auto/light/dark) and read once when the app starts. */
    static boolean NIGHT;
    static int BG, SURFACE, SURFACE_ALT, INK, MUTED, LINE, ACCENT, ACCENT_SOFT, DANGER, DANGER_SOFT;

    /** 0 = follow the system, 1 = light, 2 = dark. */
    static void init(Context c) {
        int mode = c.getSharedPreferences("ui", Context.MODE_PRIVATE).getInt("theme", 0);
        boolean dark;
        if (mode == 1) dark = false;
        else if (mode == 2) dark = true;
        else dark = (c.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        apply(dark);
    }

    static void apply(boolean dark) {
        NIGHT = dark;
        if (dark) {
            BG = 0xFF0B0F1A; SURFACE = 0xFF151B2B; SURFACE_ALT = 0xFF222B40;
            INK = 0xFFF1F5F9; MUTED = 0xFF93A0B8; LINE = 0xFF263049;
            ACCENT = 0xFF818CF8; ACCENT_SOFT = 0xFF272B5A;
            DANGER = 0xFFF87171; DANGER_SOFT = 0xFF3B1A1E;
        } else {
            BG = 0xFFF4F5F9; SURFACE = 0xFFFFFFFF; SURFACE_ALT = 0xFFE9ECF4;
            INK = 0xFF0F172A; MUTED = 0xFF7A879B; LINE = 0xFFE3E7F0;
            ACCENT = 0xFF4F46E5; ACCENT_SOFT = 0xFFEDEEFE;
            DANGER = 0xFFDC2626; DANGER_SOFT = 0xFFFCEBEB;
        }
    }

    static final int GOLD = 0xFFF59E0B;
    static final int DARK = 0xE60B1220;

    // type scale
    static final float T_TITLE = 19f, T_SECTION = 15f, T_BODY = 14f, T_CAPTION = 12f, T_MICRO = 11f;

    // shapes
    static final int R_TILE = 10, R_FOLDER = 16, R_CARD = 18, R_PILL = 22;

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable round(Context c, int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    static GradientDrawable stroke(Context c, int color, float widthDp, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.TRANSPARENT);
        d.setStroke(Math.max(1, dp(c, widthDp)), color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    static GradientDrawable scrim() {
        return new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xE6000000, 0x00000000});
    }

    static GradientDrawable topScrim() {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xC4000000, 0x00000000});
    }

    static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        t.setIncludeFontPadding(false);
        return t;
    }

    static TextView chip(Context c, String s, int color, int background) {
        TextView t = text(c, s, T_CAPTION, color, true);
        t.setPadding(dp(c, 10), dp(c, 3), dp(c, 10), dp(c, 3));
        t.setBackground(round(c, background, R_PILL));
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(c, 30));
        return t;
    }

    static Button pillButton(Context c, String label, int color, int background, View.OnClickListener l) {
        Button b = new Button(c, null, android.R.attr.borderlessButtonStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(T_BODY);
        b.setTextColor(color);
        b.setStateListAnimator(null);
        b.setPadding(dp(c, 8), 0, dp(c, 8), 0);
        b.setBackground(round(c, background, R_PILL));
        b.setOnClickListener(l);
        return b;
    }

    /** A pill that is a plain clickable TextView: no Button style, no minimum height, no surprises. */
    static TextView pill(Context c, String label, int color, int background, View.OnClickListener l) {
        TextView t = text(c, label, T_BODY, color, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 10), dp(c, 11), dp(c, 10), dp(c, 11));
        t.setBackground(round(c, background, R_PILL));
        t.setClickable(true);
        t.setFocusable(true);
        t.setOnClickListener(l);
        return t;
    }

    static Button softButton(Context c, String label, View.OnClickListener l) {
        return pillButton(c, label, ACCENT, ACCENT_SOFT, l);
    }

    static View hairline(Context c) {
        View v = new View(c);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, dp(c, 0.6f))));
        return v;
    }
}