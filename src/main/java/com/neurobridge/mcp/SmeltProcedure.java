package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.mcp.SmeltCheckpoint.*;

import static com.neurobridge.mcp.SmeltCheckpoint.confirmedDelta;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

final class SmeltProcedure {
    private static final Gson GSON = new Gson();
    private static final ReentrantLock INPUT = new ReentrantLock();
    private static final int VERSION = 1;

    private SmeltProcedure() {}

    record Result(UUID runId, String event, Stage stage, int target, int withdrawn, int loaded, int collected,
                  int deposited, Evidence pending, String detail) {
        Result(Run run, String event, String detail) {
            this(run.id(), event, run.stage(), run.parameters().count(), run.withdrawn(), run.loaded(),
                    run.collected(), run.deposited(), run.pending(), detail);
        }
    }

    static Result call(String action, JsonObject args) throws Exception {
        UUID id = id(args);
        LocalWorldMemory world = LocalWorldMemory.current();
        Path file = world.root().resolve("neurobridge-procedures").resolve(id + ".json");
        if (action.equals("status")) return status(requireRun(file));
        if (!INPUT.tryLock()) throw new ApiFailure("procedure_busy", "Another procedure call owns player input");
        try {
            Run run = read(file);
            if (action.equals("start")) {
                Parameters parameters = parameters(args);
                if (run != null) {
                    if (!run.parameters().equals(parameters)) throw new ApiFailure("request_conflict", "This run ID already has different parameters");
                    return status(run);
                }
                UUID player = ScriptEngine.submitToGameThread(() -> Minecraft.getInstance().player.getUUID());
                run = new Run(VERSION, id, player, world.dimension().location().toString(), parameters, Stage.WITHDRAW,
                        0, 0, 0, 0, null);
                Evidence seen = inspect(world, run);
                if (seen.furnaceInput() != 0 || seen.furnaceOutput() != 0) {
                    throw new ApiFailure("furnace_occupied", "Use a furnace with empty input and output slots");
                }
                if (seen.source() < parameters.count()) throw new ApiFailure("missing_input", "Source contains fewer raw iron than requested");
                write(file, run);
                return status(run);
            }
            if (run == null) throw new ApiFailure("run_not_found", "No procedure with this ID in the current world");
            if (run.stage() == Stage.DONE) return status(run);
            if (action.equals("reconcile")) return reconcile(world, file, run);
            int seconds = args.has("waitSeconds") ? number(args, "waitSeconds", 1, 15) : 5;
            return advance(world, file, run, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds));
        } finally {
            INPUT.unlock();
        }
    }

    private static Result reconcile(LocalWorldMemory world, Path file, Run run) {
        if (run.pending() == null) return status(run);
        Run checked = run.reconcile(inspect(world, run));
        if (checked == run) {
            return new Result(run, "needs_check", "Counts differ from the saved intent and do not confirm a transfer");
        }
        write(file, checked);
        return status(checked);
    }

    private static Result advance(LocalWorldMemory world, Path file, Run run, long deadline) throws Exception {
        while (run.stage() != Stage.DONE) {
            Evidence before = inspect(world, run);
            if (run.pending() != null) {
                int moved = confirmedDelta(run, run.pending(), before);
                if (moved <= 0) {
                    return new Result(run, "needs_check", "Use reconcile to recheck the pending transfer");
                }
                run = run.confirm(moved);
                write(file, run);
                continue;
            }

            String blocked = precondition(run, before);
            if (blocked != null) {
                if (!blocked.equals("smelting")) return new Result(run, "blocked", blocked);
                if (System.nanoTime() >= deadline) return new Result(run, "waiting", "Furnace is still processing the batch");
                Thread.sleep(250);
                continue;
            }
            // The input can run ahead of the checkpoint only after this durable intent exists.
            run = run.withIntent(before);
            write(file, run);
            JsonObject response = transfer(world, run);
            if (!response.get("attempted").getAsBoolean()) {
                run = run.withIntent(null);
                write(file, run);
                return new Result(run, "blocked", response.get("reason").getAsString());
            }
            Evidence after = inspect(world, run);
            int moved = confirmedDelta(run, run.pending(), after);
            if (moved <= 0 && after.equals(before) && response.get("rejected").getAsBoolean()) {
                run = run.withIntent(null);
                write(file, run);
                return new Result(run, "blocked", response.get("reason").getAsString());
            }
            if (moved <= 0) return new Result(run, "needs_check", "Could not verify transfer against both inventories");
            run = run.confirm(moved);
            write(file, run);
            if (run.stage() != Stage.DONE && System.nanoTime() >= deadline) return status(run);
        }
        return status(run);
    }

    private static String precondition(Run run, Evidence evidence) {
        return switch (run.stage()) {
            case WITHDRAW -> evidence.source() >= run.remaining() ? null : "Source no longer contains enough raw iron";
            case LOAD -> evidence.raw() >= run.remaining()
                    && evidence.furnaceInput() + evidence.furnaceOutput() == run.loaded()
                    ? null : "Raw iron inventory or furnace batch changed";
            case COLLECT -> {
                if (evidence.furnaceInput() + evidence.furnaceOutput() != run.remaining()) yield "Furnace batch changed";
                yield evidence.furnaceInput() == 0 ? null : "smelting";
            }
            case DEPOSIT -> evidence.ingots() >= run.remaining() ? null : "Finished ingots are missing from player inventory";
            case DONE -> null;
        };
    }

    private static Evidence inspect(LocalWorldMemory world, Run run) {
        assertSession(world, run);
        return world.onServer(() -> {
            ServerLevel level = world.server().getLevel(world.dimension());
            ServerPlayer player = world.server().getPlayerList().getPlayer(run.player());
            if (level == null || player == null || player.level() != level) {
                throw new ApiFailure("world_changed", "Return to the run's world and dimension");
            }
            Parameters p = run.parameters();
            Container source = container(level, p.source());
            Container destination = container(level, p.destination());
            if (!level.hasChunkAt(position(p.furnace()))
                    || !(level.getBlockEntity(position(p.furnace())) instanceof FurnaceBlockEntity furnace)) {
                throw new ApiFailure("station_unavailable", "The furnace must be loaded");
            }
            if ((!furnace.getItem(0).isEmpty() && !furnace.getItem(0).is(Items.RAW_IRON))
                    || (!furnace.getItem(2).isEmpty() && !furnace.getItem(2).is(Items.IRON_INGOT))) {
                throw new ApiFailure("furnace_occupied", "The furnace contains a different recipe");
            }
            return new Evidence(count(player.getInventory(), Items.RAW_IRON), count(player.getInventory(), Items.IRON_INGOT),
                    count(source, Items.RAW_IRON), furnace.getItem(0).getCount(), furnace.getItem(2).getCount(),
                    count(destination, Items.IRON_INGOT));
        });
    }

    private static BlockPos position(Point point) {
        return new BlockPos(point.x(), point.y(), point.z());
    }

    private static Container container(ServerLevel level, Point point) {
        BlockPos pos = position(point);
        if (level.hasChunkAt(pos)) {
            var state = level.getBlockState(pos);
            if (state.getBlock() instanceof ChestBlock chest) {
                Container container = ChestBlock.getContainer(chest, state, level, pos, false);
                if (container != null) return container;
            }
            if (level.getBlockEntity(pos) instanceof BarrelBlockEntity barrel) return barrel;
        }
        throw new ApiFailure("station_unavailable", "Expected an accessible chest or barrel at " + point.arguments());
    }

    private static int count(Container container, Item item) {
        int count = 0;
        for (int i = 0; i < container.getContainerSize(); i++) {
            var stack = container.getItem(i);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    private static void assertSession(LocalWorldMemory world, Run run) {
        LocalWorldMemory live = LocalWorldMemory.current();
        if (live.server() != world.server() || !run.dimension().equals(live.dimension().location().toString())) {
            throw new ApiFailure("world_changed", "Return to the run's world and dimension");
        }
    }

    private static JsonObject transfer(LocalWorldMemory world, Run run) throws Exception {
        assertSession(world, run);
        Point point = switch (run.stage()) {
            case WITHDRAW -> run.parameters().source();
            case LOAD, COLLECT -> run.parameters().furnace();
            case DEPOSIT -> run.parameters().destination();
            case DONE -> throw new IllegalStateException("Procedure already finished");
        };
        int remaining = run.remaining();
        String action = switch (run.stage()) {
            case WITHDRAW -> "mc.inv.takeContainerItem('minecraft:raw_iron'," + remaining + ")";
            case LOAD -> "mc.inv.furnaceLoad('minecraft:raw_iron'," + remaining + ",'minecraft:coal',"
                    + ((remaining + 7) / 8) + ")";
            case COLLECT -> "mc.inv.furnaceTake()";
            case DEPOSIT -> "mc.inv.depositItem('minecraft:iron_ingot'," + remaining + ")";
            case DONE -> throw new IllegalStateException("Procedure already finished");
        };
        String script = """
                (function() {
                  function blocked(reason) { return JSON.stringify({attempted:false, reason:reason}); }
                  if (mc.world.getDimension() !== %s) return blocked('world_changed');
                  if (mc.gui.isOpen() && !mc.gui.close().ok) return blocked('screen_blocked');
                  var target = %s;
                  var check = mc.player.canInteract(target[0], target[1], target[2]);
                  if (!check.ok) return blocked(check.reason);
                  var opened = mc.player.interactBlock(target[0], target[1], target[2]);
                  if (!opened.ok || !mc.gui.isOpen()) return blocked(opened.reason || 'screen_not_opened');
                  var result = %s;
                  mc.waitTick();
                  var rejected = result.reason === 'blocked' || result.reason === 'invalid_argument';
                  return JSON.stringify({attempted:true, rejected:rejected, reason:result.detail || result.reason || ''});
                })()
                """.formatted(GSON.toJson(run.dimension()), GSON.toJson(new int[]{point.x(), point.y(), point.z()}), action);
        return GSON.fromJson(ScriptEngine.get().evalMcpSync(script), JsonObject.class);
    }

    private static Result status(Run run) {
        return new Result(run, run.stage() == Stage.DONE ? "completed" : run.pending() == null ? "ready" : "needs_check", null);
    }

    private static Run requireRun(Path file) {
        Run run = read(file);
        if (run == null) throw new ApiFailure("run_not_found", "No procedure with this ID in the current world");
        return run;
    }

    private static Run read(Path file) {
        try {
            String json = WorldMemoryFiles.read(file);
            if (json == null) return null;
            Run run = GSON.fromJson(json, Run.class);
            if (run == null || run.version() != VERSION) throw new ApiFailure("unsupported_procedure_version", "Unsupported saved procedure version");
            return run;
        } catch (IOException e) {
            throw LocalWorldMemory.failure(file.getFileName().toString(), e);
        }
    }

    private static void write(Path file, Run run) {
        try {
            WorldMemoryFiles.write(file, GSON.toJson(run));
        } catch (IOException e) {
            throw LocalWorldMemory.failure(file.getFileName().toString(), e);
        }
    }

    private static UUID id(JsonObject args) {
        try {
            return UUID.fromString(LocalWorldMemory.field(args, "runId", 36, true));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("runId must be a UUID");
        }
    }

    private static Parameters parameters(JsonObject args) {
        Point source = point(args, "source");
        Point furnace = point(args, "furnace");
        Point destination = point(args, "destination");
        if (source.equals(destination)) throw new IllegalArgumentException("Choose separate source and destination containers");
        return new Parameters(source, furnace, destination, number(args, "count", 1, 64));
    }

    private static Point point(JsonObject args, String key) {
        var value = args.get(key);
        if (value == null || !value.isJsonObject()) throw new IllegalArgumentException(key + " must contain x, y and z");
        JsonObject point = value.getAsJsonObject();
        return new Point(number(point, "x", -30_000_000, 30_000_000), number(point, "y", -2048, 2048),
                number(point, "z", -30_000_000, 30_000_000));
    }

    private static int number(JsonObject args, String key, int min, int max) {
        var value = args.get(key);
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int n = value.getAsBigDecimal().intValueExact();
                if (n >= min && n <= max) return n;
            } catch (ArithmeticException ignored) {
                // Report the same range error for fractional inputs.
            }
        }
        throw new IllegalArgumentException(key + " must be an integer from " + min + " to " + max);
    }
}
