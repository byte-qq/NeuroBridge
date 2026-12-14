package com.neurobridge.api;

import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;

/** Copy world data on the client thread before handing it to a script worker. */
public final class GameQueries {
    private GameQueries() {}

    public record Position(double x, double y, double z) {}

    private static net.minecraft.client.player.LocalPlayer requirePlayer() {
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) throw new ApiFailure("no_world", "No world loaded");
        return mc.player;
    }

    public record Effect(String id, int amplifier, int duration) {}

    public static Position vector(boolean eye) {
        return ScriptEngine.submitToGameThread(() -> {
            var player = requirePlayer();
            var point = eye ? player.getEyePosition() : player.getDeltaMovement();
            return new Position(point.x, point.y, point.z);
        });
    }

    public static java.util.List<Effect> effects() {
        return ScriptEngine.submitToGameThread(() -> requirePlayer().getActiveEffects().stream()
                .map(e -> new Effect(net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT
                        .getKey(e.getEffect()).toString(), e.getAmplifier(), e.getDuration())).toList());
    }

    public static double getYaw() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().getYRot());
    }

    public static double getPitch() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().getXRot());
    }

    public static double getX() {
        return ScriptEngine.submitToGameThread(() -> requirePlayer().getX());
    }

    public static double getY() {
        return ScriptEngine.submitToGameThread(() -> requirePlayer().getY());
    }

    public static double getZ() {
        return ScriptEngine.submitToGameThread(() -> requirePlayer().getZ());
    }

    public static boolean isOnGround() {
        return ScriptEngine.submitToGameThread(() -> requirePlayer().onGround());
    }

    public static boolean isInWater() {
        return ScriptEngine.submitToGameThread(() -> requirePlayer().isInWater());
    }

    public static boolean isSneaking() {
        return ScriptEngine.submitToGameThread(() -> requirePlayer().isShiftKeyDown());
    }

    public static boolean isSprinting() {
        return ScriptEngine.submitToGameThread(() -> requirePlayer().isSprinting());
    }

    public static boolean isSleeping() {
        return ScriptEngine.submitToGameThread(() -> requirePlayer().isSleeping());
    }

    public static double getHealth() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().getHealth());
    }

    public static double getMaxHealth() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().getMaxHealth());
    }

    public static double getHunger() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().getFoodData().getFoodLevel());
    }

    public static double getSaturation() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().getFoodData().getSaturationLevel());
    }

    public static double getArmor() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().getArmorValue());
    }

    public static double getXpLevel() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().experienceLevel);
    }

    public static double getAttackCooldown() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().getAttackStrengthScale(0.0F));
    }

    public static double getReachDistance() {
        return ScriptEngine.submitToGameThread(() -> (double) requirePlayer().getBlockReach());
    }

    public static double distance(double x, double y, double z, boolean eye) {
        return ScriptEngine.submitToGameThread(() -> {
            var player = requirePlayer();
            var point = eye ? player.getEyePosition() : player.position();
            return point.distanceTo(new net.minecraft.world.phys.Vec3(x, y, z));
        });
    }

    public static Position position() {
        return ScriptEngine.submitToGameThread(() -> {
            var point = requirePlayer().position();
            return new Position(point.x, point.y, point.z);
        });
    }

    public static int selectedSlot() {
        return ScriptEngine.submitToGameThread(() -> {
            var player = Minecraft.getInstance().player;
            if (player == null) throw new ApiFailure("no_world", "No player or world loaded");
            return player.getInventory().selected;
        });
    }
}
