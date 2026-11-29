package com.neurobridge.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;

public final class NeuroConfig {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static volatile NeuroConfig instance = new NeuroConfig();

    public boolean mcpEnabled = true;
    public String mcpHost = "127.0.0.1";
    public int mcpPort = 25566;
    public int mcpEvalTimeoutSeconds = 120;
    /**
     * Baritone's own {@code failureTimeoutMS}, applied on startup and on {@code /nb reload}.
     * Baritone's default of 2000 ms is longer than a caller wants to wait for a refusal;
     * 1000 ms still gives pathing a fair chance. Use 0 to leave Baritone's value untouched.
     */
    public int baritoneFailureTimeoutMs = 1000;
    public boolean allowBreak = true;
    public boolean allowPlace = true;
    public boolean quietChat = false;

    public static NeuroConfig get() {
        return instance;
    }

    private static Path configPath() {
        return Minecraft.getInstance().gameDirectory.toPath().resolve("config").resolve("neurobridge.json");
    }

    public static boolean load() {
        Path p = configPath();
        try {
            if (Files.exists(p)) {
                NeuroConfig loaded = GSON.fromJson(Files.readString(p), NeuroConfig.class);
                if (loaded == null || loaded.mcpHost == null || loaded.mcpHost.isBlank()
                        || loaded.mcpPort < 1 || loaded.mcpPort > 65535) {
                    throw new IllegalArgumentException("Invalid MCP host or port");
                }
                instance = loaded;
                return true;
            }
            return save();
        } catch (Exception e) {
            LOGGER.warn("Failed to load neurobridge.json, keeping current settings");
            return false;
        }
    }

    public static boolean save() {
        Path p = configPath();
        try {
            Files.createDirectories(p.getParent());
            Files.writeString(p, GSON.toJson(instance));
            return true;
        } catch (Exception e) {
            LOGGER.warn("Failed to save neurobridge.json");
            return false;
        }
    }
}
