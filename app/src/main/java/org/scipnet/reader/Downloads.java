package org.scipnet.reader;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Owns the process-wide download limits and resumes unfinished work from the queue. */
final class Downloads {
    enum State { QUEUED, RUNNING, COMPLETE, PARTIAL, FAILED, CANCELLED }
    record Item(String slug, String title, long updatedAt, long bytes) {}
    record Job(long id, String slug, String title, int depth, State state, int saved,
               int failed, int pending, boolean limited, long updatedAt) {}
    record Snapshot(List<Item> items, List<Job> jobs, long bytes) {}

    static final int MAX_ACTIVE_JOBS = 8;
    private static final String TAG = "ScipnetDownloads";
    private static Downloads instance;

    private final Context context;
    private final ConnectivityManager network;
    private final DownloadQueue queue;
    private final WikiRepository repository;
    private final WikiOfflineAssets assets;
    private final ScheduledExecutorService coordinator = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService workers = Executors.newFixedThreadPool(DownloadSettings.MAX_PARALLELISM);
    private final Worker[] active = new Worker[DownloadSettings.MAX_PARALLELISM];
    private final long[] lastFinished = new long[DownloadSettings.MAX_PARALLELISM];
    private ScheduledFuture<?> wakeup;
    private ScheduledFuture<?> deletionRetry;
    private long deletionRetryAt;
    private final DeletionBackoff deletionBackoff = new DeletionBackoff();
    private DownloadService service;
    private int serviceStartId;
    private boolean startingService;
    private boolean recovered;
    private boolean paused;
    private final Set<Long> notifiedJobs = new HashSet<>();
    private final Map<String, List<Consumer<Boolean>>> deletingItems = new HashMap<>();
    private final Map<Long, List<Consumer<Boolean>>> deletingJobs = new HashMap<>();
    private final Set<String> deletedFiles = new HashSet<>();

