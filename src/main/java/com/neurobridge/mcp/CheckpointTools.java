package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.neurobridge.NeuroBridgeMod;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.CheckpointStore.Checkpoint;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class CheckpointTools {
    private static final CheckpointStore STORE = new CheckpointStore();

    private CheckpointTools() {}

    static Saved save(JsonObject args) {
        String name = string(args, "name").strip();
        String note = args.has("note") ? string(args, "note").strip() : "";
        Coordinates explicit = coordinates(args);
        World world = ScriptEngine.submitToGameThread(CheckpointTools::currentWorld);
        Coordinates pos = explicit == null ? world.playerPos() : explicit;
        Checkpoint checkpoint = new Checkpoint(name, world.dimension(), pos.x(), pos.y(), pos.z(),
                note.isEmpty() ? null : note);
        try {
            STORE.save(world.file(), checkpoint);
            return new Saved(true, checkpoint);
        } catch (IOException e) {
            throw storageFailure("save", e);
        }
    }

    static Listing list() {
        World world = ScriptEngine.submitToGameThread(CheckpointTools::currentWorld);
        try {
            return new Listing(true, world.dimension(), STORE.list(world.file()));
        } catch (IOException e) {
            throw storageFailure("read", e);
        }
    }

    private static World currentWorld() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            throw new ApiFailure("no_world", "No world or player loaded");
        }
        var pos = mc.player.blockPosition();
        return new World(checkpointFile(mc), mc.level.dimension().location().toString(),
                new Coordinates(pos.getX(), pos.getY(), pos.getZ()));
    }

    private static Path checkpointFile(Minecraft mc) {
        var local = mc.getSingleplayerServer();
        if (local != null) {
            return local.getWorldPath(LevelResource.ROOT).resolve("neurobridge-checkpoints.json");
        }
        var remote = mc.getCurrentServer();
        if (mc.isConnectedToRealms() || remote == null || !ServerAddress.isValidAddress(remote.ip)) {
            throw new ApiFailure("world_unidentified", "No stable address for this world");
        }
        ServerAddress address = ServerAddress.parseString(remote.ip);
        String key = address.getHost().toLowerCase(Locale.ROOT) + ":" + address.getPort();
        UUID id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        return mc.gameDirectory.toPath().resolve("config").resolve("neurobridge-checkpoints").resolve(id + ".json");
    }

    static Coordinates coordinates(JsonObject args) {
        if (!args.has("x") && !args.has("y") && !args.has("z")) return null;
        return new Coordinates(integer(args, "x"), integer(args, "y"), integer(args, "z"));
    }

    private static int integer(JsonObject args, String key) {
        JsonElement value = args.get(key);
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                return value.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Use the same error for fractional, out-of-range and nonnumeric coordinates.
            }
        }
        throw new IllegalArgumentException("Provide x, y and z together as 32-bit integers");
    }

    private static String string(JsonObject args, String key) {
        JsonElement value = args.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(key + " must be a string");
        }
        return value.getAsString();
    }

    private static ApiFailure storageFailure(String action, IOException error) {
        NeuroBridgeMod.LOGGER.warn("Could not {} NeuroBridge checkpoints", action, error);
        return new ApiFailure("checkpoint_io_error", "Could not " + action + " checkpoints. See the game log.");
    }

    private record World(Path file, String dimension, Coordinates playerPos) {}

    record Coordinates(int x, int y, int z) {}

    record Saved(boolean ok, Checkpoint checkpoint) {}

    record Listing(boolean ok, String dimension, List<Checkpoint> checkpoints) {}
}
