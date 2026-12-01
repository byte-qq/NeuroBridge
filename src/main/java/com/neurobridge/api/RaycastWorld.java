package com.neurobridge.api;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.function.Function;

final class RaycastWorld {
    private RaycastWorld() {}

    static RaycastScan.Sample cast(BlockGetter level, Entity viewer, Vec3 eye, double range,
                                  RaycastScan.Ray ray, Function<BlockPos, BlockState> loadedState) {
        // World headings start north and turn clockwise. Minecraft yaw starts south.
        Vec3 end = eye.add(Vec3.directionFromRotation(ray.pitch(), (float) (ray.heading() - 180)).scale(range));
        var context = new ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.ANY, viewer);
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
                    pos.getX(), pos.getY(), pos.getZ(), id, hit.getDirection().getName()), false);
        }, clip -> RaycastScan.MISS);
    }
}
