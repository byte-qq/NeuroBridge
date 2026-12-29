package com.neurobridge.mcp;

import com.google.gson.*;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.script.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.ItemStack;
import java.util.*;

/** One monitor per wait invocation. All world reads happen together on the client thread. */
final class FlowEvents {
    private final FlowGuard guard;
    private final WaitPlan plan;
    private final Map<Integer,List<ItemStack>> stacks = new HashMap<>();
    private final Map<Integer,List<?>> blocks = new HashMap<>();
    private final Map<Integer,WaitPlan.Motion> motions = new HashMap<>();
    private AbstractContainerMenu menu;
    private final long start = System.nanoTime();

    FlowEvents(FlowGuard guard, WaitPlan plan) {
        this.guard = guard;
        this.plan = plan;
    }

    boolean sample(JsonObject out) {
        var mc = Minecraft.getInstance();
        if (mc.level != guard.level || mc.player != guard.player) throw new ApiFailure("world_changed","Wait ended");
        BitSet bits = new BitSet();
        JsonArray hits = new JsonArray();
        JsonObject evidence = new JsonObject();
        JsonArray events = new JsonArray();
        for (int i=0;i<plan.leaves().size();i++) {
            var leaf = plan.leaves().get(i);
            if (matches(i,leaf,evidence)) {
                bits.set(i);
                hits.add(i);
                events.add(leaf.event());
            }
        }
        out.addProperty("elapsedMs",(System.nanoTime()-start)/1_000_000);
        out.add("matched",hits);
        out.add("events",events);
        out.add("observed",evidence);
        if (!plan.condition().test(bits)) return false;
        for (int i=bits.nextSetBit(0);i>=0;i=bits.nextSetBit(i+1)) {
            String name = plan.leaves().get(i).event();
            if (name.equals("stuck") || name.equals("durability_below"))
                throw new ApiFailure(name,"Check navigation or equipment before continuing");
        }
        return true;
    }

    private boolean matches(int index, WaitPlan.Leaf leaf, JsonObject evidence) {
        var player = guard.player;
        var inv = player.getInventory();
        var level = guard.level;
        String key = Integer.toString(index);
        switch (leaf.event()) {
            case "goal" -> {
                var goal = leaf.goal();
                JsonObject counts = new JsonObject();
                boolean enough = true;
                for (var entry : goal.items().entrySet()) {
                    int n = inv.countItem(BuiltInRegistries.ITEM.get(new ResourceLocation(entry.getKey())));
                    counts.addProperty(entry.getKey(),n);
                    enough &= n >= entry.getValue();
                }
                if (counts.size()>0) evidence.add(key,counts);
                var p = player.blockPosition();
                return enough && goal.near(new CollectCheckpoint.Point(p.getX(),p.getY(),p.getZ()))
                        && (!goal.idle() || BaritoneBridge.idleForFlow());
            }
            case "chat_received" -> { return !guard.cursor.equals(ChatInbox.get().cursorId()); }
            case "stuck" -> {
                return motions.computeIfAbsent(index, k -> new WaitPlan.Motion()).stalled(
                        BaritoneBridge.isActuallyNavigatingFast() && !BaritoneBridge.isPausedNow(),
                        player.getX(),player.getY(),player.getZ(),System.nanoTime(),leaf.value());
            }
            case "durability_below" -> {
                ItemStack held = player.getMainHandItem();
                int remaining = held.isDamageableItem() ? held.getMaxDamage()-held.getDamageValue() : 0;
                evidence.addProperty(key,remaining);
                return remaining < leaf.value();
            }
            case "entity_nearby" -> {
                var id = ResourceLocation.tryParse(leaf.type());
                if (id == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(id))
                    throw new ApiFailure("unknown_entity","Unknown entity type");
                var type = BuiltInRegistries.ENTITY_TYPE.get(id);
                return !level.getEntities(player,player.getBoundingBox().inflate(leaf.value()),
                        e -> e.isAlive() && e.getType()==type && e.distanceToSqr(player)<=leaf.value()*leaf.value()).isEmpty();
            }
            case "block_changed","region_changed" -> {
                var b = leaf.box();
                List<Object> now = new ArrayList<>();
                for (var pos : BlockPos.betweenClosed(b[0],b[1],b[2],b[3],b[4],b[5])) {
                    if (level.isOutsideBuildHeight(pos) || !level.hasChunkAt(pos))
                        throw new ApiFailure("unloaded","Region unavailable");
                    now.add(level.getBlockState(pos));
                }
                var before = blocks.computeIfAbsent(index,k -> now);
                int changed = 0;
                for (int i=0;i<now.size();i++) if (!now.get(i).equals(before.get(i))) changed++;
                evidence.addProperty(key,changed);
                return changed>0;
            }
            case "inventory_changed" -> {
                List<ItemStack> now = new ArrayList<>();
                for (int i=0;i<inv.getContainerSize();i++) now.add(inv.getItem(i));
                return changed(index,now);
            }
            case "container_changed","furnace_finished" -> {
                if (menu == null) menu = player.containerMenu;
                if (menu == player.inventoryMenu || menu != player.containerMenu)
                    throw new ApiFailure("menu_changed","Keep the target menu open");
                if (leaf.event().equals("furnace_finished")) {
                    if (!(menu instanceof AbstractFurnaceMenu furnace))
                        throw new ApiFailure("not_furnace","Open a furnace");
                    return !furnace.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT).hasItem()
                            && furnace.getSlot(AbstractFurnaceMenu.RESULT_SLOT).hasItem();
                }
                return changed(index,menu.slots.stream().filter(s -> s.container != inv).map(Slot::getItem).toList());
            }
            default -> throw new IllegalStateException(leaf.event());
        }
    }

    private boolean changed(int index, List<ItemStack> now) {
        var previous = stacks.computeIfAbsent(index,k -> now.stream().map(ItemStack::copy).toList());
        if (previous.size()!=now.size()) return true;
        for (int i=0;i<now.size();i++) if (!ItemStack.matches(previous.get(i),now.get(i))) return true;
        return false;
    }
}
