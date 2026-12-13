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
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Blocking access to Wiki articles and the durable, app-private offline copy. */
final class WikiRepository {
    record Page(String slug, String title, String url, String creator, String html,
                boolean hub, boolean original, boolean profile, boolean profileKnown) {
        Page(String slug, String title, String url, String creator, String html, boolean hub, boolean original) {
            this(slug, title, url, creator, html, hub, original, false, false);
        }
        boolean hasIncompleteSnapshot() {
            return !original && ORIGINAL_FIRST.equals(slug);
        }
    }
    record Downloaded(Page page, long bytes) {}
    static final class DownloadStorageFull extends IOException {
        DownloadStorageFull() {
            super("Offline page storage is full");
        }
    }

    // The Data API omits most of this page's inline illustrations.
    private static final String ORIGINAL_FIRST = "scp-front-jp";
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
    private static final Object ORIGINAL_FIRST_WRITER = new Object();
    private static final Object DOWNLOAD_STORAGE = new Object();
    private static final Map<Path, Long> DOWNLOAD_BYTES = new HashMap<>();
    private static final Map<String, Object> INDEX_WRITERS = Map.of(
            "items", new Object(), "tales", new Object(), "goi", new Object());

    private final Path directory;

    WikiRepository(Context context) {
        directory = context.getNoBackupFilesDir().toPath().resolve("wiki-v1");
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

    /** Uses a saved article, refreshing known incomplete snapshots when online. */
    Page fetchPage(String slug) throws IOException {
        String normalized = normalizePageTarget(slug);
        if (normalized == null) {
            throw new IOException("Invalid page slug");
        }
        if (WikiHubRoute.isListing(normalized) || "top-rated-pages".equals(normalized)
                || "highest-rated-scps".equals(normalized)) {
            Page cached = tryCachedPage(normalized);
            return cached != null ? cached : fetchOriginal(normalized, null);
        }
        if (ORIGINAL_FIRST.equals(normalized)) {
            synchronized (ORIGINAL_FIRST_WRITER) {
                return fetchPage(normalized, true);
            }
        }
        return fetchPage(normalized, false);
    }

    /** Gives a queued download its own durable article entry, including hubs normally held in the catalog. */
    Downloaded downloadPage(String target, boolean nested) throws IOException {
        String normalized = normalizePageTarget(target);
        if (normalized == null) {
            throw new IOException("Invalid download target");
        }
        Path file = downloadFile(normalized);
        Page previous = readDownload(normalized);
        if (previous != null && (!nested || previous.profileKnown())) {
            if (nested && previous.profile()) {
                return null;
            }
            return new Downloaded(previous, Files.size(file));
        }
        synchronized (DOWNLOAD_STORAGE) {
            if (downloadedBytes(file.getParent()) >= MAX_DOWNLOAD_BYTES) {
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
            try {
                page = readOriginal(normalized, null).toPage(isHub(normalized));
            } catch (IOException originalFailure) {
                WikiDataSource.checkInterrupted();
                if (WikiHubRoute.isListing(normalized)) {
                    throw originalFailure;
                }
                try {
                    page = fetchPage(normalized);
                } catch (IOException lookupFailure) {
                    lookupFailure.addSuppressed(originalFailure);
                    throw lookupFailure;
                }
            }
        } else if (page.hasIncompleteSnapshot()) {
            page = fetchPage(normalized);
        }
        if (page.hasIncompleteSnapshot()) {
            throw new IOException("The complete Wiki page is not available for download");
        }
        if (nested && page.profile()) {
            return null;
        }
        Entry entry = new Entry(normalized, normalized, page.title(), page.creator(), null,
                page.html(), page.original(), page.hub(), page.profile(), page.profileKnown());
        writeCache(file, writer -> {
            writeFields(writer, entry);
            return null;
        }, true);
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
        synchronized (DOWNLOAD_STORAGE) {
            Path folder = directory.resolve("downloads");
            try {
                return Files.deleteIfExists(folder.resolve(normalized.replace('/', '@') + ".json"));
            } finally {
                DOWNLOAD_BYTES.remove(folder);
            }
        }
    }

    private Page fetchPage(String normalized, boolean originalFirst) throws IOException {
        Page cached = tryCachedPage(normalized);
        IOException failure = null;
        if (originalFirst && (cached == null || cached.hasIncompleteSnapshot())) {
            try {
                return fetchOriginal(normalized, cached == null ? null : cached.creator());
            } catch (IOException e) {
                WikiDataSource.checkInterrupted();
                failure = e;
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
                return saveArticle(article);
            }
        }

        // Standalone links can target a hub not already in the offline snapshot.
        try {
            WikiDataSource.checkInterrupted();
            refreshHubs();
            Page hub = cachedPage(normalized);
            if (hub != null) {
                return hub;
            }
        } catch (IOException e) {
            WikiDataSource.checkInterrupted();
            failure = rememberFailure(failure, e);
        }

        // A catalog can link to a canonical page that is not in the dataset.
        if (!originalFirst) {
            try {
                return fetchOriginal(normalized, null);
            } catch (IOException e) {
                WikiDataSource.checkInterrupted();
                if (failure != null) {
                    e.addSuppressed(failure);
                }
                failure = e;
            }
        }
        throw new IOException("Couldn't look up page: " + normalized, failure);
    }

    private Page fetchOriginal(String normalized, String previousCreator) throws IOException {
        return saveArticle(readOriginal(normalized, previousCreator));
    }

    private static Entry readOriginal(String normalized, String previousCreator) throws IOException {
        WikiPageFallback.Article article = WikiPageFallback.fetch(normalized);
        if (article.html().length() > MAX_HTML_CHARS) {
            throw new IOException("SCP Wiki article is too large");
        }
        return new Entry(normalized, normalized, article.title(), first(article.creator(), previousCreator),
                null, article.html(), true, false, article.profile(), true);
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
                              content.profile() || metadata.profile(), content.profileKnown() || metadata.profileKnown());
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
                         boolean profile, boolean profileKnown) {
        Page toPage(boolean hub) {
            // Use the canonical HTTPS origin for WebView-relative article URLs.
            return new Page(slug, first(title, slug), WikiDataSource.WIKI + slug,
                    first(creator, ""), html, hub || savedHub, original, profile, profileKnown);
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
                original, savedHub, profile, profileKnown);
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
