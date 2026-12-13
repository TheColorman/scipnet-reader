package org.scipnet.reader;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/** A single HTTP byte range over a complete, validated cached audio file. */
final class WikiAudioRange {
    enum Status { IGNORE, UNSATISFIABLE, PARTIAL }
    record Range(long start, long end) {
        long length() { return end - start + 1; }
    }
    record Selection(Status status, Range range, boolean explicitStart) {}

    static Selection select(String header, String ifRange, long size) {
        // No validators are supplied for these private responses.
        if (ifRange != null || header == null || !header.startsWith("bytes="))
            return new Selection(Status.IGNORE, null, false);
        String spec = header.substring(6);
        if (!spec.matches("[0-9]*-[0-9]*") || spec.equals("-"))
            return new Selection(Status.IGNORE, null, false);
        String[] parts = spec.split("-", -1);
        try {
            if (parts[0].isEmpty()) {
                long suffix = Long.parseLong(parts[1]);
                return suffix <= 0 || size <= 0
                        ? new Selection(Status.UNSATISFIABLE, null, false)
                        : new Selection(Status.PARTIAL, new Range(Math.max(0, size - suffix), size - 1), false);
            }
            long start = Long.parseLong(parts[0]);
            long end = parts[1].isEmpty() ? size - 1 : Math.min(Long.parseLong(parts[1]), size - 1);
            if (!parts[1].isEmpty() && Long.parseLong(parts[1]) < start)
                return new Selection(Status.IGNORE, null, false);
            return start >= size
                    ? new Selection(Status.UNSATISFIABLE, null, true)
                    : new Selection(Status.PARTIAL, new Range(start, end), true);
        } catch (NumberFormatException invalid) {
            return new Selection(Status.IGNORE, null, false);
        }
    }

    /** WebView may skip explicit range offsets a second time on intercepted 206 streams.
     * The prefix is skippable only: readers that do not skip still see the correct body.
     * Audio files are limited to 32 MiB, so available() cannot overflow.
     */
    static InputStream webViewPrefix(InputStream body, long prefix) {
        return new FilterInputStream(body) {
            long remaining = prefix;
            @Override public long skip(long n) throws IOException {
                if (n <= 0) return 0;
                if (remaining > 0) {
                    long skipped = Math.min(n, remaining);
                    remaining -= skipped;
                    return skipped;
                }
                return in.skip(n);
            }
            @Override public int available() throws IOException {
                return (int) Math.min(Integer.MAX_VALUE, remaining + in.available());
            }
        };
    }
}
