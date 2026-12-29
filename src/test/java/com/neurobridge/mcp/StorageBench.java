package com.neurobridge.mcp;

import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Spot;
import com.neurobridge.mcp.StorageObservationCore.Env;
import com.neurobridge.mcp.StorageObservationCore.Target;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Deterministic fixtures for offline regression tests. */
public final class StorageBench {
    private static final Spot LEFT = new Spot("minecraft:overworld", 10, 64, 2);

    private StorageBench() {}

    record Stats(int n, long p50, long p95, long max, double mean, boolean sparseTail) {}

    static Stats summarize(long[] values) {
        int n = values.length;
        if (n == 0) return new Stats(0, 0, 0, 0, 0.0, true);
        long[] copy = Arrays.copyOf(values, n);
        Arrays.sort(copy);
        long sum = 0;
        for (long v : copy) sum += v;
        return new Stats(n, pct(copy, 50), pct(copy, 95), copy[n - 1], (double) sum / n, n < 20);
    }

    private static long pct(long[] sorted, int p) {
        int idx = (int) Math.ceil((p / 100.0) * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    static final class RealDiskIo implements StorageStore.IndexIo {
        final AtomicInteger readCalls = new AtomicInteger();
        final AtomicInteger writeCalls = new AtomicInteger();
        final AtomicInteger successfulWrites = new AtomicInteger();
        final AtomicLong lastReadNs = new AtomicLong();
        final AtomicLong lastWriteNs = new AtomicLong();
        final AtomicLong lastSerializedBytes = new AtomicLong();
        final List<Long> readTimesNs = new ArrayList<>();
        final List<Long> writeTimesNs = new ArrayList<>();
        final List<Long> writeBytes = new ArrayList<>();

        @Override
        public synchronized Map<Spot, Entry> read(Path file) throws IOException {
            readCalls.incrementAndGet();
            long start = System.nanoTime();
            Map<Spot, Entry> res = StorageIndex.read(file);
            long elapsed = System.nanoTime() - start;
            lastReadNs.set(elapsed);
            readTimesNs.add(elapsed);
            return res;
        }

        @Override
        public synchronized void write(Path file, Map<Spot, Entry> index) throws IOException {
            writeCalls.incrementAndGet();
            long start = System.nanoTime();
            StorageIndex.write(file, index);
            long elapsed = System.nanoTime() - start;
            long bytes = Files.exists(file) ? Files.size(file) : 0L;
            successfulWrites.incrementAndGet();
            lastWriteNs.set(elapsed);
            lastSerializedBytes.set(bytes);
            writeTimesNs.add(elapsed);
            writeBytes.add(bytes);
        }

        synchronized void resetTimings() {
            readTimesNs.clear();
            writeTimesNs.clear();
            writeBytes.clear();
        }
    }

    static final class FakeScheduler implements StorageSessionRouter.Scheduler {
        static final class Task implements Comparable<Task> {
            final long dueMs;
            final long seq;
            final boolean delayed;
            final Runnable runnable;
            boolean cancelled;

            Task(long dueMs, long seq, boolean delayed, Runnable runnable) {
                this.dueMs = dueMs;
                this.seq = seq;
                this.delayed = delayed;
                this.runnable = runnable;
            }

            @Override
            public int compareTo(Task o) {
                int c = Long.compare(this.dueMs, o.dueMs);
                return c != 0 ? c : Long.compare(this.seq, o.seq);
            }
        }

        long nowMs;
        long nextSeq;
        int delayedScheduled;
        int immediateSubmitted;
        int peakLiveDelayed;
        final PriorityQueue<Task> queue = new PriorityQueue<>();

        @Override
        public void execute(Runnable command) {
            immediateSubmitted++;
            queue.add(new Task(nowMs, nextSeq++, false, command));
            trackPeak();
        }

        @Override
        public StorageSessionRouter.Cancellable schedule(Runnable command, long delayMs) {
            delayedScheduled++;
            Task t = new Task(nowMs + delayMs, nextSeq++, true, command);
            queue.add(t);
            trackPeak();
            return () -> {
                t.cancelled = true;
                queue.remove(t);
            };
        }

        private void trackPeak() {
            int delayed = 0;
            for (Task t : queue) if (!t.cancelled && t.delayed) delayed++;
            peakLiveDelayed = Math.max(peakLiveDelayed, delayed);
        }

        void serviceDue() {
            while (!queue.isEmpty() && queue.peek().dueMs <= nowMs) {
                Task next = queue.poll();
                if (!next.cancelled) next.runnable.run();
            }
        }

        void advanceTo(long targetMs) {
            while (!queue.isEmpty() && queue.peek().dueMs <= targetMs) {
                Task next = queue.poll();
                if (next.cancelled) continue;
                nowMs = Math.max(nowMs, next.dueMs);
                next.runnable.run();
            }
            nowMs = Math.max(nowMs, targetMs);
        }
    }

    record SimResult(String scenario, long delayMs, int reads, int writes, long totalBytes,
                     int readSlots, int itemIds, int remembers, int flushes,
                     int delayedScheduled, int immediateSubmitted, int peakLiveDelayed,
                     int finalAppleCount, long maxWriteNs) {}

    static SimResult runUnchangedScenario(Path dir, int slotCount, int ticks, long delayMs) throws IOException {
        Path file = dir.resolve("unchanged-" + slotCount + "-" + delayMs + ".json");
        Files.deleteIfExists(file);
        RealDiskIo io = new RealDiskIo();
        FakeScheduler sched = new FakeScheduler();
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> { throw new RuntimeException(e); }, delayMs);
        StorageObservationCore core = new StorageObservationCore();
        Object level = new Object();
        Object player = new Object();
        Object screenObj = new Object();
        Object menuObj = new Object();
        Object[] slotItems = new Object[slotCount];
        int[] slotCounts = new int[slotCount];
        slotItems[0] = "minecraft:apple";
        slotCounts[0] = 5;
        int[] counters = new int[4]; // readSlot, itemId, remember, flush
        long[] clock = {1_700_000_000L};

        Env env = new Env() {
            @Override public boolean isSameThread() { return true; }
            @Override public Object level() { return level; }
            @Override public Object player() { return player; }
            @Override public boolean playerAlive() { return true; }
            @Override public Object openMenu() { return menuObj; }
            @Override public Object screen() { return screenObj; }
            @Override public Object screenMenu(Object s) { return s == screenObj ? menuObj : null; }
            @Override public long tickNow() { return sched.nowMs / 50L; }
            @Override public long inputEpoch() { return 1L; }
            @Override public boolean sameSource(Target t) { return true; }
            @Override public CompletableFuture<Boolean> verifyBacking(Target t, int id) { return CompletableFuture.completedFuture(true); }
            @Override public boolean menuSynced(Object o, Object m) { return true; }
            @Override public void chestBlocked(Object o) {}
            @Override public boolean isChestMenu(Object m) { return m == menuObj; }
            @Override public int menuContainerId(Object m) { return 7; }
            @Override public int menuSlotCount(Object m) { return slotCount + 36; }
            @Override public int chestSlotCount(Object m) { return slotCount; }
            @Override public boolean cursorEmpty(Object m) { return true; }
            @Override public void readSlot(Object m, int i, StorageSlotFingerprint.Slot out) {
                counters[0]++;
                if (slotItems[i] != null && slotCounts[i] > 0) out.set(slotItems[i], slotCounts[i]);
            }
            @Override public String itemId(Object raw) { counters[1]++; return (String) raw; }
            @Override public long epochSecond() { return clock[0]; }
            @Override public void remember(Path f, Entry e) { counters[2]++; router.remember(f, e); }
            @Override public void flush(Path f) { counters[3]++; router.flush(f); }
            @Override public void flushAndInvalidate(Path f) { router.flushAndInvalidate(f); }
            @Override public void flushAndResetSession(Path f) { router.flushAndResetSession(f); }
        };

        Point pos = new Point(10, 64, 2);
        ChestEntry chest = new ChestEntry(pos, null, slotCount == 54 ? "double" : "single", "inspected", Map.of(), null);
        core.beginUse(env, 1, false);
        core.activate(new Target(level, player, pos, "minecraft:chest", chest, new Object(), null,
                file, "minecraft:overworld", null));
        core.opened(env, menuObj, true);
        core.content(env, 7, slotCount + 36);
        core.acknowledge(env, 1);

        for (int t = 0; t < ticks; t++) {
            core.tick(env);
            sched.advanceTo(sched.nowMs + 50L);
        }
        core.beforeClose(env);
        sched.serviceDue();

        Map<Spot, Entry> disk = StorageIndex.read(file);
        int finalCount = disk.get(LEFT).items().getOrDefault("minecraft:apple", 0);
        long bytes = io.writeBytes.stream().mapToLong(Long::longValue).sum();
        long maxWrite = io.writeTimesNs.stream().mapToLong(Long::longValue).max().orElse(0L);
        return new SimResult("unchanged_" + slotCount, delayMs, io.readCalls.get(), io.writeCalls.get(),
                bytes, counters[0], counters[1], counters[2], counters[3],
                sched.delayedScheduled, sched.immediateSubmitted, sched.peakLiveDelayed, finalCount, maxWrite);
    }

    static SimResult runStreamScenario(Path dir, int updates, long intervalMs, long delayMs) throws IOException {
        Path file = dir.resolve("stream-" + updates + "-" + delayMs + ".json");
        Files.deleteIfExists(file);
        RealDiskIo io = new RealDiskIo();
        FakeScheduler sched = new FakeScheduler();
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> { throw new RuntimeException(e); }, delayMs);

        for (int step = 1; step <= updates; step++) {
            sched.serviceDue();
            router.remember(file, new Entry(LEFT, null, 1_000L + step, Map.of("minecraft:apple", step)));
            sched.serviceDue();
            if (step < updates) sched.advanceTo(sched.nowMs + intervalMs);
        }
        router.flush(file);
        sched.serviceDue();

        Map<Spot, Entry> disk = StorageIndex.read(file);
        int finalCount = disk.get(LEFT).items().getOrDefault("minecraft:apple", 0);
        long bytes = io.writeBytes.stream().mapToLong(Long::longValue).sum();
        long maxWrite = io.writeTimesNs.stream().mapToLong(Long::longValue).max().orElse(0L);
        return new SimResult("stream_" + updates + "_50ms", delayMs, io.readCalls.get(), io.writeCalls.get(),
                bytes, 0, 0, updates, 1, sched.delayedScheduled, sched.immediateSubmitted,
                sched.peakLiveDelayed, finalCount, maxWrite);
    }

