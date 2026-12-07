package org.scipnet.reader;

import android.app.Activity;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MainActivity extends Activity {
    private static final String TAG = "ScipnetCatalog";
    private static final String DESTINATION = "destination";
    private static final Pattern SERIES = Pattern.compile("scp-series(?:-([0-9]{1,3}))?");
    private static final List<String> DISCOVERY = List.of(
            "top-rated-pages-this-month", "top-rated-pages", "foundation-tales");
    private static final List<String> OTHER_HUBS = List.of(
            "series-archive", "curated-tale-series", "canon-hub", "universe-hub", "goi-formats");

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ConnectivityManager.NetworkCallback onNetwork =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    runOnUiThread(() -> requestCatalog(true));
                }
            };
    private WikiRepository repository;
    private ConnectivityManager connectivity;
    private LinearLayout catalogView;
    private TextView statusView;
    private Button refreshButton;
    private RadioGroup navigation;
    private OnBackInvokedCallback homeOnBack;
    private Catalog displayed = new Catalog(List.of(), List.of(), List.of());
    private boolean started;
    private boolean loading;
    private boolean refreshing;
    private boolean refreshPending;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main);
        ScreenInsets.applyTo(findViewById(R.id.screen));
        navigation = findViewById(R.id.bottom_navigation);
        navigation.setOnCheckedChangeListener((group, destination) -> showDestination(destination));
        navigation.check(savedInstanceState == null ? R.id.nav_home
                : savedInstanceState.getInt(DESTINATION, R.id.nav_home));

        repository = new WikiRepository(this);
        connectivity = getSystemService(ConnectivityManager.class);
        catalogView = findViewById(R.id.catalog);
        statusView = findViewById(R.id.catalog_status);
        refreshButton = findViewById(R.id.refresh_catalog);
        refreshButton.setOnClickListener(view -> requestCatalog(hasNetwork()));

        LinearLayout demo = findViewById(R.id.demo_articles);
        for (Article article : Article.values()) {
            addDemoCard(demo, article);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        if (connectivity != null) {
            connectivity.registerDefaultNetworkCallback(onNetwork);
        }
        requestCatalog(hasNetwork());
    }

    @Override
    protected void onStop() {
        started = false;
        if (connectivity != null) {
            connectivity.unregisterNetworkCallback(onNetwork);
        }
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt(DESTINATION, navigation.getCheckedRadioButtonId());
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
        setTitle(title);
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

    private boolean hasNetwork() {
        return connectivity != null && connectivity.getActiveNetwork() != null;
    }

    private void requestCatalog(boolean refresh) {
        if (!started || isDestroyed()) {
            return;
        }
        if (loading) {
            refreshPending |= refresh && !refreshing;
            return;
        }
        loading = true;
        refreshing = refresh;
        refreshButton.setEnabled(false);
        if (refresh) {
            statusView.setText(R.string.catalog_refreshing);
        }
        worker.execute(() -> loadCatalog(refresh));
    }

    private void loadCatalog(boolean refresh) {
        try {
            Catalog saved = selectHubs(repository.cachedHubs());
            runOnUiThread(() -> {
                if (!isDestroyed() && !saved.isEmpty()) {
                    showCatalog(saved);
                }
            });
        } catch (IOException exception) {
            Log.w(TAG, "Could not read the saved catalog", exception);
        }

        if (refresh) {
            try {
                Catalog updated = selectHubs(repository.refreshHubs());
                if (!updated.isEmpty()) {
                    runOnUiThread(() -> finishLoad(updated));
                    return;
                }
            } catch (IOException exception) {
                Log.w(TAG, "Could not refresh the catalog", exception);
            }
        }
        runOnUiThread(() -> finishLoad(null));
    }

    private void finishLoad(Catalog updated) {
        if (isDestroyed()) {
            return;
        }
        if (updated != null) {
            showCatalog(updated);
        }
        statusView.setText(updated != null ? R.string.catalog_available
                : displayed.isEmpty() ? R.string.catalog_unavailable : R.string.catalog_saved);
        loading = false;
        refreshButton.setEnabled(true);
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

    private void addDemoCard(LinearLayout list, Article article) {
        View card = getLayoutInflater().inflate(R.layout.article_card, list, false);
        ((TextView) card.findViewById(R.id.article_title)).setText(article.title);
        ((TextView) card.findViewById(R.id.article_number)).setText(article.number);
        ((TextView) card.findViewById(R.id.article_summary)).setText(article.summary);
        card.setOnClickListener(view -> startActivity(ArticleActivity.intent(this, article)));
        list.addView(card);
    }

    private static Catalog selectHubs(List<WikiRepository.Page> pages) {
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
            HubLink link = new HubLink(page.slug(), page.title(), order);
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
