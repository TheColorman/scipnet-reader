package org.scipnet.reader;

import android.content.Context;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Blocking access to Wiki articles and the durable, app-private offline copy. */
final class WikiRepository {
    private static final int CANONICAL_FORMAT = 1;
    record Page(String slug, String title, String url, String creator, String html,
                boolean hub, boolean original, boolean profile, boolean profileKnown,
                int format) {
        Page(String slug, String title, String url, String creator, String html, boolean hub, boolean original) {
            this(slug, title, url, creator, html, hub, original, false, false,
                    original ? CANONICAL_FORMAT : 0);
        }
        boolean hasIncompleteSnapshot() {
            return !original || format < CANONICAL_FORMAT;
        }
    }
    record Downloaded(Page page, long bytes) {}
    static final class DownloadStorageFull extends IOException {
        DownloadStorageFull() {
            super("Offline page storage is full");
        }
    }

    private static final List<String> FEATURED = List.of(
            "scp-series", "scp-series-2", "scp-series-3", "scp-series-4", "scp-series-5",
            "scp-series-6", "scp-series-7", "scp-series-8", "scp-series-9", "scp-series-10",
            "lost-scp-series", "top-rated-pages-this-month", "top-rated-pages", "foundation-tales", "series-archive", "canon-hub",
            "goi-formats");
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9_:-]{0,199}");
    private static final Pattern RELATIVE_JSON =
            Pattern.compile("(?:[a-zA-Z0-9][a-zA-Z0-9._-]*/)*[a-zA-Z0-9][a-zA-Z0-9._-]*\\.json");
    private static final int MAX_HTML_CHARS = 4 * 1024 * 1024;
    private static final long INDEX_AGE_MS = 24 * 60 * 60 * 1000L;
    private static final long MAX_DOWNLOAD_BYTES = 512L << 20;
    // Both activities may construct repositories pointing at the same files.
    private static final Object HUB_WRITER = new Object();
    private static final long ORIGINAL_RETRY_MS = 15 * 60 * 1000L;
    private static final Object[] PAGE_WRITERS = new Object[64];
    private static final Map<Path, Long> ORIGINAL_FAILURES = new LinkedHashMap<>();
    private static final Map<Path, Long> DURABLE_FAILURES = new LinkedHashMap<>();
    static {
        for (int i = 0; i < PAGE_WRITERS.length; i++) {
            PAGE_WRITERS[i] = new Object();
        }
    }
    private static final Object DOWNLOAD_STORAGE = new Object();
    private static final Map<Path, Long> DOWNLOAD_BYTES = new HashMap<>();
    private static final Map<String, Object> INDEX_WRITERS = Map.of(
            "items", new Object(), "tales", new Object(), "goi", new Object());
    private static final Set<Path> AUTHOR_PENDING = ConcurrentHashMap.newKeySet();
    private static final ThreadPoolExecutor AUTHOR_WORKER = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), task -> {
                Thread thread = new Thread(task, "wiki-author-lookup");
                thread.setDaemon(true);
                return thread;
            });

    private final Path directory;
    private final OriginalSource originals;
    private final AssetPinner assets;
    private final boolean enrichAuthors;
    private final MetadataSource metadataSource;

    interface OriginalSource {
        WikiPageFallback.Article fetch(String slug) throws IOException;
    }

    interface AssetPinner {
        boolean pin(Page page) throws IOException;
    }

    interface MetadataSource {
        String creator(String kind, String slug) throws IOException;
    }

    WikiRepository(Context context) {
        this(context.getNoBackupFilesDir().toPath().resolve("wiki-v1"), WikiPageFallback::fetch,
                page -> new WikiOfflineAssets(context.getApplicationContext()).download(page, false).assetsComplete(),
                true, null);
    }

    WikiRepository(Path directory, OriginalSource originals) {
        this(directory, originals, page -> true, false, null);
    }

    WikiRepository(Path directory, OriginalSource originals, AssetPinner assets) {
        this(directory, originals, assets, false, null);
    }

    WikiRepository(Path directory, OriginalSource originals, AssetPinner assets,
                   boolean enrichAuthors, MetadataSource metadataSource) {
        this.directory = directory;
        this.originals = originals;
        this.assets = assets;
        this.enrichAuthors = enrichAuthors;
        this.metadataSource = metadataSource;
    }

    List<Page> cachedHubs() throws IOException {
        Map<String, Page> pages = readHubs(FEATURED::contains);
        List<Page> result = new ArrayList<>();
        for (String slug : FEATURED) {
            Page page = pages.get(slug);
            if (page != null) {
                result.add(page);
            } else if ("top-rated-pages".equals(slug)) {
                // This live listing is absent from the Data API hub feed.
                result.add(new Page(slug, "Top Rated Pages of All Time", WikiDataSource.WIKI + slug,
                        "", "", true, true));
            }
        }
        return Collections.unmodifiableList(result);
    }

    List<Page> refreshHubs() throws IOException {
        synchronized (HUB_WRITER) {
            WikiDataSource.Validators validators;
            try (JsonReader reader = openCache(hubFile())) {
                reader.beginArray();
                validators = new WikiDataSource.Validators(readString(reader), readString(reader));
            } catch (IOException | IllegalStateException e) {
                validators = WikiDataSource.Validators.NONE;
            }
            try (WikiDataSource download = WikiDataSource.open("hubs/index.json", validators)) {
                if (!download.notModified()) {
                    WikiDataSource.Validators updated = download.validators();
                    try (JsonReader source = download.reader()) {
                        writeCache(hubFile(), writer -> {
                            writer.beginArray();
                            writer.value(updated.etag());
                            writer.value(updated.lastModified());
                            writer.beginObject();
                            int featured = 0;
                            source.beginObject();
                            while (source.hasNext()) {
                                Entry entry = readEntry(source, source.nextName());
                                if (entry != null && entry.html() != null) {
                                    writeEntry(writer, entry.slug(), entry);
                                    if (FEATURED.contains(entry.slug())) {
                                        featured++;
                                    }
                                }
                            }
                            endDocument(source);
                            if (featured == 0) {
                                throw new IOException("The hub index contains no featured hubs");
                            }
                            writer.endObject();
                            writer.endArray();
                            return null;
                        });
                    }
                }
            } catch (IllegalStateException e) {
                throw new IOException("Invalid hub index", e);
            }
            List<Page> hubs = cachedHubs();
            if (hubs.isEmpty()) {
                throw new IOException("No cached hubs are available");
            }
            return hubs;
        }
    }

    /** Returns null for a slug that isn't available offline. */
    Page cachedPage(String slug) throws IOException {
        String normalized = normalizePageTarget(slug);
        if (normalized == null) {
            return null;
        }
        Page downloaded = readDownload(normalized);
        if (downloaded != null) {
            if (downloaded.creator().isBlank()) {
                try {
                    Page article = readLocalArticle(normalized, articleFile(normalized));
                    if (!article.creator().isBlank() && article.html().equals(downloaded.html())) {
                        return new Page(downloaded.slug(), downloaded.title(), downloaded.url(), article.creator(),
                                downloaded.html(), downloaded.hub(), downloaded.original(), downloaded.profile(),
                                downloaded.profileKnown(), downloaded.format());
                    }
                } catch (IOException ignored) {
                    // The durable copy remains usable without optional metadata.
                }
            }
            return downloaded;
        }
        try {
            return readLocalArticle(normalized, articleFile(normalized));
        } catch (NoSuchFileException e) {
            return WikiHubRoute.isListing(normalized) ? null : readHubs(normalized::equals).get(normalized);
        }
    }

    private Page readDownload(String normalized) {
        try {
            return readLocalArticle(normalized, downloadFile(normalized));
        } catch (IOException e) {
            // A missing or unreadable download can be restored using the ordinary article cache.
            return null;
        }
    }

    private static Page readLocalArticle(String normalized, Path file) throws IOException {
        try (JsonReader reader = openCache(file)) {
            Entry entry = readEntry(reader, normalized, true);
            if (entry == null || entry.html() == null || !normalized.equals(entry.slug())) {
                throw new IOException("Invalid cached article: " + normalized);
            }
            return entry.toPage(isHub(normalized));
        } catch (IllegalStateException e) {
            throw new IOException("Invalid cached article: " + normalized, e);
        }
    }

    /** Prefer canonical content, upgrading older API snapshots when possible. */
    Page fetchPage(String slug) throws IOException {
        String normalized = normalizePageTarget(slug);
        if (normalized == null) {
            throw new IOException("Invalid page slug");
        }
        synchronized (pageWriter(normalized)) {
            return fetchPageLocked(normalized, false);
        }
    }

    /** Gives a queued download its own durable article entry, including hubs normally held in the catalog. */
    Downloaded downloadPage(String target, boolean nested) throws IOException {
        String normalized = normalizePageTarget(target);
        if (normalized == null) {
            throw new IOException("Invalid download target");
        }
        synchronized (pageWriter(normalized)) {
            return downloadPageLocked(normalized, nested);
        }
    }

    private Downloaded downloadPageLocked(String normalized, boolean nested) throws IOException {
        Path file = downloadFile(normalized);
        Page previous = readDownload(normalized);
        if (previous != null && previous.hasIncompleteSnapshot()) {
            fetchPageLocked(normalized, true);
            previous = readDownload(normalized);
        }
        if (previous != null && (!nested || previous.profileKnown())) {
            if (nested && previous.profile()) {
                return null;
            }
            // A failed refresh or quota-limited replacement leaves the old download intact.
            Page saved = readDownload(normalized);
            if (saved != null && (!nested || saved.profileKnown())) {
                return new Downloaded(saved, Files.size(file));
            }
        }
        synchronized (DOWNLOAD_STORAGE) {
            if (previous == null && downloadedBytes(file.getParent()) >= MAX_DOWNLOAD_BYTES) {
                throw new DownloadStorageFull();
            }
        }
        Page page = tryCachedPage(normalized);
        if (nested && page != null && !page.profileKnown()) {
            // Older caches predate profile classification. Resolve tags before
            // following an unmarked body link, rather than treating unknown as a tale.
            page = readOriginal(normalized, page.creator()).toPage(isHub(normalized));
        }
        if (page == null) {
            page = fetchPageLocked(normalized, true);
        } else if (page.hasIncompleteSnapshot()) {
            page = fetchPageLocked(normalized, true);
        }
        if (nested && page.profile()) {
            return null;
        }
        saveDownload(file, page);
        return new Downloaded(page, Files.size(file));
    }

    long downloadStorageBytes() throws IOException {
        return downloadStorageBytes(directory);
    }

    static long downloadStorageBytes(Path directory) throws IOException {
        synchronized (DOWNLOAD_STORAGE) {
            return downloadedBytes(directory.resolve("downloads"));
        }
    }

    DownloadQueue.Saved savedDownload(String slug) throws IOException {
        Path file = downloadFile(slug);
        long bytes;
        try {
            bytes = Files.size(file);
        } catch (NoSuchFileException missing) {
            return null;
        }
        Page page = readLocalArticle(slug, file);
        return new DownloadQueue.Saved(slug, page.title(), bytes);
    }

    /** Unknown or inaccessible file state is treated as pre-existing. */
    boolean downloadMayExist(String slug) {
        try {
            Files.readAttributes(downloadFile(slug), java.nio.file.attribute.BasicFileAttributes.class);
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        } catch (IOException | RuntimeException unknown) {
            return true;
        }
    }

    boolean deleteDownload(String slug) throws IOException {
        return deleteDownload(directory, slug);
    }

    static boolean deleteDownload(Path directory, String slug) throws IOException {
        String normalized = normalizePageTarget(slug);
        if (normalized == null) {
            throw new IOException("Invalid download target");
        }
        synchronized (pageWriter(normalized)) {
            synchronized (DOWNLOAD_STORAGE) {
                Path folder = directory.resolve("downloads");
                try {
                    return Files.deleteIfExists(folder.resolve(normalized.replace('/', '@') + ".json"));
                } finally {
                    DOWNLOAD_BYTES.remove(folder);
                }
            }
        }
    }

    private static Object pageWriter(String slug) {
        return PAGE_WRITERS[(slug.hashCode() & Integer.MAX_VALUE) % PAGE_WRITERS.length];
    }

    private Page fetchPageLocked(String normalized, boolean forceRepair) throws IOException {
        Page cached = tryCachedPage(normalized);
        IOException failure = null;
        if (cached != null && !cached.hasIncompleteSnapshot()) {
            return cached;
        }
        try {
            Page article = readLocalArticle(normalized, articleFile(normalized));
            if (!article.hasIncompleteSnapshot()) {
                upgradeSaved(normalized, article, forceRepair);
                return article;
            }
        } catch (IOException e) {
            WikiDataSource.checkInterrupted();
            // Missing or damaged ordinary cache can be recovered from the Wiki.
        }
        Path retryKey = articleFile(normalized).toAbsolutePath();
        if (cached == null || retryOriginal(retryKey)) {
            try {
                Page original = fetchOriginal(normalized, cached == null ? null : cached.creator());
                clearOriginalFailure(retryKey);
                upgradeSaved(normalized, original, forceRepair);
                return original;
            } catch (IOException e) {
                WikiDataSource.checkInterrupted();
                failure = e;
                if (cached != null) {
                    recordOriginalFailure(retryKey);
                }
            }
        }
        if (cached != null) {
            return cached;
        }

        if (!FEATURED.contains(normalized)) {
            List<String> kinds = normalized.startsWith("scp-")
                    ? List.of("items", "tales", "goi") : List.of("tales", "goi", "items");
            for (String kind : kinds) {
                WikiDataSource.checkInterrupted();
                Entry article;
                try {
                    Entry metadata;
                    synchronized (INDEX_WRITERS.get(kind)) {
                        WikiDataSource.checkInterrupted();
                        metadata = findMetadata(kind, normalized);
                    }
                    if (metadata == null) {
                        continue;
                    }
                    article = metadata.html() != null ? metadata : fetchContent(kind, metadata);
                } catch (IOException e) {
                    WikiDataSource.checkInterrupted();
                    failure = rememberFailure(failure, e);
                    continue;
                }
                Page result = saveArticle(article);
                if (failure != null) {
                    recordOriginalFailure(retryKey);
                }
                return result;
            }
        }

        // Standalone links can target a hub not already in the offline snapshot.
        try {
            WikiDataSource.checkInterrupted();
            refreshHubs();
            Page hub = cachedPage(normalized);
            if (hub != null) {
                if (failure != null) {
                    recordOriginalFailure(retryKey);
                }
                return hub;
            }
        } catch (IOException e) {
            WikiDataSource.checkInterrupted();
            failure = rememberFailure(failure, e);
        }

        throw new IOException("Couldn't look up page: " + normalized, failure);
    }

    private void upgradeSaved(String slug, Page original, boolean force) throws IOException {
        Page saved = readDownload(slug);
        Path key = downloadFile(slug).toAbsolutePath();
        if (saved == null || !saved.hasIncompleteSnapshot() || (!force && !retryDurable(key))) {
            return;
        }
        try {
            if (!assets.pin(original)) {
                throw new IOException("Some offline resources could not be saved");
            }
            WikiDataSource.checkInterrupted();
            saveDownload(downloadFile(slug), original);
            clearDurableFailure(key);
        } catch (IOException | RuntimeException e) {
            WikiDataSource.checkInterrupted();
            recordDurableFailure(key);
            // Leave the prior offline copy untouched if assets or article cannot be saved.
        }
    }

    private static synchronized boolean retryDurable(Path key) {
        Long failedAt = DURABLE_FAILURES.get(key);
        return failedAt == null || System.nanoTime() - failedAt >= ORIGINAL_RETRY_MS * 1_000_000L;
    }

    private static synchronized void recordDurableFailure(Path key) {
        DURABLE_FAILURES.put(key, System.nanoTime());
        if (DURABLE_FAILURES.size() > 1024) {
            DURABLE_FAILURES.remove(DURABLE_FAILURES.keySet().iterator().next());
        }
    }

    private static synchronized void clearDurableFailure(Path key) {
        DURABLE_FAILURES.remove(key);
    }

    private static synchronized boolean retryOriginal(Path key) {
        Long failedAt = ORIGINAL_FAILURES.get(key);
        return failedAt == null || System.nanoTime() - failedAt >= ORIGINAL_RETRY_MS * 1_000_000L;
    }

    private static synchronized void recordOriginalFailure(Path key) {
        ORIGINAL_FAILURES.put(key, System.nanoTime());
        if (ORIGINAL_FAILURES.size() > 1024) {
            ORIGINAL_FAILURES.remove(ORIGINAL_FAILURES.keySet().iterator().next());
        }
    }

    private static synchronized void clearOriginalFailure(Path key) {
        ORIGINAL_FAILURES.remove(key);
    }

    private static void saveDownload(Path file, Page page) throws IOException {
        Entry entry = new Entry(page.slug(), page.slug(), page.title(), page.creator(), null,
                page.html(), page.original(), page.hub(), page.profile(), page.profileKnown(), page.format());
        writeCache(file, writer -> {
            writeFields(writer, entry);
            return null;
        }, true);
    }

    private Page fetchOriginal(String normalized, String previousCreator) throws IOException {
        Page page = saveArticle(readOriginal(normalized, previousCreator));
        if (enrichAuthors && page.creator().isBlank()) {
            enrichCreatorAsync(page);
        }
        return page;
    }

    private void enrichCreatorAsync(Page page) {
        Path key = articleFile(page.slug()).toAbsolutePath();
        if (!AUTHOR_PENDING.add(key)) {
            return;
        }
        try {
            AUTHOR_WORKER.execute(() -> {
                try {
                    List<String> kinds = page.slug().startsWith("scp-")
                            ? List.of("items", "tales", "goi") : List.of("tales", "goi", "items");
                    for (String kind : kinds) {
                        String creator;
                        try {
                            synchronized (INDEX_WRITERS.get(kind)) {
                                if (metadataSource == null) {
                                    Entry metadata = findMetadata(kind, page.slug());
                                    creator = metadata == null ? null : metadata.creator();
                                } else {
                                    creator = metadataSource.creator(kind, page.slug());
                                }
                            }
                        } catch (IOException e) {
                            continue;
                        }
                        if (creator == null || creator.isBlank()) {
                            continue;
                        }
                        synchronized (pageWriter(page.slug())) {
                            Page current = readLocalArticle(page.slug(), articleFile(page.slug()));
                            if (!current.hasIncompleteSnapshot() && current.creator().isBlank()
                                    && current.html().equals(page.html())) {
                                saveArticle(new Entry(current.slug(), current.slug(), current.title(),
                                        creator, null, current.html(), true, current.hub(),
                                        current.profile(), current.profileKnown(), current.format()));
                            }
                        }
                        return;
                    }
                } catch (IOException ignored) {
                    // Best-effort metadata must not interfere with reading or offline copies.
                } finally {
                    AUTHOR_PENDING.remove(key);
                }
            });
        } catch (RejectedExecutionException full) {
            AUTHOR_PENDING.remove(key);
        }
    }

    private Entry readOriginal(String normalized, String previousCreator) throws IOException {
        WikiPageFallback.Article article = originals.fetch(normalized);
        if (article.html().length() > MAX_HTML_CHARS) {
            throw new IOException("SCP Wiki article is too large");
        }
        String creator = first(article.creator(), previousCreator);
        if (creator == null || creator.isBlank()) {
            creator = cachedCreator(normalized);
        }
        return new Entry(normalized, normalized, article.title(), creator,
                null, article.html(), true, false, article.profile(), true, CANONICAL_FORMAT);
    }

    /** Consult already-downloaded metadata only; never fetch large indexes for an author. */
    private String cachedCreator(String slug) {
        for (String kind : List.of("items", "tales", "goi")) {
            Path file = directory.resolve(kind + "-index.json");
            try {
                // Large indexes are handled by the bounded asynchronous lookup.
                if (Files.size(file) > 2L * 1024 * 1024) {
                    continue;
                }
            } catch (IOException ignored) {
                continue;
            }
            try (JsonReader reader = openCache(file)) {
                reader.beginObject();
                while (reader.hasNext()) {
                    WikiDataSource.checkInterrupted();
                    Entry entry = readEntry(reader, reader.nextName());
                    if (entry != null && slug.equals(entry.slug())
                            && entry.creator() != null && !entry.creator().isBlank()) {
                        return entry.creator();
                    }
                }
            } catch (IOException | IllegalStateException ignored) {
                // Missing and damaged metadata must never prevent canonical reading.
            }
        }
        return null;
    }

    private static IOException rememberFailure(IOException previous, IOException failure) {
        if (previous == null) {
            return failure;
        }
        previous.addSuppressed(failure);
        return previous;
    }

    private Map<String, Page> readHubs(Predicate<String> wanted) throws IOException {
        Map<String, Page> pages = new HashMap<>();
        try (JsonReader reader = openCache(hubFile())) {
            reader.beginArray();
            reader.skipValue(); // ETag
            reader.skipValue(); // Last-Modified
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (!wanted.test(key)) {
                    reader.skipValue();
                    continue;
                }
                Entry entry = readEntry(reader, key);
                if (entry != null && entry.html() != null) {
                    pages.put(key, entry.toPage(true));
                }
            }
            reader.endObject();
            reader.endArray();
        } catch (NoSuchFileException e) {
            return Map.of();
        } catch (IllegalStateException e) {
            throw new IOException("Invalid cached hubs", e);
        }
        return pages;
    }

    private Entry findMetadata(String kind, String slug) throws IOException {
        Path file = directory.resolve(kind + "-index.json");
        Entry previous = null;
        try (JsonReader reader = openCache(file)) {
            reader.beginObject();
            while (reader.hasNext()) {
                Entry entry = readEntry(reader, reader.nextName());
                if (entry != null && slug.equals(entry.slug())) {
                    previous = entry;
                    break;
                }
            }
            if (System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis() < INDEX_AGE_MS) {
                return previous;
            }
        } catch (IOException | IllegalStateException e) {
            // Missing or damaged local maps are rebuilt from the data feed.
        }

        try (WikiDataSource download = WikiDataSource.open(
                kind + "/index.json", WikiDataSource.Validators.NONE);
                 JsonReader source = download.reader()) {
            return writeCache(file, writer -> {
                Entry match = null;
                writer.beginObject();
                source.beginObject();
                while (source.hasNext()) {
                    Entry entry = readEntry(source, source.nextName());
                    if (entry == null || (entry.contentFile() == null && entry.html() == null)) {
                        continue;
                    }
                    writeEntry(writer, entry.key(), entry);
                    if (match == null && slug.equals(entry.slug())) {
                        match = entry;
                    }
                }
                endDocument(source);
                writer.endObject();
                return match;
            });
        } catch (IOException | IllegalStateException e) {
            if (previous != null) {
                return previous;
            }
            throw new IOException("Couldn't read the " + kind + " index", e);
        }
    }

    private Entry fetchContent(String kind, Entry metadata) throws IOException {
        try (WikiDataSource download = WikiDataSource.open(
                kind + "/" + metadata.contentFile(), WikiDataSource.Validators.NONE);
                 JsonReader reader = download.reader()) {
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (!metadata.key().equals(normalizeSlug(key))) {
                    reader.skipValue();
                    continue;
                }
                Entry content = readEntry(reader, key);
                if (content != null && content.html() != null) {
                    return new Entry(metadata.key(), metadata.slug(),
                            first(content.title(), metadata.title()),
                              first(content.creator(), metadata.creator()), null, content.html(), false, false,
                              content.profile() || metadata.profile(), content.profileKnown() || metadata.profileKnown(), 0);
                }
                break;
            }
        } catch (IllegalStateException e) {
            throw new IOException("Invalid article data: " + metadata.slug(), e);
        }
        throw new IOException("No article content found for " + metadata.slug());
    }

    private record Entry(String key, String slug, String title, String creator,
                         String contentFile, String html, boolean original, boolean savedHub,
                         boolean profile, boolean profileKnown, int format) {
        Page toPage(boolean hub) {
            // Use the canonical HTTPS origin for WebView-relative article URLs.
            return new Page(slug, first(title, slug), WikiDataSource.WIKI + slug,
                    first(creator, ""), html, hub || savedHub, original, profile, profileKnown, format);
        }
    }

    private static Entry readEntry(JsonReader reader, String rawKey) throws IOException {
        return readEntry(reader, rawKey, false);
    }

    private static Entry readEntry(JsonReader reader, String rawKey, boolean localArticle) throws IOException {
        String key = localArticle ? normalizePageTarget(rawKey) : normalizeSlug(rawKey);
        if (key == null || reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue();
            return null;
        }
        String link = null;
        String url = null;
        String title = null;
        String creator = null;
        String createdBy = null;
        String contentFile = null;
        String html = null;
        boolean original = false;
        boolean savedHub = false;
        boolean profile = false;
        boolean profileKnown = false;
        int format = 0;
        reader.beginObject();
        while (reader.hasNext()) {
            switch (reader.nextName()) {
                case "link" -> link = readString(reader);
                case "url" -> url = readString(reader);
                case "title" -> title = readString(reader);
                case "creator" -> creator = readString(reader);
                case "created_by" -> createdBy = readString(reader);
                case "content_file" -> contentFile = readString(reader);
                case "raw_content" -> html = readString(reader);
                case "_scipnet_original" -> original = readCacheFlag(reader, localArticle);
                case "_scipnet_hub" -> savedHub = readCacheFlag(reader, localArticle);
                case "_scipnet_format" -> {
                    if (localArticle && reader.peek() == JsonToken.NUMBER) {
                        try {
                            format = reader.nextInt();
                        } catch (NumberFormatException e) {
                            throw new IOException("Invalid cache format", e);
                        }
                    } else {
                        reader.skipValue();
                    }
                }
                case "_scipnet_profile" -> {
                    if (reader.peek() == JsonToken.BOOLEAN) {
                        profile |= reader.nextBoolean();
                        profileKnown = true;
                    } else {
                        reader.skipValue();
                    }
                }
                case "tags" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        profileKnown = true;
                        reader.beginArray();
                        while (reader.hasNext()) {
                            String tag = readString(reader);
                            profile |= "author".equals(tag) || "artist".equals(tag);
                        }
                        reader.endArray();
                    } else {
                        reader.skipValue();
                    }
                }
                default -> reader.skipValue();
            }
        }
        reader.endObject();
        String urlSlug = slugFromUrl(url);
        String linkTarget = localArticle ? normalizePageTarget(link) : normalizeSlug(link);
        String slug = first(linkTarget, first(urlSlug, key));
        if (contentFile != null
                && (contentFile.length() > 200 || !RELATIVE_JSON.matcher(contentFile).matches())) {
            contentFile = null;
        }
        if (html != null && (html.isEmpty() || html.length() > MAX_HTML_CHARS)) {
            html = null;
        }
        return new Entry(key, slug, title, first(creator, createdBy), contentFile, html,
                original, savedHub, profile, profileKnown, format);
    }

    private static String slugFromUrl(String url) {
        if (url == null || url.length() > 1000) {
            return null;
        }
        try {
            URI uri = new URI(url);
            if ((!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme()))
                    || (!"scp-wiki.wikidot.com".equalsIgnoreCase(uri.getHost())
                    && !"www.scp-wiki.net".equalsIgnoreCase(uri.getHost()))) {
                return null;
            }
            String path = uri.getPath();
            return path != null && path.startsWith("/") ? normalizeSlug(path.substring(1)) : null;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static String normalizeSlug(String raw) {
        if (raw == null || raw.length() > 200) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return SLUG.matcher(normalized).matches() ? normalized : null;
    }

    static String normalizePageTarget(String value) {
        return WikiHubRoute.isListing(value) ? value : normalizeSlug(value);
    }

    private static boolean isHub(String slug) {
        return FEATURED.contains(slug) || WikiHubRoute.isListing(slug) || "highest-rated-scps".equals(slug);
    }

    private static String first(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value;
    }

    private static String readString(JsonReader reader) throws IOException {
        if (reader.peek() == JsonToken.STRING) {
            return reader.nextString();
        }
        reader.skipValue();
        return null;
    }

    private static boolean readCacheFlag(JsonReader reader, boolean localArticle) throws IOException {
        if (localArticle && reader.peek() == JsonToken.BOOLEAN) {
            return reader.nextBoolean();
        }
        reader.skipValue();
        return false;
    }

    private static void endDocument(JsonReader reader) throws IOException {
        reader.endObject();
        if (reader.peek() != JsonToken.END_DOCUMENT) {
            throw new IOException("Unexpected trailing JSON data");
        }
    }

    private static void writeEntry(JsonWriter writer, String key, Entry entry) throws IOException {
        writer.name(key);
        writeFields(writer, entry);
    }

    private static void writeFields(JsonWriter writer, Entry entry) throws IOException {
        writer.beginObject();
        writer.name("link").value(entry.slug());
        writeString(writer, "title", entry.title());
        writeString(writer, "creator", entry.creator());
        writeString(writer, "content_file", entry.contentFile());
        writeString(writer, "raw_content", entry.html());
        if (entry.original()) {
            writer.name("_scipnet_original").value(true);
            writer.name("_scipnet_format").value(entry.format());
        }
        if (entry.savedHub()) {
            writer.name("_scipnet_hub").value(true);
        }
        if (entry.profileKnown()) {
            writer.name("_scipnet_profile").value(entry.profile());
        }
        writer.endObject();
    }

    private static void writeString(JsonWriter writer, String field, String value) throws IOException {
        if (value != null) {
            writer.name(field).value(value);
        }
    }

    private Path hubFile() {
        return directory.resolve("hubs.json");
    }

    private Path articleFile(String slug) {
        // Listing routes have multiple segments; @ is outside both slug and tag syntax.
        return directory.resolve("articles").resolve(slug.replace('/', '@') + ".json");
    }

    private Path downloadFile(String slug) {
        return directory.resolve("downloads").resolve(slug.replace('/', '@') + ".json");
    }

    private Page tryCachedPage(String slug) {
        try {
            return cachedPage(slug);
        } catch (IOException e) {
            // A failed cache read doesn't prevent recovering the page from the live feed.
            return null;
        }
    }

    private Page saveArticle(Entry entry) throws IOException {
        WikiDataSource.checkInterrupted();
        return writeCache(articleFile(entry.slug()), writer -> {
            writeFields(writer, entry);
            return entry.toPage(isHub(entry.slug()));
        });
    }

    private static JsonReader openCache(Path file) throws IOException {
        return new JsonReader(Files.newBufferedReader(file, StandardCharsets.UTF_8));
    }

    private interface CacheWriter<T> {
        T write(JsonWriter writer) throws IOException;
    }

    private static <T> T writeCache(Path file, CacheWriter<T> action) throws IOException {
        return writeCache(file, action, false);
    }

    private static <T> T writeCache(Path file, CacheWriter<T> action, boolean download) throws IOException {
        Files.createDirectories(file.getParent());
        Path staging = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".new");
        try {
            T result;
            try (FileOutputStream stream = new FileOutputStream(staging.toFile());
                    JsonWriter writer = new JsonWriter(
                            new OutputStreamWriter(stream, StandardCharsets.UTF_8))) {
                result = action.write(writer);
                writer.flush();
                stream.getFD().sync();
            }
            if (download) {
                commitDownload(staging, file);
            } else {
                Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            return result;
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    private static void commitDownload(Path staging, Path file) throws IOException {
        synchronized (DOWNLOAD_STORAGE) {
            WikiDataSource.checkInterrupted();
            Path folder = file.getParent();
            long used = downloadedBytes(folder);
            long previous = Files.exists(file) ? Files.size(file) : 0;
            long total = used - previous + Files.size(staging);
            if (total > MAX_DOWNLOAD_BYTES) {
                throw new DownloadStorageFull();
            }
            Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            DOWNLOAD_BYTES.put(folder, total);
        }
    }

    private static long downloadedBytes(Path folder) throws IOException {
        Long known = DOWNLOAD_BYTES.get(folder);
        if (known != null) {
            return known;
        }
        long bytes = 0;
        if (Files.isDirectory(folder)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.json")) {
                for (Path file : files) {
                    bytes += Files.size(file);
                }
            }
        }
        DOWNLOAD_BYTES.put(folder, bytes);
        return bytes;
    }
}
