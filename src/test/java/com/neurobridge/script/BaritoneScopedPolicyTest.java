package com.neurobridge.script;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BaritoneScopedPolicyTest {
    public static final class BoolSetting {
        public Object value;
        BoolSetting(Object value) { this.value = value; }
    }

    public static final class LongSetting {
        public Object value;
        LongSetting(Object value) { this.value = value; }
    }

    public static final class ListSetting {
        public Object value;
        ListSetting(Object value) { this.value = value; }
    }

    public static final class SafeSettings {
        public BoolSetting allowBreak;
        public BoolSetting allowPlace;
        public ListSetting allowBreakAnyway;
        public LongSetting failureTimeoutMS;

        SafeSettings(Object allowBreak, Object allowPlace, Object allowBreakAnyway, Object failureTimeoutMS) {
            this.allowBreak = new BoolSetting(allowBreak);
            this.allowPlace = new BoolSetting(allowPlace);
            this.allowBreakAnyway = new ListSetting(allowBreakAnyway);
            this.failureTimeoutMS = new LongSetting(failureTimeoutMS);
        }
    }

    public static final class IncompleteSettings {
        public BoolSetting allowBreak = new BoolSetting(false);
        public BoolSetting allowPlace = new BoolSetting(false);
    }

    @Test
    void walkScopesRestoreExceptionsAndFlagsWithoutChangingTimeout() {
        for (boolean abort : List.of(true, false)) {
            var exceptions = List.of("dirt");
            var s = new SafeSettings(true, true, exceptions, 987L);
            var scope = new BaritoneBridge.TravelScope(s, null);
            var registry = new java.util.HashMap<Integer, BaritoneBridge.PresetScope>();
            var changes = BaritoneBridge.applyOverridesAtomic(s, BaritoneBridge.presetTargets(
                    BaritoneBridge.ScopedPreset.parse("protected_walk")), new ArrayList<>(), new ArrayList<>());
            BaritoneBridge.registerPreset(1, this, scope, changes, registry);
            assertNull(BaritoneBridge.protectedNavigationError(s));
            assertEquals(987L, s.failureTimeoutMS.value);
            if (!abort) assertTrue(BaritoneBridge.exitPresetScope(1, owner -> owner == this, registry)
                    .get("restored").getAsBoolean());
            assertTrue(BaritoneBridge.closeTravelScope(scope, registry).allRestored());
            assertEquals(true, s.allowBreak.value);
            assertEquals(true, s.allowPlace.value);
            assertSame(exceptions, s.allowBreakAnyway.value);
            assertTrue(registry.isEmpty());
        }
    }

    @Test
    void configuredTimeoutZeroLeavesSettingAloneAndPresetIsSingleConstant() {
        assertFalse(BaritoneBridge.shouldApplyConfiguredTimeout(0));
        assertFalse(BaritoneBridge.shouldApplyConfiguredTimeout(-1));
        assertTrue(BaritoneBridge.shouldApplyConfiguredTimeout(1000));
        assertEquals(2000, BaritoneBridge.TEMPORARY_FAILURE_TIMEOUT_MS);
        assertEquals(BaritoneBridge.ScopedPreset.EXCAVATE, BaritoneBridge.ScopedPreset.parse("excavate"));
        assertEquals(BaritoneBridge.ScopedPreset.RETURN_NO_DIG, BaritoneBridge.ScopedPreset.parse("return_no_dig"));
        assertNull(BaritoneBridge.ScopedPreset.parse("allowBreak"));
        assertNull(BaritoneBridge.ScopedPreset.parse("arbitrary"));
    }

    @Test
    void typedNavigationGuardRejectsMissingWrongAndUnsafeSettings() {
        assertNull(BaritoneBridge.protectedNavigationError(new SafeSettings(false, false, List.of(), 1000L)));
        assertEquals("unsafe_navigation_settings", BaritoneBridge.protectedNavigationError(null));
        assertEquals("unsafe_navigation_settings", BaritoneBridge.protectedNavigationError(new IncompleteSettings()));
        assertEquals("unsafe_navigation_settings",
                BaritoneBridge.protectedNavigationError(new SafeSettings(true, false, List.of(), 1000L)));
        assertEquals("unsafe_navigation_settings",
                BaritoneBridge.protectedNavigationError(new SafeSettings(false, true, List.of(), 1000L)));
        assertEquals("unsafe_navigation_settings",
                BaritoneBridge.protectedNavigationError(new SafeSettings("false", false, List.of(), 1000L)));
        assertEquals("unsafe_navigation_settings",
                BaritoneBridge.protectedNavigationError(new SafeSettings(false, "false", List.of(), 1000L)));
        assertEquals("unsafe_navigation_settings",
                BaritoneBridge.protectedNavigationError(new SafeSettings(false, false, List.of("minecraft:stone"), 1000L)));
        assertEquals("unsafe_navigation_settings",
                BaritoneBridge.protectedNavigationError(new SafeSettings(false, false, "[]", 1000L)));
    }

    @Test
    void protectedApproachHandlesSuccessDeniedTimeoutForeignTakeoverAndExceptions() {
        // Safe success: no cancellation.
        List<String> events = new ArrayList<>();
        var okPort = new BaritoneBridge.ProtectedApproachPort() {
            @Override public BaritoneBridge.ProtectedStart start(int x, int y, int z, int radius) {
                events.add("start:" + x + "," + y + "," + z + "," + radius);
                return new BaritoneBridge.ProtectedStart(null, null);
            }
            @Override public JsonObject await(double timeoutSec, double stallSec, BaritoneBridge.KnownGoal goal,
                                               BaritoneBridge.NativeNavigation nativeNav) {
                events.add("await:" + timeoutSec + "," + stallSec);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("reason", "completed");
                return res;
            }
            @Override public boolean idle() { return true; }
            @Override public void cancelOwnedIfCurrent(BaritoneBridge.KnownGoal goal,
                                                       BaritoneBridge.NativeNavigation nativeNav) { events.add("cancel"); }
        };
        assertTrue(BaritoneBridge.runProtectedApproach(okPort, 1, 64, 2, 2, 20.0, 5.0).get("ok").getAsBoolean());
        assertEquals(List.of("start:1,64,2,2", "await:20.0,5.0"), events);

        // Denied at dispatch: never waits and never cancels.
        for (String denied : List.of("unsafe_navigation_settings", "navigation_busy", "navigation_not_started")) {
            events.clear();
            var deniedPort = new BaritoneBridge.ProtectedApproachPort() {
                @Override public BaritoneBridge.ProtectedStart start(int x, int y, int z, int radius) {
                    return new BaritoneBridge.ProtectedStart(null, denied);
                }
                @Override public JsonObject await(double timeoutSec, double stallSec, BaritoneBridge.KnownGoal goal,
                                                   BaritoneBridge.NativeNavigation nativeNav) {
                    events.add("await");
                    return new JsonObject();
                }
                @Override public boolean idle() { return true; }
                @Override public void cancelOwnedIfCurrent(BaritoneBridge.KnownGoal goal,
                                                           BaritoneBridge.NativeNavigation nativeNav) { events.add("cancel"); }
            };
            var res = BaritoneBridge.runProtectedApproach(deniedPort, 1, 64, 2, 2, 20.0, 5.0);
            assertFalse(res.get("ok").getAsBoolean());
            assertEquals(denied, res.get("reason").getAsString());
            assertTrue(events.isEmpty(), denied);
        }

        // Timeout: cancels only owned navigation.
        events.clear();
        var timeoutPort = new BaritoneBridge.ProtectedApproachPort() {
            @Override public BaritoneBridge.ProtectedStart start(int x, int y, int z, int radius) {
                return new BaritoneBridge.ProtectedStart(null, null);
            }
            @Override public JsonObject await(double timeoutSec, double stallSec, BaritoneBridge.KnownGoal goal,
                                               BaritoneBridge.NativeNavigation nativeNav) {
                JsonObject res = new JsonObject();
                res.addProperty("ok", false);
                res.addProperty("reason", "timeout");
                return res;
            }
            @Override public boolean idle() { return true; }
            @Override public void cancelOwnedIfCurrent(BaritoneBridge.KnownGoal goal,
                                                       BaritoneBridge.NativeNavigation nativeNav) { events.add("cancelOwned"); }
        };
        var timeoutRes = BaritoneBridge.runProtectedApproach(timeoutPort, 1, 64, 2, 2, 20.0, 5.0);
        assertFalse(timeoutRes.get("ok").getAsBoolean());
        assertEquals("timeout", timeoutRes.get("reason").getAsString());
        assertEquals(List.of("cancelOwned"), events);

        // Foreign takeover: reports navigation_changed and leaves foreign path alone.
        boolean[] owns = {false};
        boolean[] foreignCancelled = {false};
        var takeoverPort = new BaritoneBridge.ProtectedApproachPort() {
            @Override public BaritoneBridge.ProtectedStart start(int x, int y, int z, int radius) {
                return new BaritoneBridge.ProtectedStart(null, null);
            }
            @Override public JsonObject await(double timeoutSec, double stallSec, BaritoneBridge.KnownGoal goal,
                                               BaritoneBridge.NativeNavigation nativeNav) {
                JsonObject res = new JsonObject();
                res.addProperty("ok", false);
                res.addProperty("reason", "navigation_changed");
                return res;
            }
            @Override public boolean idle() { return false; }
            @Override public void cancelOwnedIfCurrent(BaritoneBridge.KnownGoal goal,
                                                       BaritoneBridge.NativeNavigation nativeNav) {
                if (owns[0]) foreignCancelled[0] = true;
            }
        };
        var takeoverRes = BaritoneBridge.runProtectedApproach(takeoverPort, 1, 64, 2, 2, 20.0, 5.0);
        assertFalse(takeoverRes.get("ok").getAsBoolean());
        assertEquals("navigation_changed", takeoverRes.get("reason").getAsString());
        assertFalse(foreignCancelled[0]);

        // Wait exception: still calls cancelOwnedIfCurrent and rethrows.
        events.clear();
        var throwingPort = new BaritoneBridge.ProtectedApproachPort() {
            @Override public BaritoneBridge.ProtectedStart start(int x, int y, int z, int radius) {
                return new BaritoneBridge.ProtectedStart(null, null);
            }
            @Override public JsonObject await(double timeoutSec, double stallSec, BaritoneBridge.KnownGoal goal,
                                               BaritoneBridge.NativeNavigation nativeNav) {
                throw new IllegalStateException("boom");
            }
            @Override public boolean idle() { return true; }
            @Override public void cancelOwnedIfCurrent(BaritoneBridge.KnownGoal goal,
                                                       BaritoneBridge.NativeNavigation nativeNav) {
                events.add("cancelOwned");
            }
        };
        assertThrows(IllegalStateException.class,
                () -> BaritoneBridge.runProtectedApproach(throwingPort, 1, 64, 2, 2, 20.0, 5.0));
        assertEquals(List.of("cancelOwned"), events);

        // Non-idle after completion reports navigation_busy.
        var busyEndPort = new BaritoneBridge.ProtectedApproachPort() {
            @Override public BaritoneBridge.ProtectedStart start(int x, int y, int z, int radius) {
                return new BaritoneBridge.ProtectedStart(null, null);
            }
            @Override public JsonObject await(double timeoutSec, double stallSec, BaritoneBridge.KnownGoal goal,
                                               BaritoneBridge.NativeNavigation nativeNav) {
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("reason", "completed");
                return res;
            }
            @Override public boolean idle() { return false; }
            @Override public void cancelOwnedIfCurrent(BaritoneBridge.KnownGoal goal,
                                                       BaritoneBridge.NativeNavigation nativeNav) {
                fail("unexpected cancel");
            }
        };
        var busyRes = BaritoneBridge.runProtectedApproach(busyEndPort, 1, 64, 2, 2, 20.0, 5.0);
        assertFalse(busyRes.get("ok").getAsBoolean());
        assertEquals("navigation_busy", busyRes.get("reason").getAsString());
    }

    private static final class PauseProcess {
        @SuppressWarnings("unused") public String displayName() { return "Paused"; }
    }

    @Test
    void nativeOwnershipDecisionsCatchStaleMarkersAndReplacementGoalOrProcess() {
        var ourGoal = new Object();
        var foreignGoal = new Object();
        var ourProcess = new Object();
        var foreignProcess = new Object();
        var pauseProcess = new PauseProcess();
        var marker = new BaritoneBridge.KnownGoal(1, 64, 2, 3.5);
        var expected = new BaritoneBridge.NativeNavigation(new Object(), ourProcess, ourGoal);

        // Normal active match: cancellation is allowed.
        assertTrue(BaritoneBridge.decideOwnedCancellation(true, marker, marker, expected,
                new BaritoneBridge.NativeSnapshot(ourProcess, ourGoal, false, true)));
        // Idle with own goal or cleared goal: allowed.
        assertTrue(BaritoneBridge.decideOwnedCancellation(true, marker, marker, expected,
                new BaritoneBridge.NativeSnapshot(null, ourGoal, true, true)));
        assertTrue(BaritoneBridge.decideOwnedCancellation(true, marker, marker, expected,
                new BaritoneBridge.NativeSnapshot(null, null, true, true)));
        // Stale internal markers (scriptOwns=true, marker==marker), but external command replaced native goal.
        assertFalse(BaritoneBridge.decideOwnedCancellation(true, marker, marker, expected,
                new BaritoneBridge.NativeSnapshot(ourProcess, foreignGoal, false, true)));
        // Stale internal markers, but external command replaced native process (e.g. #mine).
        assertFalse(BaritoneBridge.decideOwnedCancellation(true, marker, marker, expected,
                new BaritoneBridge.NativeSnapshot(foreignProcess, ourGoal, false, true)));
        // Idle after external command replaced goal: must not claim success or cancel replacement.
        assertFalse(BaritoneBridge.decideOwnedCancellation(true, marker, marker, expected,
                new BaritoneBridge.NativeSnapshot(null, foreignGoal, true, true)));
        // Paused by guard: allowed only while our goal is still installed.
        assertTrue(BaritoneBridge.decideOwnedCancellation(true, marker, marker, expected,
                new BaritoneBridge.NativeSnapshot(pauseProcess, ourGoal, true, true)));
        assertFalse(BaritoneBridge.decideOwnedCancellation(true, marker, marker, expected,
                new BaritoneBridge.NativeSnapshot(pauseProcess, foreignGoal, true, true)));
        // Unreadable native snapshot: refuse cancellation.
        assertFalse(BaritoneBridge.decideOwnedCancellation(true, marker, marker, expected,
                BaritoneBridge.NativeSnapshot.UNREADABLE));
        // Script lost ownership: refuse cancellation even if native objects match.
        assertFalse(BaritoneBridge.decideOwnedCancellation(false, marker, marker, expected,
                new BaritoneBridge.NativeSnapshot(ourProcess, ourGoal, false, true)));
        // Missing native evidence must never authorize cancellation when expectedNative is null.
        assertFalse(BaritoneBridge.matchesNativeNavigation(null,
                new BaritoneBridge.NativeSnapshot(ourProcess, ourGoal, false, true)));
        assertFalse(BaritoneBridge.decideOwnedCancellation(true, marker, marker, null,
                new BaritoneBridge.NativeSnapshot(ourProcess, ourGoal, false, true)));
    }

    @Test
    void ownershipTransitionsPreventForeignCancelAfterCompletionGoalNotReachedAndUnverifiedFallback() {
        var ourOwner = new Object();
        var otherOwner = new Object();
        var ourGoal = new Object();
        var foreignGoal = new Object();
        var ourProcess = new Object();
        var foreignProcess = new Object();
        var marker = new BaritoneBridge.KnownGoal(1, 64, 2, 3.5);
        var nativeNav = new BaritoneBridge.NativeNavigation(new Object(), ourProcess, ourGoal);

        // 1) Tracked success -> retire atomically -> external replacement -> finally cancelOwned & deferred cleanup.
        var state = new BaritoneBridge.OwnershipState();
        state.claimTracked(ourOwner, marker, nativeNav);
        var idleOwn = new BaritoneBridge.NativeSnapshot(null, ourGoal, true, true);
        assertTrue(state.retireIfCurrent(ourOwner, true, marker, nativeNav, idleOwn, true));
        assertNull(state.scriptOwner);
        assertNull(state.knownGoal);
        assertNull(state.nativeNav);
        assertFalse(state.requiresNativeProof);
        var foreignLive = new BaritoneBridge.NativeSnapshot(foreignProcess, foreignGoal, false, true);
        // Simulate stale scriptOwns=true after external replacement (no marker left).
        assertFalse(state.canCancelOwned(ourOwner, true, marker, nativeNav, foreignLive));
        assertFalse(state.canCancelOwned(ourOwner, false, null, null, foreignLive));
        // If another run replaced ownership, deferred cleanup for ourOwner must IGNORE it.
        state.claimTracked(otherOwner, new BaritoneBridge.KnownGoal(9, 64, 9, 3.5),
                new BaritoneBridge.NativeNavigation(new Object(), foreignProcess, foreignGoal));
        assertEquals(BaritoneBridge.CleanupAction.IGNORE, state.decideDeferredCleanup(ourOwner, foreignLive));

        // 2) Tracked goal_not_reached retires ownership atomically; replacement before finally is never cancelled.
        state.clearAll();
        state.claimTracked(ourOwner, marker, nativeNav);
        var stoppedShort = new BaritoneBridge.NativeSnapshot(null, null, true, true);
        assertTrue(state.retireIfCurrent(ourOwner, true, marker, nativeNav, stoppedShort, true));
        assertFalse(state.canCancelOwned(ourOwner, false, null, null, foreignLive));

        // 3) External replacement happens BEFORE retireIfCurrent: retire fails, markers remain untouched, no cancel.
        state.clearAll();
        state.claimTracked(ourOwner, marker, nativeNav);
        assertFalse(state.retireIfCurrent(ourOwner, true, marker, nativeNav, foreignLive, true));
        assertSame(ourOwner, state.scriptOwner);
        assertFalse(state.canCancelOwned(ourOwner, true, marker, nativeNav, foreignLive));
        assertEquals(BaritoneBridge.CleanupAction.DROP_MARKERS, state.decideDeferredCleanup(ourOwner, foreignLive));
        assertNull(state.scriptOwner);

        // 4) Unverified fallback / missing native evidence on a tracked claim never authorizes owned cancel.
        state.clearAll();
        state.claimTracked(ourOwner, marker, null);
        assertFalse(state.canCancelOwned(ourOwner, true, marker, null, foreignLive));
        assertEquals(BaritoneBridge.CleanupAction.DROP_MARKERS, state.decideDeferredCleanup(ourOwner, foreignLive));

        // 5) Still-owned timeout allows normal cancellation.
        state.clearAll();
        state.claimTracked(ourOwner, marker, nativeNav);
        var activeOwn = new BaritoneBridge.NativeSnapshot(ourProcess, ourGoal, false, true);
        assertTrue(state.canCancelOwned(ourOwner, true, marker, nativeNav, activeOwn));
        assertEquals(BaritoneBridge.CleanupAction.CANCEL, state.decideDeferredCleanup(ourOwner, activeOwn));

        // 6) Transitioning from tracked claim to claimGoal clears stale nativeNav and requiresNativeProof.
        state.claimGoal(new BaritoneBridge.KnownGoal(5, 64, 5, 2.5));
        assertNull(state.nativeNav);
        assertFalse(state.requiresNativeProof);
        assertTrue(state.canCancelOwned(ourOwner, true, state.knownGoal, null, null));
    }

    @Test
    void scopedOverridesHandleNestedLifoPartialSetupManualEditsAndRestoreFailure() throws Exception {
        // Nested scopes: 500 -> 1000 -> 2000 unwinds cleanly to 1000 then 500.
        var settings = new SafeSettings(false, false, List.of(), 500L);
        var failed = new ArrayList<String>();
        var conflicts = new ArrayList<String>();
        var outer = BaritoneBridge.applyOverridesAtomic(settings,
                List.of(Map.entry("failureTimeoutMS", 1000L)), failed, conflicts);
        assertNotNull(outer);
        assertEquals(1000L, settings.failureTimeoutMS.value);
        var inner = BaritoneBridge.applyOverridesAtomic(settings, List.of(
                Map.entry("failureTimeoutMS", (long) BaritoneBridge.TEMPORARY_FAILURE_TIMEOUT_MS),
                Map.entry("allowBreak", true),
                Map.entry("allowPlace", true)), failed, conflicts);
        assertNotNull(inner);
        assertEquals(2000L, settings.failureTimeoutMS.value);
        assertEquals(true, settings.allowBreak.value);
        assertEquals(true, settings.allowPlace.value);

        var innerReport = BaritoneBridge.restoreOverridesWithReport(inner);
        assertTrue(innerReport.allRestored());
        assertEquals(1000L, settings.failureTimeoutMS.value);
        assertEquals(false, settings.allowBreak.value);
        assertEquals(false, settings.allowPlace.value);

        var outerReport = BaritoneBridge.restoreOverridesWithReport(outer);
        assertTrue(outerReport.allRestored());
        assertEquals(500L, settings.failureTimeoutMS.value);

        // Partial setup failure (wrong value type for allowPlace) leaves nothing changed.
        failed.clear();
        conflicts.clear();
        var bad = BaritoneBridge.applyOverridesAtomic(settings, List.of(
                Map.entry("failureTimeoutMS", 2000L),
                Map.entry("allowBreak", true),
                Map.entry("allowPlace", "not-a-boolean")), failed, conflicts);
        assertNull(bad);
        assertEquals(List.of("allowPlace"), failed);
        assertEquals(500L, settings.failureTimeoutMS.value);
        assertEquals(false, settings.allowBreak.value);

        // Manual edit during scope is preserved and reported as conflict (restored=false).
        failed.clear();
        conflicts.clear();
        var edited = BaritoneBridge.applyOverridesAtomic(settings, List.of(
                Map.entry("failureTimeoutMS", 2000L),
                Map.entry("allowBreak", true)), failed, conflicts);
        assertNotNull(edited);
        settings.failureTimeoutMS.value = 1500L;
        var conflictReport = BaritoneBridge.restoreOverridesWithReport(edited);
        assertFalse(conflictReport.allRestored());
        assertEquals(List.of("failureTimeoutMS"), conflictReport.conflicts());
        assertTrue(conflictReport.failed().isEmpty());
        assertEquals(1500L, settings.failureTimeoutMS.value);
        assertEquals(false, settings.allowBreak.value);

        // Restoration failure (simulated broken Field reflection) is reported in failed.
        var holder = new BoolSetting(true);
        Field brokenField = String.class.getDeclaredField("value");
        var brokenOverride = new BaritoneBridge.SettingOverride("allowBreak", holder, brokenField, false, true);
        var failReport = BaritoneBridge.restoreOverridesWithReport(List.of(brokenOverride));
        assertFalse(failReport.allRestored());
        assertEquals(List.of("allowBreak"), failReport.failed());
    }

    @Test
    void presetLifecycleEnforcesPerScopeLifoOwnerCheckDuplicateExitIdentityRemovalAndAbort() {
        var settings = new SafeSettings(false, false, List.of(), 1000L);
        var travel = new BaritoneBridge.TravelScope(settings, null);
        var registry = new java.util.HashMap<Integer, BaritoneBridge.PresetScope>();
        var ownerA = new Object();
        var ownerB = new Object();
        var failed = new ArrayList<String>();
        var conflicts = new ArrayList<String>();

        var t1Changes = BaritoneBridge.applyOverridesAtomic(settings, List.of(
                Map.entry("failureTimeoutMS", (long) BaritoneBridge.TEMPORARY_FAILURE_TIMEOUT_MS),
                Map.entry("allowBreak", true),
                Map.entry("allowPlace", true)), failed, conflicts);
        assertNotNull(t1Changes);
        BaritoneBridge.registerPreset(1, ownerA, travel, t1Changes, registry);

        var t2Changes = BaritoneBridge.applyOverridesAtomic(settings, List.of(
                Map.entry("failureTimeoutMS", (long) BaritoneBridge.TEMPORARY_FAILURE_TIMEOUT_MS),
                Map.entry("allowBreak", true),
                Map.entry("allowPlace", true)), failed, conflicts);
        assertNotNull(t2Changes);
        BaritoneBridge.registerPreset(2, ownerA, travel, t2Changes, registry);

        // Wrong order: closing outer token 1 while inner token 2 is active must fail without side effects.
        var wrongOrder = BaritoneBridge.exitPresetScope(1, o -> o == ownerA, registry);
        assertFalse(wrongOrder.get("ok").getAsBoolean());
        assertFalse(wrongOrder.get("restored").getAsBoolean());
        assertEquals("out_of_order_scope", wrongOrder.get("reason").getAsString());
        assertEquals(2000L, settings.failureTimeoutMS.value);
        assertEquals(true, settings.allowBreak.value);
        assertEquals(true, settings.allowPlace.value);
        assertEquals(2, registry.size());

        // Owner mismatch on top token must not consume token 2 or mutate settings.
        var wrongOwner = BaritoneBridge.exitPresetScope(2, o -> o == ownerB, registry);
        assertFalse(wrongOwner.get("ok").getAsBoolean());
        assertEquals("scope_owner_mismatch", wrongOwner.get("reason").getAsString());
        assertEquals(2, registry.size());
        assertEquals(2000L, settings.failureTimeoutMS.value);

        // Normal LIFO unwind: exit 2 leaves 1 active, duplicate exit 2 fails cleanly, exit 1 restores 1000/false/false.
        var exit2 = BaritoneBridge.exitPresetScope(2, o -> o == ownerA, registry);
        assertTrue(exit2.get("ok").getAsBoolean());
        assertTrue(exit2.get("restored").getAsBoolean());
        assertEquals(2000L, settings.failureTimeoutMS.value);
        assertEquals(true, settings.allowBreak.value);
        assertEquals(1, registry.size());
        assertEquals(3, travel.changes.size());

        var dupExit2 = BaritoneBridge.exitPresetScope(2, o -> o == ownerA, registry);
        assertFalse(dupExit2.get("ok").getAsBoolean());
        assertEquals("invalid_scope", dupExit2.get("reason").getAsString());

        var exit1 = BaritoneBridge.exitPresetScope(1, o -> o == ownerA, registry);
        assertTrue(exit1.get("ok").getAsBoolean());
        assertTrue(exit1.get("restored").getAsBoolean());
        assertEquals(1000L, settings.failureTimeoutMS.value);
        assertEquals(false, settings.allowBreak.value);
        assertEquals(false, settings.allowPlace.value);
        assertTrue(registry.isEmpty());
        assertTrue(travel.changes.isEmpty());

        // Equal records from distinct leases: removeByIdentity removes only the targeted lease entries.
        var copyA = new BaritoneBridge.SettingOverride("allowBreak", settings.allowBreak, t1Changes.get(1).field(), true, true);
        var copyB = new BaritoneBridge.SettingOverride("allowBreak", settings.allowBreak, t1Changes.get(1).field(), true, true);
        assertEquals(copyA, copyB);
        var list = new ArrayList<>(List.of(copyA, copyB));
        BaritoneBridge.removeByIdentity(list, List.of(copyB));
        assertEquals(1, list.size());
        assertSame(copyA, list.get(0));

        // Abort (closing parent TravelScope) unwinds remaining presets LIFO and invalidates their tokens.
        var abortChanges = BaritoneBridge.applyOverridesAtomic(settings, List.of(
                Map.entry("failureTimeoutMS", (long) BaritoneBridge.TEMPORARY_FAILURE_TIMEOUT_MS),
                Map.entry("allowBreak", true),
                Map.entry("allowPlace", true)), failed, conflicts);
        assertNotNull(abortChanges);
        BaritoneBridge.registerPreset(3, ownerA, travel, abortChanges, registry);
        var abortReport = BaritoneBridge.closeTravelScope(travel, registry);
        assertTrue(abortReport.allRestored());
        assertEquals(1000L, settings.failureTimeoutMS.value);
        assertEquals(false, settings.allowBreak.value);
        assertEquals(false, settings.allowPlace.value);
        assertTrue(registry.isEmpty());
        assertEquals("invalid_scope", BaritoneBridge.exitPresetScope(3, o -> o == ownerA, registry).get("reason").getAsString());
    }

    @Test
    void excavateAndReturnPresetsNeverTouchExploreForBlocksAndRestoreRespectsManualEdits() throws Exception {
        for (var preset : List.of(BaritoneBridge.ScopedPreset.EXCAVATE, BaritoneBridge.ScopedPreset.RETURN_NO_DIG)) {
            assertTrue(BaritoneBridge.presetTargets(preset).stream()
                            .noneMatch(e -> "exploreForBlocks".equals(e.getKey())),
                    "Preset " + preset + " must not touch exploreForBlocks");
        }
        var setting = new BoolSetting(true);
        var field = BoolSetting.class.getDeclaredField("value");
        var override = new BaritoneBridge.SettingOverride("exploreForBlocks", setting, field, true, false);
        setting.value = false;
        var clean = BaritoneBridge.restoreOverridesWithReport(List.of(override));
        assertTrue(clean.allRestored());
        assertEquals(true, setting.value);

        // External manual edit while scope active must be recorded as conflict, never overwritten.
        setting.value = true;
        var conflict = BaritoneBridge.restoreOverridesWithReport(List.of(override));
        assertFalse(conflict.allRestored());
        assertEquals(List.of("exploreForBlocks"), conflict.conflicts());
        assertEquals(true, setting.value);
    }
}
