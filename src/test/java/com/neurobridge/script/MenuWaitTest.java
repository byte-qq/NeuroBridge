package com.neurobridge.script;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MenuWaitTest {
    private final AtomicInteger ticks = new AtomicInteger();

    @Test void delayedTableCanOpenAfterTwoTicks() {
        assertEquals("", MenuWait.await(40, () -> ticks.get() >= 17 ? "" : null, ticks::incrementAndGet));
        assertEquals(17, ticks.get());
    }

    @Test void neverReturnsMissingTableForAnUnansweredUse() {
        assertEquals("open_timeout", MenuWait.await(40, () -> null, ticks::incrementAndGet));
        assertEquals(40, ticks.get());
    }

    @Test void stopsPollingOnReplacementOrInput() {
        for (String reason : new String[]{"menu_changed", "manual_input", "world_changed", "death", "damage"}) {
            ticks.set(0);
            assertEquals(reason, MenuWait.await(40, () -> ticks.get() == 3 ? reason : null, ticks::incrementAndGet));
            assertEquals(3, ticks.get());
        }
    }

    @Test void abortDuringTickWaitEscapesImmediately() {
        assertThrows(CancellationException.class, () -> MenuWait.await(40, () -> null, () -> {
            if (ticks.incrementAndGet() == 5) throw new CancellationException();
        }));
        assertEquals(5, ticks.get());
    }
}
