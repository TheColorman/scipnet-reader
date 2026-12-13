package org.scipnet.reader;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/** Type-scoped HTTPS fetcher and private, bounded cache shared by both image surfaces. */
final class WikiAssetCache {
    enum Kind {
        STYLE("style", 2 << 20, "text/css"),
        FONT("font", 3 << 20, "font/*"),
        IMAGE("image", 16 << 20, "image/*"),
        // Full file is validated before serving: recordings over 32 MiB or exceeding the
        // shared 15-second deadline cannot play, including when a byte range was requested.
        AUDIO("audio", 32 << 20, "audio/*"),
        SCRIPT("script", 1 << 20, "text/javascript, application/javascript"),
        EMBED("embed", 1 << 20, "text/html");

        final String path;
        final int maxBytes;
        final String accept;

        Kind(String path, int maxBytes, String accept) {
            this.path = path;
            this.maxBytes = maxBytes;
            this.accept = accept;
        }
    }

    record Asset(File file, URI url, String mime) {}

    private static final long MAX_CACHE_BYTES = 64L << 20;
    private static final int MAX_CACHE_ENTRIES = 512;
    private static final long MAX_PINNED_BYTES = 512L << 20;
    private static final String PINNED_STAGING_PREFIX = ".asset-";
    private static final String PINNED_BODY = "body";
    private static final String PINNED_META = "meta";
    private static final int TIMEOUT_MS = 4_000;
    private static final int MAX_REDIRECTS = 4;
    private static final Semaphore DOWNLOADS = new Semaphore(4);
    private static final Object DISK = new Object();
    private static final Map<File, Long> PINNED_BYTES = new ConcurrentHashMap<>();
    private static final Object[] KEYS = new Object[32];
    static {
        Arrays.setAll(KEYS, ignored -> new Object());
    }

    private static final Set<String> WIKI_HOSTS = Set.of(
            "scpwiki.com", "www.scpwiki.com", "scp-wiki.wikidot.com",
            "scp-wiki.net", "www.scp-wiki.net");
    private static final String WIKI_FILES = "scp-wiki.wdfiles.com";
    private static final String WIKI_CDN = "cdn.scpwiki.com";
    private static final String WIKI_CDN_STORAGE = "scp-wiki-cdn.nyc3.cdn.digitaloceanspaces.com";
    private static final String WIKIDOT_CDN = "d3g0gp89917ko0.cloudfront.net";
    private static final String WIKIDOT_AVATAR_CDN = "d2qhngyckgiutd.cloudfront.net";
    private static final Set<String> JP_IMAGE_HOSTS = Set.of(
            "scp-jp-storage.wikidot.com", "scp-jp-storage.wdfiles.com");
    private static final String HIGHLIGHTER = "/Black-Highlighter/";
    private static final Pattern AVATAR_QUERY = Pattern.compile(
            "userid=[0-9]{1,10}(?:&size=(?:small|medium|large))?(?:&(?:v=[0-9a-f]{32}|timestamp=[0-9]{1,13}))?");
    private static final Pattern KARMA_QUERY = Pattern.compile("u=[0-9]{1,10}");
    private static final Pattern AVATAR_PATH = Pattern.compile(
            "/(?:[0-9a-f]{32}|default_avatar)(?:_(?:small|medium|large))?");
    private static final Pattern STATIC_PATH = Pattern.compile("^/v--[a-zA-Z0-9-]+/common--(?:theme|images|javascript|modules)/.+$");
    private static final Pattern WIKI_LIBRARY = Pattern.compile(
            "^/v--[a-zA-Z0-9-]+/common--javascript/(?:jquery(?:\\.min|-ui\\.min|\\.form)?|skrollr(?:\\.min)?)\\.js$");
    private static final Pattern WIKI_HTML_BLOCK = Pattern.compile("^/[a-zA-Z0-9:_-]+/html/[a-fA-F0-9-]+$");
    // Wikidot stores some attachments with literal "%20" in the filename.
    private static final Pattern ENCODED_PATH_SEPARATOR = Pattern.compile("(?i)%(?:2e|2f|5c|25(?!20)|00)");
    private static final Pattern IMAGE_EXTENSION = Pattern.compile("(?i).+\\.(?:png|jpe?g|gif|webp|avif|bmp|ico|svg)$");
    private static final Pattern FONT_EXTENSION = Pattern.compile("(?i).+\\.(?:woff2?|ttf|otf|eot)$");
    private static final Set<String> IMAGE_TYPES = Set.of(
            "image/png", "image/jpeg", "image/gif", "image/webp", "image/avif",
            "image/bmp", "image/x-icon", "image/vnd.microsoft.icon", "image/svg+xml");
    private static final Set<String> FONT_TYPES = Set.of(
            "font/woff", "font/woff2", "font/ttf", "font/otf", "application/font-woff",
            "application/x-font-woff", "application/x-font-ttf", "application/x-font-opentype",
            "application/vnd.ms-fontobject");
    private static final Set<String> SCRIPT_TYPES = Set.of(
            "application/javascript", "application/x-javascript", "text/javascript");
    private static final Set<String> AUDIO_TYPES = Set.of(
            "audio/mpeg", "audio/mp4", "audio/ogg", "audio/opus", "audio/wav",
            "audio/x-wav", "audio/webm", "audio/aac", "audio/flac", "audio/x-flac");

