package com.neurobridge.script;

import com.neurobridge.mcp.FlowGuard;
import com.neurobridge.mcp.StorageObserver;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.CraftingMenu;

/** Game-thread only. A use request alone never grants permission to close a screen. */
final class MenuLease {
    private final LocalPlayer player;
    private final ClientLevel level;
    private final long input;
    private final BlockPos target;
    private final boolean table;
    private final long started;
    private boolean used, blocked;
    private AbstractContainerMenu menu;
    private AbstractContainerScreen<?> screen;

    MenuLease(Minecraft mc, BlockPos target, boolean table) {
        this.player = mc.player;
        this.level = mc.level;
        this.input = FlowGuard.inputEpoch();
        this.target = target;
        this.table = table;
        this.started = ScriptEngine.get().getClientTicks();
    }

    private boolean sameSession() {
        return FlowGuard.sessionProblem(level, player, input) == null && level.hasChunkAt(target);
    }

    void chestBlocked() { blocked = true; }

    boolean claim(BlockPos at) {
        if (used || !target.equals(at)) return false;
        used = true;
        return true;
    }

    /** null means still waiting, empty means ready. */
    String poll(Minecraft mc) {
        if (!sameSession()) return "session_or_input_changed";
        if (menu != null) return owns(mc, menu) ? "" : "menu_changed";
        if (ScriptEngine.get().getClientTicks() - started >= StorageObserver.OPEN_TICKS) return "open_timeout";
        if (blocked && mc.screen == null && player.containerMenu == player.inventoryMenu) return "chest_blocked";
        if (!StorageObserver.tracks(this)) return "menu_unconfirmed";
        return null;
    }

    void synced(Minecraft mc, AbstractContainerMenu opened) {
        if (menu != null || !sameSession() || player.containerMenu != opened
                || !(mc.screen instanceof AbstractContainerScreen<?> gui) || gui.getMenu() != opened) return;
        if (table) {
            if (opened.getClass() != CraftingMenu.class || opened.slots.size() != 46
                    || opened.getType() != net.minecraft.world.inventory.MenuType.CRAFTING
                    || !level.getBlockState(target).is(net.minecraft.world.level.block.Blocks.CRAFTING_TABLE)) return;
        } else if (opened instanceof ChestMenu chest) {
            if (!StorageObserver.matches(chest, target)) return;
        } else {
            var block = level.getBlockState(target).getBlock();
            if (!(opened instanceof net.minecraft.world.inventory.FurnaceMenu && block == net.minecraft.world.level.block.Blocks.FURNACE
                    || opened instanceof net.minecraft.world.inventory.SmokerMenu && block == net.minecraft.world.level.block.Blocks.SMOKER
                    || opened instanceof net.minecraft.world.inventory.BlastFurnaceMenu && block == net.minecraft.world.level.block.Blocks.BLAST_FURNACE))
                return;
        }
        menu = opened;
        screen = gui;
    }

    boolean owns(Minecraft mc, AbstractContainerMenu expected) {
        return menu != null && menu == expected && sameSession() && player.containerMenu == menu
                && mc.screen == screen && screen.getMenu() == menu && StorageObserver.confirmed(this, menu);
    }

    static String refusal(boolean sameSession, boolean sameMenu, boolean cursorEmpty, boolean gridEmpty) {
        if (!sameSession) return "session_or_input_changed";
        if (!sameMenu) return "menu_unconfirmed";
        if (!cursorEmpty) return "cursor_occupied";
        if (!gridEmpty) return "craft_grid_occupied";
        return null;
    }

    String close(Minecraft mc) {
        boolean owned = owns(mc, menu);
        boolean gridEmpty = true;
        if (owned && table) {
            for (int i = 0; i <= 9; i++) if (menu.getSlot(i).hasItem()) gridEmpty = false;
        }
        String reason = refusal(sameSession(), owned, owned && menu.getCarried().isEmpty(), gridEmpty);
        if (reason != null) return reason;
        if (menu instanceof ChestMenu) StorageObserver.observe();
        player.closeContainer();
        return null;
    }
}
