package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.ScriptUndefined;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;

/** In-memory plans and world comparisons. The stored plan is only accessed on the game thread. */
public final class BuildApi {
    private static final Minecraft MC = Minecraft.getInstance();
    private static final int MAX_BLOCKS = 2048;
    private static final int MAX_COLUMNS = 512;
    private static final int MAX_VOLUME = 131_072;
    private static final int MAX_EXAMPLES = 6;
    private static final int MAX_SHORTAGE_TYPES = 12;
    private static final int SURFACE_SEARCH = 4;
    private static final List<Direction> CARDINAL = List.of(Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST);
    private static WeakReference<ClientLevel> planLevel = new WeakReference<>(null);
    private static Plan plan;
    private static int sequence;

    private BuildApi() {}

    private record Cell(BlockPos pos, ResourceLocation id) {}
    private enum Kind { STRUCTURE, ROAD, FLUSH_ROAD, CLEAR }
    private record Plan(int id, BlockPos min, Vec3i size, Map<BlockPos, BlockState> cells,
                        Set<BlockPos> keepClear, Kind kind, Map<BlockPos, BlockState> replaceable) {}
    private record Height(BlockPos column, int y) {}

    /** create([x,y,z], [[dx,dy,dz,blockId], ...]); block IDs use default states. */
    public static JsonObject create(Object[] args) {
        BlockPos origin = position(array(arg(args, 0), 3, 3, "origin"), 30_000_000);
        List<?> input = array(arg(args, 1), 1, MAX_BLOCKS, "blocks");
        Set<BlockPos> keepClear = new LinkedHashSet<>();
        if (args.length > 2 && args[2] != null && args[2] != ScriptUndefined.VALUE) {
            List<?> spaces = array(args[2], 0, MAX_BLOCKS, "keepClear");
            for (int i = 0; i < spaces.size(); i++) {
                List<?> row = array(spaces.get(i), 3, 3, "keepClear entry");
                keepClear.add(origin.offset(position(row, MAX_BLOCKS)));
            }
        }
        List<Cell> cells = new ArrayList<>();
        for (int index = 0; index < input.size(); index++) {
            List<?> row = array(input.get(index), 4, 4, "block entry");
            BlockPos offset = position(row, MAX_BLOCKS);
            Object item = row.get(3);
            ResourceLocation id = item instanceof CharSequence
                    ? ResourceLocation.tryParse(BlockIds.normalize(item.toString())) : null;
            if (id == null) throw failure("invalid_argument", "Each block entry needs a valid block id");
            cells.add(new Cell(origin.offset(offset), id));
        }
        JsonObject report = ScriptEngine.submitToGameThread(() -> {
            ClientLevel level = requireLevel();
            Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();
            for (Cell cell : cells) {
                if (keepClear.contains(cell.pos())) {
                    throw failure("invalid_argument", "A block overlaps a keepClear cell at " + coordinates(cell.pos()));
                }
                Block block = BuiltInRegistries.BLOCK.getOptional(cell.id()).orElseThrow(
                        () -> failure("unknown_id", "Unknown block " + cell.id()));
                BlockState state = block.defaultBlockState();
                if (block instanceof EntityBlock || !(block.asItem() instanceof BlockItem)
                        || !state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
                    throw failure("unsupported_block", "Expected a full placeable block: " + cell.id());
                }
                if (blocks.putIfAbsent(cell.pos(), state) != null) {
                    throw failure("invalid_argument", "Duplicate target at " + coordinates(cell.pos()));
                }
            }
            return store(level, blocks, keepClear, Kind.STRUCTURE, Map.of());
        });
        return report;
    }

