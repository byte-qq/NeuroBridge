package com.neurobridge.script;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.concurrent.TimeUnit;

/** Only accessed on the client thread. A stopped mine must not outlive its script. */
record MiningGuard(BlockState target, long deadline) {
    static MiningGuard create(String name, int seconds) {
        ResourceLocation id = ResourceLocation.tryParse(name);
        if (id == null || seconds < 1 || seconds > 300) throw new IllegalArgumentException("Invalid mining target or timeout");
        var block = BuiltInRegistries.BLOCK.getOptional(id).orElseThrow(() -> new IllegalArgumentException("Unknown block " + name));
        return new MiningGuard(block.defaultBlockState(), System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds));
    }

    String check() {
        var player = Minecraft.getInstance().player;
        if (player == null || !player.isAlive()) return "no_world";
        if (System.nanoTime() - deadline >= 0) return "mine_timeout";
        if (!target.is(BlockTags.MINEABLE_WITH_PICKAXE) && !target.requiresCorrectToolForDrops()) return null;
        var inv = player.getInventory();
        int reserve = BaritoneBridge.toolReserve();
        if (usable(inv.getSelected(), reserve)) return null;
        for (int i = 0; i < 9; i++) {
            if (usable(inv.getItem(i), reserve)) {
                inv.selected = i;
                return null;
            }
        }
        return "tool_exhausted";
    }

    private boolean usable(ItemStack stack, int reserve) {
        return !stack.isEmpty() && stack.getDestroySpeed(target) > 1
                && (!target.requiresCorrectToolForDrops() || stack.isCorrectToolForDrops(target))
                && (!stack.isDamageableItem() || stack.getMaxDamage() - stack.getDamageValue() > reserve);
    }
}
