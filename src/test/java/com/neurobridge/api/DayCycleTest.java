package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DayCycleTest {
    @Test
    void clearSkyDarkeningAtNoonAndMidnight() {
        // Vanilla: the sun term is clamped to its shoulder values, so noon is full light, midnight
        // is full dark, and the shoulders sit at 5 of 11 rather than somewhere in between.
        assertEquals(0, DayCycle.skyDarkening(0.0f, 0, 0));
        assertEquals(11, DayCycle.skyDarkening(0.5f, 0, 0));
        assertEquals(5, DayCycle.skyDarkening(0.25f, 0, 0));
        assertEquals(5, DayCycle.skyDarkening(0.75f, 0, 0));
    }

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
    void dayMatchesSnapshotPhaseAtBoundaries() {
        for (long time : new long[]{0, 6_000, 12_000, 12_541, 18_000, 23_999}) {
            assertEquals("day".equals(DayCycle.phase(time)), DayCycle.isDay(time));
        }
        assertTrue(DayCycle.isDay(6_000));
        assertFalse(DayCycle.isDay(18_000));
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

    @Test
    void normalizesTimeOfDayAcrossNegativeAndWrappedTicks() {
        assertEquals(0, DayCycle.timeOfDay(0));
        assertEquals(23_999, DayCycle.timeOfDay(-1));
        assertEquals(0, DayCycle.timeOfDay(-24_000));
        assertEquals(23_999, DayCycle.timeOfDay(-24_001));
        assertEquals(23_999, DayCycle.timeOfDay(23_999));
        assertEquals(0, DayCycle.timeOfDay(24_000));
        assertEquals(1, DayCycle.timeOfDay(24_001));
    }
}
