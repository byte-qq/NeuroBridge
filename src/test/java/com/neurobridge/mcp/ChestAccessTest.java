package com.neurobridge.mcp;

import com.neurobridge.mcp.TakeJournal.Counts;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ChestAccessTest {
    @Test void cursorBlocksContentsButIsEvidenceForTheJournalAndIrrelevantToRoom() {
        var access = new ChestAccess(() -> true, () -> true);
        assertTrue(access.readable(() -> true));
        assertFalse(access.readable(() -> false));
        assertEquals(0, access.room(() -> 0));
        assertEquals(17, access.room(() -> 17));
        var occupied = new Counts(3, 10, false);
        assertSame(occupied, access.sample(null, () -> occupied));
    }

    @Test void lostOwnershipSkipsObserverAndAllSlotReads() {
        var owned = new AtomicBoolean(true);
        var access = new ChestAccess(owned::get, () -> {
            assertTrue(owned.get(), "Observer must not run after ownership is lost");
            return true;
        });
        assertTrue(access.readable(() -> true));
        owned.set(false);
        assertFalse(access.readable(() -> fail("cursor")));
        assertEquals(-1, access.room(() -> fail("player slots")));
        assertNull(access.sample(null, () -> fail("journal counters")));
    }

    @Test void changedEntryRejectsEveryReadEvenWithTheOriginalOwner() {
        var access = new ChestAccess(() -> true, () -> false);
        assertFalse(access.readable(() -> fail("cursor")));
        assertEquals(-1, access.room(() -> fail("player slots")));
        assertNull(access.sample(null, () -> fail("journal counters")));
    }

    @Test void interruptionWinsBeforeAnyObserverOrOwnershipProbe() {
        var access = new ChestAccess(() -> fail("owner"), () -> fail("entry"));
        for (String reason : List.of("world_changed", "death", "manual_input", "damage",
                "low_air", "combat", "aborted", "timeout")) {
            assertNull(access.sample(reason, () -> fail("journal counters")));
            assertEquals(reason, ChestOps.transferProblem(reason, () -> fail("point")));
        }
    }
}
