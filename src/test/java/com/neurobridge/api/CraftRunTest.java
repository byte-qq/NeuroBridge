package com.neurobridge.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.neurobridge.api.CraftSnapshot.*;
import static com.neurobridge.api.RecipeIngredients.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class CraftRunTest {
    private static final SlotItem RAW = new SlotItem("raw", 1, 64);
    private final Thread worker = Thread.currentThread();
    private Thread client;
    private final java.util.concurrent.ExecutorService game = Executors.newSingleThreadExecutor(
            task -> client = new Thread(task, "fake-client"));

    @AfterEach void stop() throws InterruptedException {
        game.shutdownNow();
        assertTrue(game.awaitTermination(2, TimeUnit.SECONDS));
    }

    private <T> T call(Supplier<T> read) {
        assertSame(worker, Thread.currentThread(), "client must never wait for itself");
        try {
            return game.submit(() -> {
                assertSame(client, Thread.currentThread());
                return read.get();
            }).get(2, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError(e.getCause());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static Pattern pattern(boolean book, boolean large) {
        return new Pattern("recipe", "end", 1, 64, book, !large, true, 0,
                List.of(new Cell("raws", List.of("raw", "other"))));
    }

    /** Each callback is a synchronous, ordered turn on a different thread. No sleeps. */
    private final class Game implements CraftRun.Port {
        final List<String> effects = new ArrayList<>();
        final List<Integer> deficits = new ArrayList<>();
        final List<SlotItem> slots = new ArrayList<>(List.of(RAW, SlotItem.EMPTY));
        final boolean book, large;
        boolean owned, foreign, table = true, unlocked, alreadyOpen;
        int target = 1, have, epoch, capturedEpoch, failAt, attempts;
        String stop, occupied, refuseBeforeDispatch;
        Runnable beforeSelection = () -> {};
        CraftSnapshot captured;
        Runnable beforeOpen = () -> {}, beforeSend = () -> {}, afterFirst = () -> {};
        Runnable beforeHint = () -> {}, duringHint = () -> {};
        final CraftGate gate = new CraftGate(this::live, this::unchanged, () -> occupied);

        Game(boolean book, boolean large) {
            this.book = unlocked = book;
            this.large = large;
        }

        private String live() {
            assertSame(client, Thread.currentThread());
            if (stop != null) return stop;
            if (foreign) return "menu_changed";
            if (large && !table) return "need_crafting_table";
            return epoch != capturedEpoch ? "not_verified" : null;
        }

        private String unchanged() {
            assertSame(client, Thread.currentThread());
            if (!slots.equals(captured.slots())) return "inventory_changed";
            if (unlocked != captured.recipes().get(0).unlocked()) return "recipe_book_changed";
            return null;
        }

        private CraftSnapshot snapshot() {
            assertSame(client, Thread.currentThread());
            capturedEpoch = epoch;
            return captured = new CraftSnapshot(slots, List.of(pattern(unlocked, large)), alreadyOpen, table, false);
        }

        @Override public boolean onClient() { return Thread.currentThread() == client; }
        @Override public CraftRun.Start capture() {
            return call(() -> new CraftRun.Start(have, snapshot(), null));
        }
        @Override public String validate(boolean execution) {
            return call(() -> {
                String problem = live();
                return problem != null || execution ? problem : unchanged();
            });
        }
        @Override public CraftRun.Failure open() {
            return call(() -> {
                beforeOpen.run();
                String problem = gate.beforeOpen();
                if (problem != null) return CraftRun.Failure.stopped(problem);
                effects.add("open");
                owned = true;
                return null;
            });
        }
        @Override public CraftRun.Failure execute(Step step) {
            assertEquals(large ? 9 : 4, step.grid().length);
            assertNull(call(gate::check));
            return call(() -> {
                assertTrue(!large || owned || alreadyOpen);
                beforeSelection.run();
                if ("no_sources".equals(refuseBeforeDispatch)) {
                    return new CraftRun.Failure("blocked", refuseBeforeDispatch, false);
                }
                beforeSend.run();
                if (refuseBeforeDispatch != null) {
                    return new CraftRun.Failure("blocked", refuseBeforeDispatch, false);
                }
                if (!gate.dispatch(() -> effects.add(book ? "packet" : "pickup"))) {
                    return CraftRun.Failure.stopped(gate.check());
                }
                if (++attempts == failAt) {
                    slots.clear();
                    return new CraftRun.Failure("blocked", "no output", false);
                }
                slots.remove(0);
                have++;
                if (attempts == 1) afterFirst.run();
                String problem = gate.check();
                if (problem != null) return CraftRun.Failure.stopped(problem);
                effects.add("take");
                return null;
            });
        }
        @Override public CraftEvidence<Void> progress(int confirmed) {
            return call(() -> CraftEvidence.sample(gate.check(), confirmed, target, () -> have, null));
        }
        @Override public void close() {
            call(() -> {
                if (owned && !foreign) effects.add("close");
                owned = false;
                return null;
            });
        }
        @Override public CraftEvidence<CraftSnapshot> finish(int confirmed, boolean diagnose) {
            return call(() -> CraftEvidence.sample(diagnose ? gate.beforeFailureSample() : live(), confirmed, target, () -> have,
                    diagnose ? n -> {
                        beforeHint.run();
                        return CraftEvidence.reuse(this::live, () -> unlocked == captured.recipes().get(0).unlocked(),
                                () -> assertNull(live()), () -> captured =
                                        new CraftSnapshot(slots, captured.recipes(), alreadyOpen, table, false));
                    } : null));
        }

        CraftRun.Result run() {
            return CraftRun.run(this, "end", target, (data, id, n) -> {
                assertSame(worker, Thread.currentThread());
                deficits.add(n);
                if (deficits.size() == 2) duringHint.run();
                return data.plan(id, n);
            });
        }
    }

    @Test void synchronousClientEntryCannotQueueOrPlan() {
        var world = new Game(true, true);
        assertEquals("blocked", call(world::run).failure().reason());
        assertTrue(world.deficits.isEmpty());
        assertTrue(world.effects.isEmpty());
    }

    @Test void manualTwoByTwoAndOwnedBookThreeByThree() {
        var small = new Game(false, false);
        assertNull(small.run().failure());
        assertEquals(List.of("pickup", "take"), small.effects);
        var large = new Game(true, true);
        large.target = 2;
        large.slots.add(0, RAW);
        var result = large.run();
        assertNull(result.failure());
        assertEquals(2, result.have());
        assertEquals(List.of("open", "packet", "take", "packet", "take", "close"), large.effects);
        var open = new Game(false, true);
        open.alreadyOpen = true;
        assertNull(open.run().failure());
        assertEquals(List.of("pickup", "take"), open.effects);
    }

    @Test void changesBeforeUseAndAfterTransitionCannotSendEvenOneClick() {
        for (boolean book : List.of(false, true)) {
            for (String change : List.of("slots", "reload", "tags", "unlock", "menu", "table", "cursor_occupied",
                    "craft_grid_occupied", "world_changed", "death", "damage", "manual_input", "combat", "no_support", "aborted")) {
                for (boolean opening : List.of(true, false)) {
                    var world = new Game(book, true);
                    Runnable mutate = () -> {
                        switch (change) {
                            case "slots" -> Collections.swap(world.slots, 0, 1);
                            case "reload", "tags" -> world.epoch++;
                            case "unlock" -> world.unlocked = !world.unlocked;
                            case "menu" -> world.foreign = true;
                            case "table" -> world.table = false;
                            case "cursor_occupied", "craft_grid_occupied" -> world.occupied = change;
                            default -> world.stop = change;
                        }
                    };
                    if (opening) world.beforeOpen = mutate;
                    else world.beforeSend = mutate;
                    var result = world.run();
                    assertTrue(result.failure().interrupted(), change);
                    assertEquals(0, result.have());
                    assertEquals(opening ? List.of() : world.foreign ? List.of("open") : List.of("open", "close"),
                            world.effects, change);
                    assertEquals(List.of(1), world.deficits);
                }
            }
        }
    }

    @Test void laterClicksRemainGuardedAndNoForeignCleanupRuns() {
        var world = new Game(true, true);
        world.afterFirst = () -> world.foreign = true;
        var result = world.run();
        assertEquals("menu_changed", result.failure().reason());
        assertEquals(0, result.have());
        assertEquals(List.of("open", "packet"), world.effects);
        assertEquals("menu_changed", call(() -> {
            world.foreign = false;
            return world.gate.check();
        }));
    }

    @Test void externalItemsBeforeSourceSelectionOrPickupAreNotCrafted() {
        for (String refusal : List.of("no_sources", "source_changed")) {
            var world = new Game(false, false);
            world.target = 2;
            world.slots.add(0, RAW);
            world.refuseBeforeDispatch = refusal;
            Runnable sync = () -> {
                world.slots.set(0, new SlotItem("end", 1, 64));
                world.have = 1;
            };
            if ("no_sources".equals(refusal)) world.beforeSelection = sync;
            else world.beforeSend = sync;
            var result = world.run();
            assertEquals("blocked", result.failure().reason());
            assertEquals(refusal, result.failure().detail());
            assertTrue(result.failure().interrupted());
            assertEquals(0, result.have());
            assertEquals(0, result.have() - result.initial());
            assertNull(result.missing());
            assertEquals(List.of(2), world.deficits);
            assertTrue(world.effects.isEmpty());
        }
    }

    @Test void unchangedRefusalCanStillDiagnoseWithoutSending() {
        var world = new Game(false, false);
        world.refuseBeforeDispatch = "no_sources";
        var result = world.run();
        assertFalse(result.failure().interrupted());
        assertEquals(List.of(1, 1), world.deficits);
        assertTrue(world.effects.isEmpty());
    }

    @Test void firstSentPacketCanChangeInventoryBeforeFailure() {
        var world = new Game(true, false);
        world.failAt = 1;
        var result = world.run();
        assertFalse(result.failure().interrupted());
        assertEquals(Map.of("#raws", 1), result.missing().missing());
        assertEquals(List.of("packet"), world.effects);
    }

    private Game partial() {
        var world = new Game(true, false);
        world.target = 2;
        world.slots.add(0, RAW);
        world.failAt = 2;
        return world;
    }

    @Test void secondPlanUsesOnlyTheRemainingDeficitAndCannotReplay() {
        var world = partial();
        var result = world.run();
        assertEquals("blocked", result.failure().reason());
        assertEquals(1, result.have());
        assertEquals(List.of(2, 1), world.deficits);
        assertEquals(Map.of("#raws", 1), result.missing().missing());
        assertEquals(List.of("#raws"), result.missing().alternatives());
        assertEquals(List.of("packet", "take", "packet"), world.effects);
    }

    @Test void partialFailureCannotRebuildTheBookOrLoseConfirmedProgressForAHint() {
        for (String change : List.of("unlock", "tags", "cancel")) {
            var world = partial();
            world.beforeHint = () -> {
                switch (change) {
                    case "unlock" -> world.unlocked = false;
                    case "tags" -> world.epoch++;
                    default -> throw new CancellationException();
                }
            };
            var result = world.run();
            assertEquals(1, result.have());
            assertEquals("blocked", result.failure().reason());
            assertEquals("no output", result.failure().detail());
            assertNull(result.missing());
            assertEquals(List.of(2), world.deficits);
            assertEquals(List.of("packet", "take", "packet"), world.effects);
        }
    }

    @Test void diagnosticCannotReplacePrimaryFailureOrBorrowNewPlayersCount() {
        for (String change : List.of("world_changed", "unlock", "tags", "slots", "cancel")) {
            var world = partial();
            world.duringHint = () -> {
                if (change.equals("cancel")) throw new CancellationException();
                call(() -> {
                    switch (change) {
                        case "unlock" -> world.unlocked = false;
                        case "tags" -> world.epoch++;
                        case "slots" -> world.slots.add(RAW);
                        default -> { world.stop = change; world.have = 100; }
                    }
                    return null;
                });
            };
            var result = world.run();
            assertEquals("blocked", result.failure().reason());
            assertEquals("no output", result.failure().detail());
            assertTrue(result.failure().interrupted());
            assertEquals(1, result.have());
            assertNull(result.missing());
            assertEquals(List.of(2, 1), world.deficits);
            assertEquals(List.of("packet", "take", "packet"), world.effects);
        }
    }

    @Test void interruptionInSearchStopsBeforeAnyClientContinuation() {
        var world = new Game(true, true);
        try {
            assertThrows(CancellationException.class, () -> CraftRun.run(world, "end", 1, (data, id, n) -> {
                assertSame(worker, Thread.currentThread());
                // Interrupt inside an actual unmetered 6A catalog traversal.
                var entries = new java.util.AbstractList<RecipeEntry>() {
                    @Override public int size() { return 2; }
                    @Override public RecipeEntry get(int index) {
                        assertEquals(0, index);
                        Thread.currentThread().interrupt();
                        return data.recipes().get(0).project(3, new java.util.IdentityHashMap<>());
                    }
                };
                return planChain(id, n, data.slots(), List.of(), entries, true, false);
            }));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        // Drain all previously queued tasks before checking for late effects.
        assertTrue(call(() -> world.effects.isEmpty()));
    }

    @Test void snapshotOwnsAllListsAndDoesNotExposeAReusableGrid() {
        var options = new ArrayList<>(List.of("raw"));
        var cells = new ArrayList<>(List.of(new Cell(null, options), Cell.EMPTY));
        var patterns = new ArrayList<>(List.of(new Pattern("r", "end", 1, 64, true, true, true, 1, cells)));
        var slots = new ArrayList<>(List.of(RAW));
        var data = new CraftSnapshot(slots, patterns, false, false, true);
        options.clear();
        cells.clear();
        patterns.clear();
        slots.clear();
        var plan = data.plan("end", 1);
        plan.steps().get(0).grid()[0] = "changed";
        assertArrayEquals(new String[]{"raw", "", "", ""}, data.plan("end", 1).steps().get(0).grid());
        assertThrows(UnsupportedOperationException.class, () -> data.recipes().get(0).cells().get(0).options().clear());
        assertEquals("recipe_locked", new CraftSnapshot(data.slots(), List.of(pattern(false, false)),
                false, true, true).plan("end", 1).reason());
    }

    @Test void sixAFixturesKeepTheirBudgetAndResults() {
        RecipePlanningFixture.scenarios(input -> {
            var patterns = input.recipes().stream().map(entry -> {
                Ingredient ing = entry.grid()[0];
                var cell = new Cell(ing.tag() ? ing.reference() : null, ing.items());
                return new Pattern(entry.id(), entry.output(), entry.count(), entry.maxOutputStack(),
                        entry.unlocked(), true, false, 0, List.of(cell));
            }).toList();
            var data = new CraftSnapshot(input.slots(), patterns, false, false, false);
            var baseline = input.plan();
            var result = data.plan("end", input.need());
            assertEquals(baseline.reason(), result.reason(), input.name());
            assertEquals(baseline.missing(), result.missing());
            assertEquals(baseline.steps().size(), result.steps().size());
        });
    }

    @Test void progressInterruptionPreservesUpdatedConfirmedCountAndSkipsNextStepAndFinish() {
        var world = new Game(true, false);
        world.target = 2;
        world.slots.add(0, RAW);
        world.afterFirst = () -> world.stop = "manual_input";
        var result = world.run();
        assertEquals("manual_input", result.failure().reason());
        assertTrue(result.failure().interrupted());
        assertEquals(0, result.have());
        assertNull(result.missing());
        assertEquals(List.of("packet"), world.effects);

        // Now interrupt specifically inside progress() after a confirmed batch.
        var effects = new ArrayList<String>();
        var port = new CraftRun.Port() {
            int executes;
            boolean finished;
            @Override public boolean onClient() { return false; }
            @Override public CraftRun.Start capture() {
                return new CraftRun.Start(0, new CraftSnapshot(List.of(RAW, RAW), List.of(pattern(false, false)),
                        false, true, false), null);
            }
            @Override public String validate(boolean forExecution) { return null; }
            @Override public CraftRun.Failure open() { return null; }
            @Override public CraftRun.Failure execute(Step step) {
                effects.add("execute:" + (++executes));
                return null;
            }
            @Override public CraftEvidence<Void> progress(int confirmed) {
                effects.add("progress:" + confirmed);
                return new CraftEvidence<>("damage", 1, null);
            }
            @Override public void close() { effects.add("close"); }
            @Override public CraftEvidence<CraftSnapshot> finish(int confirmed, boolean diagnose) {
                finished = true;
                return new CraftEvidence<>(null, confirmed, null);
            }
        };
        var interrupted = CraftRun.run(port, "end", 2);
        assertEquals("damage", interrupted.failure().reason());
        assertTrue(interrupted.failure().interrupted());
        assertEquals(1, interrupted.have());
        assertNull(interrupted.missing());
        assertFalse(port.finished);
        assertEquals(List.of("execute:1", "progress:0", "close"), effects);
    }

    @Test void finishFailurePreservesConfirmedProgressAndOriginalExecutionFailure() {
        var port = new CraftRun.Port() {
            int executes;
            @Override public boolean onClient() { return false; }
            @Override public CraftRun.Start capture() {
                return new CraftRun.Start(0, new CraftSnapshot(List.of(RAW, RAW), List.of(pattern(false, false)),
                        false, true, false), null);
            }
            @Override public String validate(boolean forExecution) { return null; }
            @Override public CraftRun.Failure open() { return null; }
            @Override public CraftRun.Failure execute(Step step) {
                return ++executes == 1 ? null : new CraftRun.Failure("not_verified", "late packet", false);
            }
            @Override public CraftEvidence<Void> progress(int confirmed) {
                return new CraftEvidence<>(null, 1, null);
            }
            @Override public void close() {}
            @Override public CraftEvidence<CraftSnapshot> finish(int confirmed, boolean diagnose) {
                assertTrue(diagnose);
                assertEquals(1, confirmed);
                throw new IllegalStateException("finish boom");
            }
        };
        var result = CraftRun.run(port, "end", 2);
        assertEquals(1, result.have());
        assertEquals("not_verified", result.failure().reason());
        assertEquals("late packet", result.failure().detail());
        assertTrue(result.failure().interrupted());
        assertNull(result.missing());
        assertEquals(2, port.executes, "must never retry an uncertain step");
    }

    @Test void shortfallAfterAllStepsReturnsNotVerifiedWithoutRetrying() {
        var executes = new ArrayList<String>();
        var port = new CraftRun.Port() {
            @Override public boolean onClient() { return false; }
            @Override public CraftRun.Start capture() {
                return new CraftRun.Start(0, new CraftSnapshot(List.of(RAW, RAW), List.of(pattern(false, false)),
                        false, true, false), null);
            }
            @Override public String validate(boolean forExecution) { return null; }
            @Override public CraftRun.Failure open() { return null; }
            @Override public CraftRun.Failure execute(Step step) {
                executes.add(step.recipeId());
                return null;
            }
            @Override public CraftEvidence<Void> progress(int confirmed) {
                return new CraftEvidence<>(null, confirmed, null);
            }
            @Override public void close() {}
            @Override public CraftEvidence<CraftSnapshot> finish(int confirmed, boolean diagnose) {
                assertFalse(diagnose);
                return new CraftEvidence<>(null, 1, null);
            }
        };
        var result = CraftRun.run(port, "end", 2);
        assertEquals("not_verified", result.failure().reason());
        assertFalse(result.failure().interrupted());
        assertEquals(1, result.have());
        assertEquals(List.of("recipe", "recipe"), executes);
    }

    @Test void invalidPlanCallsValidateWithFalseAndNeverOpensOrExecutes() {
        var events = new ArrayList<String>();
        var port = new CraftRun.Port() {
            @Override public boolean onClient() { return false; }
            @Override public CraftRun.Start capture() {
                return new CraftRun.Start(0, new CraftSnapshot(List.of(), List.of(pattern(false, false)),
                        false, true, false), null);
            }
            @Override public String validate(boolean forExecution) {
                events.add("validate:" + forExecution);
                return "inventory_changed";
            }
            @Override public CraftRun.Failure open() { events.add("open"); return null; }
            @Override public CraftRun.Failure execute(Step step) { events.add("execute"); return null; }
            @Override public CraftEvidence<Void> progress(int confirmed) { return new CraftEvidence<>(null, confirmed, null); }
            @Override public void close() { events.add("close"); }
            @Override public CraftEvidence<CraftSnapshot> finish(int confirmed, boolean diagnose) {
                events.add("finish");
                return new CraftEvidence<>(null, confirmed, null);
            }
        };
        var result = CraftRun.run(port, "end", 1);
        assertEquals("inventory_changed", result.failure().reason());
        assertTrue(result.failure().interrupted());
        assertNull(result.missing());
        assertEquals(List.of("validate:false"), events);
    }

    @Test void intermediateDispatchFollowedByFailureWithZeroTargetOutputRemainsMarkedAsMutated() {
        var attempted = new java.util.concurrent.atomic.AtomicBoolean();
        var gate = new CraftGate(() -> null, () -> null, () -> null, () -> attempted.set(true));
        var mid = new Pattern("mid_recipe", "mid", 1, 64, true, true, true, 0,
                List.of(new Cell(null, List.of("raw"))));
        var end = new Pattern("end_recipe", "end", 1, 64, true, true, true, 0,
                List.of(new Cell(null, List.of("mid"))));
        var executed = new ArrayList<String>();
        var port = new CraftRun.Port() {
            int calls;
            @Override public boolean onClient() { return false; }
            @Override public CraftRun.Start capture() {
                return new CraftRun.Start(0, new CraftSnapshot(List.of(RAW), List.of(mid, end),
                        false, true, false), null);
            }
            @Override public String validate(boolean forExecution) { return null; }
            @Override public CraftRun.Failure open() { return null; }
            @Override public CraftRun.Failure execute(Step step) {
                executed.add(step.recipeId());
                if (++calls == 1) {
                    assertTrue(gate.dispatch(() -> {}));
                    return null;
                }
                // Second step fails with crafted=0 and non-not_verified reason after intermediate dispatch.
                return new CraftRun.Failure("blocked", "no output", false);
            }
            @Override public CraftEvidence<Void> progress(int confirmed) {
                return new CraftEvidence<>(null, confirmed, null);
            }
            @Override public void close() {}
            @Override public CraftEvidence<CraftSnapshot> finish(int confirmed, boolean diagnose) {
                return new CraftEvidence<>(null, confirmed, null);
            }
        };
        var result = CraftRun.run(port, "end", 1);
        assertEquals(List.of("mid_recipe", "end_recipe"), executed);
        assertEquals(0, result.have());
        assertEquals("blocked", result.failure().reason());
        assertTrue(gate.mayHaveMutated());
        assertTrue(attempted.get());
    }
}
