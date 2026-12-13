package org.scipnet.reader;

import android.test.AndroidTestCase;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Source migration tests use real Android JSON readers but no network. */
public class WikiRepositorySourceTest extends AndroidTestCase {
    public void testSavedApiCopyUpgradesAndSurvivesReopening() throws Exception {
        Path dir = Files.createTempDirectory(getContext().getCacheDir().toPath(), "source-upgrade");
        seed(dir, "downloads", "example");
        AtomicInteger calls = new AtomicInteger();
        WikiRepository repository = new WikiRepository(dir, slug -> {
            calls.incrementAndGet();
            return new WikiPageFallback.Article("Canonical", "Author", "<div>complete</div>", false);
        });

        assertTrue(repository.cachedPage("example").hasIncompleteSnapshot());
        assertEquals("<div>complete</div>", repository.fetchPage("example").html());
        assertTrue(repository.cachedPage("example").original());
        Files.delete(dir.resolve("articles/example.json"));
        assertTrue(repository.cachedPage("example").original());
        assertEquals("Canonical", repository.savedDownload("example").title());
        assertEquals(1, calls.get());
    }

    public void testFailedUpgradeKeepsDownloadAndBacksOff() throws Exception {
        Path dir = Files.createTempDirectory(getContext().getCacheDir().toPath(), "source-offline");
        seed(dir, "downloads", "example");
        Path file = dir.resolve("downloads/example.json");
        String old = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        AtomicInteger calls = new AtomicInteger();
        WikiRepository repository = new WikiRepository(dir, slug -> {
            calls.incrementAndGet();
            throw new IOException("offline");
        });

        assertEquals("snapshot", repository.fetchPage("example").html());
        assertEquals("snapshot", repository.fetchPage("example").html());
        assertEquals("snapshot", repository.downloadPage("example", false).page().html());
        assertEquals(old, new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        assertEquals(1, calls.get());
    }

    public void testNoCachePrefersCanonical() throws Exception {
        Path dir = Files.createTempDirectory(getContext().getCacheDir().toPath(), "source-new");
        WikiRepository repository = new WikiRepository(dir, slug ->
                new WikiPageFallback.Article("Canonical", null, "<p>complete</p>", false));
        assertTrue(repository.fetchPage("arbitrary-page").original());
        assertTrue(repository.downloadPage("arbitrary-page", false).page().original());
    }

    public void testFullStorageDoesNotDestroyExistingDownload() throws Exception {
        Path dir = Files.createTempDirectory(getContext().getCacheDir().toPath(), "source-quota");
        seed(dir, "downloads", "example");
        Path file = dir.resolve("downloads/example.json");
        byte[] old = Files.readAllBytes(file);
        Path filler = dir.resolve("downloads/filler.json");
        try (RandomAccessFile sparse = new RandomAccessFile(filler.toFile(), "rw")) {
            sparse.setLength(512L << 20);
        }
        try {
            WikiRepository repository = new WikiRepository(dir, slug ->
                    new WikiPageFallback.Article("Canonical", null, "<p>complete</p>", false));
            assertTrue(repository.fetchPage("example").original());
            assertTrue(java.util.Arrays.equals(old, Files.readAllBytes(file)));
            assertFalse(repository.cachedPage("example").original());
            assertFalse(repository.downloadPage("example", false).page().original());
            assertTrue(java.util.Arrays.equals(old, Files.readAllBytes(file)));
            assertTrue(repository.deleteDownload("filler"));
            assertTrue(repository.downloadPage("example", false).page().original());
            Files.delete(dir.resolve("articles/example.json"));
            assertTrue(repository.cachedPage("example").original());
            assertFalse(repository.cachedPage("example").hasIncompleteSnapshot());
        } finally {
            Files.deleteIfExists(filler);
        }
    }

    public void testIncompleteAssetsKeepOldDownloadAndExplicitRetryRepairsIt() throws Exception {
        Path dir = Files.createTempDirectory(getContext().getCacheDir().toPath(), "source-assets");
        seed(dir, "downloads", "example");
        byte[] old = Files.readAllBytes(dir.resolve("downloads/example.json"));
        AtomicInteger attempts = new AtomicInteger();
        WikiRepository repository = new WikiRepository(dir,
                slug -> new WikiPageFallback.Article("New", null, "<img src='/local--files/a/b.png'>", false),
                page -> attempts.incrementAndGet() > 1);
        assertTrue(repository.fetchPage("example").original());
        assertTrue(java.util.Arrays.equals(old, Files.readAllBytes(dir.resolve("downloads/example.json"))));
        assertFalse(repository.cachedPage("example").original());
        // Automatic retries back off, but an explicit queued download can retry now.
        repository.fetchPage("example");
        assertEquals(1, attempts.get());
        assertTrue(repository.downloadPage("example", false).page().original());
        assertEquals(2, attempts.get());
    }

    public void testLegacyCanonicalDownloadIsMigrated() throws Exception {
        Path dir = Files.createTempDirectory(getContext().getCacheDir().toPath(), "source-legacy");
        seed(dir, "downloads", "example");
        Path download = dir.resolve("downloads/example.json");
        Files.write(download, ("{\"link\":\"example\",\"raw_content\":\"old\","
                + "\"_scipnet_original\":true}").getBytes(StandardCharsets.UTF_8));
        WikiRepository repository = new WikiRepository(dir, slug ->
                new WikiPageFallback.Article("New", null, "<style>new</style>", false));
        assertTrue(repository.cachedPage("example").hasIncompleteSnapshot());
        assertFalse(repository.fetchPage("example").hasIncompleteSnapshot());
        Files.delete(dir.resolve("articles/example.json"));
        assertFalse(repository.cachedPage("example").hasIncompleteSnapshot());
    }

    public void testCanonicalUsesCachedIndexAuthorWithoutNetwork() throws Exception {
        Path dir = Files.createTempDirectory(getContext().getCacheDir().toPath(), "source-author");
        Files.write(dir.resolve("items-index.json"),
                "{\"example\":{\"link\":\"example\",\"creator\":\"Known author\"}}"
                        .getBytes(StandardCharsets.UTF_8));
        WikiRepository repository = new WikiRepository(dir, slug ->
                new WikiPageFallback.Article("New", null, "<p>text</p>", false));
        assertEquals("Known author", repository.fetchPage("example").creator());
    }

    public void testColdAuthorLookupDoesNotBlockCanonicalPage() throws Exception {
        Path dir = Files.createTempDirectory(getContext().getCacheDir().toPath(), "source-author-cold");
        CountDownLatch lookupStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WikiRepository repository = new WikiRepository(dir,
                slug -> new WikiPageFallback.Article("New", null, "<p>text</p>", false),
                page -> true, true, (kind, slug) -> {
                    lookupStarted.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("timed out");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                    return "Known author";
                });
        try {
            assertEquals("", repository.fetchPage("example").creator());
            assertTrue(lookupStarted.await(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
    }

    public void testConcurrentRefreshSharesOneCanonicalFetch() throws Exception {
        Path dir = Files.createTempDirectory(getContext().getCacheDir().toPath(), "source-race");
        seed(dir, "downloads", "example");
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WikiRepository repository = new WikiRepository(dir, slug -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IOException("timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            return new WikiPageFallback.Article("Canonical", null, "<p>complete</p>", false);
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> repository.fetchPage("example"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var second = executor.submit(() -> repository.fetchPage("example"));
            release.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).original());
            assertTrue(second.get(5, TimeUnit.SECONDS).original());
            assertEquals(1, calls.get());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private static void seed(Path dir, String folder, String slug) throws IOException {
        Files.createDirectories(dir.resolve(folder));
        Files.write(dir.resolve(folder).resolve(slug + ".json"),
                ("{\"link\":\"" + slug + "\",\"title\":\"Snapshot\","
                        + "\"raw_content\":\"snapshot\",\"_scipnet_profile\":false}")
                        .getBytes(StandardCharsets.UTF_8));
    }
}
