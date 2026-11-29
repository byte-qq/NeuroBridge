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
    /** "auto" fights, "advisory" only reports threats, "off" does nothing. */
    public String combatMode = "auto";
    /** A mob is fought only within this distance, which keeps the guard from chasing. */
    public double combatEngageRadius = 3.2;
    /** Creepers are not worth melee: back away inside this radius. */
    public double combatCreeperRadius = 4.5;
    /** At or below this health the guard backs off instead of fighting. */
    public double combatFleeHealth = 8.0;
    /** Below this health the guard eats while no threat is close. */
    public double combatEatHealth = 14.0;
    /** Raise a shield while a threat is close but a swing is not ready. */
    public boolean combatUseShield = true;
    /** Side-step arrows, tridents and fireballs. */
    public boolean combatDodgeProjectiles = true;
    /** Shooters inside this radius are walked towards instead of traded with at range. */
    public double combatApproachRadius = 12.0;
    /** At or below this health a crowd means retreat. */
    public double combatOutnumberedHealth = 16.0;
    /** Hard cap on one engagement; after this the guard stands down. */
    public int combatMaxSeconds = 10;
    /**
     * Drop the guard still walks into while fleeing or closing on a shooter. Baritone is paused
     * during a fight, so its pathfinder cannot keep the player off a cliff; this is the guard's
     * own limit, and it matches vanilla's three-block fall-damage threshold.
     */
    public double combatSafeFall = 3.0;
    /**
     * The deepest fall the guard will still take when nothing safe is in reach - it is running from
     * a creeper, not choosing a route. Capped further by half the player's remaining health, so a
     * low-health player never jumps off a cliff to escape a mob.
     */
    public double combatMaxFall = 10.0;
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
