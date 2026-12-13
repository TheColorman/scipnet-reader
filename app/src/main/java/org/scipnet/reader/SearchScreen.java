package org.scipnet.reader;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

/** Search has independent workers so indexing cannot block downloads, profile, or query edits. */
final class SearchScreen {
    private static final int LIMIT = 200;
    private final Activity activity;
    private final WikiSearchStore store;
    private final BooleanSupplier online;
    private final ExecutorService indexWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService queryWorker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final EditText query;
    private final TextView status;
    private final ArrayAdapter<WikiSearch.Entry> rows;
    private final Map<String, ReadingHistory.Entry> history = new HashMap<>();
    private WikiSearchStore.Snapshot snapshot = new WikiSearchStore.Snapshot(List.of(), 0, 0);
    private Future<?> indexTask;
    private Future<?> queryTask;
    private Runnable pendingQuery;
    private int lifecycle;
    private int historyGeneration;
    private int queryGeneration;
    private boolean active;
    private boolean started;
    private boolean closed;
    private boolean loading;
    private boolean filtering;
    private boolean cacheLoaded;
    private boolean lastConnected;
    private boolean refreshPending;

    SearchScreen(Activity activity, BooleanSupplier online) {
        this.activity = activity;
        this.online = online;
        store = new WikiSearchStore(activity);
        query = activity.findViewById(R.id.search_query);
        status = activity.findViewById(R.id.search_status);
        ListView list = activity.findViewById(R.id.search_results);
        rows = new ArrayAdapter<>(activity, R.layout.search_row) {
            @Override
            public View getView(int position, View recycled, ViewGroup parent) {
                View row = recycled == null ? activity.getLayoutInflater().inflate(
                        R.layout.search_row, parent, false) : recycled;
                WikiSearch.Entry entry = getItem(position);
                HistoryActivity.bindArticleRow(row, entry.label(), history.get(entry.slug()), false);
                TextView author = row.findViewById(R.id.search_author);
                author.setText(activity.getString(R.string.search_author, entry.author()));
                author.setVisibility(entry.author().trim().isEmpty() ? View.GONE : View.VISIBLE);
                return row;
            }
        };
        list.setAdapter(rows);
        list.setOnItemClickListener((parent, view, position, id) -> {
            WikiSearch.Entry entry = rows.getItem(position);
            activity.startActivity(ArticleActivity.intent(activity, entry.slug(), entry.label()));
        });
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                filter(true);
            }
            @Override public void afterTextChanged(Editable value) {}
        });
        query.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) {
                return false;
            }
            filter(false);
            hideKeyboard();
            return true;
        });
    }

    void setActive(boolean value) {
        if (closed || active == value) {
            return;
        }
        active = value;
        historyGeneration++;
        cancelQuery();
        if (active) {
            int generation = historyGeneration;
            ReadingHistory.run(activity, ReadingHistory::entries, entries -> {
                if (!active || generation != historyGeneration) {
                    return;
                }
                history.clear();
                if (entries != null) {
                    for (ReadingHistory.Entry entry : entries) {
                        history.put(entry.slug(), entry);
                    }
                }
                rows.notifyDataSetChanged();
            });
            filter(false);
        } else {
            query.clearFocus();
            hideKeyboard();
        }
    }

    void start() {
        if (started || closed) {
            return;
        }
        started = true;
        lastConnected = online.getAsBoolean();
        load();
    }

    void stop() {
        if (!started) {
            return;
        }
        started = false;
        lifecycle++;
        refreshPending = false;
        loading = false;
        if (indexTask != null) {
            indexTask.cancel(true);
            indexTask = null;
        }
        if (active) {
            showStatus();
        }
    }

    void networkChanged() {
        if (!started || closed) {
            return;
        }
        boolean connected = online.getAsBoolean();
        if (connected != lastConnected) {
            lastConnected = connected;
            if (connected) {
                if (loading) {
                    refreshPending = true;
                } else {
                    load();
                }
            } else {
                refreshPending = false;
            }
        }
        if (active) {
            showStatus();
        }
    }

    void close() {
        stop();
        setActive(false);
        closed = true;
        handler.removeCallbacksAndMessages(null);
        indexWorker.shutdownNow();
        queryWorker.shutdownNow();
    }

    private void hideKeyboard() {
        InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
        if (keyboard != null) {
            keyboard.hideSoftInputFromWindow(query.getWindowToken(), 0);
        }
    }

    private void load() {
        if (!started || closed || loading || activity.isDestroyed()) {
            return;
        }
        int generation = ++lifecycle;
        loading = true;
        boolean connected = online.getAsBoolean();
        indexTask = indexWorker.submit(() -> {
            WikiSearchStore.Snapshot saved = store.cached();
            postSnapshot(generation, saved, connected);
            if (connected) {
                try {
                    WikiSearchStore.Snapshot updated = store.refresh(false,
                            partial -> postSnapshot(generation, partial, true));
                    postSnapshot(generation, updated, false);
                } catch (IOException failure) {
                    if (!Thread.currentThread().isInterrupted()) {
                        postSnapshot(generation, new WikiSearchStore.Snapshot(
                                saved.entries(), saved.sources(), 1), false);
                    }
                }
            }
        });
    }

    private void postSnapshot(int generation, WikiSearchStore.Snapshot updated, boolean stillLoading) {
        handler.post(() -> {
            if (!started || closed || generation != lifecycle || activity.isDestroyed()) {
                return;
            }
            snapshot = updated;
            cacheLoaded = true;
            loading = stillLoading;
            if (active) {
                filter(false);
            }
            if (!stillLoading && refreshPending) {
                refreshPending = false;
                if (online.getAsBoolean()) {
                    load();
                }
            }
        });
    }

    private void cancelQuery() {
        queryGeneration++;
        if (pendingQuery != null) {
            handler.removeCallbacks(pendingQuery);
        }
        if (queryTask != null) {
            queryTask.cancel(true);
        }
        filtering = false;
    }

    private void filter(boolean debounce) {
        cancelQuery();
        if (!active) {
            return;
        }
        int generation = queryGeneration;
        String text = query.getText().toString();
        rows.clear();
        filtering = !text.trim().isEmpty();
        showStatus();
        if (!filtering) {
            return;
        }
        List<WikiSearch.Entry> entries = snapshot.entries();
        pendingQuery = () -> queryTask = queryWorker.submit(() -> {
            try {
                List<WikiSearch.Entry> found = WikiSearch.find(entries, text, LIMIT);
                handler.post(() -> {
                    if (!active || generation != queryGeneration || activity.isDestroyed()) {
                        return;
                    }
                    filtering = false;
                    rows.setNotifyOnChange(false);
                    rows.clear();
                    rows.addAll(found);
                    rows.notifyDataSetChanged();
                    showStatus();
                });
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            }
        });
        handler.postDelayed(pendingQuery, debounce ? 250 : 0);
    }

    private void showStatus() {
        int message;
        if (snapshot.sources() == 0) {
            message = !cacheLoaded ? 0
                    : !online.getAsBoolean() ? R.string.search_offline_empty
                    : !loading && snapshot.failures() > 0 ? R.string.search_error : 0;
        } else if (query.getText().toString().trim().isEmpty()) {
            message = R.string.search_hint_detail;
        } else if (filtering) {
            message = 0;
        } else {
            message = rows.isEmpty() ? R.string.search_no_results : R.string.search_results_count;
        }
        status.setVisibility(message == 0 ? View.GONE : View.VISIBLE);
        if (message != 0) {
            status.setText(activity.getString(message, rows.getCount(), LIMIT));
        }
    }
}
