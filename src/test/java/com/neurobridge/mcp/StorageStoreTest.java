package com.neurobridge.mcp;

import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Spot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class StorageStoreTest {
    private static final Spot LEFT = new Spot("minecraft:overworld", 10, 64, 2);
    private static final Spot RIGHT = new Spot("minecraft:overworld", 11, 64, 2);
    private static final Spot OTHER = new Spot("minecraft:overworld", 20, 64, 2);
    private static final Spot NETHER = new Spot("minecraft:the_nether", 10, 64, 2);

    @TempDir Path tempDir;

    private static final class CountingIo implements StorageStore.IndexIo {
        final Map<Path, Map<Spot, Entry>> disk = new LinkedHashMap<>();
        int readCalls;
        int writeCalls;
        int successfulWrites;
        IOException failNextRead;
        IOException failNextWrite;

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
            if (failNextWrite != null) {
                IOException ex = failNextWrite;
                failNextWrite = null;
                throw ex;
            }
            successfulWrites++;
            disk.put(norm(file), new LinkedHashMap<>(index));
        }
    }

    private static final class ManualExecutor implements java.util.concurrent.Executor {
        final Deque<Runnable> queue = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            queue.addLast(command);
        }

        void runNext() {
            Runnable next = queue.pollFirst();
            assertNotNull(next, "Expected a queued IO task");
            next.run();
        }

        void drainAll() {
            while (!queue.isEmpty()) {
                queue.pollFirst().run();
            }
        }
    }

    private static final class SlotBuffer {
        final Object[] items;
        final int[] counts;
        int readCalls;

        SlotBuffer(int size) {
            this.items = new Object[size];
            this.counts = new int[size];
        }

        void set(int slot, Object item, int count) {
            items[slot] = item;
            counts[slot] = count;
        }

        void read(int index, StorageSlotFingerprint.Slot out) {
            readCalls++;
            if (items[index] != null && counts[index] > 0) {
                out.set(items[index], counts[index]);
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

    @Test
    void unchangedOpenContainerSkipsSnapshotRebuildsAndRedundantWrites() throws IOException {
        Path file = tempDir.resolve("world-a.json");
        int slots = 54;
        int ticks = 100;
        Object bread = "minecraft:bread";
        Object stick = "minecraft:stick";

        SlotBuffer chest = new SlotBuffer(slots);
        chest.set(0, bread, 16);
        chest.set(5, stick, 4);

        // Baseline: rebuilds a map on every tick; writes on first observation only.
        int baselineSlotReads = 0;
        int baselineSnapshots = 0;
        int baselineReads = 0;
        int baselineWrites = 0;
        Map<String, Integer> baselineLast = null;
        for (int tick = 0; tick < ticks; tick++) {
            Map<String, Integer> built = new LinkedHashMap<>();
            for (int i = 0; i < slots; i++) {
                baselineSlotReads++;
                if (chest.items[i] != null && chest.counts[i] > 0) {
                    built.merge((String) chest.items[i], chest.counts[i], Integer::sum);
                }
            }
            baselineSnapshots++;
            if (!built.equals(baselineLast)) {
                baselineLast = built;
                baselineReads++;
                baselineWrites++;
            }
        }

        // After: fingerprint reads slots once per tick, rebuilds snapshot once, writes once.
        CountingIo io = new CountingIo();
        StorageStore store = new StorageStore(io);
        StorageSlotFingerprint fingerprint = new StorageSlotFingerprint();
        int afterSnapshots = 0;
        Map<String, Integer> last = null;
        for (int tick = 0; tick < ticks; tick++) {
            if (!fingerprint.update(slots, chest::read)) continue;
            Map<String, Integer> built = new LinkedHashMap<>();
            for (int i = 0; i < slots; i++) {
                Object item = fingerprint.itemAt(i);
                if (item != null) built.merge((String) item, fingerprint.countAt(i), Integer::sum);
            }
            afterSnapshots++;
            if (!built.equals(last)) {
                last = built;
                store.enqueue(file, new Entry(LEFT, null, 100L + tick, Map.copyOf(built)));
            }
        }
        store.flush(file);

        assertEquals(ticks * slots, baselineSlotReads);
        assertEquals(ticks * slots, chest.readCalls);
        assertEquals(ticks, baselineSnapshots);
        assertEquals(1, afterSnapshots);
        assertEquals(1, baselineReads);
        assertEquals(1, baselineWrites);
        assertEquals(1, io.readCalls);
        assertEquals(1, io.writeCalls);

        // Second flush with no new changes performs zero reads and zero writes.
        assertEquals(0, store.flush(file));
        assertEquals(1, io.readCalls);
        assertEquals(1, io.writeCalls);
    }

    @Test
    void sequentialChangesReuseCachedIndexWithoutExtraReads() throws IOException {
        // Without IO backlog, StorageMemory flushes each observation immediately:
        // cache cuts disk reads from 20 -> 1 while writes remain 20.
        Path file = tempDir.resolve("sequential.json");
        CountingIo io = new CountingIo();
        StorageStore store = new StorageStore(io);

        int writes = 0;
        for (int step = 1; step <= 20; step++) {
            store.enqueue(file, new Entry(LEFT, null, (long) step, Map.of("minecraft:bread", step)));
            writes += store.flush(file);
        }
        assertEquals(1, io.readCalls);
        assertEquals(20, writes);
        assertEquals(20, io.writeCalls);
        assertEquals(Map.of("minecraft:bread", 20), store.snapshot(file).get(LEFT).items());
        assertEquals(1, io.readCalls);
    }

    @Test
    void queuedChangesUnderBacklogReplayFifoInSingleReadAndWrite() throws IOException {
        // When the single-thread IO executor is busy (backlog), all queued changes are retained
        // in strict FIFO order (no unsafe compaction) and applied in 1 read + 1 write.
        Path file = tempDir.resolve("burst.json");
        Object bread = "minecraft:bread";
        Object apple = "minecraft:apple";
        SlotBuffer chest = new SlotBuffer(27);
        StorageSlotFingerprint fp = new StorageSlotFingerprint();
        CountingIo io = new CountingIo();
        StorageStore store = new StorageStore(io);

        int snapshots = 0;
        int enqueued = 0;
        Map<String, Integer> last = null;

        // 1..18: rapid same-slot count changes
        for (int step = 1; step <= 18; step++) {
            chest.set(0, bread, step);
            if (fp.update(27, chest::read)) {
                snapshots++;
                Map<String, Integer> built = aggregate(fp, 27);
                if (!built.equals(last)) {
                    last = built;
                    store.enqueue(file, new Entry(LEFT, null, (long) step, Map.copyOf(built)));
                    enqueued++;
                }
            }
        }
        // 19: rearrange without changing total count (snapshot rebuilds, no enqueue)
        chest.set(0, bread, 10);
        chest.set(1, bread, 8);
        if (fp.update(27, chest::read)) {
            snapshots++;
            Map<String, Integer> built = aggregate(fp, 27);
            if (!built.equals(last)) {
                last = built;
                store.enqueue(file, new Entry(LEFT, null, 19L, Map.copyOf(built)));
                enqueued++;
            }
        }
        // 20: item replacement in slot 0 (apple instead of bread)
        chest.set(0, apple, 3);
        if (fp.update(27, chest::read)) {
            snapshots++;
            Map<String, Integer> built = aggregate(fp, 27);
            if (!built.equals(last)) {
                last = built;
                store.enqueue(file, new Entry(LEFT, null, 20L, Map.copyOf(built)));
                enqueued++;
            }
        }
        // 21: final change right before flush
        chest.set(0, apple, 4);
        if (fp.update(27, chest::read)) {
            snapshots++;
            Map<String, Integer> built = aggregate(fp, 27);
            if (!built.equals(last)) {
                last = built;
                store.enqueue(file, new Entry(LEFT, null, 21L, Map.copyOf(built)));
                enqueued++;
            }
        }

        assertEquals(21, snapshots);
        assertEquals(20, enqueued);
        assertEquals(20, store.pendingCount(file));
        assertEquals(1, store.flush(file));
        assertEquals(1, io.readCalls);
        assertEquals(1, io.writeCalls);

        Map<Spot, Entry> saved = store.snapshot(file);
        assertEquals(Map.of("minecraft:apple", 4, "minecraft:bread", 8), saved.get(LEFT).items());
        assertEquals(21L, saved.get(LEFT).checkedAt());
        assertEquals(1, io.readCalls);
    }

    @Test
    void transitiveDoubleChestSplitDoesNotLeaveStalePartner() throws IOException {
        Path file = tempDir.resolve("transitive.json");
        CountingIo io = new CountingIo();
        Entry diskB = new Entry(RIGHT, null, 1L, Map.of("minecraft:cobblestone", 12));
        Map<Spot, Entry> initial = Map.of(RIGHT, diskB);
        io.seed(file, initial);

        Entry mergedAB = new Entry(LEFT, RIGHT, 2L, Map.of("minecraft:bread", 6));
        Entry splitA = new Entry(LEFT, null, 3L, Map.of("minecraft:bread", 4));
        List<Entry> events = List.of(mergedAB, splitA);
        Map<Spot, Entry> expected = replaySequential(initial, events);

        StorageStore store = new StorageStore(io);
        for (Entry e : events) store.enqueue(file, e);
        assertEquals(2, store.pendingCount(file));
        assertEquals(1, store.flush(file));
        assertEquals(1, io.readCalls);
        assertEquals(1, io.writeCalls);

        Map<Spot, Entry> actual = store.snapshot(file);
        assertEquals(expected, actual);
        assertEquals(Set.of(LEFT), actual.keySet());
        assertFalse(actual.containsKey(RIGHT), "stale partner B must be removed by A+B replay");
    }

    @Test
    void failedDoubleChestWriteFollowedBySingleSplitMatchesSequentialReplay() throws IOException {
        Path file = tempDir.resolve("failed-transitive.json");
        CountingIo io = new CountingIo();
        Entry diskB = new Entry(RIGHT, null, 1L, Map.of("minecraft:cobblestone", 12));
        Map<Spot, Entry> initial = Map.of(RIGHT, diskB);
        io.seed(file, initial);

        Entry mergedAB = new Entry(LEFT, RIGHT, 2L, Map.of("minecraft:bread", 6));
        Entry splitA = new Entry(LEFT, null, 3L, Map.of("minecraft:bread", 4));
        Map<Spot, Entry> expected = replaySequential(initial, List.of(mergedAB, splitA));

        StorageStore store = new StorageStore(io);
        store.enqueue(file, mergedAB);
        io.failNextWrite = new IOException("transient write failure");
        assertThrows(IOException.class, () -> store.flush(file));
        assertEquals(Set.of(RIGHT), io.disk.get(file.toAbsolutePath().normalize()).keySet());

        // Single A arrives after A+B failed; retry must keep A+B ahead of A.
        store.enqueue(file, splitA);
        assertEquals(2, store.pendingCount(file));
        assertEquals(1, store.flush(file));
        assertEquals(1, io.successfulWrites);

        Map<Spot, Entry> actual = store.snapshot(file);
        assertEquals(expected, actual);
        assertEquals(Set.of(LEFT), actual.keySet());
    }

    @Test
    void nearCapacityIntermediateEvictionMatchesSequentialReplay() throws IOException {
        Path file = tempDir.resolve("capacity.json");
        CountingIo io = new CountingIo();
        Map<Spot, Entry> initial = new LinkedHashMap<>();
        Spot oldestA = new Spot("minecraft:overworld", 0, 64, 0);
        Spot partnerB = new Spot("minecraft:overworld", 1, 64, 0);
        initial.put(oldestA, new Entry(oldestA, null, 10L, Map.of("minecraft:dirt", 1)));
        initial.put(partnerB, new Entry(partnerB, null, 11L, Map.of("minecraft:stone", 2)));
        for (int i = 2; i < StorageIndex.MAX_CONTAINERS; i++) {
            Spot s = new Spot("minecraft:overworld", i, 64, 0);
            initial.put(s, new Entry(s, null, 100L + i, Map.of("minecraft:cobblestone", 1)));
        }
        io.seed(file, initial);

        // Queue operations at exact capacity where intermediate eviction depends on arrival order.
        Spot extra1 = new Spot("minecraft:overworld", 9001, 64, 0);
        Spot extra2 = new Spot("minecraft:overworld", 9002, 64, 0);
        List<Entry> events = List.of(
                new Entry(oldestA, partnerB, 5L, Map.of("minecraft:bread", 3)),
                new Entry(extra1, null, 50L, Map.of("minecraft:iron_ingot", 4)),
                new Entry(oldestA, null, 500L, Map.of("minecraft:bread", 1)),
                new Entry(extra2, null, 501L, Map.of("minecraft:gold_ingot", 2)));
        Map<Spot, Entry> expected = replaySequential(initial, events);

        StorageStore store = new StorageStore(io);
        for (Entry e : events) store.enqueue(file, e);
        assertEquals(events.size(), store.pendingCount(file));
        assertEquals(1, store.flush(file));
        assertEquals(1, io.readCalls);
        assertEquals(1, io.writeCalls);

        assertEquals(expected, store.snapshot(file));
    }

    @Test
    void preservesDoubleChestOrderingEmptyChestWorldAndDimensionIsolation() throws IOException {
        Path worldA = tempDir.resolve("world-a.json");
        Path worldB = tempDir.resolve("world-b.json");
        CountingIo io = new CountingIo();
        StorageStore store = new StorageStore(io);

        // All four entries stay in strict FIFO order (no unsafe overlap compaction before replay).
        store.enqueue(worldA, new Entry(LEFT, RIGHT, 1L, Map.of("minecraft:bread", 6)));
        store.enqueue(worldA, new Entry(OTHER, null, 2L, Map.of("minecraft:iron_ingot", 3)));
        store.enqueue(worldA, new Entry(RIGHT, null, 3L, Map.of()));
        store.enqueue(worldA, new Entry(NETHER, null, 4L, Map.of("minecraft:quartz", 12)));
        store.enqueue(worldB, new Entry(LEFT, null, 5L, Map.of("minecraft:diamond", 1)));

        assertEquals(4, store.pendingCount(worldA));
        assertEquals(1, store.flush(worldA));
        assertEquals(1, store.flush(worldB));

        Map<Spot, Entry> a = store.snapshot(worldA);
        Map<Spot, Entry> b = store.snapshot(worldB);
        assertEquals(Set.of(OTHER, RIGHT, NETHER), a.keySet());
        assertFalse(a.containsKey(LEFT), "absent chest must be distinguishable from confirmed empty");
        assertTrue(a.containsKey(RIGHT) && a.get(RIGHT).items().isEmpty());
        assertEquals(3L, a.get(RIGHT).checkedAt());
        assertEquals(Map.of("minecraft:iron_ingot", 3), a.get(OTHER).items());
        assertEquals(Map.of("minecraft:quartz", 12), a.get(NETHER).items());
        assertEquals(Set.of(LEFT), b.keySet());
        assertEquals(Map.of("minecraft:diamond", 1), b.get(LEFT).items());
    }

    @Test
    void sessionRouterProtectsNewSessionFromDelayedLogoutReset() throws IOException {
        Path newFile = tempDir.resolve("new-world.json");
        Path samePath = tempDir.resolve("same-path.json");
        CountingIo io = new CountingIo();
        ManualExecutor executor = new ManualExecutor();
        List<IOException> errors = new ArrayList<>();
        StorageSessionRouter router = new StorageSessionRouter(io, executor, (file, err) -> errors.add(err));

        // Scenario A: IO busy, logout with null flushFile, new world writes before queued reset runs.
        StorageStore session1 = router.currentStore();
        router.flushAndResetSession(null);
        StorageStore session2 = router.currentStore();
        assertNotSame(session1, session2, "logout must rotate store synchronously");

        Entry newWorldEntry = new Entry(LEFT, null, 10L, Map.of("minecraft:emerald", 3));
        router.remember(newFile, newWorldEntry);
        executor.drainAll();

        assertTrue(errors.isEmpty());
        assertEquals(Map.of(LEFT, newWorldEntry), session2.snapshot(newFile));
        assertEquals(Map.of(LEFT, newWorldEntry), io.disk.get(newFile.toAbsolutePath().normalize()));

        // Scenario B: Same-path reuse while old logout flush/reset is still queued.
        Entry oldSameEntry = new Entry(LEFT, null, 11L, Map.of("minecraft:bread", 5));
        router.remember(samePath, oldSameEntry);
        // Queue logout (with old file flush) before session 2's flush executes.
        StorageStore session2Ref = router.currentStore();
        router.flushAndResetSession(samePath);
        StorageStore session3 = router.currentStore();
        assertNotSame(session2Ref, session3);

        Entry newSameEntry = new Entry(RIGHT, null, 12L, Map.of("minecraft:coal", 2));
        router.remember(samePath, newSameEntry);
        // Execute queued tasks in strict order: old flush -> old reset -> new flush.
        executor.drainAll();

        Map<Spot, Entry> finalSame = session3.snapshot(samePath);
        assertTrue(finalSame.containsKey(RIGHT), "delayed logout reset must not erase new session entry");
        assertEquals(Map.of("minecraft:coal", 2), finalSame.get(RIGHT).items());

        // Scenario C: flushAndInvalidate (clone/portal) keeps the same session and retains failed pending.
        Path portalFile = tempDir.resolve("portal.json");
        router.remember(portalFile, new Entry(OTHER, null, 20L, Map.of("minecraft:torch", 8)));
        io.failNextWrite = new IOException("temp failure");
        executor.runNext();
        assertEquals(1, errors.size());
        assertSame(session3, router.currentStore());
        router.flushAndInvalidate(portalFile);
        executor.drainAll();
        assertEquals(Map.of("minecraft:torch", 8), session3.snapshot(portalFile).get(OTHER).items());
    }

    @Test
    void worldRecreationAtSamePathDoesNotInheritOldCache() throws IOException {
        Path samePath = tempDir.resolve("recreated.json");
        CountingIo io = new CountingIo();
        StorageStore store = new StorageStore(io);

        // World 1 saves an observation.
        store.enqueue(samePath, new Entry(LEFT, null, 1L, Map.of("minecraft:bread", 5)));
        assertEquals(1, store.flush(samePath));
        assertEquals(1, io.readCalls);

        // Clone/portal invalidates persisted cache while keeping any pending failed writes.
        store.enqueue(samePath, new Entry(RIGHT, null, 2L, Map.of("minecraft:coal", 3)));
        io.failNextWrite = new IOException("temp error");
        assertThrows(IOException.class, () -> store.flush(samePath));
        store.invalidateAll();
        assertTrue(store.hasPending(samePath), "invalidateAll must not drop pending entries on clone");

        // Logout flushes and resets the retiring store so a fresh world at the same path starts clean.
        store.resetSession();
        assertFalse(store.hasPending(samePath));
        io.disk.remove(samePath.toAbsolutePath().normalize()); // World deleted and recreated empty.

        Map<Spot, Entry> recreated = store.snapshot(samePath);
        assertTrue(recreated.isEmpty(), "recreated world must not inherit cached entries from previous session");
        assertTrue(io.readCalls >= 2, "must re-read disk after session reset");
    }

    @Test
    void failedWriteAndReadKeepPendingEntriesWithoutCorruptingConfirmedCache() throws IOException {
        Path file = tempDir.resolve("retry.json");
        CountingIo io = new CountingIo();
        StorageStore store = new StorageStore(io);

        // Seed confirmed state.
        store.enqueue(file, new Entry(LEFT, null, 1L, Map.of("minecraft:bread", 2)));
        assertEquals(1, store.flush(file));
        assertEquals(1, io.writeCalls);

        // Fail next write; pending entry must survive and snapshot must fail honestly.
        store.enqueue(file, new Entry(LEFT, null, 2L, Map.of("minecraft:bread", 5)));
        io.failNextWrite = new IOException("disk full");
        assertThrows(IOException.class, () -> store.flush(file));
        assertTrue(store.hasPending(file));
        assertEquals(Map.of("minecraft:bread", 2), io.disk.get(file.toAbsolutePath().normalize()).get(LEFT).items());

        // Newer update on the same container follows the failed one in FIFO order.
        store.enqueue(file, new Entry(LEFT, null, 3L, Map.of("minecraft:bread", 9)));
        io.failNextWrite = new IOException("still full");
        assertThrows(IOException.class, () -> store.snapshot(file));
        assertTrue(store.hasPending(file));

        // Once disk recovers, snapshot replays the FIFO batch and returns the latest state.
        Map<Spot, Entry> recovered = store.snapshot(file);
        assertFalse(store.hasPending(file));
        assertEquals(Map.of("minecraft:bread", 9), recovered.get(LEFT).items());
        assertEquals(3L, recovered.get(LEFT).checkedAt());

        // Read failure before initial load preserves pending entries too.
        Path fresh = tempDir.resolve("fresh.json");
        store.enqueue(fresh, new Entry(RIGHT, null, 4L, Map.of("minecraft:coal", 7)));
        io.failNextRead = new IOException("read error");
        assertThrows(IOException.class, () -> store.flush(fresh));
        assertTrue(store.hasPending(fresh));
        assertEquals(Map.of("minecraft:coal", 7), store.snapshot(fresh).get(RIGHT).items());
    }

    @Test
    void worksEndToEndWithStorageIndexAndDelegatesEvictionByCheckedAt() throws IOException {
        Path file = tempDir.resolve("real-index.json");
        StorageStore store = new StorageStore(new StorageStore.IndexIo() {
            @Override public Map<Spot, Entry> read(Path f) throws IOException { return StorageIndex.read(f); }
            @Override public void write(Path f, Map<Spot, Entry> idx) throws IOException { StorageIndex.write(f, idx); }
        });

        // Entry 0 has the newest checkedAt despite being queued first; StorageStore must not trim it away.
        Spot newestFirst = new Spot("minecraft:overworld", 0, 64, 0);
        Spot oldestSecond = new Spot("minecraft:overworld", 1, 64, 0);
        store.enqueue(file, new Entry(newestFirst, null, 999_999L, Map.of("minecraft:emerald", 1)));
        for (int i = 1; i < StorageIndex.MAX_CONTAINERS + 5; i++) {
            Spot s = new Spot("minecraft:overworld", i, 64, 0);
            store.enqueue(file, new Entry(s, null, (long) i, Map.of("minecraft:cobblestone", 1)));
        }

        // All unique queued observations remain intact until StorageIndex.remember applies checkedAt eviction.
        assertEquals(StorageIndex.MAX_CONTAINERS + 5, store.pendingCount(file));
        assertEquals(1, store.flush(file));
        Map<Spot, Entry> disk = StorageIndex.read(file);
        assertEquals(StorageIndex.MAX_CONTAINERS, disk.size());
        assertTrue(disk.containsKey(newestFirst), "newest checkedAt entry must survive flush");
        assertFalse(disk.containsKey(oldestSecond), "oldest checkedAt entry should be evicted by StorageIndex");
    }

    private static Map<String, Integer> aggregate(StorageSlotFingerprint fp, int size) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            Object item = fp.itemAt(i);
            if (item != null) out.merge((String) item, fp.countAt(i), Integer::sum);
        }
        return out;
    }
}
