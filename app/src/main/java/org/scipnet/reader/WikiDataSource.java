package org.scipnet.reader;

import android.util.JsonReader;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Bounded, streaming HTTP access to the SCP Data API and canonical Wiki pages. */
final class WikiDataSource implements AutoCloseable {
    record Validators(String etag, String lastModified) {
        static final Validators NONE = new Validators(null, null);
    }

    private static final String BASE = "https://scp-data.tedivm.com/data/scp/";
    static final String WIKI = "https://scp-wiki.wikidot.com/";
    private static final Pattern WIKI_PAGE_SLUG =
            Pattern.compile("[a-z0-9][a-z0-9_-]*(?::[a-z0-9][a-z0-9_-]*)?");
    private static final long MAX_DATA_BYTES = 128L * 1024 * 1024;
    private static final long MAX_WIKI_BYTES = 4L * 1024 * 1024;

    private final HttpURLConnection connection;
    private final boolean notModified;
    private final long deadline;
    private final long maxBytes;

    private WikiDataSource(HttpURLConnection connection, boolean notModified, long deadline,
                           long maxBytes) {
        this.connection = connection;
        this.notModified = notModified;
        this.deadline = deadline;
        this.maxBytes = maxBytes;
    }

    static WikiDataSource open(String path, Validators validators) throws IOException {
        return open(BASE + path, validators, false);
    }

    static WikiDataSource openWikiPage(String path) throws IOException {
        // Only fetch public articles and supported listing routes from the canonical Wiki.
        if (!WikiHubRoute.isTalesListing(path) && (path == null || path.length() > 200
                || !WIKI_PAGE_SLUG.matcher(path).matches()
                || path.startsWith("system:") || path.startsWith("forum:") || path.startsWith("random:"))) {
            throw new IOException("Invalid canonical Wiki page path");
        }
        return open(WIKI + path, Validators.NONE, true);
    }

    private static WikiDataSource open(String address, Validators validators, boolean wikiPage)
            throws IOException {
        checkInterrupted();
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        // The deadline is checked between reads; socket timeouts also bound stalled I/O.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(wikiPage ? 30 : 90);
        connection.setConnectTimeout(8_000);
        connection.setReadTimeout(12_000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept", wikiPage ? "text/html" : "application/json");
        if (validators.etag() != null) {
            connection.setRequestProperty("If-None-Match", validators.etag());
        }
        if (validators.lastModified() != null) {
            connection.setRequestProperty("If-Modified-Since", validators.lastModified());
        }
        try {
            int status = connection.getResponseCode();
            checkInterrupted();
            boolean notModified = status == HttpURLConnection.HTTP_NOT_MODIFIED
                    && (validators.etag() != null || validators.lastModified() != null);
            if (!notModified && status != HttpURLConnection.HTTP_OK) {
                throw new IOException((wikiPage ? "SCP Wiki" : "SCP Data API")
                        + " returned HTTP " + status + " for " + connection.getURL().getPath());
            }
            if (wikiPage) {
                String type = connection.getContentType();
                if (type == null || !"text/html".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
                    throw new IOException("SCP Wiki did not return an HTML page");
                }
            }
            return new WikiDataSource(connection, notModified, deadline,
                    wikiPage ? MAX_WIKI_BYTES : MAX_DATA_BYTES);
        } catch (IOException e) {
            connection.disconnect();
            throw e;
        }
    }

    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("SCP download was cancelled");
        }
    }

    boolean notModified() {
        return notModified;
    }

    Validators validators() {
        return new Validators(connection.getHeaderField("ETag"),
                connection.getHeaderField("Last-Modified"));
    }

    JsonReader reader() throws IOException {
        return new JsonReader(new InputStreamReader(body(), StandardCharsets.UTF_8));
    }

    InputStream body() throws IOException {
        checkInterrupted();
        // Android's HttpURLConnection negotiates and decodes gzip automatically.
        return new BoundedInput(connection.getInputStream(), deadline, maxBytes);
    }

    @Override
    public void close() {
        connection.disconnect();
    }

    private static final class BoundedInput extends FilterInputStream {
        private final long deadline;
        private final long maxBytes;
        private long bytes;

        BoundedInput(InputStream input, long deadline, long maxBytes) {
            super(input);
            this.deadline = deadline;
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            checkLimits(0);
            int value = super.read();
            checkLimits(value == -1 ? 0 : 1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            checkLimits(0);
            int count = super.read(buffer, offset, length);
            checkLimits(Math.max(0, count));
            return count;
        }

        private void checkLimits(int count) throws IOException {
            checkInterrupted();
            bytes += count;
            if (bytes > maxBytes) {
                throw new IOException("SCP response is too large");
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new IOException("SCP download timed out");
            }
        }
    }
}
