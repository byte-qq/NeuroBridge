package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import static com.neurobridge.api.CraftCaptureTest.*;
import static org.junit.jupiter.api.Assertions.*;

class CraftPreparationTest {
    /** Queue model: every submission can run immediately at START until the worker waits for END. */
    private static final class Game implements CraftPreparation.Client {
        final Fixture fixture;
        final List<Integer> work = new ArrayList<>();
        int tick, submissions, queries, publications;
        boolean client;
        String session, grid, inventory;
        Boolean rule = false;
        Runnable onEnd = () -> {}, onComplete = () -> {}, onBook = () -> {}, onRule = () -> {};

        Game(int n) {
            var rows = new ArrayList<Recipe>();
            for (int i = 0; i < n; i++) rows.add(new Recipe("r" + i, true, 0, true, new Input(null, "raw")));
            fixture = new Fixture(rows);
        }

        @Override public String live() {
            assertTrue(client);
            return session;
        }
        @Override public String emptyGrid() { return grid; }
        @Override public String inventoryProblem() { return inventory; }
        @Override public CraftCapture.State advance() {
            assertTrue(client);
            var slice = fixture.next(tick, () -> 0);
            assertEquals(tick, work.size());
            work.add(slice.work());
            if (slice.state() == CraftCapture.State.COMPLETE) onComplete.run();
            return slice.state();
        }
        @Override public String publicationProblem() {
            assertTrue(client);
            boolean same = fixture.verify();
            onBook.run();
            return same ? null : "recipe_book_changed";
        }
        @Override public CraftSnapshot snapshot(Boolean limited) {
            assertTrue(client);
            publications++;
            return new CraftSnapshot(List.of(), fixture.cursor.patterns(), false, true, limited);
        }

        private CraftPreparation.Turn submit(Supplier<CraftPreparation.Turn> task) {
            assertFalse(client);
            submissions++;
            client = true;
            try {
                return task.get();
            } finally {
                client = false;
            }
        }

        private void end() {
            assertFalse(client);
            assertTrue(++tick < 20);
            onEnd.run();
        }

        private Boolean serverRule() {
            assertFalse(client);
            if (++queries == 2) onRule.run();
            return rule;
        }

        CraftRun.Start capture(int have, boolean integrated) {
            return CraftPreparation.capture(this, have, 3, integrated ? this::serverRule : null,
                    this::submit, this::end);
        }
    }

    private static void rejected(Game g, String reason, boolean integrated) {
        var result = g.capture(1, integrated);
        assertEquals(1, result.have());
        assertNull(result.snapshot());
        assertEquals(reason, result.failure().reason());
        assertTrue(result.failure().interrupted());
        assertEquals(0, g.publications);
    }

    @Test void satisfiedSkippedAndTinyFastPathAndActualWorkerYieldCount() {
        var done = new Game(1000);
        assertEquals(new CraftRun.Start(3, null, null), done.capture(3, true));
        assertEquals(0, done.queries + done.submissions + done.fixture.enumerations);
        var tiny = new Game(1);
        assertEquals(1, tiny.capture(0, true).snapshot().recipes().size());
        assertEquals(List.of(7), tiny.work);
        assertEquals(0, tiny.tick);
        assertEquals(1, tiny.submissions);
        var large = new Game(1000);
        assertEquals(1000, large.capture(0, true).snapshot().recipes().size());
        assertEquals(List.of(2048, 2048, 1905), large.work);
        assertEquals(2, large.tick);
        assertEquals(2, large.queries);
        assertEquals(1000, large.fixture.book);
        assertEquals(1, large.fixture.pins);
        assertEquals(1, large.publications);
    }

    @Test void staleGuardStopsBeforeReadingMoreIncludingSameManagerReloadAndRebind() {
        for (String change : List.of("player", "world", "connection", "damage", "manual_input", "menu_changed",
                "aborted", "cursor_occupied", "craft_grid_occupied", "selected", "stack", "reload", "tags", "rule")) {
            Game g = new Game(1000);
            String expected = switch (change) {
                case "player", "world", "connection" -> "world_changed";
                case "selected", "stack" -> "inventory_changed";
                case "reload", "tags", "rule" -> "not_verified";
                default -> change;
            };
            g.onEnd = () -> {
                switch (change) {
                    case "cursor_occupied", "craft_grid_occupied" -> g.grid = expected;
                    case "selected", "stack" -> g.inventory = expected;
                    default -> g.session = expected;
                }
            };
            rejected(g, expected, false);
            assertEquals(List.of(2048), g.work, change);
            assertEquals(0, g.fixture.book);
        }
    }

    @Test void publicationChecksUnreadAndAlreadyReadUnlocksAndRejectsLateChanges() {
        for (String key : List.of("r0", "r999")) {
            Game g = new Game(1000);
            g.onEnd = () -> g.fixture.locked = key;
            rejected(g, "recipe_book_changed", false);
            assertEquals(1, g.fixture.pins);
            assertEquals(1, g.fixture.enumerations);
        }
        Game last = new Game(1000);
        last.onComplete = () -> last.inventory = "inventory_changed";
        rejected(last, "inventory_changed", false);
        Game book = new Game(1000);
        book.onBook = () -> book.session = "not_verified";
        rejected(book, "not_verified", false);
        Game invalid = new Game(1000);
        invalid.fixture.onOption = () -> invalid.fixture.valid = false;
        rejected(invalid, "not_verified", false);
        assertEquals(0, invalid.tick);
        assertEquals(1, invalid.fixture.options);
    }

    @Test void integratedRuleTimeoutChangeAndStateDuringFinalServerWaitFailClosed() {
        Game timeout = new Game(1000);
        timeout.rule = null;
        rejected(timeout, "not_verified", true);
        assertEquals(0, timeout.fixture.enumerations);
        Game changed = new Game(1000);
        changed.onEnd = () -> changed.rule = true;
        rejected(changed, "not_verified", true);
        Game during = new Game(1000);
        during.onRule = () -> during.grid = "cursor_occupied";
        rejected(during, "cursor_occupied", true);
    }

    @Test void workerCancellationDuringYieldCannotResubmit() {
        Game g = new Game(1000);
        g.onEnd = () -> Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> g.capture(0, false));
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, g.submissions);
        assertEquals(0, g.publications);
    }
}
