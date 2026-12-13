package org.scipnet.reader;

import android.Manifest;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.Toolbar;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ArticleActivity extends AppearanceActivity {
    private static final String TAG = "ScipnetReader";
    private static final String EXTRA_SLUG = "org.scipnet.reader.SLUG";
    private static final String EXTRA_TITLE = "org.scipnet.reader.TITLE";
    private static final String EXTRA_FRAGMENT = "org.scipnet.reader.FRAGMENT";
    private static final String SCROLL_Y = "reader_scroll_y";
    private static final String OPENED_AT = "opened_at";
    private static final String TEXT_SIZE = "text_size";
    private static final String ORIGINAL_COLORS = "original_colors:";
    private static final int DEFAULT_SIZE = 100;
    private static final int MIN_SIZE = 60;
    private static final int MAX_SIZE = 220;
    private static final int SIZE_STEP = 15;
    private static final long PROGRESS_INTERVAL_MS = 400;
    private static final long EXIT_PROGRESS_TIMEOUT_MS = 150;
    private static final String LICENSE_URL = "https://creativecommons.org/licenses/by-sa/3.0/";

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService pageWorker = Executors.newSingleThreadExecutor();
    private final Runnable checkProgress = this::checkReadingProgress;
    private final Runnable checkGate = this::checkGate;
    private final Runnable finishReader = this::finishReader;
    private WikiRepository repository;
    private WikiRepository.Page page;
    private WikiRenderer renderer;
    private WebView webView;
    private Toolbar toolbar;
    private MenuItem credits;
    private MenuItem download;
    private MenuItem markAsRead;
    private String slug;
    private String fragment;
    private String sourceUrl;
    private int textSize;
    private int restoredScrollY;
    private long openedAt;
    private boolean loadingImage;
    private boolean resumed;
    private boolean articleReady;
    private boolean scrollRestored;
    private boolean awaitingGate;
    private boolean articleVisible;
    private boolean checkingProgress;
    private boolean visitQueued;
    private boolean completionQueued;
    private boolean read;
    private boolean checkingBeforeExit;
    private boolean webFocusable;
    private boolean webFocusableInTouchMode;
    private int webDescendantFocusability;
    private Dialog footnoteDialog;
    private WebView footnoteView;
    private String footnoteId;
    private String restoreFootnoteId;
    private int restoreFootnoteScroll;
    private long loadGeneration;
    private long renderGeneration;
    private boolean renderReady;
    private boolean renderHasWarning;
    private boolean readerInteracted;
    private boolean awaitingCanonical;
    private WikiRepository.Page pendingUpgrade;
    private WikiRepository.Page upgradeFrom;
    private String pendingDownloadSlug;
    private String pendingDownloadTitle;
    private int pendingDownloadDepth;

    static Intent intent(Context context, String slug, String title) {
        return new Intent(context, ArticleActivity.class)
                .putExtra(EXTRA_SLUG, slug)
                .putExtra(EXTRA_TITLE, title);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        textSize = getSharedPreferences("reader", MODE_PRIVATE).getInt(TEXT_SIZE, DEFAULT_SIZE);
        restoredScrollY = savedInstanceState == null ? -1 : savedInstanceState.getInt(SCROLL_Y, -1);
        openedAt = savedInstanceState == null ? System.currentTimeMillis() : savedInstanceState.getLong(OPENED_AT);
        if (savedInstanceState != null) {
            pendingDownloadSlug = savedInstanceState.getString("download_slug");
            pendingDownloadTitle = savedInstanceState.getString("download_title");
            pendingDownloadDepth = savedInstanceState.getInt("download_depth");
            restoreFootnoteId = savedInstanceState.getString("footnote_id");
            restoreFootnoteScroll = savedInstanceState.getInt("footnote_scroll");
        }
        slug = getIntent().getStringExtra(EXTRA_SLUG);
        fragment = getIntent().getStringExtra(EXTRA_FRAGMENT);
        if (!isPageTarget(slug)) {
            finish();
            return;
        }

        sourceUrl = WikiHubRoute.isListing(slug) ? WikiDataSource.WIKI + slug
                : new Uri.Builder().scheme("https").authority("scp-wiki.wikidot.com")
                        .appendPath(slug).build().toString();
        repository = new WikiRepository(this);
        setContentView(R.layout.wiki_reader);
        webView = findViewById(R.id.wiki_page);
        webFocusable = webView.isFocusable();
        webFocusableInTouchMode = webView.isFocusableInTouchMode();
        webDescendantFocusability = webView.getDescendantFocusability();
        webView.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            if (renderer != null) {
                renderer.onReaderScroll(y);
            }
            if (renderReady && y != oldY) {
                readerInteracted = true;
            }
            if (trackProgress() && articleVisible && y > oldY && !view.canScrollVertically(1)) {
                // Queue completion before the reader can leave, even between DOM checks.
                saveReadingHistory(true, false);
            } else if (y != oldY) {
                scheduleProgressCheck(0);
            }
        });
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        setupToolbar(title == null || title.trim().isEmpty() ? slug : title);
        renderer = new WikiRenderer(this, webView, new WikiRenderer.Navigation() {
            @Override
            public void openArticle(String target, String anchor) {
                if (isPageTarget(target)) {
                    startActivity(intent(ArticleActivity.this, target, null)
                            .putExtra(EXTRA_FRAGMENT, anchor));
                }
            }

            @Override
            public void openExternal(String url) {
                openBrowser(url);
            }

            @Override
            public void openImage(String url, String referer) {
                showImage(url, referer);
            }

            @Override
            public void openFootnote(String path) {
                showFootnote(path);
            }
        });
        webView.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                readerInteracted = true;
            }
            renderer.onReaderInteraction();
            return false;
        });
        webView.setOnGenericMotionListener((view, event) -> {
            readerInteracted = true;
            renderer.onReaderInteraction();
            return false;
        });
        webView.setOnKeyListener((view, keyCode, event) -> {
            readerInteracted = true;
            renderer.onReaderInteraction();
            return false;
        });
        renderer.setOriginalColors(originalColors());
        findViewById(R.id.retry_page).setOnClickListener(view -> loadPage());
        findViewById(R.id.open_source).setOnClickListener(view -> openBrowser(sourceLink()));
        loadPage();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (renderer != null) {
            renderer.onResume();
        }
        applyPendingUpgrade();
        scheduleGateCheck();
        textSize = getSharedPreferences("reader", MODE_PRIVATE).getInt(TEXT_SIZE, DEFAULT_SIZE);
        applyTextSize();
        scheduleProgressCheck(0);
    }

    @Override
    protected void onPause() {
        if (renderer != null) {
            renderer.onPause();
        }
        if (trackProgress()) {
            renderer.checkReadingPosition(this::recordPosition);
        }
        resumed = false;
        if (webView != null) {
            webView.removeCallbacks(checkProgress);
            webView.removeCallbacks(checkGate);
        }
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putLong(OPENED_AT, openedAt);
        state.putString("download_slug", pendingDownloadSlug);
        state.putString("download_title", pendingDownloadTitle);
        state.putInt("download_depth", pendingDownloadDepth);
        state.putString("footnote_id", footnoteId != null ? footnoteId : restoreFootnoteId);
        state.putInt("footnote_scroll", footnoteView != null ? footnoteView.getScrollY() : restoreFootnoteScroll);
        if (webView != null) {
            state.putInt(SCROLL_Y, scrollRestored ? renderer.scrollPositionForSave() : restoredScrollY);
        }
    }

    @Override
    public void finish() {
        if (checkingBeforeExit) {
            return;
        }
        if (!trackProgress()) {
            super.finish();
            return;
        }
        // The article can end above the WebView's bottom padding. Sample once more
        // before closing, without waiting indefinitely for an unresponsive page.
        checkingBeforeExit = true;
        webView.postDelayed(finishReader, EXIT_PROGRESS_TIMEOUT_MS);
        renderer.checkReadingPosition(position -> {
            if (!isFinishing() && !isDestroyed()) {
                recordPosition(position);
                finishReader();
            }
        });
    }

    private void finishReader() {
        webView.removeCallbacks(finishReader);
        super.finish();
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        pageWorker.shutdownNow();
        if (footnoteDialog != null) {
            footnoteDialog.dismiss();
        }
        if (renderer != null) {
            webView.removeCallbacks(finishReader);
            webView.removeCallbacks(checkGate);
            renderer.close();
        }
        super.onDestroy();
    }

    private void setupToolbar(CharSequence title) {
        ScreenInsets.applyTo(findViewById(R.id.screen));
        toolbar = findViewById(R.id.reader_toolbar);
        toolbar.setTitle(title);
        toolbar.setNavigationOnClickListener(view -> finish());
        Menu menu = toolbar.getMenu();
        menu.add(R.string.original_article_colors).setCheckable(true)
                .setChecked(originalColors()).setOnMenuItemClickListener(item -> {
                    boolean original = !item.isChecked();
                    item.setChecked(original);
                    getSharedPreferences("reader", MODE_PRIVATE).edit()
                            .putBoolean(ORIGINAL_COLORS + slug, original).apply();
                    renderer.setOriginalColors(original);
                    return true;
                });
        MenuItem size = menu.add(R.string.text_size);
        size.setIcon(R.drawable.ic_text_size);
        size.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
        size.setOnMenuItemClickListener(item -> {
            showTextSizeControls();
            return true;
        });
        menu.add(R.string.open_source).setOnMenuItemClickListener(item -> {
            openBrowser(sourceLink());
            return true;
        });
        credits = menu.add(R.string.article_credits);
        credits.setEnabled(false);
        credits.setOnMenuItemClickListener(item -> {
            showCredits();
            return true;
        });
        download = menu.add(R.string.download_article).setEnabled(false);
        download.setOnMenuItemClickListener(item -> {
            showDownloadDialog();
            return true;
        });
        markAsRead = menu.add(R.string.mark_as_read).setVisible(false);
        markAsRead.setOnMenuItemClickListener(item -> {
            saveReadingHistory(true, true);
            return true;
        });
    }

    private boolean originalColors() {
        return getSharedPreferences("reader", MODE_PRIVATE).getBoolean(ORIGINAL_COLORS + slug, false);
    }

    private void showTextSizeControls() {
        View controls = getLayoutInflater().inflate(R.layout.text_size_controls, null);
        Button minus = controls.findViewById(R.id.text_size_minus);
        Button plus = controls.findViewById(R.id.text_size_plus);
        TextView current = controls.findViewById(R.id.text_size_current);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.text_size)
                .setView(controls)
                .setNeutralButton(R.string.text_reset, null)
                .setPositiveButton(R.string.text_size_done, null)
                .create();
        dialog.show();
        Button reset = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        Runnable showCurrent = () -> {
            current.setText(getString(R.string.text_size_percent, textSize));
            minus.setEnabled(textSize > MIN_SIZE);
            plus.setEnabled(textSize < MAX_SIZE);
            reset.setEnabled(textSize != DEFAULT_SIZE);
        };
        minus.setOnClickListener(view -> {
            changeTextSize(textSize - SIZE_STEP);
            showCurrent.run();
        });
        plus.setOnClickListener(view -> {
            changeTextSize(textSize + SIZE_STEP);
            showCurrent.run();
        });
        reset.setOnClickListener(view -> {
            changeTextSize(DEFAULT_SIZE);
            showCurrent.run();
        });
        showCurrent.run();
    }

    private void showFootnote(String path) {
        showFootnote(path, 0);
    }

    private void showFootnote(String path, int scrollY) {
        String id = renderer.footnoteId(path);
        if (id == null || isFinishing() || isDestroyed()) {
            return;
        }
        if (footnoteDialog != null) {
            footnoteDialog.dismiss();
        }
        Dialog dialog = new Dialog(this);
        footnoteDialog = dialog;
        footnoteId = id;
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        android.util.TypedValue background = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.colorBackground, background, true);
        panel.setBackgroundColor(background.data);
        float density = getResources().getDisplayMetrics().density;
        FrameLayout handle = new FrameLayout(this);
        View handleBar = new View(this);
        GradientDrawable handleShape = new GradientDrawable();
        android.util.TypedValue foreground = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.textColorPrimary, foreground, true);
        int color = foreground.resourceId != 0 ? getColor(foreground.resourceId) : foreground.data;
        handleShape.setColor(Color.argb(120, Color.red(color), Color.green(color), Color.blue(color)));
        handleShape.setCornerRadius(3 * density);
        handleBar.setBackground(handleShape);
        FrameLayout.LayoutParams barParams = new FrameLayout.LayoutParams((int) (48 * density), (int) (6 * density), Gravity.CENTER);
        handle.addView(handleBar, barParams);
        handle.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        panel.addView(handle, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (int) (32 * density)));
        Button close = new Button(this);
        close.setText(R.string.footnote_close);
        close.setOnClickListener(v -> dialog.dismiss());
        panel.addView(close);
        FootnoteSwipe handleSwipe = new FootnoteSwipe(80 * density);
        handle.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> handleSwipe.start(event.getRawX(), event.getRawY(), true);
                case MotionEvent.ACTION_MOVE -> {
                    if (handleSwipe.move(event.getRawX(), event.getRawY(), true)) {
                        handleSwipe.cancel();
                        dialog.dismiss();
                    }
                }
                case MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP -> handleSwipe.cancel();
            }
            return true;
        });
        FootnoteSwipe swipe = new FootnoteSwipe(80 * density);
        WebView note = new WebView(this) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> swipe.start(event.getRawX(), event.getRawY(), !canScrollVertically(-1));
                    case MotionEvent.ACTION_MOVE -> {
                        if (swipe.move(event.getRawX(), event.getRawY(), !canScrollVertically(-1))) {
                            swipe.cancel();
                            MotionEvent cancel = MotionEvent.obtain(event);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            super.dispatchTouchEvent(cancel);
                            cancel.recycle();
                            dialog.dismiss();
                            return true;
                        }
                    }
                    case MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP -> swipe.cancel();
                }
                return super.dispatchTouchEvent(event);
            }
        };
        footnoteView = note;
        panel.addView(note, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        dialog.setContentView(panel);
        dialog.setOnDismissListener(ignored -> {
            if (footnoteDialog == dialog) {
                footnoteDialog = null;
                footnoteId = null;
                footnoteView = null;
            }
            panel.removeView(note);
            note.destroy();
            webView.requestFocus();
        });
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setGravity(Gravity.BOTTOM);
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    (int) (getResources().getDisplayMetrics().heightPixels * 0.65f));
        }
        renderer.showFootnote(note, path,
                Math.round(textSize * getResources().getConfiguration().fontScale), scrollY);
    }

    private void changeTextSize(int requested) {
        textSize = Math.max(MIN_SIZE, Math.min(MAX_SIZE, requested));
        getSharedPreferences("reader", MODE_PRIVATE).edit().putInt(TEXT_SIZE, textSize).apply();
        applyTextSize();
    }

    private void applyTextSize() {
        if (webView != null) {
            webView.getSettings().setTextZoom(
                    Math.round(textSize * getResources().getConfiguration().fontScale));
        }
    }

    private void loadPage() {
        long requested = ++loadGeneration;
        pendingUpgrade = null;
        upgradeFrom = null;
        awaitingCanonical = false;
        showReaderCover();
        pageWorker.execute(() -> {
            WikiRepository.Page saved = null;
            try {
                saved = repository.cachedPage(slug);
            } catch (IOException exception) {
                Log.w(TAG, "Could not read the saved page", exception);
            }
            ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
            boolean online = connectivity == null || connectivity.getActiveNetwork() != null;
            boolean refreshing = saved != null && refreshCachedInBackground(saved, online);
            if (saved != null) {
                WikiRepository.Page cached = saved;
                runOnUiThread(() -> {
                    if (currentLoad(requested)) {
                        awaitingCanonical = refreshing;
                        displayPage(cached);
                    }
                });
                if (!refreshing) {
                    return;
                }
            }
            if (online) {
                try {
                    WikiRepository.Page fetched = repository.fetchPage(slug);
                    if (fetched != null) {
                        WikiRepository.Page cached = saved;
                        runOnUiThread(() -> {
                            if (!currentLoad(requested)) {
                                return;
                            }
                            if (cached == null) {
                                awaitingCanonical = false;
                                displayPage(fetched);
                            } else if (cached.hasIncompleteSnapshot() && !fetched.hasIncompleteSnapshot()
                                    && page == cached) {
                                upgradeFrom = cached;
                                pendingUpgrade = fetched;
                                applyPendingUpgrade();
                            } else {
                                awaitingCanonical = false;
                                scheduleProgressCheck(0);
                            }
                        });
                        return;
                    }
                } catch (IOException exception) {
                    Log.w(TAG, "Could not fetch the page", exception);
                }
            }
            runOnUiThread(() -> {
                if (!currentLoad(requested)) {
                    return;
                }
                awaitingCanonical = false;
                if (page == null) {
                    showPageError();
                } else {
                    scheduleProgressCheck(0);
                }
            });
        });
    }

    private void showReaderCover() {
        findViewById(R.id.reader_status).setVisibility(View.VISIBLE);
        webView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        webView.clearFocus();
        webView.setFocusable(false);
        webView.setFocusableInTouchMode(false);
        webView.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        findViewById(R.id.page_progress).setVisibility(View.VISIBLE);
        findViewById(R.id.retry_page).setVisibility(View.GONE);
        findViewById(R.id.open_source).setVisibility(View.GONE);
        ((TextView) findViewById(R.id.page_status)).setText(R.string.page_loading);
    }

    static boolean refreshCachedInBackground(WikiRepository.Page saved, boolean online) {
        return online && saved.hasIncompleteSnapshot();
    }

    private boolean currentLoad(long requested) {
        return requested == loadGeneration && !isDestroyed() && !isFinishing();
    }

    private void applyPendingUpgrade() {
        if (pendingUpgrade == null || page != upgradeFrom || !resumed || !renderReady
                || isDestroyed() || isFinishing()) {
            return;
        }
        WikiRepository.Page upgraded = pendingUpgrade;
        pendingUpgrade = null;
        upgradeFrom = null;
        if (!mayReplaceCached(renderHasWarning, readerInteracted || footnoteDialog != null
                || restoreFootnoteId != null)) {
            // Don't interrupt reading or reset interactive state; use the cache next time.
            awaitingCanonical = false;
            scheduleProgressCheck(0);
            return;
        }
        awaitingCanonical = false;
        restoredScrollY = webView.getScrollY();
        displayPage(upgraded);
    }

    static boolean mayReplaceCached(boolean warning, boolean interacted) {
        return !warning && !interacted;
    }

    private void displayPage(WikiRepository.Page loaded) {
        if (isDestroyed() || isFinishing()) {
            return;
        }
        showReaderCover();
        page = loaded;
        long rendering = ++renderGeneration;
        renderReady = false;
        articleReady = false;
        articleVisible = false;
        scrollRestored = false;
        awaitingGate = false;
        checkingProgress = false;
        if (isBrowserUrl(loaded.url())) {
            sourceUrl = loaded.url();
        }
        toolbar.setTitle(loaded.title());
        setTitle(loaded.title());
        credits.setEnabled(true);
        download.setEnabled(true);
        applyTextSize();
        renderer.show(loaded.slug(), sourceUrl, loaded.html(), fragment, restoredScrollY,
                warning -> {
                    if (isDestroyed() || isFinishing() || rendering != renderGeneration) {
                        return;
                    }
                    renderReady = true;
                    renderHasWarning = warning;
                    scrollRestored = !warning;
                    awaitingGate = warning;
                    scheduleGateCheck();
                    if (loaded.hub()) {
                        return;
                    }
                    articleReady = true;
                    articleVisible = !warning;
                    if (resumed && articleVisible) {
                        saveReadingHistory(false, false);
                    }
                    scheduleProgressCheck(0);
                }, displayed -> {
                    if (isDestroyed() || isFinishing() || rendering != renderGeneration) {
                        return;
                    }
                    if (displayed == WikiRenderer.DisplayResult.READY) {
                        findViewById(R.id.reader_status).setVisibility(View.GONE);
                        webView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                        webView.setDescendantFocusability(webDescendantFocusability);
                        webView.setFocusableInTouchMode(webFocusableInTouchMode);
                        webView.setFocusable(webFocusable);
                        if (restoreFootnoteId != null) {
                            String notePath = renderer.footnotePath(restoreFootnoteId);
                            restoreFootnoteId = null;
                            if (notePath != null) {
                                showFootnote(notePath, restoreFootnoteScroll);
                            }
                            restoreFootnoteScroll = 0;
                        }
                        applyPendingUpgrade();
                    } else {
                        showPageError(displayed == WikiRenderer.DisplayResult.RENDER_FAILED
                                ? R.string.page_render_failed : R.string.page_unavailable);
                    }
                });
    }

    private boolean trackProgress() {
        return resumed && canRecordProgress();
    }

    private void scheduleGateCheck() {
        if (resumed && awaitingGate && webView != null) {
            webView.removeCallbacks(checkGate);
            webView.postDelayed(checkGate, PROGRESS_INTERVAL_MS);
        }
    }

    private void checkGate() {
        if (!resumed || !awaitingGate || isDestroyed()) {
            return;
        }
        // The local compatibility script reveals the gate and restores its scroll
        // synchronously on Continue. This read-only query needs no native bridge.
        long rendering = renderGeneration;
        webView.evaluateJavascript("""
                (() => {
                    const gate = document.querySelector('[data-scipnet-gated]');
                    return !!gate && !gate.hasAttribute('data-scipnet-hidden');
                })()
                """, revealed -> {
            if (isDestroyed() || rendering != renderGeneration || !awaitingGate) {
                return;
            }
            if ("true".equals(revealed)) {
                awaitingGate = false;
                scrollRestored = true;
            } else {
                scheduleGateCheck();
            }
        });
    }

    private boolean canRecordProgress() {
        return articleReady && isReadingContentResolved(page, awaitingCanonical) && !read && !completionQueued
                && !isFinishing() && !isDestroyed();
    }

    static boolean isReadingContentResolved(WikiRepository.Page page, boolean awaitingCanonical) {
        return page != null && (!page.hasIncompleteSnapshot() || !awaitingCanonical);
    }

    private void scheduleProgressCheck(long delay) {
        if (trackProgress() && !checkingProgress) {
            webView.removeCallbacks(checkProgress);
            webView.postDelayed(checkProgress, delay);
        }
    }

    private void checkReadingProgress() {
        if (!trackProgress()) {
            return;
        }
        checkingProgress = true;
        // A visible-only check also notices gated articles being revealed and late layout changes.
        renderer.checkReadingPosition(position -> {
            checkingProgress = false;
            recordPosition(position);
            scheduleProgressCheck(PROGRESS_INTERVAL_MS);
        });
    }

    private void recordPosition(WikiRenderer.ReadingPosition position) {
        if (position != WikiRenderer.ReadingPosition.HIDDEN) {
            articleVisible = true;
            saveReadingHistory(position == WikiRenderer.ReadingPosition.END, false);
        }
    }

    private void saveReadingHistory(boolean completed, boolean manual) {
        if (!canRecordProgress() || !articleVisible || (!completed && visitQueued)) {
            return;
        }
        if (completed) {
            completionQueued = true;
        } else {
            visitQueued = true;
        }
        markAsRead.setVisible(true);
        markAsRead.setEnabled(!completionQueued);
        WikiRepository.Page article = page;
        ReadingHistory.run(this, history -> history.record(article.slug(), article.title(), openedAt, completed),
                saved -> {
                    if (completed) {
                        completionQueued = false;
                    } else if (saved == null) {
                        visitQueued = false;
                    }
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (saved != null) {
                        read |= saved;
                    }
                    markAsRead.setEnabled(!completionQueued);
                    markAsRead.setVisible(!read);
                    if (manual) {
                        Toast.makeText(this, read ? R.string.marked_as_read : R.string.mark_as_read_failed,
                                Toast.LENGTH_SHORT).show();
                    }
                    scheduleProgressCheck(saved == null ? 4000 : PROGRESS_INTERVAL_MS);
                });
    }

    private void showPageError() {
        showPageError(R.string.page_unavailable);
    }

    private void showPageError(int message) {
        if (isDestroyed() || isFinishing()) {
            return;
        }
        findViewById(R.id.page_progress).setVisibility(View.GONE);
        findViewById(R.id.retry_page).setVisibility(View.VISIBLE);
        findViewById(R.id.open_source).setVisibility(View.VISIBLE);
        ((TextView) findViewById(R.id.page_status)).setText(message);
    }

    private void showDownloadDialog() {
        WikiRepository.Page article = page;
        if (article == null) {
            return;
        }
        View controls = getLayoutInflater().inflate(R.layout.download_article, null);
        EditText depth = controls.findViewById(R.id.download_depth);
        depth.setText(Integer.toString(DownloadSettings.read(this).depth()));
        ((TextView) controls.findViewById(R.id.download_depth_label)).setText(
                getString(R.string.download_depth_label, DownloadSettings.MAX_DEPTH));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.download_article_title)
                .setView(controls)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.download_article, null)
                .show();
        Button submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        submit.setOnClickListener(view -> {
            int requested;
            try {
                requested = Integer.parseInt(depth.getText().toString());
                if (requested < 0 || requested > DownloadSettings.MAX_DEPTH) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException invalid) {
                depth.setError(getString(R.string.download_depth_error, DownloadSettings.MAX_DEPTH));
                return;
            }
            dialog.dismiss();
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    && !getSharedPreferences("reader", MODE_PRIVATE).getBoolean("asked_notifications", false)) {
                pendingDownloadSlug = article.slug();
                pendingDownloadTitle = article.title();
                pendingDownloadDepth = requested;
                getSharedPreferences("reader", MODE_PRIVATE).edit().putBoolean("asked_notifications", true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7);
                return;
            }
            queueDownload(article.slug(), article.title(), requested);
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == 7 && pendingDownloadSlug != null) {
            String target = pendingDownloadSlug;
            pendingDownloadSlug = null;
            // Permission controls visibility, not whether the requested download is allowed.
            queueDownload(target, pendingDownloadTitle, pendingDownloadDepth);
        }
    }

    private void queueDownload(String slug, String title, int depth) {
        Downloads.enqueue(this, slug, title, depth, accepted -> {
            if (!isFinishing() && !isDestroyed()) {
                Toast.makeText(this, accepted ? R.string.download_added : R.string.download_not_added,
                        Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void showCredits() {
        if (page == null) {
            return;
        }
        String creator = page.creator();
        if (creator == null || creator.trim().isEmpty()) {
            creator = getString(R.string.unknown_author);
        }
        View info = getLayoutInflater().inflate(R.layout.article_credits, null);
        String link = sourceLink();
        ((TextView) info.findViewById(R.id.credits_title)).setText(page.title());
        ((TextView) info.findViewById(R.id.credits_author)).setText(getString(R.string.credits_byline, creator));
        ((TextView) info.findViewById(R.id.credits_url)).setText(link);
        info.findViewById(R.id.copy_source_url).setOnClickListener(view -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText(page.title(), link));
                if (Build.VERSION.SDK_INT < 33) {
                    Toast.makeText(this, R.string.credits_url_copied, Toast.LENGTH_SHORT).show();
                }
            }
        });
        info.findViewById(R.id.credits_open_source).setOnClickListener(view -> openBrowser(link));
        info.findViewById(R.id.credits_open_license).setOnClickListener(view -> openBrowser(LICENSE_URL));
        new AlertDialog.Builder(this)
                .setTitle(R.string.article_credits)
                .setView(info)
                .setPositiveButton(R.string.text_size_done, null)
                .show();
    }

    private void showImage(String url, String referer) {
        if (loadingImage || isFinishing() || isDestroyed()) {
            return;
        }
        loadingImage = true;
        Toast.makeText(this, R.string.image_loading, Toast.LENGTH_SHORT).show();
        worker.execute(() -> {
            try {
                WikiRenderer.Image image = WikiRenderer.loadImage(this, url, referer);
                runOnUiThread(() -> {
                    loadingImage = false;
                    if (!isFinishing() && !isDestroyed() && hasWindowFocus()) {
                        startActivity(ImageActivity.intent(this, image.file(), image.mime(),
                                getString(R.string.image_viewer_title)));
                    }
                });
            } catch (IOException exception) {
                Log.w(TAG, "Could not load the image", exception);
                runOnUiThread(() -> {
                    loadingImage = false;
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, R.string.image_unavailable, Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private void openBrowser(String url) {
        if (!isBrowserUrl(url)) {
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException exception) {
            Toast.makeText(this, R.string.no_browser, Toast.LENGTH_SHORT).show();
        }
    }

    private String sourceLink() {
        return fragment == null ? sourceUrl : sourceUrl + "#" + fragment;
    }

    private static boolean isBrowserUrl(String url) {
        if (url == null) {
            return false;
        }
        Uri uri = Uri.parse(url);
        return ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                && uri.getHost() != null;
    }

    private static boolean isPageTarget(String value) {
        return WikiHubRoute.isListing(value) || (value != null && value.length() <= 255
                && value.matches("[\\p{L}\\p{N}][\\p{L}\\p{N}:_+.\\-]*"));
    }
}
