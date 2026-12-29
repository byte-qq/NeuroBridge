package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.neurobridge.NeuroBridgeMod;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

record LocalWorldMemory(IntegratedServer server, Path root, ResourceKey<Level> dimension, BlockPos position) {
    static LocalWorldMemory current() {
        return ScriptEngine.submitToGameThread(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null || mc.player == null) throw new ApiFailure("no_world", "No world or player loaded");
            IntegratedServer server = mc.getSingleplayerServer();
            if (server == null || server.isPublished()) {
                throw new ApiFailure("singleplayer_only", "Open a private single-player world");
            }
            return new LocalWorldMemory(server, server.getWorldPath(LevelResource.ROOT),
                    mc.level.dimension(), mc.player.blockPosition());
        });
    }

    <T> T onServer(Supplier<T> read) {
        try {
            return server.submit(() -> {
                if (!server.isRunning() || server.isPublished()) {
                    throw new ApiFailure("singleplayer_only", "The private single-player world is unavailable");
                }
                return read.get();
            }).get(15, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("World memory read failed", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiFailure("interrupted", "World memory read interrupted");
        } catch (TimeoutException e) {
            throw new ApiFailure("timeout", "World memory read timed out");
        }
    }

    static void logFailure(String file, IOException error) {
        NeuroBridgeMod.LOGGER.warn("Could not access {}", file, error);
    }

    static ApiFailure failure(String file, IOException error) {
        return failure(file, error, LocalWorldMemory::logFailure);
    }

    static ApiFailure failure(String file, IOException error, BiConsumer<String, IOException> reporter) {
        reporter.accept(file, error);
        return new ApiFailure("memory_io_error", "Could not access " + file + ". See the game log.");
    }

    static String field(JsonObject args, String key, int max, boolean required) {
        if (!required && !args.has(key)) return null;
        JsonElement value = args.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(key + " must be a string");
        }
        return text(value.getAsString().strip(), key, max, required);
    }

    static String text(String value, String key, int max, boolean required) {
        if (value == null || value.isBlank()) {
            if (required) throw new IllegalArgumentException(key + " cannot be empty");
            return null;
        }
        if (value.length() > max) throw new IllegalArgumentException(key + " exceeds " + max + " characters");
        return value;
    }
}