    private final File directory;
    private final File pinnedDirectory;

    WikiAssetCache(Context context) {
        this(context.getNoBackupFilesDir());
    }

    WikiAssetCache(File dataDirectory) {
        directory = new File(dataDirectory, "wiki-assets-v1");
        pinnedDirectory = new File(dataDirectory, "wiki-assets-offline-v1");
    }

    static boolean wikiHost(String host) {
        return host != null && WIKI_HOSTS.contains(host.toLowerCase(Locale.ROOT));
    }

    /** Resolve before checking scope. Reject browser/Java ambiguities such as backslashes. */
    static URI resolve(URI base, String reference) {
        if (reference == null || reference.trim().isEmpty() || reference.length() > 4096
                || reference.indexOf('\\') >= 0
                || reference.chars().anyMatch(c -> c < 32 || c == 127)) {
            return null;
        }
        try {
            URI uri = new URI(reference.trim().replace(" ", "%20"));
            // URI.resolve does not preserve the path for query-only references.
            if (base != null && reference.trim().startsWith("?")) {
                uri = new URI(base.toASCIIString().split("[?#]", 2)[0] + uri.toASCIIString());
            } else if (base != null) {
                uri = base.resolve(uri);
            }
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getRawUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80))) {
                return null;
            }
            return uri.normalize();
        } catch (URISyntaxException ignored) {
            return null;
        }
    }

    static URI approved(URI uri, Kind kind) {
        if (uri == null) {
            return null;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty() || ENCODED_PATH_SEPARATOR.matcher(path).find()
                || path.indexOf(';') >= 0 || path.contains("//")) {
            return null;
        }
        boolean files = WIKI_FILES.equals(host) || wikiHost(host);
        boolean attachment = files && path.startsWith("/local--files/");
        boolean cdn = (WIKI_CDN.equals(host) || WIKI_CDN_STORAGE.equals(host))
                && (path.startsWith("/theme/") || path.startsWith("/files/"));
        boolean wikidot = WIKIDOT_CDN.equals(host) && STATIC_PATH.matcher(path).matches();
        boolean highlighter = "nu-scptheme.github.io".equals(host) && path.startsWith(HIGHLIGHTER);
        boolean inter = "rsms.me".equals(host) && path.startsWith("/inter/");
        boolean awesome = ("maxcdn.bootstrapcdn.com".equals(host) || "stackpath.bootstrapcdn.com".equals(host))
                && path.startsWith("/font-awesome/");
        boolean allowed = switch (kind) {
            case STYLE -> attachment || cdn || wikidot || highlighter
                    || (inter && path.endsWith(".css")) || (awesome && path.endsWith(".css"))
                    || (files && path.startsWith("/local--code/"))
                    || ("fonts.googleapis.com".equals(host) && (path.equals("/css") || path.equals("/css2")));
            case IMAGE -> attachment || cdn || wikidot || highlighter
                    || (JP_IMAGE_HOSTS.contains(host) && path.startsWith("/local--files/")
                    && IMAGE_EXTENSION.matcher(path).matches() && uri.getRawQuery() == null)
                    || isWikidotProfileImage(host, path, uri.getRawQuery());
            case FONT -> attachment || cdn || wikidot || highlighter
                    || ((inter || awesome) && looksLikeFont(uri))
                    || ("fonts.gstatic.com".equals(host) && path.startsWith("/s/"));
            case AUDIO -> attachment || cdn;
            case SCRIPT -> WIKIDOT_CDN.equals(host) && WIKI_LIBRARY.matcher(path).matches()
                    && uri.getRawQuery() == null;
            case EMBED -> files && uri.getRawQuery() == null
                    && (path.startsWith("/local--html/") || WIKI_HTML_BLOCK.matcher(path).matches());
        };
        if (!allowed) {
            return null;
        }
        // Upgrade legacy Wiki asset links and deliberately drop the fragment from fetch/cache keys.
        return URI.create("https://" + host + path
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
    }

    private static boolean isWikidotProfileImage(String host, String path, String query) {
        if (WIKIDOT_AVATAR_CDN.equals(host)) {
            return query == null && AVATAR_PATH.matcher(path).matches();
        }
        return "www.wikidot.com".equals(host) && query != null
                && (("/avatar.php".equals(path) && AVATAR_QUERY.matcher(query).matches())
                || ("/userkarma.php".equals(path) && KARMA_QUERY.matcher(query).matches()));
    }

    static boolean looksLikeImage(URI uri) {
        return uri != null && IMAGE_EXTENSION.matcher(uri.getPath()).matches();
    }

    static boolean looksLikeFont(URI uri) {
        return uri != null && ("fonts.gstatic.com".equalsIgnoreCase(uri.getHost())
                || FONT_EXTENSION.matcher(uri.getPath()).matches());
    }

    Asset load(URI target, Kind kind, URI referer) throws IOException {
        return load(target, kind, referer, false);
    }

    Asset pin(URI target, Kind kind, URI referer) throws IOException {
        return load(target, kind, referer, true);
    }

    private Asset load(URI target, Kind kind, URI referer, boolean pin) throws IOException {
        WikiDataSource.checkInterrupted();
        URI url = approved(target, kind);
        if (url == null) {
            throw new IOException("Asset URL is not allowed");
        }
        String key = digest(kind.name() + " " + url.toASCIIString());
        synchronized (KEYS[(key.hashCode() & Integer.MAX_VALUE) % KEYS.length]) {
            WikiDataSource.checkInterrupted();
            synchronized (DISK) {
                File pinned = new File(pinnedDirectory, key);
                Asset saved = cacheEntry(new File(pinned, PINNED_BODY), new File(pinned, PINNED_META), kind);
                if (saved != null) {
                    return saved;
                }
                File body = file(key, ".body");
                File metadata = file(key, ".meta");
                Asset cached = cacheEntry(body, metadata, kind);
                if (cached != null) {
                    body.setLastModified(System.currentTimeMillis());
                    return pin ? savePinned(key, cached, metadata) : cached;
                }
            }
            try {
                if (!DOWNLOADS.tryAcquire(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    throw new IOException("Asset download queue is full");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                InterruptedIOException cancelled = new InterruptedIOException("Asset load interrupted");
                cancelled.initCause(interrupted);
                throw cancelled;
            }
            try {
                return download(url, kind, referer, key, pin);
            } finally {
                DOWNLOADS.release();
            }
        }
    }

    private static Asset cacheEntry(File body, File metadata, Kind kind) {
        if (!body.isFile() || body.length() <= 0 || body.length() > kind.maxBytes) {
            return null;
        }
        Properties properties = new Properties();
        try (InputStream input = new FileInputStream(metadata)) {
            properties.load(input);
            URI url = approved(resolve(null, properties.getProperty("url")), kind);
            String mime = properties.getProperty("mime");
            if (url != null && mime != null && mime.equals(mime(kind, url, mime))) {
                return new Asset(body, url, mime);
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // A missing or unreadable cache entry is a cache miss.
        }
        return null;
    }

    private Asset download(URI url, Kind kind, URI referer, String key, boolean pin) throws IOException {
        long start = System.nanoTime();
        for (int i = 0; i <= MAX_REDIRECTS; i++) {
            checkDeadline(start);
            HttpsURLConnection connection = (HttpsURLConnection) url.toURL().openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setRequestProperty("Accept", kind.accept);
                connection.setRequestProperty("User-Agent", "SCiPNET-Reader/0.1");
                if (referer != null && wikiHost(referer.getHost())) {
                    connection.setRequestProperty("Referer", "https://" + referer.getHost() + "/");
                }
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    url = approved(resolve(url, connection.getHeaderField("Location")), kind);
                    if (url == null) {
                        throw new IOException("Asset redirect is not allowed");
                    }
                    continue;
                }
                if (status != 200 || connection.getContentLengthLong() > kind.maxBytes) {
                    throw new IOException("Asset could not be loaded (HTTP " + status + ")");
                }
                String mime = mime(kind, url, connection.getContentType());
                if (mime == null) {
                    throw new IOException("Unexpected asset content type");
                }
                return save(connection, key, kind.maxBytes, url, mime, start, pin);
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many asset redirects");
    }

    private Asset save(HttpsURLConnection connection, String key, int limit, URI url, String mime,
                       long start, boolean pin) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Asset cache directory is unavailable");
        }
        File temporary = File.createTempFile("asset-", ".part", directory);
        File temporaryMeta = null;
        try {
            try (InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[8192];
                int length = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    checkDeadline(start);
                    length += read;
                    if (length > limit) {
                        throw new IOException("Asset exceeds maximum size");
                    }
                    output.write(buffer, 0, read);
                }
                if (length == 0) {
                    throw new IOException("Asset is empty");
                }
            }
            temporaryMeta = File.createTempFile("asset-", ".part", directory);
            Properties properties = new Properties();
            properties.setProperty("url", url.toASCIIString());
            properties.setProperty("mime", mime);
            try (FileOutputStream output = new FileOutputStream(temporaryMeta)) {
                properties.store(output, null);
            }
            File body = file(key, ".body");
            File metadata = file(key, ".meta");
            synchronized (DISK) {
                if (pin) {
                    return savePinned(key, new Asset(temporary, url, mime), temporaryMeta);
                }
                // A crash between renames leaves an intentional miss, not mismatched metadata.
                Files.deleteIfExists(metadata.toPath());
                Files.move(temporary.toPath(), body.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                Files.move(temporaryMeta.toPath(), metadata.toPath(), StandardCopyOption.ATOMIC_MOVE);
                prune(body);
            }
            return new Asset(body, url, mime);
        } finally {
            temporary.delete();
            if (temporaryMeta != null) {
                temporaryMeta.delete();
            }
        }
    }

    long storedBytes() {
        Long cached = PINNED_BYTES.get(pinnedDirectory);
        if (cached != null) {
            return cached;
        }
        synchronized (DISK) {
            try {
                return pinnedBytes();
            } catch (IOException unreadable) {
                return 0;
            }
        }
    }

    // Called with DISK held, so promotion cannot race transient-cache eviction or the storage cap.
    private Asset savePinned(String key, Asset source, File metadata) throws IOException {
        WikiDataSource.checkInterrupted();
        Files.createDirectories(pinnedDirectory.toPath());
        long stored = pinnedBytes();
        long added = source.file().length() + metadata.length();
        if (added > MAX_PINNED_BYTES - stored) {
            throw new IOException("Offline asset storage is full");
        }
        File destination = new File(pinnedDirectory, key);
        if (destination.exists()) {
            throw new IOException("Offline asset entry is unreadable");
        }
        File staging = Files.createTempDirectory(pinnedDirectory.toPath(), PINNED_STAGING_PREFIX).toFile();
        try {
            copyAndSync(source.file(), new File(staging, PINNED_BODY));
            copyAndSync(metadata, new File(staging, PINNED_META));
            WikiDataSource.checkInterrupted();
            // The body and its validated URL/MIME metadata become visible together.
            Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE);
            PINNED_BYTES.put(pinnedDirectory, stored + added);
            return new Asset(new File(destination, PINNED_BODY), source.url(), source.mime());
        } finally {
            if (staging.exists() && !removeStaging(staging)) {
                PINNED_BYTES.remove(pinnedDirectory);
            }
        }
    }

    private long pinnedBytes() throws IOException {
        Long cached = PINNED_BYTES.get(pinnedDirectory);
        if (cached != null) {
            return cached;
        }
        if (!pinnedDirectory.exists()) {
            return 0;
        }
        File[] entries = pinnedDirectory.listFiles();
        if (entries == null) {
            throw new IOException("Offline asset directory is unavailable");
        }
        long bytes = 0;
        for (File entry : entries) {
            if (entry.getName().startsWith(PINNED_STAGING_PREFIX) && removeStaging(entry)) {
                continue;
            }
            bytes += new File(entry, PINNED_BODY).length() + new File(entry, PINNED_META).length();
        }
        PINNED_BYTES.put(pinnedDirectory, bytes);
        return bytes;
    }

    private static void copyAndSync(File source, File destination) throws IOException {
        try (FileOutputStream output = new FileOutputStream(destination)) {
            Files.copy(source.toPath(), output);
            output.getFD().sync();
        }
    }

    private static boolean removeStaging(File staging) {
        new File(staging, PINNED_BODY).delete();
        new File(staging, PINNED_META).delete();
        return staging.delete();
    }

    private void prune(File protectedBody) {
        File[] entries = directory.listFiles();
        if (entries == null) {
            return;
        }
        long bytes = 0;
        int count = 0;
        for (File entry : entries) {
            String name = entry.getName();
            if (name.endsWith(".part")) {
                if (System.currentTimeMillis() - entry.lastModified() > TimeUnit.DAYS.toMillis(1)) {
                    entry.delete();
                }
            } else if (name.endsWith(".body")) {
                File meta = file(name.substring(0, name.length() - 5), ".meta");
                if (!meta.isFile()) {
                    entry.delete();
                } else {
                    count++;
                    bytes += entry.length() + meta.length();
                }
            } else if (name.endsWith(".meta") && !file(name.substring(0, name.length() - 5), ".body").isFile()) {
                entry.delete();
            }
        }
        if (bytes <= MAX_CACHE_BYTES && count <= MAX_CACHE_ENTRIES) {
            return;
        }
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified));
        for (File entry : entries) {
            String name = entry.getName();
            if (name.endsWith(".body") && !entry.equals(protectedBody) && entry.isFile()) {
                File meta = file(name.substring(0, name.length() - 5), ".meta");
                long size = entry.length() + meta.length();
                if (entry.delete()) {
                    meta.delete();
                    bytes -= size;
                    count--;
                    if (bytes <= MAX_CACHE_BYTES && count <= MAX_CACHE_ENTRIES) {
                        return;
                    }
                }
            }
        }
    }

    private File file(String key, String suffix) {
        return new File(directory, key + suffix);
    }

    private static void checkDeadline(long start) throws IOException {
        WikiDataSource.checkInterrupted();
        if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(15)) {
            throw new IOException("Asset download timed out");
        }
    }

    static String mime(Kind kind, URI url, String header) {
        String type = header == null ? "" : header.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return switch (kind) {
            case STYLE -> "text/css".equals(type) || ("text/plain".equals(type)
                    && url.getRawPath().startsWith("/local--code/")) ? "text/css" : null;
            case IMAGE -> IMAGE_TYPES.contains(type) ? type : null;
            case FONT -> FONT_TYPES.contains(type) ? type
                    : ("application/octet-stream".equals(type) && looksLikeFont(url) ? type : null);
            case AUDIO -> AUDIO_TYPES.contains(type) ? type : null;
            case SCRIPT -> SCRIPT_TYPES.contains(type) ? type : null;
            case EMBED -> "text/html".equals(type) ? type : null;
        };
    }

    private static String digest(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            char[] hex = "0123456789abcdef".toCharArray();
            char[] result = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                result[i * 2] = hex[(digest[i] & 0xff) >>> 4];
                result[i * 2 + 1] = hex[digest[i] & 0xf];
            }
            return new String(result);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
