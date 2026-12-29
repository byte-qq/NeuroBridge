package com.neurobridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.mcp.TakeJournal.Counts;
import com.neurobridge.mcp.TakeJournal.Order;
import com.neurobridge.script.ScriptTarget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TakeJournalTest {
    private static final Point CHEST = new Point(1, 64, 3);
    private static final String ITEM = "minecraft:bread";
    private static final Counts BEFORE = new Counts(3, 10, true);
    private final UUID player = UUID.randomUUID();
    private Order order;
    @TempDir Path directory;

    @BeforeEach void scan() {
        ChestRegistry.clearForTests();
        var chest = new ChestEntry(CHEST, null, "barrel", "inspected", Map.of(ITEM, 10), null);
        var scan = ChestRegistry.registerScan("world", "dim", player,
                List.of(chest, chest.withStatus("uninspected", null, "unloaded")));
        order = new Order(UUID.randomUUID(), scan.scanId, "world", "dim", player, Map.of(ITEM, 6));
    }

    private TakeJournal replay() { return TakeJournal.open(directory, order, true); }
    private Path file() { return directory.resolve(order.runId() + ".json"); }

    @Test void restartBeforeIntentAndEvictionPreserveTheOriginalSourcesAndRemainder() {
        replay();
        for (int i = 0; i < 32; i++) ChestRegistry.registerScan("world", "dim", player, List.of());
        var run = replay();
        assertEquals(1, run.sources().size());
        assertEquals(CHEST, run.sources().get(0).pos());
        assertNull(run.pending());
        run.begin(ITEM, CHEST, 4, BEFORE);
        assertTrue(run.confirm(new Counts(7, 6, true)));
        ChestRegistry.clearForTests();
        assertEquals(Map.of(ITEM, 2), replay().remaining());
        assertEquals(Map.of(ITEM, 4), replay().taken());
        assertThrows(ApiFailure.class, () -> replay().begin(ITEM, CHEST, 3, BEFORE));
    }

    @Test void interruptionAfterIntentNeverAuthorizesAnotherDebitOnAmbiguousEvidence() {
        replay().begin(ITEM, CHEST, 4, BEFORE);
        ChestRegistry.clearForTests();
        assertFalse(replay().confirm(null));
        for (Counts after : List.of(BEFORE, new Counts(7, 6, false), new Counts(5, 8, true),
                new Counts(7, 10, true), new Counts(3, 6, true), new Counts(8, 5, true))) {
            assertFalse(replay().confirm(after));
            assertTrue(replay().taken().isEmpty());
            assertNotNull(replay().pending());
            assertThrows(ApiFailure.class, () -> replay().begin(ITEM, CHEST, 4, BEFORE));
        }
        var stale = replay();
        assertTrue(replay().confirm(new Counts(7, 6, true)));
        assertThrows(ApiFailure.class, () -> stale.confirm(new Counts(7, 6, true)));
        assertFalse(replay().confirm(new Counts(7, 6, true)));
        assertEquals(Map.of(ITEM, 2), replay().remaining());
    }

    @Test void lostSecondSampleKeepsOnlyPreviouslyConfirmedProgress() {
        var run = replay();
        run.begin(ITEM, CHEST, 4, BEFORE);
        Counts partial = new Counts(7, 6, true);
        assertTrue(run.confirm(partial));
        run.begin(ITEM, CHEST, 2, partial);
        assertFalse(run.confirm(null));
        assertFalse(run.confirm(new Counts(9, 4, false)));
        var resumed = replay();
        assertEquals(Map.of(ITEM, 4), resumed.taken());
        assertEquals(Map.of(ITEM, 2), resumed.remaining());
        assertThrows(ApiFailure.class, () -> resumed.begin(ITEM, CHEST, 2, partial));
        assertTrue(resumed.confirm(new Counts(9, 4, true)));
        assertEquals(Map.of(ITEM, 6), replay().taken());
    }

    @Test void missingCorruptOrConflictingOrdersCannotBecomeNewOrders() throws Exception {
        assertEquals("take_recovery_required", assertThrows(ApiFailure.class,
                () -> TakeJournal.open(directory, order, false)).reason());
        replay().begin(ITEM, CHEST, 6, BEFORE);
        for (Order other : List.of(
                new Order(order.runId(), "other", "world", "dim", player, order.requested()),
                new Order(order.runId(), order.scanId(), "elsewhere", "dim", player, order.requested()),
                new Order(order.runId(), order.scanId(), "world", "nether", player, order.requested()),
                new Order(order.runId(), order.scanId(), "world", "dim", UUID.randomUUID(), order.requested()),
                new Order(order.runId(), order.scanId(), "world", "dim", player, Map.of(ITEM, 7))))
            assertEquals("request_conflict", assertThrows(ApiFailure.class,
                    () -> TakeJournal.open(directory, other, true)).reason());
        String original = Files.readString(file());
        Files.writeString(file(), original.replace("bread", "stone"));
        assertEquals("take_recovery_required", assertThrows(ApiFailure.class, this::replay).reason());
        Files.writeString(file(), "{");
        assertThrows(ApiFailure.class, this::replay);
        Files.delete(file());
        assertEquals("take_recovery_required", assertThrows(ApiFailure.class, this::replay).reason());
    }

    @Test void crashAfterConfirmationBeforeParentProgressDoesNotRepeatTake() throws Exception {
        var steps = new JsonArray();
        var step = new JsonObject();
        step.addProperty("op", "take");
        step.addProperty("scanId", order.scanId());
        steps.add(step);
        var parent = new FlowJournal(UUID.randomUUID(), player, "dim", steps, 0, null, null,
                "ready", null, null, null, ScriptTarget.GRAAL).bind(steps);
        assertFalse(parent.startedTake());
        assertTrue(parent.state("needs_check", "transfer_conflict").startedTake());
        assertTrue(parent.state("pending", null).startedTake());
        order = new Order(parent.takeId(), order.scanId(), "world", "dim", player, order.requested());
        var child = replay();
        Path flow = directory.resolve("flow.json");
        parent.startTake().save(flow);
        child.begin(ITEM, CHEST, 6, BEFORE);
        assertThrows(ApiFailure.class, () -> parent.startTake().reconciledTake(null));
        assertThrows(ApiFailure.class, () -> parent.startTake().reconciledTake(child));
        assertTrue(child.confirm(new Counts(9, 4, true)));
        ChestRegistry.clearForTests();
        var restored = FlowJournal.read(flow, parent.runId(), player, "dim");
        assertEquals(order.runId(), restored.takeId());
        assertEquals("ready", restored.reconciledTake(replay()).event());
        assertTrue(restored.reconciledTake(replay()).startedTake());
        assertTrue(replay().remaining().isEmpty());
        assertThrows(ApiFailure.class, () -> replay().begin(ITEM, CHEST, 1, BEFORE));
        assertFalse(restored.next(CHEST).startedTake());
    }
}
