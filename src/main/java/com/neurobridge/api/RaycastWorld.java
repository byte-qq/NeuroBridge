package com.neurobridge.api;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

final class RaycastWorld {
    private RaycastWorld() {}

    static RaycastScan.Sample cast(BlockGetter level, Entity viewer, Vec3 eye, double range,
                                  RaycastScan.Ray ray, Function<BlockPos, BlockState> loadedState) {
        // World headings start north and turn clockwise. Minecraft yaw starts south.
        Vec3 end = eye.add(Vec3.directionFromRotation(ray.pitch(), (float) (ray.heading() - 180)).scale(range));
        return trace(level, viewer, eye, end, ClipContext.Fluid.ANY, loadedState);
    }

    static List<RaycastScene.VisibleEntity> visibleEntities(Level level, Player player, Vec3 eye, double range,
                                                            Function<BlockPos, BlockState> loadedState) {
        List<Entity> candidates = level.getEntities(player, player.getBoundingBox().inflate(range),
                entity -> entity instanceof LivingEntity && entity.isAlive() && !entity.isSpectator()
                        && !entity.isInvisibleTo(player) && eye.distanceToSqr(entity.getBoundingBox().getCenter()) <= range * range);
        candidates.sort(Comparator.comparingDouble(entity -> eye.distanceToSqr(entity.getBoundingBox().getCenter())));
        List<RaycastScene.VisibleEntity> visible = new ArrayList<>();
        for (int i = 0; i < Math.min(candidates.size(), 12) && visible.size() < 4; i++) {
            Entity entity = candidates.get(i);
            Vec3 center = entity.getBoundingBox().getCenter();
            var sample = trace(level, player, eye, center, ClipContext.Fluid.NONE, loadedState);
            if (!sample.equals(RaycastScan.MISS)) continue;
            Vec3 pos = entity.position();
            visible.add(new RaycastScene.VisibleEntity(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(),
                    RaycastScan.direction(pos.x - eye.x, pos.z - eye.z),
                    new double[]{RaycastScan.round(pos.x), RaycastScan.round(pos.y), RaycastScan.round(pos.z)},
                    RaycastScan.round(eye.distanceTo(center))));
        }
        return visible;
    }

    private static RaycastScan.Sample trace(BlockGetter level, Entity viewer, Vec3 eye, Vec3 end,
                                           ClipContext.Fluid fluids, Function<BlockPos, BlockState> loadedState) {
        var context = new ClipContext(eye, end, ClipContext.Block.COLLIDER, fluids, viewer);
        return BlockGetter.traverseBlocks(eye, end, context, (clip, pos) -> {
            if (level.isOutsideBuildHeight(pos)) return null;
            BlockState state = loadedState.apply(pos);
            if (state == null) return RaycastScan.UNKNOWN;
            if (state.isAir()) return null;
            var fluid = state.getFluidState();
            var block = clip.getBlockShape(state, level, pos).clip(eye, end, pos);
            var liquid = fluid.isEmpty() ? null : clip.getFluidShape(fluid, level, pos).clip(eye, end, pos);
            if (block == null && liquid == null) return null;
            boolean fluidFirst = liquid != null && (block == null ||
                    eye.distanceToSqr(liquid.getLocation()) < eye.distanceToSqr(block.getLocation()));
            var hit = fluidFirst ? liquid : block;
            String id = (fluidFirst ? BuiltInRegistries.FLUID.getKey(fluid.getType())
                    : BuiltInRegistries.BLOCK.getKey(state.getBlock())).toString();
            return new RaycastScan.Sample(new RaycastScan.Hit(eye.distanceTo(hit.getLocation()),
                    pos.getX(), pos.getY(), pos.getZ(), id, hit.getDirection().getName(), fluidFirst), false);
        }, clip -> RaycastScan.MISS);
    }
}
