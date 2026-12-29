package com.neurobridge.mcp;

import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Spot;
import com.neurobridge.mcp.StorageObservationCore.Env;
import com.neurobridge.mcp.StorageObservationCore.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class StorageCoalescingTest {
    private static final Spot LEFT = new Spot("minecraft:overworld", 10, 64, 2);
    private static final Spot RIGHT = new Spot("minecraft:overworld", 11, 64, 2);
    private static final Spot NETHER = new Spot("minecraft:the_nether", 10, 64, 2);

    @TempDir Path tempDir;

    private static final class CountingIo implements StorageStore.IndexIo {
        final Map<Path, Map<Spot, Entry>> disk = new LinkedHashMap<>();
        int readCalls;
        int writeCalls;
        int successfulWrites;
        IOException failNextRead;
        IOException failNextWrite;
        Runnable onWrite;

        private static Path norm(Path file) {
            return file.toAbsolutePath().normalize();
        }

        void seed(Path file, Map<Spot, Entry> entries) {
            disk.put(norm(file), new LinkedHashMap<>(entries));
        }

        @Override
        public Map<Spot, Entry> read(Path file) throws IOException {
            readCalls++;
            if (failNextRead != null) {
                IOException ex = failNextRead;
                failNextRead = null;
                throw ex;
            }
            Map<Spot, Entry> saved = disk.get(norm(file));
            return saved == null ? new LinkedHashMap<>() : new LinkedHashMap<>(saved);
        }

        @Override
        public void write(Path file, Map<Spot, Entry> index) throws IOException {
            writeCalls++;
            if (onWrite != null) {
                Runnable hook = onWrite;
                onWrite = null;
                hook.run();
            }
            if (failNextWrite != null) {
                IOException ex = failNextWrite;
                failNextWrite = null;
                throw ex;
            }
            successfulWrites++;
            disk.put(norm(file), new LinkedHashMap<>(index));
        }
    }

    private static final class FakeScheduler implements StorageSessionRouter.Scheduler {
        static final class Task implements Comparable<Task> {
            final long dueMs;
            final long seq;
            final boolean delayed;
            final Runnable runnable;
            boolean cancelled;
            boolean executed;

            Task(long dueMs, long seq, boolean delayed, Runnable runnable) {
                this.dueMs = dueMs;
                this.seq = seq;
                this.delayed = delayed;
                this.runnable = runnable;
            }

            @Override
            public int compareTo(Task other) {
                int byDue = Long.compare(this.dueMs, other.dueMs);
                return byDue != 0 ? byDue : Long.compare(this.seq, other.seq);
            }
        }

        long nowMs;
        long nextSeq;
        long maxScheduledDelayMs;
        int totalImmediateSubmitted;
        int totalDelayedScheduled;
        int totalCancelled;
        int peakLiveTasks;
        int peakLiveDelayed;
        boolean ignoreCancel;
        final PriorityQueue<Task> queue = new PriorityQueue<>();
        final List<Task> allDelayedTasks = new ArrayList<>();

        @Override
        public void execute(Runnable command) {
            totalImmediateSubmitted++;
            queue.add(new Task(nowMs, nextSeq++, false, command));
            recordPeaks();
        }

        @Override
        public StorageSessionRouter.Cancellable schedule(Runnable command, long delayMs) {
            totalDelayedScheduled++;
            maxScheduledDelayMs = Math.max(maxScheduledDelayMs, delayMs);
            Task task = new Task(nowMs + delayMs, nextSeq++, true, command);
            queue.add(task);
            allDelayedTasks.add(task);
            recordPeaks();
            return () -> {
                if (task.cancelled || task.executed) return;
                totalCancelled++;
                if (!ignoreCancel) {
                    task.cancelled = true;
                    queue.remove(task);
                }
            };
        }

        private void recordPeaks() {
            int live = 0;
            int liveDelayed = 0;
            for (Task t : queue) {
                if (!t.cancelled) {
                    live++;
                    if (t.delayed) liveDelayed++;
                }
            }
            peakLiveTasks = Math.max(peakLiveTasks, live);
            peakLiveDelayed = Math.max(peakLiveDelayed, liveDelayed);
        }

        void serviceDue() {
            while (!queue.isEmpty() && queue.peek().dueMs <= nowMs) {
                Task next = queue.poll();
                if (next.cancelled) continue;
                next.executed = true;
                next.runnable.run();
            }
        }

        void advanceTo(long targetMs) {
            while (!queue.isEmpty() && queue.peek().dueMs <= targetMs) {
                Task next = queue.poll();
                if (next.cancelled) continue;
                nowMs = Math.max(nowMs, next.dueMs);
                next.executed = true;
                next.runnable.run();
            }
            nowMs = Math.max(nowMs, targetMs);
        }

        int liveImmediateCount() {
            int n = 0;
            for (Task t : queue) if (!t.cancelled && !t.delayed) n++;
            return n;
        }

        int liveDelayedCount() {
            int n = 0;
            for (Task t : queue) if (!t.cancelled && t.delayed) n++;
            return n;
        }

        void drainAll() {
            while (!queue.isEmpty()) {
                Task next = queue.poll();
                if (next.cancelled) continue;
                nowMs = Math.max(nowMs, next.dueMs);
                next.executed = true;
                next.runnable.run();
            }
        }
    }

    private static Map<Spot, Entry> replaySequential(Map<Spot, Entry> initial, List<Entry> events) {
        Map<Spot, Entry> state = new LinkedHashMap<>(initial);
        for (Entry entry : events) {
            StorageIndex.remember(state, entry);
        }
        return state;
    }

    private static final class ScenarioStats {
        final int reads;
        final int writes;
        final long maxDelayMs;
        final int scheduledDelayed;
        final int submittedImmediate;
        final int peakLiveDelayed;
        final List<Long> writeTimes;

        ScenarioStats(int reads, int writes, long maxDelayMs, int scheduledDelayed,
                      int submittedImmediate, int peakLiveDelayed, List<Long> writeTimes) {
            this.reads = reads;
            this.writes = writes;
            this.maxDelayMs = maxDelayMs;
            this.scheduledDelayed = scheduledDelayed;
            this.submittedImmediate = submittedImmediate;
            this.peakLiveDelayed = peakLiveDelayed;
            this.writeTimes = writeTimes;
        }
    }

    private ScenarioStats runIntervalScenario(String name, long coalesceMs, int updates, long intervalMs,
                                              boolean closeAtEnd) throws IOException {
        Path file = tempDir.resolve(name + ".json");
        CountingIo io = new CountingIo();
        FakeScheduler sched = new FakeScheduler();
        List<Long> writeTimes = new ArrayList<>();
        io.onWrite = () -> {};
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> fail(e), coalesceMs);
        List<Entry> events = new ArrayList<>();

        for (int step = 1; step <= updates; step++) {
            int before = io.writeCalls;
            sched.serviceDue();
            if (io.writeCalls > before) writeTimes.add(sched.nowMs);
            Entry entry = new Entry(LEFT, null, 1_000L + step, Map.of("minecraft:bread", step));
            events.add(entry);
            router.remember(file, entry);
            before = io.writeCalls;
            sched.serviceDue();
            if (io.writeCalls > before) writeTimes.add(sched.nowMs);
            if (step < updates) {
                before = io.writeCalls;
                long target = sched.nowMs + intervalMs;
                sched.advanceTo(target);
                if (io.writeCalls > before) writeTimes.add(sched.nowMs);
            }
        }
        if (closeAtEnd) {
            int before = io.writeCalls;
            router.flush(file);
            sched.serviceDue();
            if (io.writeCalls > before) writeTimes.add(sched.nowMs);
        } else {
            int before = io.writeCalls;
            sched.drainAll();
            if (io.writeCalls > before) writeTimes.add(sched.nowMs);
        }

        assertEquals(replaySequential(Map.of(), events), router.snapshotNow(router.captureForSnapshot(), file));
        return new ScenarioStats(io.readCalls, io.writeCalls, sched.maxScheduledDelayMs,
                sched.totalDelayedScheduled, sched.totalImmediateSubmitted, sched.peakLiveDelayed, writeTimes);
    }

    @Test
    void comparesBaselineAgainstBounded200msCoalescing() throws IOException {
        ScenarioStats base20 = runIntervalScenario("base-20", 0L, 20, 50L, true);
        ScenarioStats opt20 = runIntervalScenario("opt-20", StorageSessionRouter.DEFAULT_COALESCE_MS, 20, 50L, true);

        assertEquals(1, base20.reads);
        assertEquals(20, base20.writes);
        assertEquals(0L, base20.maxDelayMs);

        assertEquals(1, opt20.reads);
        assertEquals(5, opt20.writes);
        assertTrue(opt20.writes < base20.writes);
        assertEquals(200L, opt20.maxDelayMs);
        assertEquals(1, opt20.peakLiveDelayed, "at most one delayed task per file");
        assertEquals(5, opt20.scheduledDelayed, "one timer per 200ms window, not per observation");
        assertEquals(1, opt20.submittedImmediate, "final close submits one immediate flush");

        // Constant traffic beyond several windows (60 updates at 50 ms = 2950 ms) never starves
        ScenarioStats base60 = runIntervalScenario("base-60", 0L, 60, 50L, true);
        ScenarioStats opt60 = runIntervalScenario("opt-60", StorageSessionRouter.DEFAULT_COALESCE_MS, 60, 50L, true);
        assertEquals(60, base60.writes);
        assertEquals(15, opt60.writes);
        assertEquals(200L, opt60.maxDelayMs);
        assertEquals(1, opt60.peakLiveDelayed);
        for (int i = 1; i < opt60.writeTimes.size(); i++) {
            long gap = opt60.writeTimes.get(i) - opt60.writeTimes.get(i - 1);
            assertTrue(gap <= 200L, "writes must never be postponed past 200ms window: gap=" + gap);
        }

        // Single isolated change with no subsequent tick flushes at exactly 200 ms
        {
            Path file = tempDir.resolve("single.json");
            CountingIo io = new CountingIo();
            FakeScheduler sched = new FakeScheduler();
            StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> fail(e), 200L);
            Entry entry = new Entry(LEFT, null, 3_000L, Map.of("minecraft:emerald", 1));
            router.remember(file, entry);
            sched.advanceTo(199L);
            assertEquals(0, io.writeCalls, "must still be waiting before window expires");
            sched.advanceTo(200L);
            assertEquals(1, io.readCalls);
            assertEquals(1, io.writeCalls);
            assertEquals(200L, sched.maxScheduledDelayMs);
            assertEquals(Map.of(LEFT, entry), router.snapshotNow(router.captureForSnapshot(), file));
        }

        // Unchanged observations (duplicate entry repeated 20 times) do 1 read and 1 write
        {
            Path file = tempDir.resolve("unchanged.json");
            CountingIo io = new CountingIo();
            FakeScheduler sched = new FakeScheduler();
            StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> fail(e), 200L);
            Entry entry = new Entry(LEFT, null, 4_000L, Map.of("minecraft:stick", 4));
            for (int step = 1; step <= 20; step++) {
                sched.serviceDue();
                router.remember(file, entry);
                sched.serviceDue();
                if (step < 20) sched.advanceTo(sched.nowMs + 50L);
            }
            router.flush(file);
            sched.serviceDue();
            assertEquals(1, io.readCalls);
            assertEquals(1, io.writeCalls);
            assertEquals(1, sched.peakLiveDelayed);
        }

        // Revert to persisted value within window skips write completely
        {
            Path file = tempDir.resolve("revert.json");
            CountingIo io = new CountingIo();
            Entry initial = new Entry(LEFT, null, 5_000L, Map.of("minecraft:bread", 4));
            io.seed(file, Map.of(LEFT, initial));
            FakeScheduler sched = new FakeScheduler();
            StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> fail(e), 200L);
            router.remember(file, new Entry(LEFT, null, 5_000L, Map.of("minecraft:bread", 9)));
            router.remember(file, initial);
            sched.advanceTo(200L);
            assertEquals(1, io.readCalls);
            assertEquals(0, io.writeCalls);
        }

        System.out.println("COALESCE_20 before=" + base20.reads + "r/" + base20.writes + "w"
                + " after=" + opt20.reads + "r/" + opt20.writes + "w"
                + " maxDelayMs=" + opt20.maxDelayMs + " peakDelayed=" + opt20.peakLiveDelayed);
        System.out.println("COALESCE_60 before=" + base60.reads + "r/" + base60.writes + "w"
                + " after=" + opt60.reads + "r/" + opt60.writes + "w"
                + " maxDelayMs=" + opt60.maxDelayMs + " peakDelayed=" + opt60.peakLiveDelayed);
    }

    @Test
    void earlyCloseImmediateReopenAndRepeatedCloseBypassDelayWithoutStaleTimerEffects() throws IOException {
        Path file = tempDir.resolve("early-close.json");
        CountingIo io = new CountingIo();
        FakeScheduler sched = new FakeScheduler();
        sched.ignoreCancel = true; // Simulate timers that cannot be cancelled after popping from queue.
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> fail(e), 200L);

        Entry e1 = new Entry(LEFT, null, 10L, Map.of("minecraft:bread", 1));
        Entry e2 = new Entry(LEFT, null, 11L, Map.of("minecraft:bread", 2));
        router.remember(file, e1);
        sched.advanceTo(50L);
        router.remember(file, e2);
        assertEquals(0, io.writeCalls);
        assertEquals(1, sched.totalDelayedScheduled);

        // Early close must NOT be suppressed by the queued delayed task; repeated close adds no duplicates.
        router.flush(file);
        router.flush(file);
        router.flush(file);
        assertEquals(1, sched.liveImmediateCount());
        sched.serviceDue();
        assertEquals(1, io.readCalls);
        assertEquals(1, io.writeCalls);
        assertEquals(Map.of(LEFT, e2), io.disk.get(file.toAbsolutePath().normalize()));

        // Immediate reopen at t=60 before the old uncancelled t=200 timer fires.
        sched.advanceTo(60L);
        Entry e3 = new Entry(LEFT, null, 12L, Map.of("minecraft:bread", 3));
        router.remember(file, e3);
        assertEquals(2, sched.totalDelayedScheduled);

        // When the stale t=200 timer fires, it must NOT flush e3 early!
        sched.advanceTo(200L);
        assertEquals(1, io.writeCalls, "stale delayed callback from closed batch must not flush new batch");
        assertTrue(router.currentStore().hasPending(file));

        // New batch flushes on its own deadline at t=260.
        sched.advanceTo(260L);
        assertEquals(2, io.writeCalls);
        assertEquals(Map.of(LEFT, e3), io.disk.get(file.toAbsolutePath().normalize()));
        assertFalse(router.currentStore().hasPending(file));
    }

    @Test
    void snapshotBypassesDelayAndPreservesNewerBatchCreatedDuringIo() throws IOException {
        Path file = tempDir.resolve("snapshot.json");
        CountingIo io = new CountingIo();
        FakeScheduler sched = new FakeScheduler();
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> fail(e), 200L);

        Entry e1 = new Entry(LEFT, null, 100L, Map.of("minecraft:iron_ingot", 5));
        Entry e2 = new Entry(LEFT, null, 101L, Map.of("minecraft:iron_ingot", 9));
        router.remember(file, e1);
        sched.advanceTo(30L);

        // Simulate e2 arriving from the game thread while snapshot's disk write for e1 is executing.
        // StorageStore.snapshot loops while pending is non-empty, so it flushes e2 too and cancels both timers.
        io.onWrite = () -> router.remember(file, e2);

        Map<Spot, Entry> snap = router.snapshotNow(router.captureForSnapshot(), file);
        assertEquals(Map.of(LEFT, e2), snap);
        assertEquals(2, io.writeCalls, "snapshot must flush immediately without waiting for timer");
        assertFalse(router.currentStore().hasPending(file));
        assertEquals(0, sched.liveDelayedCount(), "both superseded delayed timers must be cancelled");

        // During a regular explicit close flush (non-snapshot), e4 arriving mid-write keeps its own timer.
        Entry e3 = new Entry(LEFT, null, 102L, Map.of("minecraft:iron_ingot", 12));
        Entry e4 = new Entry(LEFT, null, 103L, Map.of("minecraft:iron_ingot", 15));
        router.remember(file, e3);
        sched.advanceTo(40L);
        io.onWrite = () -> router.remember(file, e4);
        router.flush(file);
        sched.serviceDue();
        assertEquals(3, io.writeCalls);
        assertTrue(router.currentStore().hasPending(file), "e4 arriving during close IO must remain pending");
        assertEquals(1, sched.liveDelayedCount(), "flushSafely must not cancel e4's newly scheduled delayed task");

        // e4 flushes at its own deadline (40 + 200 = 240).
        sched.advanceTo(239L);
        assertEquals(3, io.writeCalls);
        sched.advanceTo(240L);
        assertEquals(4, io.writeCalls);
        assertEquals(Map.of(LEFT, e4), io.disk.get(file.toAbsolutePath().normalize()));
    }

    @Test
    void changesArrivingDuringIoScheduleCleanlyAndLogoutIsolatesStaleTimersAtSamePath() throws IOException {
        Path samePath = tempDir.resolve("same-path.json");
        CountingIo io = new CountingIo();
        FakeScheduler sched = new FakeScheduler();
        sched.ignoreCancel = true; // Force stale delayed callbacks to actually run.
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> fail(e), 200L);

        // Old session schedules a delayed flush for t=200.
        StorageStore oldStore = router.currentStore();
        Entry oldEntry = new Entry(LEFT, null, 10L, Map.of("minecraft:bread", 5));
        router.remember(samePath, oldEntry);
        sched.advanceTo(40L);

        // Logout rotates synchronously, flushes oldEntry immediately on the retiring store, and resets it.
        router.flushAndResetSession(samePath);
        StorageStore newStore = router.currentStore();
        assertNotSame(oldStore, newStore);

        // New world opens at the exact same path before logout IO even finishes.
        Entry newEntry = new Entry(RIGHT, null, 20L, Map.of("minecraft:coal", 7));
        router.remember(samePath, newEntry);

        // Service immediate logout task only (old flush + old reset).
        sched.serviceDue();
        assertEquals(1, io.writeCalls);
        assertEquals(Map.of(LEFT, oldEntry), io.disk.get(samePath.toAbsolutePath().normalize()));
        assertTrue(newStore.hasPending(samePath));

        // Stale t=200 callback for retiring store runs and must NOT flush or touch newStore.
        sched.advanceTo(200L);
        assertEquals(1, io.writeCalls, "retiring timer must not flush new session");
        assertTrue(newStore.hasPending(samePath));

        // New session's own t=240 timer flushes newEntry.
        sched.advanceTo(240L);
        assertEquals(2, io.writeCalls);
        assertEquals(Map.of(LEFT, oldEntry, RIGHT, newEntry), io.disk.get(samePath.toAbsolutePath().normalize()));

        // Logout with null file also cancels retiring timers and leaves new session clean.
        Path extraFile = tempDir.resolve("extra.json");
        router.remember(extraFile, new Entry(LEFT, null, 30L, Map.of("minecraft:stone", 1)));
        router.flushAndResetSession(null);
        sched.serviceDue();
        sched.advanceTo(500L);
        assertEquals(2, io.writeCalls, "null-file logout must not flush retiring extra file");
    }

    @Test
    void multipleFilesNormalizedPathsDoubleChestSplitDimensionsAndNearCapacityEvictionMatchReplay() throws IOException {
        Path worldA = tempDir.resolve("world-a.json");
        Path worldAAlias = tempDir.resolve("sub/../world-a.json");
        Path worldB = tempDir.resolve("world-b.json");
        CountingIo io = new CountingIo();
        FakeScheduler sched = new FakeScheduler();
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> fail(e), 200L);

        // Seed worldA at exact capacity with B present so transitive A+B -> A eviction matches replay.
        Map<Spot, Entry> initialA = new LinkedHashMap<>();
        initialA.put(LEFT, new Entry(LEFT, null, 10L, Map.of("minecraft:dirt", 1)));
        initialA.put(RIGHT, new Entry(RIGHT, null, 11L, Map.of("minecraft:stone", 2)));
        for (int i = 2; i < StorageIndex.MAX_CONTAINERS; i++) {
            Spot s = new Spot("minecraft:overworld", i + 100, 64, 0);
            initialA.put(s, new Entry(s, null, 100L + i, Map.of("minecraft:cobblestone", 1)));
        }
        io.seed(worldA, initialA);

        List<Entry> eventsA = List.of(
                new Entry(LEFT, RIGHT, 5L, Map.of("minecraft:bread", 6)),
                new Entry(LEFT, null, 500L, Map.of("minecraft:bread", 4)),
                new Entry(NETHER, null, 501L, Map.of("minecraft:quartz", 12)),
                new Entry(new Spot("minecraft:overworld", 9001, 64, 0), null, 502L, Map.of("minecraft:gold_ingot", 2)));
        Entry eventB = new Entry(LEFT, null, 600L, Map.of("minecraft:diamond", 1));

        // Alternate between canonical and alias path for worldA + separate file worldB.
        router.remember(worldA, eventsA.get(0));
        router.remember(worldAAlias, eventsA.get(1));
        router.remember(worldB, eventB);
        router.remember(worldA, eventsA.get(2));
        router.remember(worldAAlias, eventsA.get(3));

        assertEquals(2, sched.totalDelayedScheduled, "normalized alias must share one delayed task per file");
        assertEquals(2, sched.peakLiveDelayed);

        sched.advanceTo(200L);
        assertEquals(2, io.readCalls);
        assertEquals(2, io.writeCalls);

        Map<Spot, Entry> actualA = router.snapshotNow(router.captureForSnapshot(), worldA);
        assertEquals(replaySequential(initialA, eventsA), actualA);
        assertFalse(actualA.containsKey(RIGHT), "transitive double chest split must remove stale partner");
        assertEquals(Map.of(LEFT, eventB), router.snapshotNow(router.captureForSnapshot(), worldB));
    }

    @Test
    void failedReadsWritesAndInvalidatePreserveFifoWithoutUnboundedRetries() throws IOException {
        Path file = tempDir.resolve("failures.json");
        CountingIo io = new CountingIo();
        FakeScheduler sched = new FakeScheduler();
        List<IOException> errors = new ArrayList<>();
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> errors.add(e), 200L);

        // Read failure leaves entry pending and schedules NO automatic retry loop.
        Entry e1 = new Entry(LEFT, null, 1L, Map.of("minecraft:bread", 2));
        io.failNextRead = new IOException("read boom");
        router.remember(file, e1);
        sched.advanceTo(200L);
        assertEquals(1, errors.size());
        assertEquals(0, sched.liveDelayedCount(), "must not spin retry timers on read failure");
        assertEquals(0, sched.liveImmediateCount());
        assertTrue(router.currentStore().hasPending(file));

        // Next update schedules one timer; write failure keeps FIFO [e1, e2] and does not retry infinitely.
        Entry e2 = new Entry(LEFT, RIGHT, 2L, Map.of("minecraft:bread", 6));
        io.failNextWrite = new IOException("write boom");
        router.remember(file, e2);
        sched.advanceTo(400L);
        assertEquals(2, errors.size());
        assertEquals(0, sched.liveDelayedCount(), "must not spin retry timers on write failure");
        assertEquals(2, router.currentStore().pendingCount(file));

        // Split update arrives, then flushAndInvalidate bypasses delay, replays [e1, e2, e3] FIFO, clears cache.
        Entry e3 = new Entry(LEFT, null, 3L, Map.of("minecraft:bread", 3));
        router.remember(file, e3);
        router.flushAndInvalidate(file);
        assertEquals(1, sched.liveImmediateCount());
        sched.serviceDue();
        assertEquals(2, errors.size());
        assertFalse(router.currentStore().hasPending(file));

        Map<Spot, Entry> expected = replaySequential(Map.of(), List.of(e1, e2, e3));
        assertEquals(expected, io.disk.get(file.toAbsolutePath().normalize()));

        // Verify persisted cache was invalidated by checking next snapshot re-reads disk.
        int readsBefore = io.readCalls;
        assertEquals(expected, router.snapshotNow(router.captureForSnapshot(), file));
        assertEquals(readsBefore + 1, io.readCalls);
    }

    @Test
    void storageObservationCoreCloseFlushesCoalescedUpdatesImmediately() throws IOException {
        Path file = tempDir.resolve("core-coalesce.json");
        CountingIo io = new CountingIo();
        FakeScheduler sched = new FakeScheduler();
        StorageSessionRouter router = new StorageSessionRouter(io, sched, (f, e) -> fail(e), 200L);
        StorageObservationCore core = new StorageObservationCore();

        Object level = new Object();
        Object player = new Object();
        Object[] slotItems = new Object[27];
        int[] slotCounts = new int[27];
        Object screenObj = new Object();
        Object menuObj = new Object();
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
            @Override public boolean menuSynced(Object owner, Object menu) { return true; }
            @Override public void chestBlocked(Object owner) {}
            @Override public boolean isChestMenu(Object menu) { return menu == menuObj; }
            @Override public int menuContainerId(Object menu) { return 7; }
            @Override public int menuSlotCount(Object menu) { return 63; }
            @Override public int chestSlotCount(Object menu) { return 27; }
            @Override public boolean cursorEmpty(Object menu) { return true; }
            @Override public void readSlot(Object menu, int i, StorageSlotFingerprint.Slot out) {
                if (slotItems[i] != null && slotCounts[i] > 0) out.set(slotItems[i], slotCounts[i]);
            }
            @Override public String itemId(Object raw) { return (String) raw; }
            @Override public long epochSecond() { return clock[0]; }
            @Override public void remember(Path f, Entry e) { router.remember(f, e); }
            @Override public void flush(Path f) { router.flush(f); }
            @Override public void flushAndInvalidate(Path f) { router.flushAndInvalidate(f); }
            @Override public void flushAndResetSession(Path f) { router.flushAndResetSession(f); }
        };

        Point pos = new Point(10, 64, 2);
        ChestEntry chest = new ChestEntry(pos, null, "single", "inspected", Map.of(), null);
        assertTrue(core.beginUse(env, 1, false));
        core.activate(new Target(level, player, pos, "minecraft:chest", chest, new Object(), null,
                file, "minecraft:overworld", null));
        core.opened(env, menuObj, true);
        core.content(env, 7, 63);
        core.acknowledge(env, 1);

        // 4 rapid slot updates within 150ms coalesce into a single write on ESC close
        for (int i = 1; i <= 4; i++) {
            slotItems[0] = "minecraft:bread";
            slotCounts[0] = i;
            clock[0] = 1_700_000_000L + i;
            core.tick(env);
            if (i < 4) sched.advanceTo(sched.nowMs + 50L);
        }
        assertEquals(0, io.writeCalls, "routine updates should still be coalesced inside 200ms");

        slotCounts[0] = 9;
        clock[0] = 1_700_000_099L;
        core.beforeClose(env);
        sched.serviceDue();
        assertEquals(1, io.readCalls);
        assertEquals(1, io.writeCalls, "close must flush all 5 updates in one write without waiting for timer");
        assertEquals(Map.of("minecraft:bread", 9), io.disk.get(file.toAbsolutePath().normalize()).get(LEFT).items());
        assertEquals(1_700_000_099L, io.disk.get(file.toAbsolutePath().normalize()).get(LEFT).checkedAt());
    }

    @Test
    void scheduledExecutorAdapterRunsOnSingleThreadAndBypassesDelayOnCloseAndSnapshot() throws Exception {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, job -> {
            Thread t = new Thread(job, "nb-coalesce-test");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        try {
            Path file = tempDir.resolve("real-exec.json");
            CountingIo io = new CountingIo();
            AtomicReference<String> ioThread = new AtomicReference<>();
            io.onWrite = () -> ioThread.set(Thread.currentThread().getName());
            StorageSessionRouter router = new StorageSessionRouter(io, StorageSessionRouter.scheduled(exec),
                    (f, e) -> fail(e), StorageSessionRouter.DEFAULT_COALESCE_MS);

            Entry e1 = new Entry(LEFT, null, 700L, Map.of("minecraft:apple", 3));
            router.remember(file, e1);
            // snapshotNow must complete immediately without waiting for the 200ms delay.
            Map<Spot, Entry> snap = exec.submit(() -> router.snapshotNow(router.captureForSnapshot(), file))
                    .get(2, TimeUnit.SECONDS);
            assertEquals(Map.of(LEFT, e1), snap);
            assertEquals("nb-coalesce-test", ioThread.get());
            assertEquals(0, exec.getQueue().size(), "cancelled delayed task should be removed from queue");

            // Close flush also bypasses delay and persists cleanly.
            Entry e2 = new Entry(LEFT, null, 701L, Map.of("minecraft:apple", 8));
            router.remember(file, e2);
            router.flush(file);
            assertEquals(Map.of(LEFT, e2), exec.submit(() -> router.snapshotNow(router.captureForSnapshot(), file))
                    .get(2, TimeUnit.SECONDS));
            assertEquals(2, io.writeCalls);
            assertEquals(Set.of(LEFT), io.disk.get(file.toAbsolutePath().normalize()).keySet());
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(2, TimeUnit.SECONDS);
        }
    }
}
