package org.scipnet.reader;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toolbar;

public final class HistoryActivity extends Activity {
    private ArrayAdapter<ReadingHistory.Entry> entries;
    private TextView status;
    private int loadGeneration;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.history);
        ScreenInsets.applyTo(findViewById(R.id.screen));
        Toolbar toolbar = findViewById(R.id.history_toolbar);
        toolbar.setNavigationOnClickListener(view -> finish());
        status = findViewById(R.id.history_status);
        ListView list = findViewById(R.id.history_list);
        entries = new ArrayAdapter<>(this, R.layout.history_row) {
            @Override
            public View getView(int position, View recycled, ViewGroup parent) {
                View row = recycled != null ? recycled
                        : getLayoutInflater().inflate(R.layout.history_row, parent, false);
                ReadingHistory.Entry entry = getItem(position);
                bindArticleRow(row, entry.title(), entry, false);
                return row;
            }
        };
        list.setAdapter(entries);
        list.setEmptyView(status);
        list.setOnItemClickListener((parent, view, position, id) -> {
            ReadingHistory.Entry entry = entries.getItem(position);
            startActivity(ArticleActivity.intent(this, entry.slug(), entry.title()));
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        int generation = ++loadGeneration;
        ReadingHistory.run(this, ReadingHistory::entries, history -> {
            if (generation != loadGeneration || isFinishing()) {
                return;
            }
            status.setText(history == null ? R.string.history_unavailable : R.string.history_empty);
            entries.setNotifyOnChange(false);
            entries.clear();
            if (history != null) {
                entries.addAll(history);
            }
            entries.notifyDataSetChanged();
        });
    }

    @Override
    protected void onStop() {
        loadGeneration++;
        super.onStop();
    }

    static void bindArticleRow(View row, String title, ReadingHistory.Entry history, boolean downloaded) {
        ((TextView) row.findViewById(R.id.history_title)).setText(title);
        TextView state = row.findViewById(R.id.history_state);
        state.setVisibility(history == null ? View.GONE : View.VISIBLE);
        if (history != null) {
            state.setText(history.read() ? R.string.history_read : R.string.history_reading);
            state.setTextColor(row.getContext().getColor(history.read() ? R.color.read_text : R.color.reading_text));
            state.setBackgroundResource(history.read() ? R.drawable.read_chip : R.drawable.reading_chip);
        }
        row.findViewById(R.id.history_downloaded).setVisibility(downloaded ? View.VISIBLE : View.GONE);
    }
}