    static SimResult runCloseDuringPending(Path dir, long delayMs) throws IOException {
        Path file = dir.resolve("close-pending-" + delayMs + ".json");
        Files.deleteIfExists(file);
        RealDiskIo io = new RealDiskIo();
        FakeScheduler sched = new FakeScheduler();
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> { throw new RuntimeException(e); }, delayMs);
        StorageObservationCore core = new StorageObservationCore();
        Object level = new Object(), player = new Object(), screenObj = new Object(), menuObj = new Object();
        int[] appleCount = {1};
        long[] clock = {1_700_000_000L};
        int[] counters = new int[4];

        Env env = new Env() {
            @Override public boolean isSameThread() { return true; }
            @Override public Object level() { return level; }
            @Override public Object player() { return player; }
            @Override public boolean playerAlive() { return true; }
            @Override public Object openMenu() { return menuObj; }
            @Override public Object screen() { return screenObj; }
            @Override public Object screenMenu(Object s) { return s == screenObj ? menuObj : null; }
            @Override public long tickNow() { return sched.nowMs / 50L; }
            @Override public long inputEpoch() { return 1L; }
            @Override public boolean sameSource(Target t) { return true; }
            @Override public CompletableFuture<Boolean> verifyBacking(Target t, int id) { return CompletableFuture.completedFuture(true); }
            @Override public boolean menuSynced(Object o, Object m) { return true; }
            @Override public void chestBlocked(Object o) {}
            @Override public boolean isChestMenu(Object m) { return m == menuObj; }
            @Override public int menuContainerId(Object m) { return 7; }
            @Override public int menuSlotCount(Object m) { return 63; }
            @Override public int chestSlotCount(Object m) { return 27; }
            @Override public boolean cursorEmpty(Object m) { return true; }
            @Override public void readSlot(Object m, int i, StorageSlotFingerprint.Slot out) {
                counters[0]++;
                if (i == 0) out.set("minecraft:apple", appleCount[0]);
            }
            @Override public String itemId(Object raw) { counters[1]++; return (String) raw; }
            @Override public long epochSecond() { return clock[0]; }
            @Override public void remember(Path f, Entry e) { counters[2]++; router.remember(f, e); }
            @Override public void flush(Path f) { counters[3]++; router.flush(f); }
            @Override public void flushAndInvalidate(Path f) { router.flushAndInvalidate(f); }
            @Override public void flushAndResetSession(Path f) { router.flushAndResetSession(f); }
        };

