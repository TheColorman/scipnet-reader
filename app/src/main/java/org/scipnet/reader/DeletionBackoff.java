package org.scipnet.reader;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Per-article retry deadlines, using elapsed realtime rather than the wall clock. */
final class DeletionBackoff {
    private static final long INITIAL = TimeUnit.SECONDS.toMillis(5);
    private static final long MAX = TimeUnit.MINUTES.toMillis(5);
    private record Retry(long delay, long at) {}
    private final Map<String, Retry> retries = new HashMap<>();

    long remaining(String slug, long now) {
        Retry retry = retries.get(slug);
        return retry == null ? 0 : Math.max(0, retry.at() - now);
    }

    long failed(String slug, long now) {
        Retry previous = retries.get(slug);
        long delay = previous == null ? INITIAL : Math.min(MAX, previous.delay() * 2);
        retries.put(slug, new Retry(delay, now + delay));
        return delay;
    }

    void completed(String slug) {
        retries.remove(slug);
    }
}
