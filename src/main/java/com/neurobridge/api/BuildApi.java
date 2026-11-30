package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;
import dev.latvian.mods.rhino.Undefined;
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
    public static final List<String> FUNCTIONS = List.of("create", "road", "clear", "preview", "start", "verify", "cleanup");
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
    public static Scriptable create(Context cx, Scriptable self, Object[] args, Function fn) {
        BlockPos origin = position(array(arg(args, 0), 3, 3, "origin"), cx, 30_000_000);
        NativeArray input = array(arg(args, 1), 1, MAX_BLOCKS, "blocks");
        Set<BlockPos> keepClear = new LinkedHashSet<>();
        if (args.length > 2 && args[2] != null && !Undefined.isUndefined(args[2])) {
            NativeArray spaces = array(args[2], 0, MAX_BLOCKS, "keepClear");
            for (int i = 0; i < spaces.getLength(); i++) {
                NativeArray row = array(spaces.get(cx, i, spaces), 3, 3, "keepClear entry");
                keepClear.add(origin.offset(position(row, cx, MAX_BLOCKS)));
            }
        }
        List<Cell> cells = new ArrayList<>();
        for (int index = 0; index < input.getLength(); index++) {
            NativeArray row = array(input.get(cx, index, input), 4, 4, "block entry");
            BlockPos offset = position(row, cx, MAX_BLOCKS);
            Object item = row.get(cx, 3, row);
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
        return (Scriptable) ApiRead.toJs(cx, self, report);
    }

    /** road([[x,y,z],...], width?, maxFill?, {flush: boolean}); Y is the approximate road surface. */
    public static Scriptable road(Context cx, Scriptable self, Object[] args, Function fn) {
        NativeArray input = array(arg(args, 0), 2, 32, "waypoints");
        Object widthArg = arg(args, 1);
        int width = widthArg == null || Undefined.isUndefined(widthArg) ? 1 : integer(widthArg, 1, 5, "width");
        if ((width & 1) == 0) throw failure("invalid_argument", "Width must be 1, 3 or 5");
        Object fillArg = arg(args, 2);
        int maxFill = fillArg == null || Undefined.isUndefined(fillArg) ? 2 : integer(fillArg, 0, 4, "maxFill");
        boolean flush = flushOption(cx, arg(args, 3));
        List<BlockPos> points = new ArrayList<>();
        for (int index = 0; index < input.getLength(); index++) {
            points.add(position(array(input.get(cx, index, input), 3, 3, "waypoint"), cx, 30_000_000));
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
        return (Scriptable) ApiRead.toJs(cx, self, report);
    }

    public static Scriptable clear(Context cx, Scriptable self, Object[] args, Function fn) {
        BlockPos a = position(array(arg(args, 0), 3, 3, "first corner"), cx, 30_000_000);
        BlockPos b = position(array(arg(args, 1), 3, 3, "second corner"), cx, 30_000_000);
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
        return (Scriptable) ApiRead.toJs(cx, self, report);
    }

    public static Scriptable preview(Context cx, Scriptable self, Object[] args, Function fn) {
        return (Scriptable) ApiRead.toJs(cx, self, inspect(args, false));
    }

    public static Scriptable verify(Context cx, Scriptable self, Object[] args, Function fn) {
        return (Scriptable) ApiRead.toJs(cx, self, inspect(args, false));
    }

    public static Scriptable start(Context cx, Scriptable self, Object[] args, Function fn) {
        return (Scriptable) ApiRead.toJs(cx, self, inspect(args, true));
    }

    public static Scriptable cleanup(Context cx, Scriptable self, Object[] args, Function fn) {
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
        JsonArray blocked = new JsonArray();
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
            Scriptable result = PlayerApi.breakScaffold(cx, self, pos, eligible);
            if (Boolean.TRUE.equals(result.get(cx, "ok", result))) {
                removed++;
            } else {
                String reason = cx.toString(result.get(cx, "reason", result));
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
        report.addProperty("remaining", remaining);
        report.add("examples", blocked);
        return (Scriptable) ApiRead.toJs(cx, self, report);
    }

    private static JsonObject inspect(Object[] args, boolean start) {
        int id = integer(arg(args, 0), 1, Integer.MAX_VALUE, "plan id");
        return ScriptEngine.submitToGameThread(() -> {
            ClientLevel level = requireLevel();
            if (plan == null || planLevel.get() != level || plan.id() != id) {
                throw failure("unknown_plan", "Create a plan in this world first");
            }
            Plan current = plan;
            JsonObject report = compare(level, current);
            return start ? startPlan(level, current, report) : report;
        });
    }

    private static JsonObject startPlan(ClientLevel level, Plan current, JsonObject report) {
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
                    current.cells(), (pos, state) -> canReplace(current, pos, state), clear);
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
        JsonObject report = compare(level, next);
        if (kind == Kind.CLEAR) {
            startPlan(level, next, report);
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

    private static JsonObject compare(ClientLevel level, Plan plan) {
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
        result.addProperty("matched", matched);
        result.addProperty("missing", missing);
        result.addProperty("conflicts", conflicts);
        result.addProperty("unverified", unread);
        result.addProperty("unsupported", unsupported);
        result.addProperty("keepClear", plan.keepClear().size());
        result.addProperty("obstructed", obstructed);
        int scaffolds = plan.kind() == Kind.CLEAR ? 0 : BuildScaffolds.count(plan.id());
        result.addProperty("scaffolds", scaffolds);
        if (vegetation > 0) result.addProperty("vegetation", vegetation);
        if (replacements > 0) result.addProperty("replacements", replacements);
        if (plan.kind() == Kind.CLEAR) result.addProperty("remaining", missing);
        result.addProperty("ready", conflicts == 0 && obstructed == 0 && unread == 0 && unsupported == 0 && shortageTypes == 0);
        result.addProperty("complete", matched == plan.cells().size() && obstructed == 0 && unread == 0 && scaffolds == 0);
        result.add("shortage", shortage);
        if (shortageTypes > MAX_SHORTAGE_TYPES) result.addProperty("moreShortageTypes", shortageTypes - MAX_SHORTAGE_TYPES);
        result.add("examples", examples);
        return result;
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

    private static boolean flushOption(Context cx, Object value) {
        if (value == null || Undefined.isUndefined(value)) return false;
        if (value instanceof Scriptable options && "Object".equals(options.getClassName())) {
            Object flush = options.get(cx, "flush", options);
            if (flush == Scriptable.NOT_FOUND || Undefined.isUndefined(flush)) return false;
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

    private static NativeArray array(Object value, int min, int max, String name) {
        if (value instanceof NativeArray arr && arr.getLength() >= min && arr.getLength() <= max) return arr;
        throw failure("invalid_argument", name + " must be an array with " + min + (min == max ? "" : ".." + max) + " entries");
    }

    private static BlockPos position(NativeArray arr, Context cx, int limit) {
        return new BlockPos(integer(arr.get(cx, 0, arr), -limit, limit, "x"),
                integer(arr.get(cx, 1, arr), -limit, limit, "y"), integer(arr.get(cx, 2, arr), -limit, limit, "z"));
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
