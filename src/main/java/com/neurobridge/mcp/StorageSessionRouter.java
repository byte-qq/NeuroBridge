package com.neurobridge.mcp;

import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Spot;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Owns the active per-session {@link StorageStore} and dispatches all disk I/O onto the
 * supplied single-thread scheduler/executor.
 *
 * <p>Routine {@link #remember(Path, Entry)} calls coalesce within a fixed window measured from
 * the first pending change ({@link #DEFAULT_COALESCE_MS} in production) without postponing
 * indefinitely under continuous traffic. Explicit {@link #flush(Path)},
 * {@link #snapshotNow(StorageStore, Path)}, {@link #flushAndInvalidate(Path)} and
 * {@link #flushAndResetSession(Path)} bypass the batching delay and invalidate any stale
 * delayed callback token.
 *
 * <p>On logout, {@link #flushAndResetSession(Path)} rotates {@code current} synchronously
 * (no disk I/O on the game thread), retires delayed callbacks for the old store and queues
 * the old store's final flush + reset on the executor. Subsequent new-world observations
 * capture the new store and cannot be wiped by a delayed reset or timer for the retiring session.
 *
 * <p>Residual same-path disk race: if a retiring world is deleted and recreated at the exact
 * same {@link Path} externally before the retiring store's already-queued flush finishes on
 * the IO thread, that delayed write targets the path without a world-instance token on disk.
 * Single-thread ordering ensures new-session reads/writes run after the retiring flush completes.
 */
final class StorageSessionRouter {
    static final long DEFAULT_COALESCE_MS = 200L;

    @FunctionalInterface
    interface FailureHandler {
        void onFailure(Path file, IOException error);
    }

    @FunctionalInterface
    interface Cancellable {
        void cancel();
    }

    interface Scheduler {
        void execute(Runnable task);
        Cancellable schedule(Runnable task, long delayMs);
    }

    private record DelayedTask(long token, Cancellable handle) {}

    private final StorageStore.IndexIo io;
    private final Scheduler scheduler;
    private final FailureHandler failures;
    private final long coalesceMs;
    private final Object sessionLock = new Object();
    private final Map<StorageStore, Map<Path, DelayedTask>> delayedTasks = new IdentityHashMap<>();
    private StorageStore current;

    StorageSessionRouter(StorageStore.IndexIo io, Executor executor, FailureHandler failures) {
        this(io, immediateScheduler(executor), failures, 0L);
    }

    StorageSessionRouter(StorageStore.IndexIo io, Scheduler scheduler, FailureHandler failures, long coalesceMs) {
        this.io = io;
        this.scheduler = scheduler;
        this.failures = failures;
        this.coalesceMs = Math.max(0L, coalesceMs);
        this.current = new StorageStore(io);
    }

    static Scheduler scheduled(ScheduledExecutorService executor) {
        return new Scheduler() {
            @Override
            public void execute(Runnable task) {
                executor.execute(task);
            }

            @Override
            public Cancellable schedule(Runnable task, long delayMs) {
                ScheduledFuture<?> future = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
                return () -> future.cancel(false);
            }
        };
    }

    private static Scheduler immediateScheduler(Executor executor) {
        return new Scheduler() {
            @Override
            public void execute(Runnable task) {
                executor.execute(task);
            }

            @Override
            public Cancellable schedule(Runnable task, long delayMs) {
                executor.execute(task);
                return () -> {};
            }
        };
    }

    private static Path normalize(Path file) {
        return file.toAbsolutePath().normalize();
    }

    StorageStore currentStore() {
        synchronized (sessionLock) {
            return current;
        }
    }

    void remember(Path file, Entry entry) {
        Path normalized = normalize(file);
        StorageStore owner;
        long token;
        synchronized (sessionLock) {
            owner = current;
            token = owner.enqueueDelayed(normalized, entry);
        }
        if (token <= 0L) return;
        if (coalesceMs <= 0L) {
            scheduler.execute(() -> runDelayedFlush(owner, normalized, token));
            return;
        }
        Cancellable handle = scheduler.schedule(() -> runDelayedFlush(owner, normalized, token), coalesceMs);
        if (handle != null) {
            registerDelayedTask(owner, normalized, token, handle);
        }
    }

    void flush(Path file) {
        if (file == null) return;
        Path normalized = normalize(file);
        StorageStore owner = currentStore();
        boolean submit = owner.scheduleFlushIfPending(normalized);
        cancelStaleDelayedTask(owner, normalized);
        if (submit) {
            scheduler.execute(() -> {
                flushSafely(owner, normalized);
                cancelStaleDelayedTask(owner, normalized);
            });
        }
    }

    void flushAndInvalidate(Path file) {
        StorageStore owner = currentStore();
        Path normalized = file == null ? null : normalize(file);
        if (normalized != null) {
            owner.scheduleFlushIfPending(normalized);
            cancelStaleDelayedTask(owner, normalized);
        }
        scheduler.execute(() -> {
            if (normalized != null) {
                flushSafely(owner, normalized);
                cancelStaleDelayedTask(owner, normalized);
            }
            owner.invalidateAll();
        });
    }

    void flushAndResetSession(Path file) {
        Path normalized = file == null ? null : normalize(file);
        StorageStore retiring;
        List<Cancellable> toCancel = List.of();
        synchronized (sessionLock) {
            retiring = current;
            current = new StorageStore(io);
            retiring.beginRetirement();
            Map<Path, DelayedTask> map = delayedTasks.remove(retiring);
            if (map != null && !map.isEmpty()) {
                toCancel = new ArrayList<>(map.size());
                for (DelayedTask task : map.values()) {
                    toCancel.add(task.handle);
                }
            }
        }
        for (Cancellable handle : toCancel) {
            handle.cancel();
        }
        scheduler.execute(() -> {
            if (normalized != null) flushSafely(retiring, normalized);
            retiring.resetSession();
        });
    }

    StorageStore captureForSnapshot() {
        return currentStore();
    }

    Map<Spot, Entry> snapshotNow(StorageStore owner, Path file) throws IOException {
        Path normalized = normalize(file);
        try {
            return owner.snapshot(normalized);
        } finally {
            cancelStaleDelayedTask(owner, normalized);
        }
    }

    private void runDelayedFlush(StorageStore owner, Path normalized, long token) {
        removeDelayedTask(owner, normalized, token);
        try {
            owner.flushDelayed(normalized, token);
        } catch (IOException e) {
            failures.onFailure(normalized, e);
        }
    }

    private void registerDelayedTask(StorageStore owner, Path normalized, long token, Cancellable handle) {
        boolean cancelNow = false;
        DelayedTask superseded = null;
        synchronized (sessionLock) {
            if (owner != current || !owner.isDelayedTokenActive(normalized, token)) {
                cancelNow = true;
            } else {
                Map<Path, DelayedTask> map = delayedTasks.computeIfAbsent(owner, ignored -> new HashMap<>());
                superseded = map.put(normalized, new DelayedTask(token, handle));
            }
        }
        if (superseded != null) superseded.handle.cancel();
        if (cancelNow) handle.cancel();
    }

    private void removeDelayedTask(StorageStore owner, Path normalized, long token) {
        synchronized (sessionLock) {
            Map<Path, DelayedTask> map = delayedTasks.get(owner);
            if (map == null) return;
            DelayedTask existing = map.get(normalized);
            if (existing != null && existing.token == token) {
                map.remove(normalized);
                if (map.isEmpty()) delayedTasks.remove(owner);
            }
        }
    }

    private void cancelStaleDelayedTask(StorageStore owner, Path normalized) {
        DelayedTask stale = null;
        synchronized (sessionLock) {
            Map<Path, DelayedTask> map = delayedTasks.get(owner);
            if (map == null) return;
            DelayedTask existing = map.get(normalized);
            if (existing != null && !owner.isDelayedTokenActive(normalized, existing.token)) {
                map.remove(normalized);
                if (map.isEmpty()) delayedTasks.remove(owner);
                stale = existing;
            }
        }
        if (stale != null) stale.handle.cancel();
    }

    private void flushSafely(StorageStore owner, Path file) {
        try {
            owner.flush(file);
        } catch (IOException e) {
            failures.onFailure(file, e);
        }
    }
}