    /** road([[x,y,z],...], width?, maxFill?, {flush: boolean}); Y is the approximate road surface. */
    public static JsonObject road(Object[] args) {
        List<?> input = array(arg(args, 0), 2, 32, "waypoints");
        Object widthArg = arg(args, 1);
        int width = widthArg == null || widthArg == ScriptUndefined.VALUE ? 1 : integer(widthArg, 1, 5, "width");
        if ((width & 1) == 0) throw failure("invalid_argument", "Width must be 1, 3 or 5");
        Object fillArg = arg(args, 2);
        int maxFill = fillArg == null || fillArg == ScriptUndefined.VALUE ? 2 : integer(fillArg, 0, 4, "maxFill");
        boolean flush = flushOption(arg(args, 3));
        List<BlockPos> points = new ArrayList<>();
        for (int index = 0; index < input.size(); index++) {
            points.add(position(array(input.get(index), 3, 3, "waypoint"), 30_000_000));
        }
        Map<BlockPos, Integer> footprint = footprint(points, width / 2);
        JsonObject report = ScriptEngine.submitToGameThread(() -> {
            ClientLevel level = requireLevel();
            if (flush) return flushRoad(level, footprint);
            Map<BlockPos, Integer> terrain = new LinkedHashMap<>();
            footprint.forEach((column, hint) -> {
                BlockPos ground = surface(level, column, hint);
                int y = ground.getY();
                terrain.put(column, level.getBlockState(ground).is(Blocks.GRAVEL) ? y : y + 1);
            });
            Map<BlockPos, Integer> profile = smooth(terrain);
            Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();
            for (var entry : terrain.entrySet()) {
                BlockPos column = entry.getKey();
                int base = entry.getValue();
                int top = profile.get(column);
                boolean hasGravel = level.getBlockState(column.atY(base)).is(Blocks.GRAVEL);
                int start = hasGravel && top > base ? base + 1 : base;
                if (top - start > maxFill) {
                    throw failure("too_much_fill", "Road needs more than " + maxFill + " fill blocks at " + coordinates(column.atY(top)));
                }
                for (int y = start; y < top; y++) blocks.put(column.atY(y), Blocks.COBBLESTONE.defaultBlockState());
                blocks.put(column.atY(top), Blocks.GRAVEL.defaultBlockState());
            }
            return store(level, blocks, Set.of(), Kind.ROAD, Map.of());
        });
        return report;
    }

    public static JsonObject clear(Object[] args) {
        BlockPos a = position(array(arg(args, 0), 3, 3, "first corner"), 30_000_000);
        BlockPos b = position(array(arg(args, 1), 3, 3, "second corner"), 30_000_000);
        long volume = (Math.abs((long) a.getX() - b.getX()) + 1)
                * (Math.abs((long) a.getY() - b.getY()) + 1);
        if (volume > MAX_BLOCKS / (Math.abs((long) a.getZ() - b.getZ()) + 1)) {
            throw failure("plan_too_large", "The clear area exceeds " + MAX_BLOCKS + " cells");
        }
        JsonObject report = ScriptEngine.submitToGameThread(() -> {
            ClientLevel level = requireLevel();
            if (!NeuroConfig.get().allowBreak) {
                throw failure("config_disabled", "Clearing requires allowBreak in NeuroBridge");
            }
            Map<BlockPos, BlockState> cells = new LinkedHashMap<>();
            for (BlockPos pos : BlockPos.betweenClosed(a, b)) {
                cells.put(pos.immutable(), Blocks.AIR.defaultBlockState());
            }
            return store(level, cells, Set.of(), Kind.CLEAR, Map.of());
        });
        return report;
    }

    public static JsonObject preview(Object[] args) {
        return inspect(args, false);
    }

    public static JsonObject verify(Object[] args) {
        return inspect(args, false);
    }

    public static JsonObject start(Object[] args) {
        return inspect(args, true);
    }

    public static JsonObject progress(Object[] args) {
        return inspect(args, false, true);
    }

    public static JsonObject startLayers(Object[] args) {
        return inspect(args, true, true);
    }

