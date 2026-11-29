package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DayCycleTest {
    @Test
    void phasesChangeAtDuskNightDawnAndMidnightOfTheCounter() {
        assertEquals("day", DayCycle.phase(11_999));
        assertEquals("sunset", DayCycle.phase(12_000));
        assertEquals("night", DayCycle.phase(13_000));
        assertEquals("sunrise", DayCycle.phase(23_000));
        assertEquals("day", DayCycle.phase(24_000));
        assertEquals("sunrise", DayCycle.phase(-1));
    }

    @Test
    void sleepTimeCanStartAtDuskOrDuringAThunderstorm() {
        assertFalse(DayCycle.isSleepTime(12_541, false));
        assertTrue(DayCycle.isSleepTime(12_542, false));
        assertTrue(DayCycle.isSleepTime(23_459, false));
        assertFalse(DayCycle.isSleepTime(23_460, false));
        assertTrue(DayCycle.isSleepTime(6_000, true));
    }

    @Test
    void sleepConfirmsOnlyAnActualChangeToTheNextMorning() {
        assertFalse(DayCycle.reachedMorning(13_900, 14_000));
        assertFalse(DayCycle.reachedMorning(500, 501));
        assertTrue(DayCycle.reachedMorning(14_000, 24_001));
        assertFalse(DayCycle.reachedMorning(14_000, 25_000));
    }
}