        Point pos = new Point(10, 64, 2);
        ChestEntry chest = new ChestEntry(pos, null, "single", "inspected", Map.of(), null);
        core.beginUse(env, 1, false);
        core.activate(new Target(level, player, pos, "minecraft:chest", chest, new Object(), null,
                file, "minecraft:overworld", null));
        core.opened(env, menuObj, true);
        core.content(env, 7, 63);
        core.acknowledge(env, 1);

        // 4 rapid changes within 150ms (inside 200ms coalescing window)
        for (int i = 2; i <= 4; i++) {
            appleCount[0] = i;
            clock[0]++;
            sched.advanceTo(sched.nowMs + 50L);
            core.tick(env);
        }
        // Final change immediately followed by close before 200ms timer expires
        appleCount[0] = 9;
        clock[0] = 1_700_000_099L;
        core.beforeClose(env);
        sched.serviceDue();

        // Independent file read BEFORE any lookup/snapshotNow
        Map<Spot, Entry> diskBeforeLookup = StorageIndex.read(file);
        int diskCount = diskBeforeLookup.get(LEFT).items().getOrDefault("minecraft:apple", 0);
        if (diskCount != 9) {
            throw new AssertionError("Expected 9 on disk before lookup, got " + diskCount);
        }
        Map<Spot, Entry> lookedUp = router.snapshotNow(router.captureForSnapshot(), file);
        int lookupCount = lookedUp.get(LEFT).items().getOrDefault("minecraft:apple", 0);
        if (lookupCount != 9) {
            throw new AssertionError("Expected 9 on lookup, got " + lookupCount);
        }
        long bytes = io.writeBytes.stream().mapToLong(Long::longValue).sum();
        long maxWrite = io.writeTimesNs.stream().mapToLong(Long::longValue).max().orElse(0L);
        return new SimResult("close_during_pending", delayMs, io.readCalls.get(), io.writeCalls.get(),
                bytes, counters[0], counters[1], counters[2], counters[3],
                sched.delayedScheduled, sched.immediateSubmitted, sched.peakLiveDelayed, diskCount, maxWrite);
    }

    static Map<Spot, Entry> buildIndex(int count) {
        Map<Spot, Entry> map = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            Spot s = new Spot("minecraft:overworld", i, 64, i % 16);
            map.put(s, new Entry(s, null, 1_000L + i,
                    Map.of("minecraft:cobblestone", 64, "minecraft:oak_planks", 32, "minecraft:apple", (i % 63) + 1)));
        }
        return map;
    }
}
