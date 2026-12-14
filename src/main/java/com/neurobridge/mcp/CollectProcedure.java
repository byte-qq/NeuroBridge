package com.neurobridge.mcp;

import static com.neurobridge.mcp.CollectCheckpoint.*;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.InventoryApi;
import com.neurobridge.api.PlayerApi;
import com.neurobridge.api.WorldApi;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class CollectProcedure {
    private static final Gson GSON = new Gson();
    private CollectProcedure() {}

    record Result(UUID runId, String event, List<Integer> collected, List<Integer> remaining,
                  Evidence pending, String detail) {}

    static Result call(String action, JsonObject args) throws Exception {
        UUID id;
        try {
            id = UUID.fromString(LocalWorldMemory.field(args, "runId", 36, true));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("runId must be a UUID");
        }
        LocalWorldMemory world = LocalWorldMemory.current();
        Path file = world.root().resolve("neurobridge-collection").resolve(id + ".json");
        if (action.equals("status")) return status(require(file), null);
        if (!SmeltProcedure.INPUT.tryLock()) throw new ApiFailure("procedure_busy", "Another procedure owns player input");
        try {
            Run run = read(file);
            if (action.equals("start")) {
                List<Step> steps = parse(args);
                if (run != null) {
                    if (!run.steps().equals(steps)) throw new ApiFailure("request_conflict", "This run ID has different parameters");
                    return status(run, null);
                }
                UUID player = ScriptEngine.submitToGameThread(() -> Minecraft.getInstance().player.getUUID());
                run = new Run(1, id, player, world.dimension().location().toString(), steps,
                        new ArrayList<>(java.util.Collections.nCopies(steps.size(), 0)), null);
                write(file, run);
                return status(run, null);
            }
            if (run == null) throw new ApiFailure("run_not_found", "No collection with this ID in the current world");
            if (action.equals("reconcile")) {
                if (run.pending() == null) return status(run, null);
                Evidence current = inspect(world, run, next(run));
                Run checked = reconcile(run, current, true);
                if (checked == run) return status(run, "Transfer counts conflict with saved intent");
                write(file, checked);
                return status(checked, null);
            }
            int limit = args.has("maxTransfers") ? integer(args, "maxTransfers", 1, 32) : 32;
            for (int n = 0; n < limit; n++) {
                int index = next(run);
                if (index == -1) return status(run, null);
                Evidence before = inspect(world, run, index);
                if (run.pending() != null) {
                    Run checked = reconcile(run, before, false);
                    if (checked == run) return status(run, "Use reconcile to recheck the transfer");
                    run = checked;
                    write(file, run);
                    continue;
                }
                int remaining = run.steps().get(index).count() - run.collected().get(index);
                if (before.source() == 0) return blocked(run, "Source has no requested item");
                int amount = Math.min(before.source(), remaining);
                Evidence intent = new Evidence(before.player(), before.source(), amount);
                run = new Run(run.version(), run.id(), run.player(), run.dimension(), run.steps(), run.collected(), intent);
                write(file, run);
                JsonObject result = transfer(world, run, index, amount);
                Evidence after = inspect(world, run, index);
                Run checked = reconcile(run, after, false);
                if (checked != run) {
                    run = checked;
                    write(file, run);
                } else if (before.player() == after.player() && before.source() == after.source() && !result.get("ok").getAsBoolean()) {
                    run = new Run(run.version(), run.id(), run.player(), run.dimension(), run.steps(), run.collected(), null);
                    write(file, run);
                    return blocked(run, result.get("reason").getAsString());
                } else return status(run, "Transfer outcome is uncertain");
            }
            return status(run, null);
        } finally {
            SmeltProcedure.INPUT.unlock();
        }
    }

    private static Result status(Run run, String detail) {
        return new Result(run.id(), run.pending() != null ? "needs_check" : next(run) == -1 ? "completed" : "ready",
                run.collected(), remaining(run), run.pending(), detail);
    }

    private static Result blocked(Run run, String detail) {
        return new Result(run.id(), "blocked", run.collected(), remaining(run), run.pending(), detail);
    }

    private static List<Integer> remaining(Run run) {
        List<Integer> remaining = new ArrayList<>();
        for (int i = 0; i < run.steps().size(); i++) {
            remaining.add(run.steps().get(i).count() - run.collected().get(i));
        }
        return remaining;
    }

    private static Evidence inspect(LocalWorldMemory world, Run run, int index) {
        LocalWorldMemory live = LocalWorldMemory.current();
        if (live.server() != world.server() || !run.dimension().equals(live.dimension().location().toString()))
            throw new ApiFailure("world_changed", "Return to the run's world and dimension");
        return world.onServer(() -> {
            var level = world.server().getLevel(world.dimension());
            ServerPlayer player = world.server().getPlayerList().getPlayer(run.player());
            if (level == null || player == null || player.level() != level)
                throw new ApiFailure("world_changed", "Return to the run's world and dimension");
            Step step = run.steps().get(index);
            Point p = step.source();
            BlockPos pos = new BlockPos(p.x(), p.y(), p.z());
            Container container = null;
            if (level.hasChunkAt(pos)) {
                var state = level.getBlockState(pos);
                if (state.getBlock() instanceof ChestBlock chest) container = ChestBlock.getContainer(chest, state, level, pos, false);
                else if (level.getBlockEntity(pos) instanceof BarrelBlockEntity barrel) container = barrel;
            }
            if (container == null) throw new ApiFailure("station_unavailable", "Source chest or barrel is unavailable");
            Item item = BuiltInRegistries.ITEM.get(new ResourceLocation(step.item()));
            return new Evidence(count(player.getInventory(), item), count(container, item), 0);
        });
    }

    private static int count(Container container, Item item) {
        int total = 0;
        for (int i = 0; i < container.getContainerSize(); i++) {
            if (container.getItem(i).is(item)) total += container.getItem(i).getCount();
        }
        return total;
    }

    private static JsonObject transfer(LocalWorldMemory world, Run run, int index, int amount) throws Exception {
        LocalWorldMemory live = LocalWorldMemory.current();
        if (live.server() != world.server() || !run.dimension().equals(live.dimension().location().toString()))
            throw new ApiFailure("world_changed", "Return to the run's world and dimension");
        Step step = run.steps().get(index);
        Point p = step.source();
        return ScriptEngine.get().action("collect.transfer", () -> {
            if (!run.dimension().equals(WorldApi.getDimension())) return rejected("world_changed");
            if (GuiApi.isOpen() && !GuiApi.closeScreen().get("ok").getAsBoolean()) return rejected("screen_blocked");
            Object[] coords = {p.x(),p.y(),p.z()};
            var check = PlayerApi.canInteract(coords);
            if (!check.get("ok").getAsBoolean()) return check;
            var opened = PlayerApi.interactBlock(coords);
            if (!opened.get("ok").getAsBoolean()) return opened;
            if (!GuiApi.isOpen()) return rejected("screen_not_opened");
            var result = InventoryApi.takeContainerItem(new Object[]{step.item(),amount});
            ScriptEngine.waitTicks(1);
            return result;
        });
    }

    private static JsonObject rejected(String reason) {
        var result = new JsonObject();
        result.addProperty("ok",false);
        result.addProperty("reason",reason);
        return result;
    }

    private static List<Step> parse(JsonObject args) {
        if (!args.has("steps") || !args.get("steps").isJsonArray()) throw new IllegalArgumentException("steps must be an array");
        var array = args.getAsJsonArray("steps");
        if (array.isEmpty() || array.size() > 32) throw new IllegalArgumentException("steps must contain 1-32 entries");
        List<Step> steps = new ArrayList<>();
        for (var element : array) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("Each step must be an object");
            JsonObject step = element.getAsJsonObject();
            String item = LocalWorldMemory.field(step, "item", 256, true);
            ResourceLocation id = ResourceLocation.tryParse(item);
            if (id == null || !BuiltInRegistries.ITEM.containsKey(id) || BuiltInRegistries.ITEM.get(id) == Items.AIR)
                throw new IllegalArgumentException("Unknown item ID: " + item);
            if (!step.has("source") || !step.get("source").isJsonObject()) throw new IllegalArgumentException("source must contain x, y and z");
            JsonObject p = step.getAsJsonObject("source");
            steps.add(new Step(id.toString(), integer(step, "count", 1, 2304),
                    new Point(integer(p, "x", -30000000, 30000000), integer(p, "y", -2048, 2048),
                            integer(p, "z", -30000000, 30000000))));
        }
        return List.copyOf(steps);
    }

    private static int integer(JsonObject object, String key, int min, int max) {
        try {
            var value = object.get(key);
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                int n = value.getAsBigDecimal().intValueExact();
                if (n >= min && n <= max) return n;
            }
        } catch (ArithmeticException ignored) {}
        throw new IllegalArgumentException(key + " must be an integer from " + min + " to " + max);
    }

    private static Run require(Path file) {
        Run run = read(file);
        if (run == null) throw new ApiFailure("run_not_found", "No collection with this ID in the current world");
        return run;
    }

    private static Run read(Path file) {
        try {
            String json = WorldMemoryFiles.read(file);
            if (json == null) return null;
            Run run = GSON.fromJson(json, Run.class);
            if (run == null || run.version() != 1) throw new ApiFailure("unsupported_procedure_version", "Unsupported saved procedure version");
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
}
