package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;

import java.util.function.Supplier;

/** Client-thread only. A suggested cell never substitutes for checking the actual player. */
public final class Landing {
    private Landing() {}

    public static String unsafe(LocalPlayer p, boolean swim) {
        if (p == null || !p.isAlive()) return "no_world";
        if (p.isInLava()) return "unsafe_fluid";
        if (!swim && (p.isInWater() || p.isEyeInFluid(FluidTags.WATER))) return "in_water";
        if (p.isPassenger()) return "mounted";
        if (!(swim && p.isInWater()) && !p.onGround()) return "no_support";
        var pos = p.blockPosition();
        var body = p.getBoundingBox();
        if (!(swim && p.isInWater())) body = body.setMaxY(body.minY + 1.8);
        return check(p,pos,body,swim,true);
    }

    @FunctionalInterface
    interface Pending<L> {
        boolean at(L level, int x, int y, int z);
    }

    static <L> String evidence(L level, boolean available, int x, int y, int z, Pending<L> pending) {
        if (!available) return "unloaded";
        if (pending.at(level, x, y, z) || pending.at(level, x, y + 1, z)
                || pending.at(level, x, y - 1, z)) return "unverified";
        return null;
    }

    @FunctionalInterface
    interface ChunkLookup<C> {
        boolean hasChunk(C source, int chunkX, int chunkZ);
    }

    static <C> boolean loaded(C source, int x, int z, ChunkLookup<C> lookup) {
        return lookup.hasChunk(source, x >> 4, z >> 4);
    }

    private static boolean loaded(ClientLevel world, BlockPos pos) {
        // ClientLevel.hasChunk always returns true. The chunk cache checks FULL without loading.
        return loaded(world.getChunkSource(), pos.getX(), pos.getZ(), ClientChunkCache::hasChunk);
    }

    static String check(LocalPlayer p, BlockPos pos, AABB body, boolean swim, boolean actual) {
        var world = (ClientLevel)p.level();
        String problem = evidence(world, loaded(world, pos) && !world.isOutsideBuildHeight(pos),
                pos.getX(), pos.getY(), pos.getZ(), BlockPrediction::isPending);
        if (problem != null) return problem;
        var feet = world.getBlockState(pos);
        var head = world.getBlockState(pos.above());
        var floor = world.getBlockState(pos.below());
        boolean water = false;
        for (var state : new net.minecraft.world.level.block.state.BlockState[]{feet,head}) {
            if (state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE) || state.is(Blocks.POWDER_SNOW)
                    || state.is(Blocks.SWEET_BERRY_BUSH) || state.is(Blocks.CACTUS)) return "hazard";
            var fluid = state.getFluidState();
            if (fluid.isEmpty()) continue;
            if (!fluid.is(FluidTags.WATER)) return "unsafe_fluid";
            if (!swim) return "in_water";
            water = true;
        }
        if (!water) {
            if (floor.is(Blocks.MAGMA_BLOCK) || floor.is(Blocks.CAMPFIRE) || floor.is(Blocks.SOUL_CAMPFIRE)
                    || floor.is(Blocks.CACTUS)) return "hazard";
            if (actual ? world.noCollision(p, body.move(0,-.04,0))
                    : !floor.isFaceSturdy(world,pos.below(),Direction.UP)) return "no_support";
        }
        return world.noCollision(p,body.deflate(.001)) ? null : "blocked";
    }

    public static java.util.List<BlockPos> alternatives(LocalPlayer p,BlockPos center,int radius,int dy) {
        var result=new java.util.ArrayList<BlockPos>();
        for (int ring=0;ring<=radius;ring++)
            for (int x=-ring;x<=ring;x++) for (int z=-ring;z<=ring;z++) {
                if (Math.max(Math.abs(x),Math.abs(z))!=ring || x*x+z*z>radius*radius) continue;
                for (int k=0;k<=2*dy;k++) {
                    var q=center.offset(x,k%2==0?k/2:-(k+1)/2,z);
                    var box=new AABB(q.getX()+.2,q.getY(),q.getZ()+.2,q.getX()+.8,q.getY()+1.8,q.getZ()+.8);
                    if (check(p,q,box,false,false)!=null) continue;
                    result.add(q);
                    if (result.size()==16) return result;
                    break;
                }
            }
        return result;
    }

    private static JsonArray targetColumn(ClientLevel world, BlockPos target) {
        var column = new JsonArray();
        for (var cell : java.util.List.of(target, target.above()))
            column.add(net.minecraft.core.registries.BuiltInRegistries.BLOCK
                    .getKey(world.getBlockState(cell).getBlock()).toString());
        return column;
    }

    static boolean prepareSearch(JsonObject out, boolean search, boolean loaded, Supplier<JsonArray> readColumn) {
        if (!loaded) {
            if (search) out.addProperty("unloaded", true);
            return false;
        }
        if (search) return true;
        out.add("targetColumn", readColumn.get());
        return false;
    }

    /** Find a standable cell nearest the requested point. Defer distant unloaded targets. */
    public static JsonObject inspect(LocalPlayer p, BlockPos target, int radius, int dy, boolean swim, boolean search) {
        var out = new JsonObject();
        var here = p.blockPosition();
        var actual = unsafe(p,swim);
        var pos = new JsonObject();
        pos.addProperty("x",p.getX()); pos.addProperty("y",p.getY()); pos.addProperty("z",p.getZ());
        out.add("pos",pos);
        int dx = here.getX()-target.getX(), dz = here.getZ()-target.getZ();
        boolean horizontal = (double)dx*dx + (double)dz*dz <= radius*radius;
        boolean height = Math.abs((long)here.getY()-target.getY()) <= dy;
        boolean arrived = horizontal && height && actual == null;
        out.addProperty("ok",arrived);
        out.addProperty("reason",arrived ? "verified" : !horizontal ? "goal_unmet"
                : !height ? "height_mismatch" : actual);
        if (actual != null) out.addProperty("footing",actual);
        if (arrived) return out;
        var world = (ClientLevel)p.level();
        if (!prepareSearch(out, search, loaded(world, target), () -> targetColumn(world, target))) return out;

        int best = Integer.MAX_VALUE;
        BlockPos chosen = null;
        for (int x=-radius;x<=radius;x++) for (int z=-radius;z<=radius;z++) {
            int planar = x*x+z*z;
            if (planar > radius*radius || planar >= best) continue;
            for (int k=0;k<=dy*2;k++) {
                int y = k%2 == 0 ? k/2 : -(k+1)/2;
                int score = planar+y*y;
                if (score >= best) continue;
                var cell = target.offset(x,y,z);
                var box = new AABB(cell.getX()+.2,cell.getY(),cell.getZ()+.2,
                        cell.getX()+.8,cell.getY()+1.8,cell.getZ()+.8);
                if (check(p,cell,box,swim,false) != null) continue;
                chosen = cell;
                best = score;
            }
        }
        if (chosen != null) {
            var a = new JsonArray();
            a.add(chosen.getX()); a.add(chosen.getY()); a.add(chosen.getZ());
            out.add("target",a);
        } else out.addProperty("reason","no_safe_landing");
        return out;
    }
}
