package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class StorageCloseTest {
    private static final Point SINGLE_POS = new Point(10, 64, 2);
    private static final Point DOUBLE_LEFT = new Point(20, 64, 2);
    private static final Point DOUBLE_RIGHT = new Point(21, 64, 2);
    private static final Spot SINGLE_SPOT = new Spot("minecraft:overworld", 10, 64, 2);
    private static final Spot DOUBLE_LEFT_SPOT = new Spot("minecraft:overworld", 20, 64, 2);
    private static final Spot DOUBLE_RIGHT_SPOT = new Spot("minecraft:overworld", 21, 64, 2);
    private static final Spot NETHER_SPOT = new Spot("minecraft:the_nether", 10, 64, 2);

    @TempDir Path tempDir;

    private static final class FakeMenu {
        final int containerId;
        final boolean chest;
        final int rows;
        final Object[] items;
        final int[] counts;
        Object carried;

        FakeMenu(int containerId, boolean chest, int rows) {
            this.containerId = containerId;
            this.chest = chest;
            this.rows = rows;
            int totalSlots = rows * 9 + 36;
            this.items = new Object[totalSlots];
            this.counts = new int[totalSlots];
        }

        void setSlot(int index, Object item, int count) {
            items[index] = count <= 0 ? null : item;
            counts[index] = count <= 0 ? 0 : count;
        }

        int totalSlots() {
            return items.length;
        }

        int chestSlots() {
            return rows * 9;
        }
    }

    private static final class FakeScreen {
        final FakeMenu menu;

        FakeScreen(FakeMenu menu) {
            this.menu = menu;
        }
    }

    private static final class CountingIo implements StorageStore.IndexIo {
        final Map<Path, Map<Spot, Entry>> disk = new LinkedHashMap<>();
        int readCalls;
        int writeCalls;
        IOException failNextWrite;

        private static Path norm(Path file) {
            return file.toAbsolutePath().normalize();
        }

        @Override
        public Map<Spot, Entry> read(Path file) throws IOException {
            readCalls++;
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
            disk.put(norm(file), new LinkedHashMap<>(index));
        }
    }

    private static final class ManualExecutor implements Executor {
        final Deque<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            tasks.addLast(command);
        }

        void drain() {
            while (!tasks.isEmpty()) {
                tasks.pollFirst().run();
            }
        }
    }

    private static final class Harness implements Env {
        final CountingIo io = new CountingIo();
        final ManualExecutor executor = new ManualExecutor();
        final List<IOException> ioErrors = new ArrayList<>();
        final StorageSessionRouter router = new StorageSessionRouter(io, executor, (file, err) -> ioErrors.add(err));
        final StorageObservationCore core = new StorageObservationCore();

        Object level = new Object();
        Object player = new Object();
        boolean alive = true;
        boolean sameThread = true;
        FakeMenu openMenu;
        Object screen;
        long tick = 10;
        long inputEpoch = 1;
        long epochSecond = 1_700_000_000L;
        boolean sameSource = true;
        CompletableFuture<Boolean> backingFuture = CompletableFuture.completedFuture(true);
        boolean menuSyncedResult = true;

        int chestBlockedCalls;
        int slotReadCalls;
        int itemIdCalls;
        int rememberCalls;
        int flushCalls;

        Target openConfirmedChest(Path file, String dimension, Point pos, Point partner, Object owner, FakeMenu chestMenu) {
            ChestEntry chest = new ChestEntry(pos, partner, partner == null ? "single" : "double", "inspected", Map.of(), null);
            Target target = new Target(level, player, pos, "minecraft:chest", chest, new Object(),
                    partner == null ? null : new Object(), file, dimension, owner);
            assertTrue(core.beginUse(this, 1, owner != null));
            core.activate(target);
            openMenu = chestMenu;
            screen = new FakeScreen(chestMenu);
            core.opened(this, chestMenu, true);
            core.content(this, chestMenu.containerId, chestMenu.totalSlots());
            core.acknowledge(this, 1);
            core.tick(this);
            assertTrue(core.hasActive());
            return target;
        }

        Map<Spot, Entry> snapshotNow(Path file) throws IOException {
            executor.drain();
            return router.captureForSnapshot().snapshot(file);
        }

        void resetCounters() {
            slotReadCalls = 0;
            itemIdCalls = 0;
            rememberCalls = 0;
            flushCalls = 0;
            io.readCalls = 0;
            io.writeCalls = 0;
        }

        @Override public boolean isSameThread() { return sameThread; }
        @Override public Object level() { return level; }
        @Override public Object player() { return player; }
        @Override public boolean playerAlive() { return alive; }
        @Override public Object openMenu() { return openMenu; }
        @Override public Object screen() { return screen; }
        @Override public Object screenMenu(Object s) { return s instanceof FakeScreen fs ? fs.menu : null; }
        @Override public long tickNow() { return tick; }
        @Override public long inputEpoch() { return inputEpoch; }
        @Override public boolean sameSource(Target t) { return sameSource; }
        @Override public CompletableFuture<Boolean> verifyBacking(Target t, int containerId) { return backingFuture; }
        @Override public boolean menuSynced(Object owner, Object menu) { return menuSyncedResult; }
        @Override public void chestBlocked(Object owner) { chestBlockedCalls++; }
        @Override public boolean isChestMenu(Object menu) { return menu instanceof FakeMenu fm && fm.chest; }
        @Override public int menuContainerId(Object menu) { return ((FakeMenu) menu).containerId; }
        @Override public int menuSlotCount(Object menu) { return ((FakeMenu) menu).totalSlots(); }
        @Override public int chestSlotCount(Object menu) { return ((FakeMenu) menu).chestSlots(); }
        @Override public boolean cursorEmpty(Object menu) { return ((FakeMenu) menu).carried == null; }
        @Override public void readSlot(Object menu, int index, StorageSlotFingerprint.Slot out) {
            slotReadCalls++;
            FakeMenu fm = (FakeMenu) menu;
            if (fm.items[index] != null && fm.counts[index] > 0) {
                out.set(fm.items[index], fm.counts[index]);
            }
        }
        @Override public String itemId(Object rawItem) {
            itemIdCalls++;
            return (String) rawItem;
        }
        @Override public long epochSecond() { return epochSecond; }
        @Override public void remember(Path file, Entry entry) {
            rememberCalls++;
            router.remember(file, entry);
        }
        @Override public void flush(Path file) {
            flushCalls++;
            router.flush(file);
        }
        @Override public void flushAndInvalidate(Path file) {
            router.flushAndInvalidate(file);
        }
        @Override public void flushAndResetSession(Path file) {
            router.flushAndResetSession(file);
        }
    }

    @Test
    void eitherHalfIdentifiesAPointButTakeNeedsTheCanonicalPairAndType() {
        Harness h = new Harness();
        FakeMenu menu = new FakeMenu(17, true, 6);
        Object owner = new Object();
        Target target = h.openConfirmedChest(tempDir.resolve("pair.json"), "minecraft:overworld",
                DOUBLE_LEFT, DOUBLE_RIGHT, owner, menu);
        assertTrue(h.core.matches(h, menu, DOUBLE_LEFT));
        assertTrue(h.core.matches(h, menu, DOUBLE_RIGHT));
        assertFalse(h.core.matches(h, menu, SINGLE_POS));
        assertFalse(h.core.matches(h, menu, new ChestEntry(DOUBLE_RIGHT, DOUBLE_LEFT, "double", "inspected", Map.of(), null)));
        assertFalse(h.core.matches(h, menu, new ChestEntry(DOUBLE_LEFT, SINGLE_POS, "double", "inspected", Map.of(), null)));
        assertFalse(h.core.matches(h, menu, new ChestEntry(DOUBLE_LEFT, DOUBLE_RIGHT, "single", "inspected", Map.of(), null)));
        assertFalse(h.core.confirmed(h, new Object(), menu));
        assertTrue(h.core.confirmed(h, owner, menu));
        assertTrue(h.core.matches(h, menu, target.chest().withStatus("empty", Map.of("minecraft:stone", 1), null)));
        assertEquals(0, h.flushCalls);
    }

    @Test
    void sourceLostAfterEvidenceRejectsDispatchAndInvalidatesOnlyOnLiveProbe() {
        Harness h = new Harness();
        FakeMenu menu = new FakeMenu(17, true, 6);
        h.openConfirmedChest(tempDir.resolve("changed.json"), "minecraft:overworld",
                DOUBLE_LEFT, DOUBLE_RIGHT, new Object(), menu);
        BooleanSupplier matches = () -> h.core.matches(h, menu, DOUBLE_RIGHT);
        ChestVisit.requireEvidence(true, () -> ChestOps.transferProblem(null, matches), () -> h.cursorEmpty(menu));
        h.resetCounters();
        h.sameSource = false;
        assertEquals("timeout", ChestOps.transferProblem("timeout", matches));
        assertTrue(h.core.hasActive());
        assertEquals(0, h.flushCalls);
        var failure = assertThrows(ApiFailure.class, () ->
                ChestVisit.transferIfMatching(matches.getAsBoolean(), () -> fail("unexpected transfer")));
        assertEquals("screen_closed", failure.reason());
        assertFalse(h.core.hasActive());
        assertEquals("menu_changed", ChestOps.transferProblem(null, matches));
        assertEquals(1, h.flushCalls);
        assertEquals(0, h.slotReadCalls);
    }

    @Test
    void transferGuardRechecksThePlayerAfterSuccessfulPreflight() {
        Harness h = new Harness();
        FakeMenu menu = new FakeMenu(17, true, 3);
        h.openConfirmedChest(tempDir.resolve("player.json"), "minecraft:overworld",
                SINGLE_POS, null, new Object(), menu);
        BooleanSupplier matches = () -> h.core.matches(h, menu, SINGLE_POS);
        assertNull(ChestOps.transferProblem(null, matches));
        h.player = new Object();
        assertEquals("menu_changed", ChestOps.transferProblem(null, matches));
        assertFalse(h.core.hasActive());
        assertEquals(1, h.flushCalls);
    }

    @Test
    void replacementWithSameContainerIdInvalidatesBothObservationAndOwnership() {
        Harness h = new Harness();
        FakeMenu original = new FakeMenu(17, true, 3);
        Object owner = new Object();
        h.openConfirmedChest(tempDir.resolve("replace.json"), "minecraft:overworld", SINGLE_POS, null, owner, original);
        FakeMenu replacement = new FakeMenu(original.containerId, true, 3);
        assertFalse(h.core.matches(h, replacement, SINGLE_POS));
        assertTrue(h.core.confirmed(h, owner, original));
        h.resetCounters();
        h.openMenu = replacement;
        h.screen = new FakeScreen(replacement);
        assertFalse(h.core.matches(h, original, SINGLE_POS));
        assertFalse(h.core.confirmed(h, owner, original));
        assertFalse(h.core.matches(h, replacement, SINGLE_POS));
        h.core.beforeClose(h);
        assertEquals(1, h.flushCalls);
        assertEquals(0, h.slotReadCalls);
    }

    @Test
    void finalSlotUpdateBeforeEscCloseWithoutNextTickIsPersisted() throws IOException {
        Path file = tempDir.resolve("esc-close.json");
        Harness h = new Harness();
        FakeMenu menu = new FakeMenu(7, true, 3);
        menu.setSlot(0, "minecraft:bread", 4);
        h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
        h.executor.drain();

        // Simulate ESC: ScreenEvent.KeyPressed.Pre bumps inputEpoch for a manual chest,
        // slot changes before the next client tick, then clientSideCloseContainer runs.
        h.inputEpoch++;
        menu.setSlot(0, "minecraft:bread", 9);
        menu.setSlot(1, "minecraft:diamond", 2);
        h.epochSecond++;

        // Vanilla order: LocalPlayer.clientSideCloseContainer HEAD -> super.closeContainer() -> setScreen(null)
        h.core.beforeClose(h);
        Object oldScreen = h.screen;
        h.openMenu = null;
        h.screen = null;
        h.core.onScreenClosing(h, oldScreen);
        h.tick++;
        h.core.tick(h);

        Map<Spot, Entry> saved = h.snapshotNow(file);
        assertEquals(Map.of("minecraft:bread", 9, "minecraft:diamond", 2), saved.get(SINGLE_SPOT).items());
        assertEquals(1_700_000_001L, saved.get(SINGLE_SPOT).checkedAt());
        assertFalse(h.core.hasActive());
    }

    @Test
    void finalSlotUpdateBeforeServerCloseWithoutNextTickIsPersisted() throws IOException {
        Path file = tempDir.resolve("server-close.json");
        Harness h = new Harness();
        FakeMenu menu = new FakeMenu(8, true, 3);
        menu.setSlot(0, "minecraft:iron_ingot", 5);
        h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
        h.executor.drain();

        menu.setSlot(0, "minecraft:iron_ingot", 1);
        h.epochSecond++;

        // ClientPacketListener.handleContainerClose -> LocalPlayer.clientSideCloseContainer
        h.core.beforeClose(h);
        Object oldScreen = h.screen;
        h.openMenu = null;
        h.screen = null;
        h.core.onScreenClosing(h, oldScreen);

        Map<Spot, Entry> saved = h.snapshotNow(file);
        assertEquals(Map.of("minecraft:iron_ingot", 1), saved.get(SINGLE_SPOT).items());
        assertEquals(1_700_000_001L, saved.get(SINGLE_SPOT).checkedAt());
    }

    @Test
    void finalSlotUpdateBeforeServerReplacementCapturesOldOnlyAndNeverReplacement() throws IOException {
        Path file = tempDir.resolve("replacement.json");
        Harness h = new Harness();
        FakeMenu oldMenu = new FakeMenu(9, true, 3);
        oldMenu.setSlot(0, "minecraft:oak_planks", 10);
        h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, oldMenu);
        h.executor.drain();

        // Final update to the confirmed old chest, then server immediately opens another menu with the SAME containerId.
        oldMenu.setSlot(0, "minecraft:oak_planks", 16);
        h.epochSecond++;
        h.core.beforeOpen(h);

        FakeMenu replacementSameId = new FakeMenu(9, true, 3);
        replacementSameId.setSlot(0, "minecraft:emerald", 64);
        h.openMenu = replacementSameId;
        h.screen = new FakeScreen(replacementSameId);
        h.core.opened(h, replacementSameId, true);
        h.core.onScreenClosing(h, new FakeScreen(oldMenu));

        Map<Spot, Entry> saved = h.snapshotNow(file);
        assertEquals(Map.of("minecraft:oak_planks", 16), saved.get(SINGLE_SPOT).items());
        assertFalse(saved.get(SINGLE_SPOT).items().containsKey("minecraft:emerald"));
        assertFalse(h.core.hasActive());
    }

    @Test
    void finalSlotUpdateBeforeDirectSetScreenWithoutNextTickIsPersisted() throws IOException {
        Path file = tempDir.resolve("direct-setscreen.json");
        Harness h = new Harness();
        FakeMenu menu = new FakeMenu(10, true, 3);
        menu.setSlot(2, "minecraft:coal", 8);
        h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
        h.executor.drain();

        menu.setSlot(2, "minecraft:coal", 12);
        h.epochSecond++;

        // Direct Minecraft.setScreen(other) fires ScreenEvent.Closing(old) while containerMenu is still oldMenu.
        Object oldScreen = h.screen;
        h.core.onScreenClosing(h, oldScreen);
        h.screen = new FakeScreen(new FakeMenu(10, true, 3));

        Map<Spot, Entry> saved = h.snapshotNow(file);
        assertEquals(Map.of("minecraft:coal", 12), saved.get(SINGLE_SPOT).items());
        assertFalse(h.core.hasActive());
    }

    @Test
    void scriptedCloseAndDuplicateCloseDoNotWriteDuplicates() throws IOException {
        Path file = tempDir.resolve("scripted-close.json");
        Harness h = new Harness();
        Object owner = new Object();
        FakeMenu menu = new FakeMenu(11, true, 3);
        menu.setSlot(0, "minecraft:bread", 3);
        h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, owner, menu);
        h.executor.drain();
        assertEquals(1, h.rememberCalls);
        assertEquals(1, h.io.writeCalls);

        // Final update then MenuLease.close calls observe() before player.closeContainer().
        menu.setSlot(0, "minecraft:bread", 7);
        h.core.observe(h);
        assertEquals(2, h.rememberCalls);

        // Following clientSideCloseContainer, ScreenEvent.Closing, and next tick must not enqueue again.
        h.core.beforeClose(h);
        Object oldScreen = h.screen;
        h.openMenu = null;
        h.screen = null;
        h.core.onScreenClosing(h, oldScreen);
        h.core.beforeClose(h);
        h.core.tick(h);

        Map<Spot, Entry> saved = h.snapshotNow(file);
        assertEquals(2, h.rememberCalls);
        assertEquals(2, h.io.writeCalls);
        assertEquals(Map.of("minecraft:bread", 7), saved.get(SINGLE_SPOT).items());
    }

    @Test
    void unchangedCloseAndRearrangeOnlyDoNotWriteDuplicates() throws IOException {
        Path file = tempDir.resolve("unchanged-close.json");
        Harness h = new Harness();
        FakeMenu menu = new FakeMenu(12, true, 3);
        menu.setSlot(0, "minecraft:bread", 10);
        h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
        h.executor.drain();
        assertEquals(1, h.rememberCalls);
        assertEquals(1, h.io.writeCalls);

        // Rearrange without changing total item counts, then close.
        menu.setSlot(0, "minecraft:bread", 4);
        menu.setSlot(1, "minecraft:bread", 6);
        h.core.beforeClose(h);
        h.openMenu = null;
        h.screen = null;
        h.core.beforeClose(h);

        Map<Spot, Entry> saved = h.snapshotNow(file);
        assertEquals(1, h.rememberCalls);
        assertEquals(1, h.io.writeCalls);
        assertEquals(Map.of("minecraft:bread", 10), saved.get(SINGLE_SPOT).items());
    }

    @Test
    void rejectsOccupiedCursorAndInvalidStatesOnClose() throws IOException {
        // 1. Occupied cursor
        {
            Path file = tempDir.resolve("cursor.json");
            Harness h = new Harness();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
            h.executor.drain();

            menu.setSlot(0, "minecraft:bread", 2);
            menu.carried = "minecraft:bread";
            h.core.beforeClose(h);
            assertEquals(Map.of("minecraft:bread", 4), h.snapshotNow(file).get(SINGLE_SPOT).items());
        }

        // 2. Mismatched player
        {
            Path file = tempDir.resolve("player.json");
            Harness h = new Harness();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
            h.executor.drain();

            menu.setSlot(0, "minecraft:bread", 99);
            h.player = new Object();
            h.core.beforeClose(h);
            assertEquals(Map.of("minecraft:bread", 4), h.snapshotNow(file).get(SINGLE_SPOT).items());
        }

        // 3. Mismatched world/level
        {
            Path file = tempDir.resolve("level.json");
            Harness h = new Harness();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
            h.executor.drain();

            menu.setSlot(0, "minecraft:bread", 99);
            h.level = new Object();
            h.core.beforeClose(h);
            assertEquals(Map.of("minecraft:bread", 4), h.snapshotNow(file).get(SINGLE_SPOT).items());
        }

        // 4. Dead player
        {
            Path file = tempDir.resolve("dead.json");
            Harness h = new Harness();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
            h.executor.drain();

            menu.setSlot(0, "minecraft:bread", 99);
            h.alive = false;
            h.core.beforeClose(h);
            assertEquals(Map.of("minecraft:bread", 4), h.snapshotNow(file).get(SINGLE_SPOT).items());
        }

        // 5. Same containerId, different menu object
        {
            Path file = tempDir.resolve("same-id.json");
            Harness h = new Harness();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
            h.executor.drain();

            FakeMenu otherMenu = new FakeMenu(1, true, 3);
            otherMenu.setSlot(0, "minecraft:netherite_ingot", 64);
            h.openMenu = otherMenu;
            h.screen = new FakeScreen(otherMenu);
            h.core.beforeClose(h);
            assertEquals(Map.of("minecraft:bread", 4), h.snapshotNow(file).get(SINGLE_SPOT).items());
        }

        // 6. Mismatched screen
        {
            Path file = tempDir.resolve("screen.json");
            Harness h = new Harness();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
            h.executor.drain();

            menu.setSlot(0, "minecraft:bread", 99);
            h.screen = new FakeScreen(new FakeMenu(1, true, 3));
            h.core.beforeClose(h);
            assertEquals(Map.of("minecraft:bread", 4), h.snapshotNow(file).get(SINGLE_SPOT).items());
        }

        // 7. Mismatched source (block broken/changed/unloaded)
        {
            Path file = tempDir.resolve("source.json");
            Harness h = new Harness();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
            h.executor.drain();

            menu.setSlot(0, "minecraft:bread", 99);
            h.sameSource = false;
            h.core.beforeClose(h);
            assertEquals(Map.of("minecraft:bread", 4), h.snapshotNow(file).get(SINGLE_SPOT).items());
        }

        // 8. Managed ESC (inputEpoch changed on a managed chest) is rejected without weakening validation
        {
            Path file = tempDir.resolve("managed-esc.json");
            Harness h = new Harness();
            Object owner = new Object();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, owner, menu);
            h.executor.drain();

            menu.setSlot(0, "minecraft:bread", 99);
            h.inputEpoch++;
            h.core.beforeClose(h);
            assertEquals(Map.of("minecraft:bread", 4), h.snapshotNow(file).get(SINGLE_SPOT).items());
        }

        // 9. Unconfirmed exchange (backing future incomplete) never persists on close
        {
            Path file = tempDir.resolve("unconfirmed.json");
            Harness h = new Harness();
            h.backingFuture = new CompletableFuture<>();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            ChestEntry chest = new ChestEntry(SINGLE_POS, null, "single", "inspected", Map.of(), null);
            h.core.beginUse(h, 1, false);
            h.core.activate(new Target(h.level, h.player, SINGLE_POS, "minecraft:chest", chest, new Object(), null,
                    file, "minecraft:overworld", null));
            h.openMenu = menu;
            h.screen = new FakeScreen(menu);
            h.core.opened(h, menu, true);
            h.core.content(h, menu.containerId, menu.totalSlots());
            h.core.acknowledge(h, 1);
            h.core.tick(h);

            h.core.beforeClose(h);
            assertEquals(0, h.rememberCalls);
            assertTrue(h.snapshotNow(file).isEmpty());
            assertFalse(h.core.hasActive());
        }

        // 10. Non-matching onScreenClosing does not discard or capture active chest
        {
            Path file = tempDir.resolve("other-screen-closing.json");
            Harness h = new Harness();
            FakeMenu menu = new FakeMenu(1, true, 3);
            menu.setSlot(0, "minecraft:bread", 4);
            h.openConfirmedChest(file, "minecraft:overworld", SINGLE_POS, null, null, menu);
            h.executor.drain();

            menu.setSlot(0, "minecraft:bread", 9);
            h.core.onScreenClosing(h, new FakeScreen(new FakeMenu(2, false, 3)));
            assertTrue(h.core.hasActive());
            assertEquals(Map.of("minecraft:bread", 4), h.snapshotNow(file).get(SINGLE_SPOT).items());
        }
    }

    @Test
    void doubleChestEmptyCloseDimensionIsolationFifoAndFailureRecovery() throws IOException {
        Path file = tempDir.resolve("world-iso.json");
        Harness h = new Harness();

        // Double chest (54 slots): initial item in slot 53 (second half).
        FakeMenu dbl = new FakeMenu(20, true, 6);
        dbl.setSlot(53, "minecraft:cobblestone", 32);
        h.openConfirmedChest(file, "minecraft:overworld", DOUBLE_LEFT, DOUBLE_RIGHT, null, dbl);

        // Final update empties the double chest right before close, while IO write fails once.
        h.io.failNextWrite = new IOException("transient failure");
        dbl.setSlot(53, null, 0);
        h.epochSecond++;
        h.core.beforeClose(h);
        h.openMenu = null;
        h.screen = null;
        h.executor.drain();
        assertEquals(1, h.ioErrors.size());

        // Subsequent Nether single chest in the same file must replay after failed overworld writes (FIFO recovery).
        FakeMenu nether = new FakeMenu(21, true, 3);
        nether.setSlot(0, "minecraft:quartz", 12);
        h.epochSecond++;
        h.openConfirmedChest(file, "minecraft:the_nether", SINGLE_POS, null, null, nether);
        h.core.beforeClose(h);

        Map<Spot, Entry> saved = h.snapshotNow(file);
        assertEquals(Set.of(DOUBLE_LEFT_SPOT, NETHER_SPOT), saved.keySet());
        assertFalse(saved.containsKey(DOUBLE_RIGHT_SPOT));
        assertTrue(saved.get(DOUBLE_LEFT_SPOT).items().isEmpty());
        assertEquals(Map.of("minecraft:quartz", 12), saved.get(NETHER_SPOT).items());
    }

    @Test
    void productionPath100TickUnchangedCountersMatchFingerprintModel() throws IOException {
        Path file = tempDir.resolve("counters-100.json");
        Harness h = new Harness();
        FakeMenu dbl = new FakeMenu(30, true, 6);
        dbl.setSlot(0, "minecraft:bread", 16);
        dbl.setSlot(5, "minecraft:stick", 4);

        h.resetCounters();
        h.openConfirmedChest(file, "minecraft:overworld", DOUBLE_LEFT, DOUBLE_RIGHT, null, dbl);
        // openConfirmedChest runs tick() inside content(), acknowledge(), and explicit tick() -> 3 ticks total so far.
        for (int i = 0; i < 97; i++) {
            h.tick++;
            h.core.tick(h);
        }
        h.core.beforeClose(h);
        h.executor.drain();

        // 100 observations of 54 slots -> 5400 slot reads, only 1 snapshot build (2 itemId lookups), 1 write.
        assertEquals(100 * 54, h.slotReadCalls);
        assertEquals(2, h.itemIdCalls);
        assertEquals(1, h.rememberCalls);
        assertEquals(1, h.io.readCalls);
        assertEquals(1, h.io.writeCalls);
    }

    @Test
    void beforeCloseDoesNotDropPendingOpenWithoutMenuAndLogoutIsolatesSession() throws IOException {
        Path file = tempDir.resolve("pending-and-logout.json");
        Harness h = new Harness();
        ChestEntry chest = new ChestEntry(SINGLE_POS, null, "single", "inspected", Map.of(), null);
        assertTrue(h.core.beginUse(h, 1, false));
        h.core.activate(new Target(h.level, h.player, SINGLE_POS, "minecraft:chest", chest, new Object(), null,
                file, "minecraft:overworld", null));

        // Stray close before OpenScreen arrives (menu == null) must not discard the pending open.
        h.core.beforeClose(h);
        assertTrue(h.core.hasActive());
        assertEquals(0, h.rememberCalls);

        // Complete opening, observe final state on close, then logout before IO drains.
        FakeMenu menu = new FakeMenu(40, true, 3);
        menu.setSlot(0, "minecraft:apple", 5);
        h.openMenu = menu;
        h.screen = new FakeScreen(menu);
        h.core.opened(h, menu, true);
        h.core.content(h, menu.containerId, menu.totalSlots());
        h.core.acknowledge(h, 1);
        menu.setSlot(0, "minecraft:apple", 8);
        h.core.beforeClose(h);
        StorageStore retiring = h.router.currentStore();
        h.core.resetForLogout(h);
        StorageStore fresh = h.router.currentStore();
        assertNotSame(retiring, fresh);

        // Write a new observation in the new session before draining old logout tasks.
        Entry nextSession = new Entry(NETHER_SPOT, null, 2_000_000_000L, Map.of("minecraft:quartz", 3));
        Path nextFile = tempDir.resolve("next-session.json");
        h.router.remember(nextFile, nextSession);
        h.executor.drain();

        assertEquals(Map.of(NETHER_SPOT, nextSession), fresh.snapshot(nextFile));
        assertEquals(Map.of("minecraft:apple", 8), h.io.disk.get(file.toAbsolutePath().normalize()).get(SINGLE_SPOT).items());
    }
}