    public static JsonObject cleanup(Object[] args) {
        int id = integer(arg(args, 0), 1, Integer.MAX_VALUE, "plan id");
        List<BlockPos> targets = ScriptEngine.submitToGameThread(() -> {
            requireLevel();
            if (!NeuroConfig.get().allowBreak) throw failure("config_disabled", "Scaffold cleanup requires allowBreak in NeuroBridge");
            if (!BaritoneBridge.idleForBuildCleanup()) throw failure("baritone_busy", "Stop Baritone before cleaning scaffolds");
            BuildScaffolds.onClientTick();
            return BuildScaffolds.targets(id);
        });
        Predicate<BlockPos> eligible = candidate ->
                (plan == null || planLevel.get() != MC.level || !plan.cells().containsKey(candidate))
                        && BuildScaffolds.removable(id, candidate);
        JsonArray blocked = new JsonArray(), removedAt = new JsonArray();
        int removed = 0, attempts = 0;
        for (BlockPos pos : targets) {
            boolean reachable = ScriptEngine.submitToGameThread(() -> MC.player != null && MC.player.canReach(pos, 0));
            if (!reachable) {
                sample(blocked, pos, "out_of_reach");
                continue;
            }
            if (!ScriptEngine.submitToGameThread(() -> eligible.test(pos))) {
                sample(blocked, pos, "blocked");
                continue;
            }
            if (attempts++ >= MAX_EXAMPLES) break;
            JsonObject result = PlayerApi.breakScaffold(pos, eligible);
            if (result.get("ok").getAsBoolean()) {
                removed++;
                removedAt.add(coordinates(pos));
            } else {
                String reason = result.get("reason").getAsString();
                sample(blocked, pos, "out_of_reach".equals(reason) ? "blocked_or_out_of_reach" : reason);
            }
        }
        int remaining = ScriptEngine.submitToGameThread(() -> {
            BuildScaffolds.onClientTick();
            return BuildScaffolds.count(id);
        });
        JsonObject report = new JsonObject();
        report.addProperty("ok", true);
        report.addProperty("planId", id);
        report.addProperty("removed", removed);
        if (removed > 0) report.add("removedAt",removedAt);
        report.addProperty("remaining", remaining);
        report.add("examples", blocked);
        return report;
    }

    private static JsonObject inspect(Object[] args, boolean start) {
        return inspect(args, start, false);
    }

    private static JsonObject inspect(Object[] args, boolean start, boolean layers) {
        int id = integer(arg(args, 0), 1, Integer.MAX_VALUE, "plan id");
        return ScriptEngine.submitToGameThread(() -> {
            ClientLevel level = requireLevel();
            if (plan == null || planLevel.get() != level || plan.id() != id) {
                throw failure("unknown_plan", "Create a plan in this world first");
            }
            Plan current = plan;
            if (layers && current.kind() != Kind.STRUCTURE && current.kind() != Kind.ROAD)
                throw failure("unsupported_plan", "Layered placement requires a structure or non-flush road");
            JsonObject report = compare(level, current, layers);
            return start ? startPlan(level, current, report, layers) : report;
        });
    }

    private static JsonObject startPlan(ClientLevel level, Plan current, JsonObject report, boolean layers) {
        int id = current.id();
        boolean clear = current.kind() == Kind.CLEAR;
        if (report.get("complete").getAsBoolean()) {
            report.addProperty("reason", "already_complete");
        } else if (report.get("scaffolds").getAsInt() > 0
                && report.get("matched").getAsInt() == current.cells().size()) {
            report.addProperty("ok", false);
            report.addProperty("reason", "cleanup_required");
        } else if ((!clear && !NeuroConfig.get().allowPlace)
                || ((clear || (current.kind() == Kind.FLUSH_ROAD && !current.replaceable().isEmpty()))
                && !NeuroConfig.get().allowBreak)) {
            report.addProperty("ok", false);
            report.addProperty("reason", "config_disabled");
        } else if (!report.get("ready").getAsBoolean()) {
            report.addProperty("ok", false);
            report.addProperty("reason", "plan_blocked");
        } else {
            String name = "NeuroBridge " + (clear ? "clear " : "plan ") + id;
            JsonObject started = BaritoneBridge.startBuildPlan(name, current.min(), current.size(),
                    current.cells(), (pos, state) -> canReplace(current, pos, state), clear, layers);
            if (!clear && started.get("ok").getAsBoolean()) {
                BuildScaffolds.start(level, id, name, current.cells().keySet());
            }
            started.entrySet().forEach(entry -> report.add(entry.getKey(), entry.getValue()));
        }
        return report;
    }

