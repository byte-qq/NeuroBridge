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
    public boolean allowBreak = true;
    public boolean allowPlace = true;
    public boolean quietChat = false;
    public boolean aiEnabled = false;
    public String aiEndpoint = "";
    public String aiModel = "";
    public String aiReasoningEffort = "";
    public String aiApiKey = "";
    public boolean aiAllowNoApiKey = false;
    public boolean aiVision = false;
    public int aiTimeoutSec = 30;
    public int aiMaxTokens = 1024;
    public int aiMaxCallsPerScript = 3;

    public static NeuroConfig get() {
        return instance;
    }

    private static Path configPath() {
        return Minecraft.getInstance().gameDirectory.toPath().resolve("config").resolve("neurobridge.json");
    }

    public static void load() {
        Path p = configPath();
        try {
            if (Files.exists(p)) {
                NeuroConfig loaded = GSON.fromJson(Files.readString(p), NeuroConfig.class);
                if (loaded != null) {
                    instance = loaded;
                    return;
                }
            }
            save();
        } catch (Exception e) {
            LOGGER.warn("Failed to load neurobridge.json, using defaults");
        }
    }

    public static void save() {
        Path p = configPath();
        try {
            Files.createDirectories(p.getParent());
            Files.writeString(p, GSON.toJson(instance));
        } catch (Exception e) {
            LOGGER.warn("Failed to save neurobridge.json");
        }
    }
}
