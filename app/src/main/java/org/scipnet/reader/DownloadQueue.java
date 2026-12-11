package org.scipnet.reader;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** Persistent download jobs and saved article metadata. Accessed by the download coordinator. */
final class DownloadQueue extends SQLiteOpenHelper {
    record Task(long jobId, String slug, int distance, int maxDepth) {}
    record Saved(String slug, String title, long bytes) {}

    private record Progress(Downloads.State state, int saved, int failed, int pending, boolean limited,
                            boolean claimed) {}

    DownloadQueue(Context context) {
        super(context.getApplicationContext(),
                new File(context.getApplicationContext().getNoBackupFilesDir(), "downloads.db").getPath(),
                null, 1);
    }

    @Override
    public void onConfigure(SQLiteDatabase database) {
        database.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase database) {
        database.execSQL("""
                CREATE TABLE jobs (
                    id INTEGER PRIMARY KEY,
                    slug TEXT NOT NULL,
                    title TEXT NOT NULL,
                    depth INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    saved INTEGER NOT NULL DEFAULT 0,
                    failed INTEGER NOT NULL DEFAULT 0,
                    pending INTEGER NOT NULL DEFAULT 1,
                    limited INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )
                """);
        database.execSQL("""
                CREATE UNIQUE INDEX jobs_active ON jobs (slug, depth)
                WHERE state IN ('QUEUED', 'RUNNING')
                """);
        database.execSQL("""
                CREATE INDEX jobs_history ON jobs (updated_at DESC, id DESC)
                WHERE state NOT IN ('QUEUED', 'RUNNING')
                """);
        database.execSQL("""
                CREATE TABLE tasks (
                    job_id INTEGER NOT NULL REFERENCES jobs (id),
                    slug TEXT NOT NULL,
                    distance INTEGER NOT NULL,
                    state TEXT NOT NULL DEFAULT 'QUEUED',
                    PRIMARY KEY (job_id, slug)
                )
                """);
        database.execSQL("""
                CREATE INDEX tasks_outstanding ON tasks (job_id, distance)
                WHERE state IN ('QUEUED', 'RUNNING')
                """);
        database.execSQL("""
                CREATE INDEX tasks_queued ON tasks (job_id, distance) WHERE state = 'QUEUED'
                """);
        database.execSQL("""
                CREATE TABLE items (
                    slug TEXT PRIMARY KEY NOT NULL,
                    title TEXT NOT NULL,
                    bytes INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
                """);
    }

    @Override
    public void onUpgrade(SQLiteDatabase database, int previous, int current) {
        throw new IllegalStateException("No migration from download queue version " + previous);
    }

