package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;

import static org.junit.jupiter.api.Assertions.*;

class RegionBoundsTest {
    @Test
    void acceptsSnapshotCellBoundaries() {
        assertEquals(1, RegionBounds.validateSnapshotBudget(new int[]{0, 0, 0, 0, 0, 0}));
        assertEquals(511, RegionBounds.validateSnapshotBudget(new int[]{0, 0, 0, 510, 0, 0}));
        assertEquals(512, RegionBounds.validateSnapshotBudget(new int[]{0, 0, 0, 511, 0, 0}));
        assertEquals(512, RegionBounds.validateSnapshotBudget(new int[]{0, 0, 0, 7, 7, 7}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.validateSnapshotBudget(new int[]{0, 0, 0, 512, 0, 0}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.validateSnapshotBudget(new int[]{0, 0, 0, 8, 7, 7}));
    }

    @Test
    void rejectsReversedAndHugeVolumesWithoutOverflow() {
        int max = RegionBounds.MAX_HORIZONTAL;
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.validateSnapshotBudget(new int[]{10, 0, 0, 9, 0, 0}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.validateSnapshotBudget(new int[]{10, 0, 10, 9, 0, 9}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.parseSnapshotRequest(new Object[]{10, 0, 10, 9, 0, 9}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.validateSnapshotBudget(new int[]{-max, -max, -max, max, max, max}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.parseSnapshotRequest(new Object[]{-max, -max, -max, max, max, max}));
    }

    @Test
    void enforcesCoordinateEndpointsAndOptionalWithIdsFlag() {
        int max = RegionBounds.MAX_HORIZONTAL;
        var neg = RegionBounds.parseSnapshotRequest(new Object[]{-max, -max, -max, -max, -max, -max});
        assertArrayEquals(new int[]{-max, -max, -max, -max, -max, -max}, neg.region());
        assertEquals(1, neg.cells());
        assertFalse(neg.withIds());

        var pos = RegionBounds.parseSnapshotRequest(new Object[]{max, max, max, max, max, max, Boolean.TRUE});
        assertArrayEquals(new int[]{max, max, max, max, max, max}, pos.region());
        assertEquals(1, pos.cells());
        assertTrue(pos.withIds());

        var yPolicy = RegionBounds.NAMED_REGION;
        assertEquals(RegionBounds.MAX_VERTICAL, yPolicy.axisLimit(1));
        assertEquals(RegionBounds.MAX_HORIZONTAL, yPolicy.axisLimit(0));
        assertEquals(RegionBounds.MAX_HORIZONTAL, yPolicy.axisLimit(2));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.validateOrderedBox(new int[]{0, 2049, 0, 0, 2049, 0}, yPolicy));
        assertDoesNotThrow(() -> RegionBounds.validateOrderedBox(new int[]{0, -2048, 0, 100, 2048, 100}, yPolicy));

        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.parseSnapshotRequest(null));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.parseSnapshotRequest(new Object[]{0, 0, 0, 0, 0}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.parseSnapshotRequest(new Object[]{0, 0, 0, 0, 0, 0, Boolean.FALSE}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.parseSnapshotRequest(new Object[]{0, 0, 0, 0, 0, 0, "true"}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.parseSnapshotRequest(new Object[]{max + 1, 0, 0, max + 1, 0, 0}));
        assertThrows(IllegalArgumentException.class,
                () -> RegionBounds.parseSnapshotRequest(new Object[]{-max - 1, 0, 0, -max - 1, 0, 0}));
    }

    @Test
    void rejectsMalformedFractionalNonFiniteAndPrecisionLosingNumbers() {
        assertEquals(5, RegionBounds.exactInt(5.0, -10, 10, "bad"));
        assertEquals(-5, RegionBounds.exactInt(new BigDecimal("-5.00"), -10, 10, "bad"));
        assertEquals(7, RegionBounds.exactInt(BigInteger.valueOf(7), -10, 10, "bad"));
        assertEquals(3, RegionBounds.exactInt(3L, -10, 10, "bad"));

        for (Object invalid : new Object[]{
                null, "1", Boolean.TRUE, 1.5, -0.1,
                Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                Float.NaN, Float.POSITIVE_INFINITY,
                Long.valueOf(4_294_967_296L),
                new BigDecimal("1.00000000000000000001"),
                new BigDecimal("1e1000000000"),
                BigInteger.valueOf(RegionBounds.MAX_HORIZONTAL + 1L)
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> RegionBounds.parseSnapshotRequest(new Object[]{invalid, 0, 0, 0, 0, 0}),
                    String.valueOf(invalid));
        }
    }
}
