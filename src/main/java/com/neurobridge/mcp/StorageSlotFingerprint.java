package com.neurobridge.mcp;

import java.util.Arrays;

/**
 * Tracks per-slot {@code (item identity, count)} for one active container menu without
 * allocating maps or resolving registry keys on unchanged ticks.
 *
 * <p>This does not eliminate reading the slot array itself; it proves whether any slot
 * changed before rebuilding the aggregated {@code itemId -> totalCount} snapshot.
 */
final class StorageSlotFingerprint {
    static final class Slot {
        Object item;
        int count;

        void set(Object item, int count) {
            this.item = item;
            this.count = count;
        }

        void empty() {
            this.item = null;
            this.count = 0;
        }
    }

    @FunctionalInterface
    interface Reader {
        void read(int index, Slot out);
    }

    private final Slot cursor = new Slot();
    private int size = -1;
    private Object[] items = new Object[0];
    private int[] counts = new int[0];

    void reset() {
        size = -1;
        Arrays.fill(items, null);
        Arrays.fill(counts, 0);
        cursor.empty();
    }

    /** Returns {@code true} if the slot count or any slot's {@code (item, count)} changed. */
    boolean update(int slotCount, Reader reader) {
        boolean changed = size != slotCount;
        if (changed) {
            size = slotCount;
            if (items.length != slotCount) {
                items = new Object[slotCount];
                counts = new int[slotCount];
            }
        }
        for (int i = 0; i < slotCount; i++) {
            cursor.empty();
            reader.read(i, cursor);
            Object item = cursor.count <= 0 ? null : cursor.item;
            int count = item == null ? 0 : cursor.count;
            if (!changed && (items[i] != item || counts[i] != count)) {
                changed = true;
            }
            if (changed) {
                items[i] = item;
                counts[i] = count;
            }
        }
        cursor.empty();
        return changed;
    }

    Object itemAt(int index) {
        return items[index];
    }

    int countAt(int index) {
        return counts[index];
    }
}
