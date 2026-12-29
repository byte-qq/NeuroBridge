package com.neurobridge.script;

import com.neurobridge.api.ApiFailure;
import com.neurobridge.api.GatherPages;
import com.neurobridge.api.GatherPreScan.Pos;
import com.neurobridge.api.WorldApi;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Optional native peer. Cross the reflection boundary once, without a compile-time dependency. */
public record ItemMine(Supplier<?> status, Runnable cancel, Class<?> contract) {
    // Older bounded peers can still execute. Do not invent missing observations.
    public Map<?,?> observations() {
        try {
            Object value = contract.getMethod("observations").invoke(status);
            if (value instanceof Map<?,?> map) return map;
        } catch (ReflectiveOperationException | LinkageError ignored) {}
        return Map.of();
    }

    public String reason() { return String.valueOf(status.get()); }

    public int broken() { return ((java.util.function.IntSupplier)status).getAsInt(); }

    static Method entry(Object process) { return entry(process,false); }

    static Method entry(Object process, boolean blocks) {
        try {
            if (process != null) {
                Method method = blocks
                        ? process.getClass().getMethod("mineBlocks", Block.class, int.class,
                                BiFunction.class, Predicate.class, Supplier.class)
                        : process.getClass().getMethod("mineItems", List.class, Item.class, int.class,
                                BiFunction.class, Predicate.class, Supplier.class);
                if ((!blocks || java.util.function.IntSupplier.class.isAssignableFrom(method.getReturnType()))
                        && Supplier.class.isAssignableFrom(method.getReturnType())
                        && Runnable.class.isAssignableFrom(method.getReturnType())) return method;
            }
        } catch (ReflectiveOperationException | LinkageError ignored) {}
        throw unavailable(blocks);
    }

    private static ApiFailure unavailable(boolean blocks) {
        if (blocks) return new ApiFailure("block_mine_unavailable", "Gather count requires a peer with mineBlocks");
        return new ApiFailure("item_mine_unavailable", "Gather requires a Baritone peer with mineItems");
    }

    public static ItemMine start(List<Block> blocks, Item item, int target,
                                 GatherPages<BlockState> source, Supplier<String> stop) {
        return start(blocks,item,target,source,stop,false);
    }

    public static ItemMine start(List<Block> blocks, Item item, int target,
                                 GatherPages<BlockState> source, Supplier<String> stop, boolean count) {
        try {
            Object bot = BaritoneBridge.getPrimaryBaritone();
            if (bot == null) throw unavailable(count);
            Object process = bot.getClass().getMethod("getMineProcess").invoke(bot);
            Method method = entry(process,count);
            if (!com.neurobridge.config.NeuroConfig.get().allowPlace
                    && !"false".equals(BaritoneBridge.setting(new Object[]{"allowPlace"})))
                throw new ApiFailure("placement_disabled", "Disable Baritone placement before gathering");
            if (!BaritoneBridge.idleForFlow()) throw new ApiFailure("navigation_busy", "Existing navigation");
            BiFunction<Integer,List<BlockPos>,Map.Entry<String,List<BlockPos>>> pages = (capacity, changed) -> {
                var page = source.poll(WorldApi.loadedChunkView(), capacity,
                        changed.stream().map(p -> new Pos(p.getX(),p.getY(),p.getZ())).toList());
                return Map.entry(page.getKey(), page.getValue().stream()
                        .map(p -> new BlockPos(p.x(),p.y(),p.z())).toList());
            };
            var bounds = source.bounds();
            Predicate<BlockPos> inBounds = p -> bounds.contains(p.getX(),p.getY(),p.getZ());
            Object handle = count ? method.invoke(process,blocks.get(0),target,pages,inBounds,stop)
                    : method.invoke(process, blocks, item, target, pages, inBounds, stop);
            return new ItemMine((Supplier<?>)handle, (Runnable)handle,method.getReturnType());
        } catch (java.lang.reflect.InvocationTargetException failure) {
            throw new ApiFailure(count ? "block_mine_rejected" : "item_mine_rejected", String.valueOf(failure.getCause()));
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw unavailable(count);
        }
    }
}
