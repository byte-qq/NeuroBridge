package com.neurobridge.mcp;

import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.TakeJournal.Counts;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.world.inventory.ChestMenu;

import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** One game-thread read of a scanned chest. Never retain a validation result between tasks. */
record ChestAccess(BooleanSupplier ownsMenu, BooleanSupplier matchesEntry) {
    static ChestAccess forScan(ChestMenu menu, ChestEntry source) {
        return new ChestAccess(() -> ScriptEngine.ownsMenu(menu), () -> StorageObserver.matches(menu, source));
    }

    private boolean ownsSource() {
        // Matching can discard an invalid observation, so do not probe it after losing ownership.
        return ownsMenu.getAsBoolean() && matchesEntry.getAsBoolean();
    }

    boolean readable(BooleanSupplier cursorEmpty) {
        return ownsSource() && cursorEmpty.getAsBoolean();
    }

    int room(IntSupplier count) {
        return ownsSource() ? count.getAsInt() : -1;
    }

    Counts sample(String interruption, Supplier<Counts> count) {
        // The journal needs the actual cursor state even when it is occupied.
        return interruption == null && ownsSource() ? count.get() : null;
    }
}
