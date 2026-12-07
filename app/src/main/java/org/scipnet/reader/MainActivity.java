package org.scipnet.reader;

import android.app.Activity;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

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
    private Catalog displayed = new Catalog(List.of(), List.of(), List.of());
    private boolean started;
    private boolean loading;
    private boolean refreshing;
    private boolean refreshPending;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.archive);
        ScreenInsets.applyTo(findViewById(R.id.screen));

        repository = new WikiRepository(this);
        connectivity = getSystemService(ConnectivityManager.class);
        catalogView = findViewById(R.id.catalog);
        statusView = findViewById(R.id.catalog_status);
        refreshButton = findViewById(R.id.refresh_catalog);
        refreshButton.setOnClickListener(view -> requestCatalog(hasNetwork()));

        LinearLayout demo = findViewById(R.id.demo_articles);
        for (Article article : Article.values()) {
            addCard(demo, getText(article.title), getText(article.number), getText(article.summary),
                    () -> startActivity(ArticleActivity.intent(this, article)));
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
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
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
            addCard(catalogView, hub.title(), null, null,
                    () -> startActivity(ArticleActivity.intent(this, hub.slug(), hub.title())));
        }
    }

    private void addCard(LinearLayout list, CharSequence title, CharSequence number,
                         CharSequence summary, Runnable open) {
        View card = getLayoutInflater().inflate(R.layout.article_card, list, false);
        ((TextView) card.findViewById(R.id.article_title)).setText(title);
        setOptionalText(card.findViewById(R.id.article_number), number);
        setOptionalText(card.findViewById(R.id.article_summary), summary);
        card.setOnClickListener(view -> open.run());
        list.addView(card);
    }

    private static void setOptionalText(TextView view, CharSequence text) {
        view.setText(text);
        view.setVisibility(text == null ? View.GONE : View.VISIBLE);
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
