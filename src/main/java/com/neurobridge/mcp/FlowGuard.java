package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
import com.neurobridge.combat.CombatGuard;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Only an executing flow owns input. Standalone waits are read-only. */
public final class FlowGuard implements AutoCloseable {
    private static volatile FlowGuard active;
    private static volatile long inputEpoch;
    final UUID id;
    final Thread owner = Thread.currentThread();
    final long deadline;
    final long input = inputEpoch;
    final String cursor = ChatInbox.get().cursorId();
    final AtomicReference<String> reason = new AtomicReference<>();
    final ClientLevel level;
    final LocalPlayer player;
    private float health;
    private final long damageAtStart = damageEpoch;
    private static volatile long damageEpoch;
    private static float lastHealth;
    private static java.lang.ref.WeakReference<LocalPlayer> observed = new java.lang.ref.WeakReference<>(null);

    FlowGuard(UUID id, int seconds) {
        this.id = id;
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        var mc = Minecraft.getInstance();
        record Start(ClientLevel level, LocalPlayer player, float health) {}
        var start = ScriptEngine.submitToGameThread(() -> {
            if (mc.level == null || mc.player == null) throw new ApiFailure("no_world", "No player");
            return new Start(mc.level, mc.player, mc.player.getHealth());
        });
        level = start.level();
        player = start.player();
        health = start.health();
    }

    void register() { active = this; }
    public void close() { if (active == this) active = null; }

    public static void manualInput() {
        com.neurobridge.control.AirRescue.manual();
        inputEpoch++;
        var guard = active;
        if (guard != null) guard.stop("manual_input");
    }

    public static long inputEpoch() {
        return inputEpoch;
    }

    public static long damageEpoch() {
        return damageEpoch;
    }

    public static boolean owns(Thread caller) {
        var guard = active;
        return guard != null && guard.owner == caller;
    }

    public static void playerChanged() {
        var guard = active;
        if (guard != null) guard.stop("world_changed");
    }

    public static void emergency() {
        var guard = active;
        if (guard != null) guard.stop("low_air");
    }

    public static void tick() {
        var current = Minecraft.getInstance().player;
        if (observed.get() != current) observed = new java.lang.ref.WeakReference<>(current);
        else if (current != null && current.getHealth() < lastHealth) damageEpoch++;
        if (current != null) lastHealth = current.getHealth();
        var guard = active;
        if (guard != null) guard.observe();
    }

    static boolean cancel(UUID id) {
        var guard = active;
        if (guard == null || !guard.id.equals(id)) return false;
        guard.stop("cancelled");
        return true;
    }

    private void stop(String why) {
        reason.compareAndSet(null, why);
        if (this == active) ScriptEngine.get().abortOwnedBy(owner, reason.get());
    }

    /** Common identity and input boundary. Each caller retains its own safety policy. */
    public static String sessionProblem(ClientLevel level, LocalPlayer player, long input) {
        var mc = Minecraft.getInstance();
        if (mc.level != level || mc.player != player || player == null || level == null) return "world_changed";
        if (!player.isAlive()) return "death";
        return inputEpoch != input ? "manual_input" : null;
    }

    private void observe() {
        var mc = Minecraft.getInstance();
        String problem = sessionProblem(level, player, input);
        if (problem != null) stop(problem);
        else if (com.neurobridge.control.AirRescue.active()) stop("low_air");
        else if (damageEpoch != damageAtStart || player.getHealth() < health) stop("damage");
        else if (System.nanoTime() >= deadline) stop("timeout");
        else if (this == active && (mc.getSingleplayerServer() == null || mc.getSingleplayerServer().isPublished()))
            stop("world_changed");
        else if (this == active && CombatGuard.get().blocksActions()) stop("combat");
        health = player.getHealth();
        if (reason.get() != null && this == active) ScriptEngine.get().abortOwnedBy(owner, reason.get());
    }

    <T> T read(java.util.function.Supplier<T> sample) {
        T value = ScriptEngine.submitToGameThread(() -> {
            observe();
            return reason.get() == null ? sample.get() : null;
        });
        if (reason.get() != null) throw new ApiFailure(reason.get(), "Flow interrupted");
        return value;
    }

    void check() { read(() -> null); }
}
