package org.scipnet.reader;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MainActivity extends AppearanceActivity {
    private static final String TAG = "ScipnetCatalog";
    private static final String DESTINATION = "destination";
    private static final String SETTINGS_STATE = "settings_state";
    private static final String SETTINGS_DEPTH = "depth";
    private static final String SETTINGS_PARALLELISM = "parallelism";
    private static final String SETTINGS_COOLDOWN = "cooldown";
    private static final String SETTINGS_APPEARANCE = "appearance";
    private static final long DOWNLOAD_REFRESH_MS = 1_000;
    private static final Pattern SERIES = Pattern.compile("scp-series(?:-([0-9]{1,3}))?");
    private static final List<String> DISCOVERY = List.of(
            "top-rated-pages-this-month", "top-rated-pages", "foundation-tales");
    private static final List<String> OTHER_HUBS = List.of(
            "series-archive", "curated-tale-series", "canon-hub", "universe-hub", "goi-formats");
    private static final Comparator<ArticleRow> NEWEST_ARTICLE_FIRST =
            Comparator.comparingLong(ArticleRow::updatedAt).reversed().thenComparing(ArticleRow::slug);

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler downloadUpdates = new Handler(Looper.getMainLooper());
    private final Runnable updateDownloads = this::requestDownloads;
    private final ConnectivityManager.NetworkCallback onNetwork =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    runOnUiThread(() -> {
                        requestCatalog(true);
                        searchScreen.networkChanged();
                    });
                }

                @Override
                public void onLost(Network network) {
                    runOnUiThread(() -> {
                        networkLostDuringLoad = true;
                        searchScreen.networkChanged();
                    });
                }
            };
    private WikiRepository repository;
    private SearchScreen searchScreen;
    private ConnectivityManager connectivity;
    private LinearLayout catalogView;
    private TextView catalogEmpty;
    private RadioGroup navigation;
    private ListView profileList;
    private ListView downloadsList;
    private TextView profileStorage;
    private TextView profileStatus;
    private OfflineRowsAdapter profileRows;
    private OfflineRowsAdapter downloadRows;
    private Map<String, ReadingHistory.Entry> readingHistory;
    private Downloads.Snapshot downloadSnapshot;
    private int historyGeneration;
    private boolean historyLoaded;
    private boolean snapshotLoaded;
    private boolean snapshotInFlight;
    private OnBackInvokedCallback homeOnBack;
    private Catalog displayed = new Catalog(List.of(), List.of(), List.of());
    private boolean started;
    private boolean loading;
    private boolean refreshing;
    private boolean networkLostDuringLoad;
    private boolean refreshPending;
    private boolean hasCatalogData;
    private AlertDialog settingsDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main);
        ScreenInsets.applyTo(findViewById(R.id.screen));

        profileList = findViewById(R.id.profile_list);
        downloadsList = findViewById(R.id.downloads_list);
        downloadsList.setItemsCanFocus(true);
        View profileHeader = getLayoutInflater().inflate(R.layout.profile_header, profileList, false);
        profileStorage = profileHeader.findViewById(R.id.profile_storage);
        profileStatus = profileHeader.findViewById(R.id.profile_recent_status);
        TextView settings = profileHeader.findViewById(R.id.settings_button);
        settings.setText(R.string.profile_settings);
        settings.setOnClickListener(view -> showSettings(null));
        TextView history = profileHeader.findViewById(R.id.history_button);
        history.setText(R.string.history_title);
        history.setOnClickListener(view -> startActivity(new Intent(this, HistoryActivity.class)));
        profileList.addHeaderView(profileHeader, null, false);
        profileRows = configureOfflineList(profileList);
        downloadRows = configureOfflineList(downloadsList);

        repository = new WikiRepository(this);
        connectivity = getSystemService(ConnectivityManager.class);
        searchScreen = new SearchScreen(this, this::hasNetwork);
        navigation = findViewById(R.id.bottom_navigation);
        navigation.setOnCheckedChangeListener((group, destination) -> showDestination(destination));
        navigation.check(getIntent().getBooleanExtra(DownloadService.OPEN_DOWNLOADS, false) ? R.id.nav_downloads
                : savedInstanceState == null ? R.id.nav_home
                : savedInstanceState.getInt(DESTINATION, R.id.nav_home));
        getIntent().removeExtra(DownloadService.OPEN_DOWNLOADS);

        catalogView = findViewById(R.id.catalog);
        catalogEmpty = findViewById(R.id.catalog_empty);
        if (savedInstanceState != null && savedInstanceState.containsKey(SETTINGS_STATE)) {
            showSettings(savedInstanceState.getBundle(SETTINGS_STATE));
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        // Connectivity may have changed while callbacks were unregistered.
        if (loading) {
            networkLostDuringLoad = true;
        }
        searchScreen.start();
        searchScreen.setActive(navigation.getCheckedRadioButtonId() == R.id.nav_search);
        Downloads.resume(this);
        refreshOfflineViews();
        if (connectivity != null) {
            connectivity.registerDefaultNetworkCallback(onNetwork);
        }
        requestCatalog(hasNetwork());
    }

    @Override
    protected void onStop() {
        started = false;
        searchScreen.setActive(false);
        searchScreen.stop();
        historyGeneration++;
        downloadUpdates.removeCallbacks(updateDownloads);
        if (connectivity != null) {
            connectivity.unregisterNetworkCallback(onNetwork);
        }
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt(DESTINATION, navigation.getCheckedRadioButtonId());
        if (settingsDialog != null && settingsDialog.isShowing()) {
            Bundle settings = new Bundle();
            settings.putString(SETTINGS_DEPTH, settingsText(R.id.settings_depth));
            settings.putString(SETTINGS_PARALLELISM, settingsText(R.id.settings_parallelism));
            settings.putString(SETTINGS_COOLDOWN, settingsText(R.id.settings_cooldown));
            RadioGroup appearance = settingsDialog.findViewById(R.id.settings_appearance);
            settings.putInt(SETTINGS_APPEARANCE, appearance.getCheckedRadioButtonId());
            state.putBundle(SETTINGS_STATE, settings);
        }
    }

    private String settingsText(int id) {
        EditText field = settingsDialog.findViewById(id);
        return field.getText().toString();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent.getBooleanExtra(DownloadService.OPEN_DOWNLOADS, false)) {
            navigation.check(R.id.nav_downloads);
            intent.removeExtra(DownloadService.OPEN_DOWNLOADS);
        }
    }

    @Override
    @SuppressWarnings("deprecation") // Android 11–12 use this instead of OnBackInvokedDispatcher.
    public void onBackPressed() {
        if (navigation.getCheckedRadioButtonId() != R.id.nav_home) {
            navigation.check(R.id.nav_home);
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33 && homeOnBack != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(homeOnBack);
        }
        worker.shutdownNow();
        searchScreen.close();
        super.onDestroy();
    }

    private void showDestination(int id) {
        int title = R.string.app_name;
        if (id == R.id.nav_search) {
            title = R.string.nav_search;
        } else if (id == R.id.nav_downloads) {
            title = R.string.nav_downloads;
        } else if (id == R.id.nav_profile) {
            title = R.string.nav_profile;
        }
        boolean home = title == R.string.app_name;
        findViewById(R.id.home_page).setVisibility(home ? View.VISIBLE : View.GONE);
        TextView destination = findViewById(R.id.destination_title);
        destination.setText(title);
        destination.setVisibility(home ? View.GONE : View.VISIBLE);
        profileList.setVisibility(id == R.id.nav_profile ? View.VISIBLE : View.GONE);
        downloadsList.setVisibility(id == R.id.nav_downloads ? View.VISIBLE : View.GONE);
        findViewById(R.id.search_page).setVisibility(id == R.id.nav_search ? View.VISIBLE : View.GONE);
        searchScreen.setActive(started && id == R.id.nav_search);
        setTitle(title);
        showOfflineViews();
        refreshOfflineViews();
        if (Build.VERSION.SDK_INT >= 33) {
            if (home && homeOnBack != null) {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(homeOnBack);
                homeOnBack = null;
            } else if (!home && homeOnBack == null) {
                homeOnBack = () -> navigation.check(R.id.nav_home);
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, homeOnBack);
            }
        }
    }

    private OfflineRowsAdapter configureOfflineList(ListView list) {
        OfflineRowsAdapter adapter = new OfflineRowsAdapter(list == downloadsList);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (parent.getItemAtPosition(position) instanceof ArticleRow article) {
                startActivity(ArticleActivity.intent(this, article.slug(), article.title()));
            }
        });
        return adapter;
    }

    private boolean showingOfflineViews() {
        int destination = navigation.getCheckedRadioButtonId();
        return started && (destination == R.id.nav_profile || destination == R.id.nav_downloads);
    }

    private void refreshOfflineViews() {
        downloadUpdates.removeCallbacks(updateDownloads);
        int generation = ++historyGeneration;
        if (!showingOfflineViews()) {
            return;
        }
        ReadingHistory.run(this, ReadingHistory::entries, entries -> {
            if (generation != historyGeneration || isFinishing()) {
                return;
            }
            historyLoaded = true;
            readingHistory = null;
            if (entries != null) {
                readingHistory = new HashMap<>();
                for (ReadingHistory.Entry entry : entries) {
                    readingHistory.put(entry.slug(), entry);
                }
            }
            showOfflineViews();
        });
        requestDownloads();
    }

    private void requestDownloads() {
        if (!showingOfflineViews() || snapshotInFlight || isFinishing()) {
            return;
        }
        snapshotInFlight = true;
        Downloads.snapshot(this, snapshot -> {
            snapshotInFlight = false;
            if (!showingOfflineViews() || isFinishing()) {
                return;
            }
            if (!snapshotLoaded || !Objects.equals(downloadSnapshot, snapshot)) {
                snapshotLoaded = true;
                downloadSnapshot = snapshot;
                showOfflineViews();
            }
            downloadUpdates.postDelayed(updateDownloads, DOWNLOAD_REFRESH_MS);
        });
    }

    private void showOfflineViews() {
        int destination = navigation.getCheckedRadioButtonId();
        if (destination == R.id.nav_profile) {
            showProfile();
        } else if (destination == R.id.nav_downloads) {
            showDownloads();
        }
    }

    private void showProfile() {
        if (downloadSnapshot != null) {
            profileStorage.setText(getString(R.string.profile_storage,
                    Formatter.formatFileSize(this, downloadSnapshot.bytes())));
        } else {
            profileStorage.setText(snapshotLoaded ? R.string.profile_storage_unavailable
                    : R.string.profile_storage_loading);
        }

        Map<String, ArticleRow> recent = new HashMap<>();
        for (ArticleRow page : savedPages()) {
            ReadingHistory.Entry history = page.history();
            if (history != null && history.openedAt() > page.updatedAt()) {
                page = new ArticleRow(history.slug(), history.title(), history, true, history.openedAt());
            }
            recent.put(page.slug(), page);
        }
        if (readingHistory != null) {
            for (ReadingHistory.Entry entry : readingHistory.values()) {
                if (!entry.read() && !recent.containsKey(entry.slug())) {
                    recent.put(entry.slug(),
                            new ArticleRow(entry.slug(), entry.title(), entry, false, entry.openedAt()));
                }
            }
        }
        List<ArticleRow> rows = new ArrayList<>(recent.values());
        rows.sort(NEWEST_ARTICLE_FIRST);
        profileRows.replace(rows);

        int status = 0;
        if (!snapshotLoaded || !historyLoaded) {
            status = R.string.profile_recent_loading;
        } else if (downloadSnapshot == null || readingHistory == null) {
            status = R.string.profile_recent_unavailable;
        } else if (rows.isEmpty()) {
            status = R.string.profile_recent_empty;
        }
        if (status != 0) {
            profileStatus.setText(status);
        }
        profileStatus.setVisibility(status == 0 ? View.GONE : View.VISIBLE);
    }

    private List<ArticleRow> savedPages() {
        List<ArticleRow> pages = new ArrayList<>();
        if (downloadSnapshot != null) {
            for (Downloads.Item item : downloadSnapshot.items()) {
                ReadingHistory.Entry history = readingHistory == null ? null : readingHistory.get(item.slug());
                pages.add(new ArticleRow(item.slug(), item.title(), history, true, item.updatedAt()));
            }
        }
        return pages;
    }

    private void showDownloads() {
        List<OfflineRow> rows = new ArrayList<>();
        if (downloadSnapshot == null) {
            rows.add(new TextRow(snapshotLoaded ? R.string.downloads_load_failed : R.string.downloads_loading, false));
        } else if (downloadSnapshot.jobs().isEmpty() && downloadSnapshot.items().isEmpty()) {
            rows.add(new TextRow(R.string.downloads_empty, false));
        } else {
            List<Downloads.Job> jobs = new ArrayList<>(downloadSnapshot.jobs());
            jobs.sort(Comparator.comparing((Downloads.Job job) -> !isActive(job))
                    .thenComparing(Comparator.comparingLong(Downloads.Job::updatedAt).reversed())
                    .thenComparingLong(Downloads.Job::id));
            if (!jobs.isEmpty()) {
                rows.add(new TextRow(R.string.downloads_requests, true));
                for (Downloads.Job job : jobs) {
                    rows.add(new JobRow(job));
                }
            }
            rows.add(new TextRow(R.string.downloads_saved_pages, true));
            List<ArticleRow> pages = savedPages();
            pages.sort(NEWEST_ARTICLE_FIRST);
            rows.addAll(pages);
            if (pages.isEmpty()) {
                rows.add(new TextRow(R.string.downloads_no_saved_pages, false));
            }
        }
        downloadRows.replace(rows);
    }

    private static boolean isActive(Downloads.Job job) {
        return job.state() == Downloads.State.QUEUED || job.state() == Downloads.State.RUNNING;
    }

    private void bindJobRow(View row, Downloads.Job job) {
        TextView title = row.findViewById(R.id.download_job_title);
        TextView state = row.findViewById(R.id.download_job_state);
        TextView counts = row.findViewById(R.id.download_job_counts);
        title.setText(job.title());
        int label = switch (job.state()) {
            case QUEUED -> R.string.downloads_queued;
            case RUNNING -> R.string.downloads_running;
            case COMPLETE -> R.string.downloads_complete;
            case PARTIAL -> R.string.downloads_partial;
            case FAILED -> R.string.downloads_failed;
            case CANCELLED -> R.string.downloads_cancelled;
        };
        state.setText(getString(R.string.downloads_job_state, getString(label), job.depth()));
        counts.setText(getString(R.string.downloads_job_counts, job.saved(), job.pending(), job.failed()));
        row.findViewById(R.id.download_job_limited).setVisibility(job.limited() ? View.VISIBLE : View.GONE);

        boolean active = isActive(job);
        ProgressBar progress = row.findViewById(R.id.download_job_progress);
        progress.setVisibility(active ? View.VISIBLE : View.GONE);
        progress.setIndeterminate(job.state() == Downloads.State.RUNNING);
        Button cancel = row.findViewById(R.id.download_job_cancel);
        cancel.setVisibility(active ? View.VISIBLE : View.GONE);
        cancel.setContentDescription(getString(R.string.downloads_cancel_named, job.title()));
        cancel.setOnClickListener(view -> Downloads.cancel(this, job.id()));
        Button delete = row.findViewById(R.id.download_job_delete);
        delete.setContentDescription(getString(R.string.downloads_delete_job_named, job.title()));
        delete.setOnClickListener(view -> new AlertDialog.Builder(this)
                .setTitle(R.string.downloads_delete_job_title)
                .setMessage(getString(R.string.downloads_delete_job_message, job.title()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.downloads_delete,
                        (dialog, which) -> Downloads.deleteJob(this, job.id(), this::downloadDeleted))
                .show());
    }

    private void confirmDeletePage(ArticleRow article) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.downloads_delete_page_title)
                .setMessage(getString(R.string.downloads_delete_page_message, article.title()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.downloads_delete,
                        (dialog, which) -> Downloads.deleteItem(this, article.slug(), this::downloadDeleted))
                .show();
    }

    private void downloadDeleted(boolean success) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (!success) {
            Toast.makeText(this, R.string.downloads_delete_failed, Toast.LENGTH_LONG).show();
        }
        downloadUpdates.removeCallbacks(updateDownloads);
        requestDownloads();
    }

    private void showSettings(Bundle savedState) {
        DownloadSettings current = DownloadSettings.read(this);
        View form = getLayoutInflater().inflate(R.layout.download_settings, null);
        RadioGroup appearance = form.findViewById(R.id.settings_appearance);
        int selected = switch (Appearance.read(this)) {
            case Appearance.LIGHT -> R.id.appearance_light;
            case Appearance.DARK -> R.id.appearance_dark;
            default -> R.id.appearance_system;
        };
        appearance.check(selected);
        EditText depth = settingsField(form, R.id.settings_depth, current.depth(), 0, DownloadSettings.MAX_DEPTH);
        EditText parallelism = settingsField(form, R.id.settings_parallelism, current.parallelism(),
                1, DownloadSettings.MAX_PARALLELISM);
        EditText cooldown = settingsField(form, R.id.settings_cooldown, current.cooldownSeconds(),
                0, DownloadSettings.MAX_COOLDOWN_SECONDS);
        if (savedState != null) {
            depth.setText(savedState.getString(SETTINGS_DEPTH, ""));
            parallelism.setText(savedState.getString(SETTINGS_PARALLELISM, ""));
            cooldown.setText(savedState.getString(SETTINGS_COOLDOWN, ""));
            appearance.check(savedState.getInt(SETTINGS_APPEARANCE, selected));
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.profile_settings)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_save, null)
                .create();
        settingsDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (settingsDialog == dialog) {
                settingsDialog = null;
            }
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            int depthValue = settingValue(depth, 0, DownloadSettings.MAX_DEPTH);
            int parallelismValue = settingValue(parallelism, 1, DownloadSettings.MAX_PARALLELISM);
            int cooldownValue = settingValue(cooldown, 0, DownloadSettings.MAX_COOLDOWN_SECONDS);
            if (depthValue >= 0 && parallelismValue >= 0 && cooldownValue >= 0) {
                new DownloadSettings(depthValue, parallelismValue, cooldownValue).save(this);
                Downloads.resume(this);
                int mode = appearance.getCheckedRadioButtonId() == R.id.appearance_light ? Appearance.LIGHT
                        : appearance.getCheckedRadioButtonId() == R.id.appearance_dark ? Appearance.DARK
                        : Appearance.SYSTEM;
                boolean changed = mode != Appearance.read(this);
                Appearance.save(this, mode);
                dialog.dismiss();
                if (changed) {
                    recreate();
                }
            }
        });
    }

    private EditText settingsField(View form, int id, int value, int min, int max) {
        EditText field = form.findViewById(id);
        field.setText(getString(R.string.settings_number_value, value));
        field.setHint(getString(R.string.settings_number_hint, min, max));
        return field;
    }

    private int settingValue(EditText field, int min, int max) {
        try {
            int value = Integer.parseInt(field.getText().toString().trim());
            if (value >= min && value <= max) {
                field.setError(null);
                return value;
            }
        } catch (NumberFormatException ignored) {
            // Empty input and values outside the integer range also receive the range error.
        }
        field.setError(getString(R.string.settings_number_range, min, max));
        return -1;
    }

    private interface OfflineRow {}

    private record ArticleRow(String slug, String title, ReadingHistory.Entry history,
                              boolean downloaded, long updatedAt) implements OfflineRow {}

    private record JobRow(Downloads.Job job) implements OfflineRow {}

    private record TextRow(int label, boolean heading) implements OfflineRow {}

    private final class OfflineRowsAdapter extends BaseAdapter {
        private List<? extends OfflineRow> displayedRows = List.of();
        private final boolean downloads;

        OfflineRowsAdapter(boolean downloads) {
            this.downloads = downloads;
        }

        void replace(List<? extends OfflineRow> rows) {
            if (!displayedRows.equals(rows)) {
                displayedRows = rows;
                notifyDataSetChanged();
            }
        }

        @Override
        public int getCount() {
            return displayedRows.size();
        }

        @Override
        public OfflineRow getItem(int position) {
            return displayedRows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 4;
        }

        @Override
        public int getItemViewType(int position) {
            OfflineRow row = getItem(position);
            if (row instanceof ArticleRow) {
                return 0;
            }
            if (row instanceof JobRow) {
                return 1;
            }
            return ((TextRow) row).heading() ? 2 : 3;
        }

        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        @Override
        public boolean isEnabled(int position) {
            return !(getItem(position) instanceof TextRow);
        }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            OfflineRow row = getItem(position);
            if (row instanceof ArticleRow article) {
                int layout = downloads ? R.layout.download_saved_row : R.layout.history_row;
                View articleView = recycled == null ? getLayoutInflater().inflate(layout, parent, false) : recycled;
                HistoryActivity.bindArticleRow(articleView, article.title(), article.history(), article.downloaded());
                if (downloads) {
                    articleView.findViewById(R.id.download_saved_article).setOnClickListener(view ->
                            startActivity(ArticleActivity.intent(MainActivity.this, article.slug(), article.title())));
                    Button delete = articleView.findViewById(R.id.download_saved_delete);
                    delete.setContentDescription(getString(R.string.downloads_delete_page_named, article.title()));
                    delete.setOnClickListener(view -> confirmDeletePage(article));
                }
                return articleView;
            }
            if (row instanceof JobRow job) {
                View jobView = recycled == null ? getLayoutInflater().inflate(R.layout.download_job_row, parent, false)
                        : recycled;
                bindJobRow(jobView, job.job());
                return jobView;
            }
            TextRow text = (TextRow) row;
            TextView textView = (TextView) recycled;
            if (textView == null) {
                textView = new TextView(MainActivity.this, null, 0,
                        text.heading() ? R.style.ArchiveLabel : R.style.ArchiveSecondary);
                textView.setAccessibilityHeading(text.heading());
                float density = getResources().getDisplayMetrics().density;
                textView.setPadding(0, Math.round(12 * density), 0, Math.round(8 * density));
            }
            textView.setText(text.label());
            return textView;
        }
    }

    private boolean hasNetwork() {
        return connectivity != null && connectivity.getActiveNetwork() != null;
    }

    private void requestCatalog(boolean refresh) {
        if (!started || isDestroyed()) {
            return;
        }
        if (loading) {
            refreshPending |= refresh && (!refreshing || networkLostDuringLoad);
            return;
        }
        loading = true;
        refreshing = refresh;
        networkLostDuringLoad = false;
        worker.execute(() -> loadCatalog(refresh));
    }

    private void loadCatalog(boolean refresh) {
        try {
            List<WikiRepository.Page> pages = repository.cachedHubs();
            Catalog saved = selectHubs(pages);
            boolean available = hasCatalogPages(pages);
            runOnUiThread(() -> {
                if (!isDestroyed() && !saved.isEmpty()) {
                    hasCatalogData = available;
                    if (available) {
                        catalogEmpty.setVisibility(View.GONE);
                    }
                    showCatalog(saved);
                }
            });
        } catch (IOException exception) {
            Log.w(TAG, "Could not read the saved catalog", exception);
        }

        if (refresh) {
            try {
                List<WikiRepository.Page> pages = repository.refreshHubs();
                Catalog updated = selectHubs(pages);
                if (!updated.isEmpty()) {
                    boolean available = hasCatalogPages(pages);
                    runOnUiThread(() -> finishLoad(updated, available));
                    return;
                }
            } catch (IOException exception) {
                Log.w(TAG, "Could not refresh the catalog", exception);
            }
        }
        runOnUiThread(() -> finishLoad(null, false));
    }

    private static boolean hasCatalogPages(List<WikiRepository.Page> pages) {
        // The all-time ranking is always offered as a placeholder, even when
        // no actual catalog has been downloaded yet.
        return pages.stream().anyMatch(page -> !page.html().isEmpty());
    }

    private void finishLoad(Catalog updated, boolean available) {
        if (isDestroyed()) {
            return;
        }
        if (updated != null) {
            hasCatalogData = available;
            showCatalog(updated);
        }
        catalogEmpty.setVisibility(hasCatalogData ? View.GONE : View.VISIBLE);
        if (!hasCatalogData) {
            catalogEmpty.setText(hasNetwork() ? R.string.catalog_load_failed : R.string.catalog_unavailable);
        }
        loading = false;
        if (refreshPending) {
            refreshPending = false;
            requestCatalog(true);
        }
    }

    private void showCatalog(Catalog catalog) {
        if (catalog.equals(displayed)) {
            return;
        }
        displayed = catalog;
        catalogView.removeAllViews();
        addSection(R.string.catalog_discovery, catalog.discovery());
        addSection(R.string.catalog_series, catalog.series());
        addSection(R.string.catalog_other_hubs, catalog.otherHubs());
    }

    private void addSection(int label, List<HubLink> hubs) {
        if (hubs.isEmpty()) {
            return;
        }
        TextView heading = new TextView(this, null, 0, R.style.ArchiveLabel);
        heading.setText(label);
        heading.setAccessibilityHeading(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = Math.round(24 * getResources().getDisplayMetrics().density);
        catalogView.addView(heading, params);
        for (HubLink hub : hubs) {
            TextView row = (TextView) getLayoutInflater().inflate(
                    R.layout.catalog_row, catalogView, false);
            row.setText(hub.title());
            row.setOnClickListener(view ->
                    startActivity(ArticleActivity.intent(this, hub.slug(), hub.title())));
            catalogView.addView(row);
        }
    }

    private Catalog selectHubs(List<WikiRepository.Page> pages) {
        Map<String, HubLink> links = new HashMap<>();
        List<HubLink> series = new ArrayList<>();
        for (WikiRepository.Page page : pages) {
            Matcher parsedSeries = SERIES.matcher(page.slug());
            int order = 0;
            if (parsedSeries.matches()) {
                String number = parsedSeries.group(1);
                order = number == null ? 1 : Integer.parseInt(number);
            } else if ("lost-scp-series".equals(page.slug())) {
                order = Integer.MAX_VALUE;
            }
            HubLink link = new HubLink(page.slug(), "top-rated-pages".equals(page.slug())
                    ? getString(R.string.catalog_all_time_title) : page.title(), order);
            links.put(page.slug(), link);
            if (order > 0) {
                series.add(link);
            }
        }
        series.sort(Comparator.comparingInt(HubLink::order));
        return new Catalog(selectLinks(links, DISCOVERY), series, selectLinks(links, OTHER_HUBS));
    }

    private static List<HubLink> selectLinks(Map<String, HubLink> links, List<String> slugs) {
        List<HubLink> selected = new ArrayList<>();
        for (String slug : slugs) {
            HubLink link = links.get(slug);
            if (link != null) {
                selected.add(link);
            }
        }
        return selected;
    }

    private record HubLink(String slug, String title, int order) {}

    private record Catalog(List<HubLink> discovery, List<HubLink> series, List<HubLink> otherHubs) {
        boolean isEmpty() {
            return discovery.isEmpty() && series.isEmpty() && otherHubs.isEmpty();
        }
    }
}