    void recover() {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            database.execSQL("UPDATE tasks SET state = 'QUEUED' WHERE state = 'RUNNING'");
            database.execSQL("UPDATE jobs SET state = 'QUEUED', updated_at = ? WHERE state = 'RUNNING'",
                    new Object[]{System.currentTimeMillis()});
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    boolean enqueue(String slug, String title, int depth, int maxActiveJobs) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            try (Cursor cursor = database.rawQuery("""
                    SELECT COUNT(*), COUNT(CASE WHEN slug = ? AND depth = ? THEN 1 END)
                    FROM jobs WHERE state IN ('QUEUED', 'RUNNING')
                    """, new String[]{slug, Integer.toString(depth)})) {
                if (cursor.moveToFirst() && (cursor.getInt(0) >= maxActiveJobs || cursor.getInt(1) > 0)) {
                    return false;
                }
            }

            ContentValues values = new ContentValues();
            values.put("slug", slug);
            values.put("title", title);
            values.put("depth", depth);
            values.put("state", "QUEUED");
            values.put("updated_at", System.currentTimeMillis());
            long jobId = database.insertOrThrow("jobs", null, values);
            addTask(database, jobId, slug, 0);
            database.setTransactionSuccessful();
            return true;
        } finally {
            database.endTransaction();
        }
    }

    Task claim(Set<String> busySlugs) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            Task task = nextTask(database, busySlugs);
            if (task == null) {
                return null;
            }
            database.execSQL("UPDATE tasks SET state = 'RUNNING' WHERE job_id = ? AND slug = ?",
                    new Object[]{task.jobId(), task.slug()});
            database.execSQL("UPDATE jobs SET state = 'RUNNING', updated_at = ? WHERE id = ?",
                    new Object[]{System.currentTimeMillis(), task.jobId()});
            database.setTransactionSuccessful();
            return task;
        } finally {
            database.endTransaction();
        }
    }

    private static Task nextTask(SQLiteDatabase database, Set<String> busySlugs) {
        // A running or busy page in an earlier layer blocks only its own job.
        try (Cursor cursor = database.rawQuery("""
                SELECT task.job_id, task.slug, task.distance, jobs.depth
                FROM tasks AS task JOIN jobs ON jobs.id = task.job_id
                WHERE task.state = 'QUEUED' AND NOT EXISTS (
                    SELECT 1 FROM tasks AS earlier
                    WHERE earlier.job_id = task.job_id AND earlier.distance < task.distance
                        AND earlier.state IN ('QUEUED', 'RUNNING')
                )
                ORDER BY task.job_id, task.distance, task.rowid
                """, null)) {
            while (cursor.moveToNext()) {
                String slug = cursor.getString(1);
                if (!busySlugs.contains(slug)) {
                    return new Task(cursor.getLong(0), slug, cursor.getInt(2), cursor.getInt(3));
                }
            }
        }
        return null;
    }

    void finish(Task task, Saved saved, List<String> links, boolean assetsComplete, boolean storageFull, boolean skipped) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            Progress progress = readProgress(database, task);
            if (progress == null || (!progress.claimed() && progress.state() != Downloads.State.CANCELLED)) {
                return;
            }
            long now = System.currentTimeMillis();
            if (saved != null) {
                saveItem(database, saved, now);
            }
            // A completed worker can still contribute its saved article after cancellation.
            if (progress.state() != Downloads.State.CANCELLED) {
                finishTask(database, task, progress, saved, links, assetsComplete, storageFull, skipped, now);
            }
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    private static void saveItem(SQLiteDatabase database, Saved saved, long updatedAt) {
        database.execSQL("INSERT OR REPLACE INTO items (slug, title, bytes, updated_at) VALUES (?, ?, ?, ?)",
                new Object[]{saved.slug(), saved.title(), saved.bytes(), updatedAt});
    }

    private static Progress readProgress(SQLiteDatabase database, Task task) {
        try (Cursor cursor = database.rawQuery("""
                SELECT state, saved, failed, pending, limited, EXISTS (
                    SELECT 1 FROM tasks WHERE job_id = jobs.id AND slug = ? AND state = 'RUNNING'
                )
                FROM jobs WHERE id = ?
                """, new String[]{task.slug(), Long.toString(task.jobId())})) {
            if (!cursor.moveToFirst()) {
                return null;
            }
            return new Progress(Downloads.State.valueOf(cursor.getString(0)), cursor.getInt(1), cursor.getInt(2),
                    cursor.getInt(3), cursor.getInt(4) != 0, cursor.getInt(5) != 0);
        }
    }

    private static void finishTask(SQLiteDatabase database, Task task, Progress progress, Saved saved,
                                   List<String> links, boolean assetsComplete, boolean storageFull,
                                   boolean skipped, long now) {
        database.execSQL("UPDATE tasks SET state = 'DONE' WHERE job_id = ? AND slug = ?",
                new Object[]{task.jobId(), task.slug()});

        int pending = progress.pending() - 1;
        boolean limited = progress.limited() || storageFull;
        if (storageFull) {
            pending -= database.delete("tasks", "job_id = ? AND state = 'QUEUED'",
                    new String[]{Long.toString(task.jobId())});
        } else if (!limited && saved != null && task.distance() < task.maxDepth() && !links.isEmpty()) {
            pending += enqueueLinks(database, task, links);
        }

        int savedCount = progress.saved() + (saved == null ? 0 : 1);
        // A saved article with missing assets counts as both saved and incomplete.
        int failedCount = progress.failed() + (!skipped && (saved == null || !assetsComplete) ? 1 : 0);
        Downloads.State state = Downloads.State.RUNNING;
        if (pending == 0) {
            if (savedCount == 0) {
                state = Downloads.State.FAILED;
            } else if (failedCount > 0 || limited) {
                state = Downloads.State.PARTIAL;
            } else {
                state = Downloads.State.COMPLETE;
            }
            clearTasks(database, task.jobId());
        }
        database.execSQL("""
                UPDATE jobs SET saved = ?, failed = ?, pending = ?, limited = ?, state = ?, updated_at = ?
                WHERE id = ?
                """, new Object[]{savedCount, failedCount, pending, limited ? 1 : 0, state.name(), now, task.jobId()});
    }

    private static int enqueueLinks(SQLiteDatabase database, Task task, List<String> links) {
        int added = 0;
        try (SQLiteStatement insert = database.compileStatement(
                "INSERT OR IGNORE INTO tasks (job_id, slug, distance) VALUES (?, ?, ?)")) {
            insert.bindLong(1, task.jobId());
            insert.bindLong(3, task.distance() + 1);
            for (String slug : links) {
                insert.bindString(2, slug);
                if (insert.executeInsert() != -1) {
                    added++;
                }
            }
        }
        return added;
    }

    private static void addTask(SQLiteDatabase database, long jobId, String slug, int distance) {
        database.execSQL("INSERT INTO tasks (job_id, slug, distance) VALUES (?, ?, ?)",
                new Object[]{jobId, slug, distance});
    }

    private static void clearTasks(SQLiteDatabase database, long jobId) {
        database.execSQL("DELETE FROM tasks WHERE job_id = ?", new Object[]{jobId});
    }

    void retry(Task task, Saved saved) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            long now = System.currentTimeMillis();
            if (saved != null) {
                // The text is already safe even if the remaining assets are paused.
                saveItem(database, saved, now);
            }
            ContentValues values = new ContentValues();
            values.put("state", "QUEUED");
            if (database.update("tasks", values, "job_id = ? AND slug = ? AND state = 'RUNNING'",
                    new String[]{Long.toString(task.jobId()), task.slug()}) > 0) {
                database.execSQL("""
                        UPDATE jobs SET updated_at = ?, state = CASE WHEN EXISTS (
                            SELECT 1 FROM tasks WHERE job_id = jobs.id AND state = 'RUNNING'
                        ) THEN 'RUNNING' ELSE 'QUEUED' END
                        WHERE id = ?
                        """, new Object[]{now, task.jobId()});
            }
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    void cancel(long jobId) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            ContentValues values = new ContentValues();
            values.put("state", "CANCELLED");
            values.put("pending", 0);
            values.put("updated_at", System.currentTimeMillis());
            if (database.update("jobs", values, "id = ? AND state IN ('QUEUED', 'RUNNING')",
                    new String[]{Long.toString(jobId)}) > 0) {
                clearTasks(database, jobId);
            }
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    boolean hasWork() {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT 1 FROM jobs WHERE state IN ('QUEUED', 'RUNNING') LIMIT 1", null)) {
            return cursor.moveToFirst();
        }
    }

    Downloads.Snapshot snapshot(long storedBytes) {
        SQLiteDatabase database = getReadableDatabase();
        List<Downloads.Item> items = new ArrayList<>();
        try (Cursor cursor = database.rawQuery(
                "SELECT slug, title, updated_at, bytes FROM items ORDER BY updated_at DESC, slug", null)) {
            while (cursor.moveToNext()) {
                long itemBytes = cursor.getLong(3);
                items.add(new Downloads.Item(cursor.getString(0), cursor.getString(1), cursor.getLong(2), itemBytes));
            }
        }
        List<Downloads.Job> jobs = new ArrayList<>();
        try (Cursor cursor = database.rawQuery("""
                WITH recent_history AS (
                    SELECT * FROM jobs WHERE state NOT IN ('QUEUED', 'RUNNING')
                    ORDER BY updated_at DESC, id DESC LIMIT 30
                )
                SELECT id, slug, title, depth, state, saved, failed, pending, limited, updated_at
                FROM (
                    SELECT * FROM jobs WHERE state IN ('QUEUED', 'RUNNING')
                    UNION ALL SELECT * FROM recent_history
                )
                ORDER BY updated_at DESC, id DESC
                """, null)) {
            while (cursor.moveToNext()) {
                jobs.add(new Downloads.Job(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                        cursor.getInt(3), Downloads.State.valueOf(cursor.getString(4)), cursor.getInt(5),
                        cursor.getInt(6), cursor.getInt(7), cursor.getInt(8) != 0, cursor.getLong(9)));
            }
        }
        return new Downloads.Snapshot(Collections.unmodifiableList(items), Collections.unmodifiableList(jobs), storedBytes);
    }
}