    private Downloads(Context context) {
        this.context = context;
        queue = new DownloadQueue(context);
        repository = new WikiRepository(context);
        assets = new WikiOfflineAssets(context);
        network = context.getSystemService(ConnectivityManager.class);
        if (network != null) {
            network.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network available) {
                    post(() -> {
                        startServiceIfNeeded();
                        dispatch();
                    });
                }

                @Override
                public void onLost(Network lost) {
                    post(() -> {
                        if (!online()) {
                            interruptWorkers();
                        }
                        dispatch();
                    });
                }
            });
        }
    }

    private static synchronized Downloads get(Context context) {
        if (instance == null) {
            instance = new Downloads(context.getApplicationContext());
        }
        return instance;
    }

    static void resume(Context context) {
        Downloads downloads = get(context);
        downloads.post(() -> {
            downloads.paused = false;
            downloads.startServiceIfNeeded();
            downloads.dispatch();
        });
    }

    static void enqueue(Context context, String slug, String title, int depth, Consumer<Boolean> result) {
        Downloads downloads = get(context);
        downloads.coordinator.execute(() -> {
            boolean accepted = false;
            try {
                downloads.recover();
                String target = WikiRepository.normalizePageTarget(slug);
                if (target != null && depth >= 0 && depth <= DownloadSettings.MAX_DEPTH) {
                    String label = title == null || title.trim().isEmpty() ? target : title;
                    accepted = downloads.queue.enqueue(target, label, depth, MAX_ACTIVE_JOBS);
                }
                if (accepted) {
                    downloads.paused = false;
                    downloads.startServiceIfNeeded();
                    downloads.dispatch();
                }
            } catch (RuntimeException exception) {
                Log.w(TAG, "Could not queue download", exception);
                downloads.scheduleRecovery();
            }
            boolean queued = accepted;
            downloads.context.getMainExecutor().execute(() -> result.accept(queued));
        });
    }

    static void cancel(Context context, long id) {
        Downloads downloads = get(context);
        downloads.post(() -> {
            downloads.queue.cancel(id);
            downloads.notifyFinished(id);
            for (Worker worker : downloads.active) {
                if (worker != null && worker.task.jobId() == id) {
                    worker.stop(Stop.CANCEL);
                }
            }
            downloads.dispatch();
        });
    }

    /**
     * Completes on the main thread after any worker using this article has stopped.
     * Pinned assets are shared without ownership records, so they cannot safely be removed here.
     * Another queued request may subsequently download the same article again.
     * Once deletion is recorded, transient failures are retried and the callback waits for completion.
     */
    static void deleteItem(Context context, String slug, Consumer<Boolean> result) {
        Downloads downloads = get(context);
        downloads.coordinator.execute(() -> {
            try {
                downloads.recover();
                String target = WikiRepository.normalizePageTarget(slug);
                if (target == null) {
                    downloads.answer(result, false);
                    return;
                }
                downloads.queue.beginDeleteItem(target);
                downloads.deletingItems.computeIfAbsent(target, ignored -> new ArrayList<>()).add(result);
            } catch (RuntimeException exception) {
                Log.w(TAG, "Could not delete downloaded article", exception);
                downloads.scheduleRecovery();
                downloads.answer(result, false);
                return;
            }
            downloads.settleDeletions();
            downloads.post(downloads::dispatch);
        });
    }

    /**
     * Cancels remaining work and removes its history and exclusively owned articles.
     * Once deletion is recorded, transient failures are retried and the callback waits for completion.
     */
    static void deleteJob(Context context, long id, Consumer<Boolean> result) {
        Downloads downloads = get(context);
        downloads.coordinator.execute(() -> {
            try {
                downloads.recover();
                downloads.queue.beginDeleteJob(id);
                downloads.deletingJobs.computeIfAbsent(id, ignored -> new ArrayList<>()).add(result);
                for (Worker worker : downloads.active) {
                    if (worker != null && worker.task.jobId() == id) {
                        worker.stop(Stop.CANCEL);
                    }
                }
            } catch (RuntimeException exception) {
                Log.w(TAG, "Could not delete download request", exception);
                downloads.scheduleRecovery();
                downloads.answer(result, false);
                return;
            }
            downloads.settleDeletions();
            downloads.post(downloads::dispatch);
        });
    }

    private void answer(Consumer<Boolean> result, boolean success) {
        context.getMainExecutor().execute(() -> result.accept(success));
    }

    private void settleDeletions() {
        // A failed worker write may still need its task to reconcile a saved file.
        if (!recovered) {
            return;
        }
        Set<String> busySlugs = new HashSet<>();
        Set<Long> busyJobs = new HashSet<>();
        for (Worker worker : active) {
            if (worker != null) {
                busySlugs.add(worker.task.slug());
                busyJobs.add(worker.task.jobId());
            }
        }
        List<String> pendingItems;
        List<Long> pendingJobs;
        try {
            pendingJobs = queue.deletingJobIds();
            for (long id : pendingJobs) {
                if (!busyJobs.contains(id)) {
                    queue.prepareDeleteJob(id);
                }
            }
            pendingItems = queue.deletingItems();
        } catch (RuntimeException exception) {
            Log.w(TAG, "Could not read pending article deletions", exception);
            recovered = false;
            scheduleRecovery();
            return;
        }
        for (String slug : pendingItems) {
            if (busySlugs.contains(slug)) {
                continue;
            }
            long now = SystemClock.elapsedRealtime();
            long remaining = deletionBackoff.remaining(slug, now);
            if (remaining > 0) {
                scheduleDeletionRetry(remaining);
                continue;
            }
            boolean success = false;
            try {
                if (queue.cancelAutomaticDeletionIfOwned(slug)) {
                    deletionBackoff.completed(slug);
                    continue;
                }
                if (repository.deleteDownload(slug)) {
                    deletedFiles.add(slug);
                }
                boolean metadata = queue.finishDeleteItem(slug);
                success = deletedFiles.remove(slug) || metadata;
                deletionBackoff.completed(slug);
            } catch (IOException | RuntimeException exception) {
                Log.w(TAG, "Could not delete downloaded article", exception);
                scheduleDeletionRetry(deletionBackoff.failed(slug, now));
                continue;
            }
            List<Consumer<Boolean>> callbacks = deletingItems.remove(slug);
            if (callbacks != null) {
                for (Consumer<Boolean> callback : callbacks) {
                    answer(callback, success);
                }
            }
        }
        for (Long id : pendingJobs) {
            if (busyJobs.contains(id)) {
                continue;
            }
            boolean success = false;
            try {
                success = queue.deleteJob(id);
                if (!success) {
                    continue;
                }
                notifiedJobs.remove(id);
            } catch (RuntimeException exception) {
                Log.w(TAG, "Could not delete download request", exception);
                recovered = false;
                scheduleRecovery();
                return;
            }
            List<Consumer<Boolean>> callbacks = deletingJobs.remove(id);
            if (callbacks != null) {
                for (Consumer<Boolean> callback : callbacks) {
                    answer(callback, success);
                }
            }
        }
        // A request that was already absent has no durable marker.
        for (Long id : new ArrayList<>(deletingJobs.keySet())) {
            if (!pendingJobs.contains(id) && !busyJobs.contains(id)) {
                for (Consumer<Boolean> callback : deletingJobs.remove(id)) {
                    answer(callback, false);
                }
            }
        }
    }

    static void snapshot(Context context, Consumer<Snapshot> result) {
        Downloads downloads = get(context);
        downloads.coordinator.execute(() -> {
            Snapshot snapshot = null;
            try {
                downloads.recover();
                long bytes = downloads.repository.downloadStorageBytes()
                        + WikiOfflineAssets.storedBytes(downloads.context);
                snapshot = downloads.queue.snapshot(bytes);
            } catch (IOException | RuntimeException exception) {
                Log.w(TAG, "Could not read downloads", exception);
                downloads.scheduleRecovery();
            }
            Snapshot answer = snapshot;
            downloads.context.getMainExecutor().execute(() -> result.accept(answer));
        });
    }

    static void attach(DownloadService service, int startId) {
        Downloads downloads = get(service);
        downloads.post(() -> {
            downloads.service = service;
            downloads.serviceStartId = startId;
            downloads.startingService = false;
            downloads.dispatch();
        });
    }

    static void detach(DownloadService service) {
        Downloads downloads = get(service);
        downloads.post(() -> {
            if (downloads.service == service) {
                downloads.service = null;
                downloads.startingService = false;
            }
        });
    }

    static void pause(DownloadService service) {
        Downloads downloads = get(service);
        downloads.post(() -> {
            downloads.paused = true;
            downloads.interruptWorkers();
            downloads.dispatch();
        });
    }

    private void interruptWorkers() {
        for (Worker worker : active) {
            if (worker != null) {
                worker.stop(Stop.PAUSE);
            }
        }
    }

    private void post(Runnable action) {
        coordinator.execute(() -> {
            try {
                recover();
                action.run();
            } catch (RuntimeException exception) {
                Log.w(TAG, "Could not update download queue", exception);
                scheduleRecovery();
            }
        });
    }

    private void recover() {
        if (!recovered && !hasActiveWorkers()) {
            DownloadRecovery.Results results = DownloadRecovery.collect(queue.interruptedSlugs(),
                    repository::savedDownload,
                    (slug, exception) -> Log.w(TAG, "Could not read interrupted download " + slug, exception));
            queue.recover(results.saved(), results.unreadable());
            recovered = true;
            settleDeletions();
        }
    }

    private void scheduleDeletionRetry(long delay) {
        long at = SystemClock.elapsedRealtime() + delay;
        if (deletionRetry != null && !deletionRetry.isDone()) {
            if (deletionRetryAt <= at) {
                return;
            }
            deletionRetry.cancel(false);
        }
        deletionRetryAt = at;
        deletionRetry = coordinator.schedule(() -> {
            deletionRetry = null;
            try {
                recover();
                if (recovered) {
                    settleDeletions();
                } else {
                    scheduleDeletionRetry(TimeUnit.SECONDS.toMillis(5));
                }
                startServiceIfNeeded();
                dispatch();
            } catch (RuntimeException exception) {
                Log.w(TAG, "Could not retry article deletion", exception);
                scheduleRecovery();
                scheduleDeletionRetry(TimeUnit.SECONDS.toMillis(5));
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    private boolean hasActiveWorkers() {
        for (Worker worker : active) {
            if (worker != null) {
                return true;
            }
        }
        return false;
    }

    private void scheduleRecovery() {
        if (!recovered && !hasActiveWorkers() && (wakeup == null || wakeup.isDone())) {
            wakeup = coordinator.schedule(() -> post(() -> {
                startServiceIfNeeded();
                dispatch();
            }), 5, TimeUnit.SECONDS);
        }
    }

    private boolean online() {
        return network == null || network.getActiveNetwork() != null;
    }

    private void startServiceIfNeeded() {
        if (!recovered || service != null || startingService || paused || !queue.hasWork()) {
            return;
        }
        startingService = true;
        context.getMainExecutor().execute(() -> {
            try {
                context.startForegroundService(new Intent(context, DownloadService.class));
            } catch (IllegalStateException | SecurityException restricted) {
                // Wait for the next foreground resume if Android disallows a background start.
                post(() -> startingService = false);
            }
        });
    }

    private void stopServiceIfIdle() {
        if (service != null) {
            DownloadService stopping = service;
            int startId = serviceStartId;
            service = null;
            context.getMainExecutor().execute(() -> stopping.stopSelf(startId));
        }
    }

    private void dispatch() {
        if (wakeup != null) {
            wakeup.cancel(false);
            wakeup = null;
        }
        Set<String> busy = new HashSet<>();
        int running = 0;
        for (Worker worker : active) {
            if (worker != null) {
                running++;
                busy.add(worker.task.slug());
            }
        }
        busy.addAll(deletingItems.keySet());
        if (!recovered) {
            scheduleRecovery();
            return;
        }
        if (service != null && queue.hasWork()) {
            DownloadService current = service;
            List<Job> jobs = queue.snapshot(0).jobs();
            boolean connected = online();
            boolean isPaused = paused;
            context.getMainExecutor().execute(() -> current.update(jobs, connected, isPaused));
        }
        if (paused || !queue.hasWork()) {
            if (running == 0) {
                stopServiceIfIdle();
            }
            return;
        }
        if (service == null || !online()) {
            return;
        }
        DownloadSettings settings = DownloadSettings.read(context);
        int parallelism = settings.parallelism();
        long cooldown = TimeUnit.SECONDS.toMillis(settings.cooldownSeconds());
        long now = SystemClock.elapsedRealtime();
        long next = Long.MAX_VALUE;
        for (int slot = 0; slot < parallelism && running < parallelism; slot++) {
            if (active[slot] != null) {
                continue;
            }
            long available = lastFinished[slot] == 0 ? 0 : lastFinished[slot] + cooldown;
            if (available > now) {
                next = Math.min(next, available);
                continue;
            }
            DownloadQueue.Task task = queue.claim(busy);
            if (task == null) {
                break;
            }
            // Persist provenance before a worker can create a file. A crash before
            // this point leaves NULL, which recovery treats conservatively.
            try {
                queue.recordPreexisting(task, repository.downloadMayExist(task.slug()));
            } catch (RuntimeException failedWrite) {
                recovered = false;
                throw failedWrite;
            }
            Worker worker = new Worker(slot, task);
            active[slot] = worker;
            busy.add(task.slug());
            running++;
            workers.execute(() -> download(worker));
        }
        if (next != Long.MAX_VALUE && running < parallelism) {
            wakeup = coordinator.schedule(() -> post(this::dispatch), next - now, TimeUnit.MILLISECONDS);
        }
    }

    private void download(Worker worker) {
        DownloadQueue.Saved saved = null;
        List<String> links = List.of();
        boolean assetsComplete = false;
        boolean storageFull = false;
        boolean skipped = false;
        try {
            if (worker.start()) {
                WikiRepository.Downloaded stored = repository.downloadPage(worker.task.slug(), worker.task.distance() > 0);
                skipped = stored == null;
                if (!skipped) {
                    WikiRepository.Page page = stored.page();
                    saved = new DownloadQueue.Saved(page.slug(), page.title(), stored.bytes());
                    boolean follow = worker.task.distance() < worker.task.maxDepth();
                    WikiOfflineAssets.Result offline = assets.download(page, follow);
                    links = follow ? normalizedLinks(offline.links()) : List.of();
                    assetsComplete = offline.assetsComplete();
                }
            }
        } catch (WikiRepository.DownloadStorageFull quota) {
            storageFull = true;
        } catch (IOException | RuntimeException exception) {
            if (!Thread.currentThread().isInterrupted()) {
                Log.w(TAG, "Could not complete download of " + worker.task.slug(), exception);
            }
        } finally {
            worker.finished();
            Thread.interrupted(); // Do not carry a cancelled job's interrupt into later work.
            DownloadQueue.Saved result = saved;
            List<String> targets = links;
            boolean complete = assetsComplete;
            boolean limited = storageFull;
            boolean ignored = skipped;
            post(() -> finish(worker, result, targets, complete, limited, ignored));
        }
    }

    private static List<String> normalizedLinks(List<String> links) {
        List<String> targets = new ArrayList<>(links.size());
        for (String link : links) {
            String target = WikiRepository.normalizePageTarget(link);
            if (target != null) {
                targets.add(target);
            }
        }
        return targets;
    }

    private void finish(Worker worker, DownloadQueue.Saved saved, List<String> links, boolean assetsComplete,
                        boolean storageFull, boolean skipped) {
        active[worker.slot] = null;
        lastFinished[worker.slot] = SystemClock.elapsedRealtime();
        try {
            if (saved == null && !skipped) {
                // A write can succeed just before an interrupt or later I/O failure.
                // Reconcile it before the running task (and its ownership) is cleared.
                try {
                    saved = repository.savedDownload(worker.task.slug());
                } catch (IOException | RuntimeException unreadable) {
                    recovered = false;
                    throw new IllegalStateException("Could not reconcile downloaded article", unreadable);
                }
            }
            if (worker.reason() == Stop.PAUSE) {
                queue.retry(worker.task, saved);
            } else {
                queue.finish(worker.task, saved, links, assetsComplete, storageFull, skipped);
                notifyFinished(worker.task.jobId());
            }
        } catch (RuntimeException failedWrite) {
            recovered = false;
            throw failedWrite;
        } finally {
            if (recovered) {
                settleDeletions();
            }
            dispatch();
        }
    }

    private void notifyFinished(long id) {
        for (Job job : queue.snapshot(0).jobs()) {
            if (job.id() == id && job.state() != State.RUNNING && job.state() != State.QUEUED
                    && notifiedJobs.add(id)) {
                context.getMainExecutor().execute(() -> DownloadService.finished(context, job));
                break;
            }
        }
    }

    private enum Stop { NONE, PAUSE, CANCEL }

    private static final class Worker {
        final int slot;
        final DownloadQueue.Task task;
        private Thread thread;
        private Stop reason = Stop.NONE;

        Worker(int slot, DownloadQueue.Task task) {
            this.slot = slot;
            this.task = task;
        }

        synchronized boolean start() {
            if (reason != Stop.NONE) {
                return false;
            }
            thread = Thread.currentThread();
            return true;
        }

        synchronized void stop(Stop requested) {
            if (reason != Stop.CANCEL) {
                reason = requested;
            }
            if (thread != null) {
                thread.interrupt();
            }
        }

        synchronized void finished() {
            thread = null;
        }

        synchronized Stop reason() {
            return reason;
        }
    }
}
