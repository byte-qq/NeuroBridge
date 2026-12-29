package com.neurobridge.mcp;

import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Spot;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-file in-memory cache and strict FIFO queue for {@link StorageIndex}.
 *
 * <p>Enqueueing never performs disk I/O (safe for the game thread). Pending entries are
 * preserved in exact arrival order without overlap pruning, because {@link StorageIndex#remember}
 * has transitive double-chest invalidation and capacity-eviction side effects (for example:
 * disk {@code B}, queued {@code A+B} then {@code A} must remove {@code B} and keep only
 * {@code A}). Applying the FIFO batch sequentially produces one atomic disk write per flush
 * and matches sequential replay exactly, including near {@link StorageIndex#MAX_CONTAINERS}.
 *
 * <p>Reads and writes are serialized per file via {@code ioLock}. On write failure,
 * {@code persisted} stays at the last confirmed disk state and the failed batch is prepended
 * back to {@code pending} in FIFO order so a later flush or read replays it verbatim.
 */
final class StorageStore {
    interface IndexIo {
        Map<Spot, Entry> read(Path file) throws IOException;
        void write(Path file, Map<Spot, Entry> index) throws IOException;
    }

    private static final class FileState {
        final Object ioLock = new Object();
        final List<Entry> pending = new ArrayList<>();
        boolean delayedScheduled;
        boolean immediateScheduled;
        long delayedToken;
        Map<Spot, Entry> persisted;
    }

    private final IndexIo io;
    private final Object lock = new Object();
    private final Map<Path, FileState> files = new HashMap<>();
    private boolean retiring;

    StorageStore(IndexIo io) {
        this.io = io;
    }

    private static Path key(Path file) {
        return file.toAbsolutePath().normalize();
    }

    private FileState state(Path normalized) {
        return files.computeIfAbsent(normalized, ignored -> new FileState());
    }

    /**
     * Queues an observation in strict FIFO order without blocking on disk I/O.
     * Returns {@code true} when the caller should submit an immediate flush job for {@code file}.
     */
    boolean enqueue(Path file, Entry entry) {
        Path normalized = key(file);
        synchronized (lock) {
            FileState state = state(normalized);
            state.pending.add(entry);
            if (state.immediateScheduled) return false;
            if (state.delayedScheduled) {
                state.delayedScheduled = false;
                state.delayedToken++;
            }
            state.immediateScheduled = true;
            return true;
        }
    }

    /**
     * Queues a routine observation in strict FIFO order for bounded coalescing.
     * Returns a positive generation token when the caller should schedule a delayed flush,
     * or {@code 0} when a flush is already scheduled (delayed or immediate) or the store is retiring.
     */
    long enqueueDelayed(Path file, Entry entry) {
        Path normalized = key(file);
        synchronized (lock) {
            FileState state = state(normalized);
            state.pending.add(entry);
            if (retiring || state.immediateScheduled || state.delayedScheduled) return 0L;
            state.delayedScheduled = true;
            return ++state.delayedToken;
        }
    }

    /**
     * Invalidates any queued delayed flush for {@code file} and marks an immediate flush as needed
     * if {@code file} still has pending entries and no immediate flush is already queued.
     */
    boolean scheduleFlushIfPending(Path file) {
        Path normalized = key(file);
        synchronized (lock) {
            FileState state = files.get(normalized);
            if (state == null) return false;
            if (state.delayedScheduled) {
                state.delayedScheduled = false;
                state.delayedToken++;
            }
            if (state.pending.isEmpty() || state.immediateScheduled) return false;
            state.immediateScheduled = true;
            return true;
        }
    }

    boolean isDelayedTokenActive(Path file, long token) {
        Path normalized = key(file);
        synchronized (lock) {
            if (retiring) return false;
            FileState state = files.get(normalized);
            return state != null && state.delayedScheduled && state.delayedToken == token;
        }
    }

    /**
     * Marks this store as retiring so stale delayed callbacks can never flush it.
     * Explicit {@link #flush(Path)} still runs so logout can persist the retiring file before reset.
     */
    void beginRetirement() {
        synchronized (lock) {
            retiring = true;
            for (FileState state : files.values()) {
                if (state.delayedScheduled) {
                    state.delayedScheduled = false;
                    state.delayedToken++;
                }
            }
        }
    }

    boolean hasPending(Path file) {
        Path normalized = key(file);
        synchronized (lock) {
            FileState state = files.get(normalized);
            return state != null && !state.pending.isEmpty();
        }
    }

    int pendingCount(Path file) {
        Path normalized = key(file);
        synchronized (lock) {
            FileState state = files.get(normalized);
            return state == null ? 0 : state.pending.size();
        }
    }

    /**
     * Drains pending entries for {@code file} and replays them sequentially in one atomic write.
     * Returns {@code 1} if a write occurred, {@code 0} if nothing needed to be written.
     */
    int flush(Path file) throws IOException {
        return flush(key(file), false, 0L);
    }

    /**
     * Runs a scheduled routine flush only if the store is not retiring and {@code token}
     * still matches the active delayed flush generation for {@code file}.
     */
    int flushDelayed(Path file, long token) throws IOException {
        return flush(key(file), true, token);
    }

    private int flush(Path normalized, boolean checkToken, long expectedToken) throws IOException {
        FileState state;
        synchronized (lock) {
            if (checkToken && retiring) return 0;
            state = files.get(normalized);
            if (state == null) return 0;
            if (checkToken && (!state.delayedScheduled || state.delayedToken != expectedToken)) return 0;
        }
        synchronized (state.ioLock) {
            List<Entry> batch;
            synchronized (lock) {
                if (checkToken && (retiring || !state.delayedScheduled || state.delayedToken != expectedToken)) {
                    return 0;
                }
                state.delayedScheduled = false;
                state.immediateScheduled = false;
                state.delayedToken++;
                if (state.pending.isEmpty()) return 0;
                batch = new ArrayList<>(state.pending);
                state.pending.clear();
            }
            if (state.persisted == null) {
                try {
                    state.persisted = io.read(normalized);
                } catch (IOException e) {
                    requeueFront(state, batch);
                    throw e;
                }
            }
            Map<Spot, Entry> working = new LinkedHashMap<>(state.persisted);
            for (Entry entry : batch) {
                StorageIndex.remember(working, entry);
            }
            if (working.equals(state.persisted)) {
                return 0;
            }
            try {
                io.write(normalized, working);
                state.persisted = working;
                return 1;
            } catch (IOException e) {
                requeueFront(state, batch);
                throw e;
            }
        }
    }

    /**
     * Flushes any pending observations for {@code file} first (read-after-write),
     * then returns a read-only copy of the confirmed persisted index.
     */
    Map<Spot, Entry> snapshot(Path file) throws IOException {
        Path normalized = key(file);
        FileState state;
        synchronized (lock) {
            state = state(normalized);
        }
        synchronized (state.ioLock) {
            while (hasPending(normalized)) {
                flush(normalized);
            }
            if (state.persisted == null) {
                state.persisted = io.read(normalized);
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(state.persisted));
        }
    }

    /**
     * Drops cached {@code persisted} snapshots while preserving any still-pending entries
     * (used on clone/dimension changes within the same world).
     */
    void invalidateAll() {
        List<FileState> snapshot;
        synchronized (lock) {
            snapshot = new ArrayList<>(files.values());
        }
        for (FileState state : snapshot) {
            synchronized (state.ioLock) {
                state.persisted = null;
            }
        }
        synchronized (lock) {
            Iterator<Map.Entry<Path, FileState>> it = files.entrySet().iterator();
            while (it.hasNext()) {
                FileState state = it.next().getValue();
                if (state.pending.isEmpty() && !state.delayedScheduled && !state.immediateScheduled
                        && state.persisted == null) {
                    it.remove();
                }
            }
        }
    }

    /**
     * Clears both cached {@code persisted} snapshots and any unsaved pending entries for this
     * retiring session store. Only safe once callers have already been rotated to a new store.
     */
    void resetSession() {
        List<FileState> snapshot;
        synchronized (lock) {
            retiring = true;
            snapshot = new ArrayList<>(files.values());
            files.clear();
        }
        for (FileState state : snapshot) {
            synchronized (state.ioLock) {
                state.persisted = null;
                synchronized (lock) {
                    state.pending.clear();
                    state.delayedScheduled = false;
                    state.immediateScheduled = false;
                    state.delayedToken++;
                }
            }
        }
    }

    private void requeueFront(FileState state, List<Entry> failedBatch) {
        synchronized (lock) {
            if (failedBatch.isEmpty()) return;
            List<Entry> merged = new ArrayList<>(failedBatch.size() + state.pending.size());
            merged.addAll(failedBatch);
            merged.addAll(state.pending);
            state.pending.clear();
            state.pending.addAll(merged);
        }
    }
}
