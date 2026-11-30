package com.neurobridge.api;

import com.neurobridge.script.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.Event;

import java.lang.ref.WeakReference;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Remembers placements attributed to Baritone while a NeuroBridge plan owns the builder. Game thread only. */
public final class BuildScaffolds {
    private static final int LIMIT = 512;
    private static final Minecraft MC = Minecraft.getInstance();
    private static WeakReference<ClientLevel> world = new WeakReference<>(null);
    private static int activePlan;
    private static String activeName;
    private static Set<BlockPos> permanent = Set.of();
    private static final Map<BlockPos, Candidate> attempts = new LinkedHashMap<>();
    private static final Map<BlockPos, Owned> owned = new LinkedHashMap<>();

    private record Candidate(int plan, BlockState state, long deadline) {}
    private record Owned(int plan, BlockState state) {}

    private BuildScaffolds() {}

    static void start(ClientLevel level, int id, String name, Set<BlockPos> cells) {
        if (world.get() != level) clear();
        world = new WeakReference<>(level);
        activePlan = id;
        activeName = name;
        permanent = cells;
        // A new plan can explicitly adopt an existing block.
        cells.forEach(pos -> {
            attempts.remove(pos);
            owned.remove(pos);
        });
    }

    public static void onBlockUse(PlayerInteractEvent.RightClickBlock event) {
        if (!MC.isSameThread() || activeName == null || MC.level == null || world.get() != MC.level
                || event.getEntity() != MC.player || event.getUseItem() == Event.Result.DENY
                || !(event.getItemStack().getItem() instanceof BlockItem item)
                || item.getClass() != BlockItem.class || item.getBlock() instanceof FallingBlock) return;
        BlockPlaceContext place = new BlockPlaceContext(MC.player, event.getHand(), event.getItemStack(), event.getHitVec());
        BlockPos pos = place.getClickedPos();
        if (permanent.contains(pos) || !loaded(pos) || !MC.level.getBlockState(pos).isAir()
                || pending(pos) || attempts.size() + owned.size() >= LIMIT || !place.canPlace()
                || !BaritoneBridge.isBuilderPlacement(activeName)) return;
        attempts.put(pos.immutable(), new Candidate(activePlan, item.getBlock().defaultBlockState(),
                MC.level.getGameTime() + 20));
    }

    public static void onClientTick() {
        if (activeName == null) return;
        if (MC.level == null || world.get() != MC.level) {
            clear();
            return;
        }
        for (var iterator = attempts.entrySet().iterator(); iterator.hasNext(); ) {
            var entry = iterator.next();
            BlockPos pos = entry.getKey();
            Candidate attempt = entry.getValue();
            if (!loaded(pos) || MC.level.getGameTime() > attempt.deadline()) {
                iterator.remove();
            } else if (!pending(pos)) {
                if (MC.level.getBlockState(pos).equals(attempt.state())) {
                    owned.put(pos, new Owned(attempt.plan(), attempt.state()));
                }
                iterator.remove();
            }
        }
        // Ownership ends when the cell changes or its chunk leaves the client.
        owned.entrySet().removeIf(entry -> !loaded(entry.getKey()) ||
                (!pending(entry.getKey()) && !MC.level.getBlockState(entry.getKey()).equals(entry.getValue().state())));
    }

    public static void clear() {
        world.clear();
        activeName = null;
        permanent = Set.of();
        attempts.clear();
        owned.clear();
    }

    static int count(int id) {
        if (MC.level == null || world.get() != MC.level) return 0;
        return (int) (attempts.values().stream().filter(attempt -> attempt.plan() == id).count()
                + owned.values().stream().filter(block -> block.plan() == id).count());
    }

    static List<BlockPos> targets(int id) {
        if (MC.level == null || world.get() != MC.level || MC.player == null) return List.of();
        BlockPos player = MC.player.blockPosition();
        return owned.entrySet().stream().filter(entry -> entry.getValue().plan() == id).map(Map.Entry::getKey)
                .sorted(Comparator.comparingDouble(player::distSqr)).toList();
    }

    static boolean removable(int id, BlockPos pos) {
        if (MC.level == null || world.get() != MC.level || !loaded(pos) || pending(pos) || pending(pos.above())) return false;
        Owned block = owned.get(pos);
        BlockPos above = pos.above();
        BlockState over = MC.level.getBlockState(above);
        boolean independent = over.isAir() || (!(over.getBlock() instanceof FallingBlock)
                && !(over.getBlock() instanceof EntityBlock)
                && over.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, above));
        return block != null && block.plan() == id && MC.level.getBlockState(pos).equals(block.state())
                && MC.player != null && !MC.player.blockPosition().below().equals(pos)
                && independent && BaritoneBridge.idleForBuildCleanup();
    }

    private static boolean loaded(BlockPos pos) {
        return MC.level.getChunkSource().hasChunk(pos.getX() >> 4, pos.getZ() >> 4);
    }

    private static boolean pending(BlockPos pos) {
        return MC.level.getBlockStatePredictionHandler().serverVerifiedStates.containsKey(pos.asLong());
    }
}
