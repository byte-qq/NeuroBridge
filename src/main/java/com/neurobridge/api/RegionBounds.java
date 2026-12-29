package com.neurobridge.api;

import java.math.BigDecimal;
import java.math.BigInteger;

/** Shared integer geometry, ordering, and cell-budget validation for axis-aligned regions. */
public final class RegionBounds {
    public static final int MAX_HORIZONTAL = 30_000_000;
    public static final int MAX_VERTICAL = 2048;
    public static final int MAX_SNAPSHOT_CELLS = 512;

    public record Limits(int horizontal, int vertical) {
        public int axisLimit(int index) {
            return index % 3 == 1 ? vertical : horizontal;
        }
    }

    public static final Limits NAMED_REGION = new Limits(MAX_HORIZONTAL, MAX_VERTICAL);
    public static final Limits SNAPSHOT = new Limits(MAX_HORIZONTAL, MAX_HORIZONTAL);

    public record SnapshotRequest(int[] region, int cells, boolean withIds) {}

    private RegionBounds() {}

    public static void validateOrderedBox(int[] coords, Limits limits) {
        if (coords == null || coords.length != 6) {
            throw new IllegalArgumentException("Expected [x1,y1,z1,x2,y2,z2]");
        }
        for (int i = 0; i < 6; i++) {
            int bound = limits.axisLimit(i);
            if (coords[i] < -bound || coords[i] > bound) {
                throw new IllegalArgumentException("Coordinate out of bounds");
            }
        }
        for (int i = 0; i < 3; i++) {
            if (coords[i] > coords[i + 3]) {
                throw new IllegalArgumentException("Order region corners");
            }
        }
    }

    public static int validateSnapshotBudget(int[] ordered) {
        return validateCellBudget(ordered, MAX_SNAPSHOT_CELLS, "Expected 1-512 ordered cells");
    }

    public static int validateCellBudget(int[] ordered, int maxCells) {
        return validateCellBudget(ordered, maxCells, "Expected 1-" + maxCells + " ordered cells");
    }

    private static int validateCellBudget(int[] ordered, int maxCells, String message) {
        if (ordered == null || ordered.length != 6 || maxCells < 1) {
            throw new IllegalArgumentException(message);
        }
        int cells = 1;
        for (int i = 0; i < 3; i++) {
            if (ordered[i] > ordered[i + 3]) {
                throw new IllegalArgumentException(message);
            }
            long extent = (long) ordered[i + 3] - (long) ordered[i] + 1L;
            int remaining = maxCells / cells;
            if (extent < 1L || extent > remaining) {
                throw new IllegalArgumentException(message);
            }
            cells *= (int) extent;
        }
        return cells;
    }

    public static int exactInt(Object value, int min, int max, String message) {
        int result;
        if (value instanceof Integer i) {
            result = i;
        } else if (value instanceof Short s) {
            result = s;
        } else if (value instanceof Byte b) {
            result = b;
        } else if (value instanceof Long l) {
            if (l < min || l > max) throw new IllegalArgumentException(message);
            return l.intValue();
        } else if (value instanceof BigInteger bi) {
            if (bi.compareTo(BigInteger.valueOf(min)) < 0 || bi.compareTo(BigInteger.valueOf(max)) > 0) {
                throw new IllegalArgumentException(message);
            }
            return bi.intValueExact();
        } else if (value instanceof BigDecimal bd) {
            if (bd.compareTo(BigDecimal.valueOf(min)) < 0 || bd.compareTo(BigDecimal.valueOf(max)) > 0) {
                throw new IllegalArgumentException(message);
            }
            try {
                result = bd.intValueExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException(message);
            }
        } else if (value instanceof Double d) {
            if (!Double.isFinite(d) || Math.rint(d) != d || d < min || d > max) {
                throw new IllegalArgumentException(message);
            }
            result = d.intValue();
        } else if (value instanceof Float f) {
            double d = f.doubleValue();
            if (!Double.isFinite(d) || Math.rint(d) != d || d < min || d > max) {
                throw new IllegalArgumentException(message);
            }
            result = f.intValue();
        } else {
            throw new IllegalArgumentException(message);
        }
        if (result < min || result > max) {
            throw new IllegalArgumentException(message);
        }
        return result;
    }

    public static SnapshotRequest parseSnapshotRequest(Object[] args) {
        boolean withIds = args != null && args.length == 7 && Boolean.TRUE.equals(args[6]);
        if (args == null || (args.length != 6 && !withIds)) {
            throw new IllegalArgumentException("Expected 6 coordinates and optional true");
        }
        int[] r = new int[6];
        for (int i = 0; i < 6; i++) {
            int bound = SNAPSHOT.axisLimit(i);
            r[i] = exactInt(args[i], -bound, bound, "Invalid coordinate");
        }
        validateOrderedBox(r, SNAPSHOT);
        int cells = validateSnapshotBudget(r);
        return new SnapshotRequest(r, cells, withIds);
    }
}
