package org.scipnet.reader;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

/** App-private, offline reading history. All database work runs on the same worker. */
final class ReadingHistory extends SQLiteOpenHelper {
    record Entry(String slug, String title, boolean read, long openedAt) {}

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static ReadingHistory instance;

    private ReadingHistory(Context context) {
        super(context, new File(context.getNoBackupFilesDir(), "reading-history.db").getPath(), null, 1);
    }

    static <T> void run(Context context, Function<ReadingHistory, T> work, Consumer<T> result) {
        Context application = context.getApplicationContext();
        WORKER.execute(() -> {
            if (instance == null) {
                instance = new ReadingHistory(application);
            }
            T value;
            try {
                value = work.apply(instance);
            } catch (SQLiteException exception) {
                Log.w("ScipnetHistory", "Could not access reading history", exception);
                value = null;
            }
            T answer = value;
            application.getMainExecutor().execute(() -> result.accept(answer));
        });
    }

    @Override
    public void onCreate(SQLiteDatabase database) {
        database.execSQL("""
                CREATE TABLE history (
                    slug TEXT PRIMARY KEY NOT NULL,
                    title TEXT NOT NULL,
                    opened_at INTEGER NOT NULL,
                    completed INTEGER NOT NULL
                )
                """);
    }

    @Override
    public void onUpgrade(SQLiteDatabase database, int previous, int current) {
        throw new IllegalStateException("No migration from reading history version " + previous);
    }

    /** Reopening refreshes recency but can never undo completion. */
    boolean record(String slug, String title, long openedAt, boolean read) {
        SQLiteDatabase database = getWritableDatabase();
        database.execSQL("""
                INSERT INTO history (slug, title, opened_at, completed) VALUES (?, ?, ?, ?)
                ON CONFLICT(slug) DO UPDATE SET
                    title = CASE WHEN excluded.opened_at >= opened_at THEN excluded.title ELSE title END,
                    opened_at = MAX(opened_at, excluded.opened_at),
                    completed = MAX(completed, excluded.completed)
                """, new Object[]{slug, title, openedAt, read ? 1 : 0});
        try (Cursor cursor = database.rawQuery(
                "SELECT completed FROM history WHERE slug = ?", new String[]{slug})) {
            return cursor.moveToFirst() && cursor.getInt(0) != 0;
        }
    }

    List<Entry> entries() {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT slug, title, completed, opened_at FROM history ORDER BY opened_at DESC, slug", null)) {
            List<Entry> entries = new ArrayList<>();
            while (cursor.moveToNext()) {
                entries.add(new Entry(cursor.getString(0), cursor.getString(1),
                        cursor.getInt(2) != 0, cursor.getLong(3)));
            }
            return entries;
        }
    }
}