    private static JsonObject store(ClientLevel level, Map<BlockPos, BlockState> blocks, Set<BlockPos> keepClear,
                                    Kind kind, Map<BlockPos, BlockState> replaceable) {
        if (blocks.size() + keepClear.size() > MAX_BLOCKS) throw failure("plan_too_large", "The plan exceeds " + MAX_BLOCKS + " cells");
        Set<BlockPos> targets = new LinkedHashSet<>(blocks.keySet());
        targets.addAll(keepClear);
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockPos pos : targets) {
            if (level.isOutsideBuildHeight(pos) || !level.getWorldBorder().isWithinBounds(pos)) {
                throw failure("invalid_argument", "Target outside the playable world at " + coordinates(pos));
            }
            minX = Math.min(minX, pos.getX());
            minY = Math.min(minY, pos.getY());
            minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX());
            maxY = Math.max(maxY, pos.getY());
            maxZ = Math.max(maxZ, pos.getZ());
        }
        Vec3i size = new Vec3i(maxX - minX + 1, maxY - minY + 1, maxZ - minZ + 1);
        if ((long) size.getX() * size.getY() * size.getZ() > MAX_VOLUME) {
            throw failure("plan_too_large", "The plan bounding box exceeds " + MAX_VOLUME + " cells");
        }
        int id = sequence == Integer.MAX_VALUE ? 1 : sequence + 1;
        Plan next = new Plan(id, new BlockPos(minX, minY, minZ), size, Collections.unmodifiableMap(blocks),
                Collections.unmodifiableSet(keepClear), kind, Collections.unmodifiableMap(replaceable));
        JsonObject report = compare(level, next, false);
        if (kind == Kind.CLEAR) {
            startPlan(level, next, report, false);
            if (!report.get("ok").getAsBoolean()) {
                report.remove("planId");
                return report;
            }
        }
        planLevel = new WeakReference<>(level);
        plan = next;
        sequence = id;
        return report;
    }

    private static JsonObject compare(ClientLevel level, Plan plan, boolean layers) {
        int layer = Integer.MAX_VALUE;
        Map<Block,Integer> needs = new LinkedHashMap<>();
        BlockPos first = null;
        int matched = 0, missing = 0, conflicts = 0, unread = 0, unsupported = 0, vegetation = 0;
        int obstructed = 0, replacements = 0;
        JsonArray examples = new JsonArray();
        JsonArray missingExamples = new JsonArray();
        Map<Block, Integer> required = new LinkedHashMap<>();
        for (BlockPos pos : plan.keepClear()) {
            if (!loaded(level, pos) || pending(level, pos)) {
                unread++;
                sample(examples, pos, "unverified");
            } else if (!level.getBlockState(pos).isAir()) {
                obstructed++;
                sample(examples, pos, "keep_clear_obstructed");
            }
        }
        for (var entry : plan.cells().entrySet()) {
            BlockPos pos = entry.getKey();
            BlockState desired = entry.getValue();
            if (!loaded(level, pos) || pending(level, pos)) {
                unread++;
                sample(examples, pos, "unverified");
                continue;
            }
            BlockState actual = level.getBlockState(pos);
            if (actual.equals(desired) || (desired.isAir() && actual.isAir())) {
                matched++;
                continue;
            }
            if (!actual.isAir() && !canReplace(plan, pos, actual)) {
                conflicts++;
                sample(examples, pos, "occupied");
                continue;
            }
            if (!actual.isAir()) {
                if (isRoadVegetation(actual) && plan.kind() != Kind.CLEAR) vegetation++;
                if (plan.kind() == Kind.FLUSH_ROAD) replacements++;
            }
            missing++;
            if (layers && !desired.isAir() && pos.getY() <= layer) {
                if (pos.getY() < layer) {
                    needs.clear();
                    first = pos;
                    layer = pos.getY();
                }
                needs.merge(desired.getBlock(), 1, Integer::sum);
            }
            if (!desired.isAir()) required.merge(desired.getBlock(), 1, Integer::sum);
            if (desired.getBlock() instanceof FallingBlock && !hasSupport(level, plan, pos.below())) {
                unsupported++;
                sample(examples, pos, "unsupported");
            } else {
                sample(missingExamples, pos, desired.isAir() ? "occupied" : "missing");
            }
        }
        for (var example : missingExamples) {
            if (examples.size() >= MAX_EXAMPLES) break;
            examples.add(example);
        }
        JsonObject shortage = new JsonObject();
        int shortageTypes = 0;
        for (var entry : required.entrySet()) {
            Block block = entry.getKey();
            int quantity = entry.getValue();
            int available = MC.player.getInventory().items.stream()
                    .filter(stack -> stack.is(block.asItem())).mapToInt(stack -> stack.getCount()).sum();
            if (available >= quantity || (MC.player.getAbilities().instabuild && available > 0)) continue;
            if (shortageTypes++ < MAX_SHORTAGE_TYPES) {
                int deficit = MC.player.getAbilities().instabuild ? 1 : quantity - available;
                shortage.addProperty(BuiltInRegistries.BLOCK.getKey(block).toString(), deficit);
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("planId", plan.id());
        result.add("origin", coordinates(plan.min()));
        result.add("size", coordinates(plan.size()));
        if (layers && first != null) {
            result.addProperty("layer", layer);
            result.add("target", coordinates(first));
            JsonArray stock = new JsonArray();
            var inv = MC.player.getInventory();
            for (var entry : needs.entrySet()) {
                var item = entry.getKey().asItem();
                int bar = 0, total = 0;
                for (int i = 0; i < 36; i++) {
                    var stack = inv.getItem(i);
                    if (stack.is(item)) {
                        if (i < 9) bar += stack.getCount();
                        total += stack.getCount();
                    }
                }
                JsonObject row = new JsonObject();
                row.addProperty("item", BuiltInRegistries.ITEM.getKey(item).toString());
                row.addProperty("need", entry.getValue());
                row.addProperty("bar", bar);
                row.addProperty("total", total);
                stock.add(row);
            }
            result.add("stock", stock);
        }
        result.addProperty("matched", matched);
        result.addProperty("missing", missing);
        result.addProperty("conflicts", conflicts);
        result.addProperty("unverified", unread);
        result.addProperty("unsupported", unsupported);
        result.addProperty("keepClear", plan.keepClear().size());
        result.addProperty("obstructed", obstructed);
        int scaffolds = plan.kind() == Kind.CLEAR ? 0 : BuildScaffolds.count(plan.id());
        result.addProperty("scaffolds", scaffolds);
        if (scaffolds > 0 && !layers) {
            var positions = new JsonArray();
            BuildScaffolds.targets(plan.id()).stream().limit(MAX_EXAMPLES).forEach(p -> positions.add(coordinates(p)));
            result.add("scaffoldAt",positions);
        }
        if (vegetation > 0) result.addProperty("vegetation", vegetation);
        if (replacements > 0) result.addProperty("replacements", replacements);
        if (plan.kind() == Kind.CLEAR) result.addProperty("remaining", missing);
        result.addProperty("ready", conflicts == 0 && obstructed == 0 && unread == 0 && unsupported == 0 && shortageTypes == 0);
        result.addProperty("complete", matched == plan.cells().size() && obstructed == 0 && unread == 0 && scaffolds == 0);
        result.add("shortage", shortage);
        if (shortageTypes > MAX_SHORTAGE_TYPES) result.addProperty("moreShortageTypes", shortageTypes - MAX_SHORTAGE_TYPES);
        result.add("examples", examples);
        if (!layers && plan.kind() == Kind.STRUCTURE) inspectSite(level, plan, result);
        return result;
    }

    // Only inspect requested cells and openings. Never clear a bounding rectangle.
    private static void inspectSite(ClientLevel level, Plan plan, JsonObject report) {
        var footprint = new LinkedHashSet<>(plan.cells().keySet());
        footprint.addAll(plan.keepClear());
        var tops = new LinkedHashMap<BlockPos,Integer>();
        int ground = plan.cells().keySet().stream().mapToInt(BlockPos::getY).min().orElseThrow();
        int plants = 0, gaps = 0;
        for (BlockPos pos : footprint) {
            if (plan.cells().containsKey(pos)) {
                tops.merge(new BlockPos(pos.getX(), 0, pos.getZ()), pos.getY(), Math::max);
                if (pos.getY() == ground && !hasSupport(level, plan, pos.below())) {
                    if (gaps++ == 0) report.add("gapAt", coordinates(pos));
                }
            }
            if (!loaded(level,pos) || pending(level,pos)) continue;
            var state = level.getBlockState(pos);
            if (isSiteVegetation(state)) {
                if (plants++ == 0) {
                    report.add("plantAt", coordinates(pos));
                    report.addProperty("plantId", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
                }
            }
        }
        report.addProperty("groundY", ground);
        if (gaps > 0) report.addProperty("foundationGaps", gaps);
        if (plants > 0) {
            report.addProperty("plants", plants);
            report.addProperty("canPrepare", report.get("conflicts").getAsInt() + report.get("obstructed").getAsInt() == plants
                    && report.get("unverified").getAsInt() == 0 && report.get("unsupported").getAsInt() == 0
                    && report.getAsJsonObject("shortage").size() == 0 && gaps == 0);
        }
        // Reverse search from ground-level exits over the planned top surfaces.
        // This is a geometric warning only. Baritone still validates the live route.
        int top = Collections.max(tops.values());
        if (top - ground < 3) return;
        var exits = new LinkedHashMap<BlockPos,BlockPos>();
        var queue = new java.util.ArrayDeque<BlockPos>();
        for (var entry : tops.entrySet()) {
            var col = entry.getKey();
            for (var dir : CARDINAL) {
                var side = col.relative(dir);
                if (tops.containsKey(side)) continue;
                var feet = side.above(ground);
                if (entry.getValue() + 1 - ground <= 3 && loaded(level, feet)
                        && level.isEmptyBlock(feet) && level.isEmptyBlock(feet.above())
                        && level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP)
                        && !level.getBlockState(feet.below()).is(Blocks.MAGMA_BLOCK)) {
                    exits.put(col, feet);
                    queue.add(col);
                    break;
                }
            }
        }
        while (!queue.isEmpty()) {
            var col = queue.remove();
            for (var dir : CARDINAL) {
                var next = col.relative(dir);
                if (!tops.containsKey(next)) continue;
                int drop = tops.get(next) - tops.get(col);
                if (drop >= 0 && drop <= 3 && exits.putIfAbsent(next, exits.get(col)) == null) queue.add(next);
            }
        }
        for (var entry : tops.entrySet()) {
            if (entry.getValue() != top) continue;
            if (!exits.containsKey(entry.getKey())) {
                report.add("descentRisk", coordinates(entry.getKey().above(top)));
                break;
            }
            if (!report.has("exit")) report.add("exit", coordinates(exits.get(entry.getKey())));
        }
    }

    private static boolean hasSupport(ClientLevel level, Plan plan, BlockPos below) {
        if (level.isOutsideBuildHeight(below) || !loaded(level, below) || pending(level, below)) return false;
        BlockState desired = plan.cells().get(below);
        return desired != null ? !desired.isAir() : level.getBlockState(below).isFaceSturdy(level, below, Direction.UP);
    }

    private static boolean canReplace(Plan plan, BlockPos pos, BlockState state) {
        return switch (plan.kind()) {
            case STRUCTURE -> false;
            case ROAD -> isRoadVegetation(state);
            case FLUSH_ROAD -> state.equals(plan.replaceable().get(pos));
            case CLEAR -> true;
        };
    }

    private static Map<BlockPos, Integer> footprint(List<BlockPos> points, int radius) {
        Map<BlockPos, Integer> columns = new LinkedHashMap<>();
        for (int index = 1; index < points.size(); index++) {
            BlockPos from = points.get(index - 1);
            BlockPos to = points.get(index);
            int dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
            int steps = Math.max(Math.abs(dx), Math.abs(dz));
            if (steps == 0) throw failure("invalid_argument", "Consecutive waypoints must differ in X or Z");
            if (steps >= MAX_COLUMNS) throw failure("plan_too_large", "A road segment exceeds the footprint limit");
            int previousX = from.getX(), previousZ = from.getZ();
            for (int step = 0; step <= steps; step++) {
                double fraction = (double) step / steps;
                int x = from.getX() + (int) Math.round(dx * fraction);
                int z = from.getZ() + (int) Math.round(dz * fraction);
                int y = from.getY() + (int) Math.round((to.getY() - from.getY()) * fraction);
                if (x != previousX && z != previousZ) addWidth(columns, x, y, previousZ, radius);
                addWidth(columns, x, y, z, radius);
                previousX = x;
                previousZ = z;
            }
        }
        return columns;
    }

    private static void addWidth(Map<BlockPos, Integer> columns, int x, int y, int z, int radius) {
        for (int offsetX = -radius; offsetX <= radius; offsetX++) {
            int span = radius - Math.abs(offsetX);
            for (int offsetZ = -span; offsetZ <= span; offsetZ++) {
                columns.putIfAbsent(new BlockPos(x + offsetX, 0, z + offsetZ), y);
            }
        }
        if (columns.size() > MAX_COLUMNS) throw failure("plan_too_large", "The road exceeds " + MAX_COLUMNS + " columns");
    }

    private static JsonObject flushRoad(ClientLevel level, Map<BlockPos, Integer> footprint) {
        Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();
        Map<BlockPos, BlockState> replaceable = new LinkedHashMap<>();
        footprint.forEach((column, hint) -> {
            BlockPos ground = surface(level, column, hint);
            BlockState state = level.getBlockState(ground);
            if (!state.is(Blocks.GRAVEL)) {
                if (!state.is(Blocks.GRASS_BLOCK) && !state.is(Blocks.DIRT)
                        && !state.is(Blocks.COARSE_DIRT) && !state.is(Blocks.ROOTED_DIRT)) {
                    throw failure("unsupported_surface", "Flush roads replace grass and dirt at " + coordinates(ground));
                }
                replaceable.put(ground, state);
            }
            blocks.put(ground, Blocks.GRAVEL.defaultBlockState());
            BlockPos headroom = ground.above();
            while (!level.isOutsideBuildHeight(headroom) && isRoadVegetation(level.getBlockState(headroom))) {
                if (pending(level, headroom)) {
                    throw failure("not_verified", "Wait for the block update at " + coordinates(headroom));
                }
                replaceable.put(headroom, level.getBlockState(headroom));
                blocks.put(headroom, Blocks.AIR.defaultBlockState());
                headroom = headroom.above();
            }
        });
        return store(level, blocks, Set.of(), Kind.FLUSH_ROAD, replaceable);
    }

    private static boolean flushOption(Object value) {
        if (value == null || value == ScriptUndefined.VALUE) return false;
        if (value instanceof Map<?,?> options) {
            Object flush = options.get("flush");
            if (!options.containsKey("flush") || flush == ScriptUndefined.VALUE) return false;
            if (flush instanceof Boolean enabled) return enabled;
        }
        throw failure("invalid_argument", "Road options must be an object with an optional boolean flush");
    }

    private static BlockPos surface(ClientLevel level, BlockPos column, int hint) {
        if (!loaded(level, column)) throw failure("chunk_not_loaded", "Load the chunk at " + coordinates(column));
        int high = Math.min(hint + SURFACE_SEARCH, level.getMaxBuildHeight() - 1);
        int low = Math.max(hint - SURFACE_SEARCH, level.getMinBuildHeight());
        for (int y = high; y >= low; y--) {
            BlockPos pos = column.atY(y);
            BlockState state = level.getBlockState(pos);
            if (pending(level, pos) || pending(level, pos.above())) {
                throw failure("not_verified", "Wait for the block update at " + coordinates(pos));
            }
            BlockState above = level.getBlockState(pos.above());
            if (state.getFluidState().isEmpty() && state.isFaceSturdy(level, pos, Direction.UP)
                    && (above.isAir() || isRoadVegetation(above))) {
                return pos;
            }
        }
        throw failure("no_road_surface", "No exposed solid ground near " + coordinates(column.atY(hint)));
    }

    private static boolean isRoadVegetation(BlockState state) {
        return state.is(Blocks.GRASS) || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN);
    }

    static boolean isSiteVegetation(BlockState state) {
        return isRoadVegetation(state) || state.is(Blocks.DANDELION) || state.is(Blocks.POPPY)
                || state.is(Blocks.BLUE_ORCHID) || state.is(Blocks.ALLIUM) || state.is(Blocks.AZURE_BLUET)
                || state.is(Blocks.RED_TULIP) || state.is(Blocks.ORANGE_TULIP) || state.is(Blocks.WHITE_TULIP)
                || state.is(Blocks.PINK_TULIP) || state.is(Blocks.OXEYE_DAISY) || state.is(Blocks.CORNFLOWER)
                || state.is(Blocks.LILY_OF_THE_VALLEY);
    }

    /** Raise low columns until adjacent road heights differ by at most one. */
    private static Map<BlockPos, Integer> smooth(Map<BlockPos, Integer> terrain) {
        Map<BlockPos, Integer> height = new LinkedHashMap<>(terrain);
        PriorityQueue<Height> queue = new PriorityQueue<>(Comparator.comparingInt(Height::y).reversed());
        height.forEach((column, y) -> queue.add(new Height(column, y)));
        while (!queue.isEmpty()) {
            Height next = queue.remove();
            if (height.get(next.column()) != next.y()) continue;
            for (Direction direction : CARDINAL) {
                BlockPos neighbor = next.column().relative(direction);
                Integer old = height.get(neighbor);
                if (old != null && old < next.y() - 1) {
                    height.put(neighbor, next.y() - 1);
                    queue.add(new Height(neighbor, next.y() - 1));
                }
            }
        }
        return height;
    }

    private static boolean loaded(ClientLevel level, BlockPos pos) {
        return level.getChunkSource().hasChunk(pos.getX() >> 4, pos.getZ() >> 4);
    }

    private static boolean pending(ClientLevel level, BlockPos pos) {
        return level.getBlockStatePredictionHandler().serverVerifiedStates.containsKey(pos.asLong());
    }

    private static ClientLevel requireLevel() {
        if (MC.level == null || MC.player == null) throw failure("no_world", "Join a world first");
        return MC.level;
    }

    private static Object arg(Object[] args, int index) {
        return args.length > index ? args[index] : null;
    }

    private static List<?> array(Object value, int min, int max, String name) {
        if (value instanceof List<?> arr && arr.size() >= min && arr.size() <= max) return arr;
        throw failure("invalid_argument", name + " must be an array with " + min + (min == max ? "" : ".." + max) + " entries");
    }

    private static BlockPos position(List<?> arr, int limit) {
        return new BlockPos(integer(arr.get(0), -limit, limit, "x"),
                integer(arr.get(1), -limit, limit, "y"), integer(arr.get(2), -limit, limit, "z"));
    }

    private static int integer(Object value, int min, int max, String name) {
        if (value instanceof Number number) {
            double decimal = number.doubleValue();
            if (decimal >= min && decimal <= max && decimal == Math.rint(decimal)) return (int) decimal;
        }
        throw failure("invalid_argument", name + " must be an integer from " + min + " to " + max);
    }

    private static void sample(JsonArray examples, BlockPos pos, String reason) {
        if (examples.size() >= MAX_EXAMPLES) return;
        JsonObject issue = new JsonObject();
        issue.add("pos", coordinates(pos));
        issue.addProperty("reason", reason);
        examples.add(issue);
    }

    private static JsonArray coordinates(Vec3i pos) {
        JsonArray result = new JsonArray();
        result.add(pos.getX());
        result.add(pos.getY());
        result.add(pos.getZ());
        return result;
    }

    private static ApiFailure failure(String reason, String detail) {
        return new ApiFailure(reason, detail);
    }
}
