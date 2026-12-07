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

/** Bounded, streaming HTTP access to the static SCP dataset. */
final class WikiDataSource implements AutoCloseable {
    record Validators(String etag, String lastModified) {
        static final Validators NONE = new Validators(null, null);
    }

    private static final String BASE = "https://scp-data.tedivm.com/data/scp/";
    private static final long MAX_BYTES = 128L * 1024 * 1024;
    private static final long MAX_NANOS = TimeUnit.SECONDS.toNanos(90);

    private final HttpURLConnection connection;
    private final boolean notModified;
    private final long deadline;

    private WikiDataSource(HttpURLConnection connection, boolean notModified, long deadline) {
        this.connection = connection;
        this.notModified = notModified;
        this.deadline = deadline;
    }

    static WikiDataSource open(String path, Validators validators) throws IOException {
        checkInterrupted();
        HttpURLConnection connection = (HttpURLConnection) new URL(BASE + path).openConnection();
        long deadline = System.nanoTime() + MAX_NANOS;
        connection.setConnectTimeout(8_000);
        connection.setReadTimeout(12_000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept", "application/json");
        if (validators.etag() != null) {
            connection.setRequestProperty("If-None-Match", validators.etag());
        }
        if (validators.lastModified() != null) {
            connection.setRequestProperty("If-Modified-Since", validators.lastModified());
        }
        try {
            int status = connection.getResponseCode();
            boolean notModified = status == HttpURLConnection.HTTP_NOT_MODIFIED
                    && (validators.etag() != null || validators.lastModified() != null);
            if (!notModified && status != HttpURLConnection.HTTP_OK) {
                throw new IOException("SCP Data API returned HTTP " + status + " for " + path);
            }
            return new WikiDataSource(connection, notModified, deadline);
        } catch (IOException e) {
            connection.disconnect();
            throw e;
        }
    }

    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("SCP dataset download was cancelled");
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
        // Android's HttpURLConnection negotiates and decodes gzip automatically.
        InputStream input = new BoundedInput(connection.getInputStream(), deadline);
        return new JsonReader(new InputStreamReader(input, StandardCharsets.UTF_8));
    }

    @Override
    public void close() {
        connection.disconnect();
    }

    private static final class BoundedInput extends FilterInputStream {
        private final long deadline;
        private long bytes;

        BoundedInput(InputStream input, long deadline) {
            super(input);
            this.deadline = deadline;
        }

        @Override
        public int read() throws IOException {
            checkInterrupted();
            int value = super.read();
            checkLimits(value == -1 ? 0 : 1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            checkInterrupted();
            int count = super.read(buffer, offset, length);
            checkLimits(Math.max(0, count));
            return count;
        }

        private void checkLimits(int count) throws IOException {
            checkInterrupted();
            bytes += count;
            if (bytes > MAX_BYTES) {
                throw new IOException("SCP dataset response is too large");
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new IOException("SCP dataset download timed out");
            }
        }
    }
}
