package org.scipnet.reader;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.sqlite.SQLiteDatabase;
import android.test.AndroidTestCase;

import java.io.File;
import java.util.List;
import java.util.Set;

/** Database lifecycle tests; use an isolated no-backup directory for every test. */
public class DownloadQueueOwnershipTest extends AndroidTestCase {
    private DownloadQueue queue;
    private File directory;

    @Override protected void setUp() throws Exception {
        super.setUp();
        directory = new File(getContext().getCacheDir(), "queue-test-" + System.nanoTime());
        assertTrue(directory.mkdirs());
        Context isolated = new ContextWrapper(getContext()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getNoBackupFilesDir() { return directory; }
        };
        queue = new DownloadQueue(isolated);
    }

    @Override protected void tearDown() throws Exception {
        queue.close();
        for (File file : directory.listFiles()) file.delete();
        directory.delete();
        super.tearDown();
    }

    private DownloadQueue.Task claim(String slug, int depth) {
        assertTrue(queue.enqueue(slug, slug, depth, 8));
        DownloadQueue.Task task = queue.claim(Set.of());
        assertNotNull(task);
        queue.recordPreexisting(task, false);
        return task;
    }

    private DownloadQueue.Saved saved(String slug) {
        return new DownloadQueue.Saved(slug, slug, 12);
    }

    private void finish(DownloadQueue.Task task) {
        queue.finish(task, saved(task.slug()), List.of(), true, false, false);
    }

    public void testSharedPageAndExplicitDeletionThenRedownload() {
        DownloadQueue.Task first = claim("page", 0);
        finish(first);
        DownloadQueue.Task second = claim("page", 0);
        finish(second);
        queue.beginDeleteJob(first.jobId());
        queue.prepareDeleteJob(first.jobId());
        assertTrue(queue.deletingItems().isEmpty());
        assertTrue(queue.deleteJob(first.jobId()));
        queue.beginDeleteItem("page");
        assertTrue(queue.finishDeleteItem("page"));
        queue.beginDeleteJob(second.jobId());
        queue.prepareDeleteJob(second.jobId());
        assertTrue(queue.deletingItems().isEmpty());
        assertTrue(queue.deleteJob(second.jobId()));

        DownloadQueue.Task third = claim("page", 0);
        finish(third);
        queue.beginDeleteJob(third.jobId());
        queue.prepareDeleteJob(third.jobId());
        assertEquals(List.of("page"), queue.deletingItems());
        assertFalse(queue.deleteJob(third.jobId()));
        queue.finishDeleteItem("page");
        assertTrue(queue.deleteJob(third.jobId()));
    }

    public void testWorkerFinishingAfterDeletionAndCompetingOwner() {
        DownloadQueue.Task first = claim("page", 0);
        finish(first);
        DownloadQueue.Task other = claim("page", 0);
        queue.beginDeleteJob(first.jobId());
        queue.prepareDeleteJob(first.jobId());
        assertEquals(List.of("page"), queue.deletingItems());
        finish(other);
        assertTrue(queue.cancelAutomaticDeletionIfOwned("page"));
        assertTrue(queue.deleteJob(first.jobId()));
        queue.beginDeleteJob(other.jobId());
        queue.prepareDeleteJob(other.jobId());
        assertEquals(List.of("page"), queue.deletingItems());
    }

    public void testCancelledRetryAndInterruptedDeletionRecovery() {
        DownloadQueue.Task cancelled = claim("cancelled", 0);
        queue.beginDeleteJob(cancelled.jobId());
        queue.finish(cancelled, saved("cancelled"), List.of(), false, false, false);
        queue.prepareDeleteJob(cancelled.jobId());
        assertEquals(List.of("cancelled"), queue.deletingItems());
        queue.finishDeleteItem("cancelled");
        assertTrue(queue.deleteJob(cancelled.jobId()));

        DownloadQueue.Task paused = claim("paused", 0);
        queue.retry(paused, saved("paused"));
        queue.beginDeleteJob(paused.jobId());
        queue.prepareDeleteJob(paused.jobId());
        assertEquals(List.of("paused"), queue.deletingItems());
        queue.finishDeleteItem("paused");
        assertTrue(queue.deleteJob(paused.jobId()));

        DownloadQueue.Task interrupted = claim("interrupted", 0);
        queue.beginDeleteJob(interrupted.jobId());
        queue.recover(List.of(saved("interrupted")), List.of());
        assertEquals(List.of(interrupted.jobId()), queue.deletingJobIds());
        queue.prepareDeleteJob(interrupted.jobId());
        assertEquals(List.of("interrupted"), queue.deletingItems());
        assertFalse(queue.deleteJob(interrupted.jobId()));
        queue.finishDeleteItem("interrupted");
        assertTrue(queue.deleteJob(interrupted.jobId()));
    }

