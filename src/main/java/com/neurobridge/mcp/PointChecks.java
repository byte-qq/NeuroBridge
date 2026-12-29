package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.CheckpointStore.Checkpoint;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Only stations have an expected block. A home, field or waypoint may legitimately be air. */
final class PointChecks {
    private static final Pattern BLOCK = Pattern.compile("^block=([a-z0-9_.-]+:[a-z0-9_./-]+)(?:\\s|$)");
    private static final List<String> STATIONS = List.of("blast_furnace", "furnace", "crafting_table", "chest", "barrel", "smoker");

    static String expected(Checkpoint point) {
        if (point.note() != null) {
            if (point.note().equals("waypoint")) return null;
            var match = BLOCK.matcher(point.note());
            if (match.find()) return match.group(1);
        }
        for (String id : STATIONS)
            if (point.name().equals(id) || point.name().endsWith("_"+id)) return "minecraft:"+id;
        return null;
    }

    static Map<String,String> inspect(List<Checkpoint> points, String dimension, Function<Checkpoint,String> lookup) {
        var result = new LinkedHashMap<String,String>();
        for (var point : points) {
            if (!point.dimension().equals(dimension)) continue;
            var expected = expected(point);
            if (expected == null) continue;
            String actual = lookup.apply(point);
            result.put(point.name(), actual == null ? "unloaded" : expected.equals(actual) ? "ok"
                    : "stale: expected "+expected+", found "+actual);
        }
        return result;
    }

    static Map<String,String> inspect(LocalWorldMemory world, List<Checkpoint> points) {
        return world.onServer(() -> {
            var level = world.server().getLevel(world.dimension());
            if (level == null) throw new ApiFailure("world_changed","Dimension unavailable");
            return inspect(points,world.dimension().location().toString(),p -> {
                var pos = new BlockPos(p.x(),p.y(),p.z());
                if (level.isOutsideBuildHeight(pos) || !level.hasChunkAt(pos)) return null;
                return BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
            });
        });
    }

    static void requireCurrent(String name, String state) {
        if (state != null && state.startsWith("stale:"))
            throw new ApiFailure("stale_point",name+" "+state);
    }
}