    public void testLegacyItemRemainsIndependent() {
        SQLiteDatabase db = queue.getWritableDatabase();
        db.execSQL("INSERT INTO items (slug, title, bytes, updated_at) VALUES ('old', 'old', 1, 0)");
        DownloadQueue.Task task = claim("old", 0);
        finish(task);
        queue.beginDeleteJob(task.jobId());
        queue.prepareDeleteJob(task.jobId());
        assertTrue(queue.deletingItems().isEmpty());
        assertTrue(queue.deleteJob(task.jobId()));
        assertEquals(1, queue.snapshot(0).items().size());
    }

    public void testVersionThreeMigrationPreservesLegacyItems() {
        SQLiteDatabase legacy = SQLiteDatabase.openOrCreateDatabase(new File(directory, "downloads.db"), null);
        legacy.execSQL("CREATE TABLE items (slug TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL, bytes INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
        legacy.execSQL("CREATE TABLE jobs (id INTEGER PRIMARY KEY, slug TEXT NOT NULL, title TEXT NOT NULL, depth INTEGER NOT NULL, state TEXT NOT NULL, saved INTEGER NOT NULL DEFAULT 0, failed INTEGER NOT NULL DEFAULT 0, pending INTEGER NOT NULL DEFAULT 1, limited INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
        legacy.execSQL("CREATE TABLE tasks (job_id INTEGER NOT NULL REFERENCES jobs (id), slug TEXT NOT NULL, distance INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'QUEUED', PRIMARY KEY (job_id, slug))");
        legacy.execSQL("CREATE TABLE deleting_jobs (job_id INTEGER PRIMARY KEY REFERENCES jobs (id) ON DELETE CASCADE)");
        legacy.execSQL("CREATE TABLE deleting_items (slug TEXT PRIMARY KEY NOT NULL)");
        legacy.execSQL("CREATE TABLE job_sequence (last_id INTEGER NOT NULL)");
        legacy.execSQL("INSERT INTO job_sequence VALUES (100)");
        legacy.execSQL("INSERT INTO items VALUES ('old', 'old', 1, 0)");
        legacy.setVersion(3);
        legacy.close();
        DownloadQueue.Task task = claim("old", 0);
        finish(task);
        queue.beginDeleteJob(task.jobId());
        queue.prepareDeleteJob(task.jobId());
        assertTrue(queue.deletingItems().isEmpty());
        assertTrue(queue.deleteJob(task.jobId()));
        assertEquals(1, queue.snapshot(0).items().size());
    }

    public void testOrphanFileRemainsIndependentOnFinishAndRetry() {
        assertTrue(queue.enqueue("orphan", "orphan", 0, 8));
        DownloadQueue.Task task = queue.claim(Set.of());
        queue.recordPreexisting(task, true);
        queue.retry(task, saved("orphan"));
        task = queue.claim(Set.of());
        // A retry must not replace the first observation.
        queue.recordPreexisting(task, false);
        finish(task);
        queue.beginDeleteJob(task.jobId());
        queue.prepareDeleteJob(task.jobId());
        assertTrue(queue.deletingItems().isEmpty());
        assertTrue(queue.deleteJob(task.jobId()));
        assertEquals(1, queue.snapshot(0).items().size());
    }

    public void testRecoveryPreservesUnknownAndUnreadablePreexistingFiles() {
        assertTrue(queue.enqueue("unknown", "unknown", 0, 8));
        DownloadQueue.Task unknown = queue.claim(Set.of());
        // Crash before recording the pre-write inspection.
        queue.beginDeleteJob(unknown.jobId());
        queue.recover(List.of(saved("unknown")), List.of());
        queue.prepareDeleteJob(unknown.jobId());
        assertTrue(queue.deletingItems().isEmpty());
        assertTrue(queue.deleteJob(unknown.jobId()));

        assertTrue(queue.enqueue("unreadable", "unreadable", 0, 8));
        DownloadQueue.Task unreadable = queue.claim(Set.of());
        queue.recordPreexisting(unreadable, true);
        queue.beginDeleteJob(unreadable.jobId());
        queue.recover(List.of(), List.of("unreadable"));
        queue.prepareDeleteJob(unreadable.jobId());
        assertTrue(queue.deletingItems().isEmpty());
        assertTrue(queue.deleteJob(unreadable.jobId()));
        assertEquals(2, queue.snapshot(0).items().size());
    }

    public void testFreshInterruptedFileIsStillOwned() {
        DownloadQueue.Task task = claim("fresh", 0);
        queue.beginDeleteJob(task.jobId());
        queue.recover(List.of(), List.of("fresh"));
        queue.prepareDeleteJob(task.jobId());
        assertEquals(List.of("fresh"), queue.deletingItems());
    }
}
