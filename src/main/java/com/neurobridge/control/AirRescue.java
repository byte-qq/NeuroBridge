package com.neurobridge.control;

import com.google.gson.JsonObject;
import com.neurobridge.combat.AutoHunt;
import com.neurobridge.mcp.FlowGuard;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.HashSet;

/** Private-world emergency movement. Runs before damage handling, even between MCP calls. */
public final class AirRescue {
    private AirRescue() {}
    private static BreathState state = new BreathState();
    private static LocalPlayer owner;
    private static Vec3 waypoint;
    private static volatile boolean busy;
    public static boolean active() { return busy; }

    public static void reset() {
        owner = null;
        state = new BreathState();
        waypoint = null;
        busy = false;
    }

    public static void manual() {
        state.manual();
        busy = false;
        waypoint = null;
    }

    public static void tick() {
        var mc = Minecraft.getInstance();
        var p = mc.player;
        if (owner != p) reset();
        if (p == null || !p.isAlive() || p.isSpectator() || mc.getSingleplayerServer() == null
                || mc.getSingleplayerServer().isPublished()) {
            if (owner != null) reset();
            return;
        }
        owner = p;
        if (mc.isPaused()) return;
        var keys = mc.options;
        if (keys.keyUp.isDown() || keys.keyDown.isDown() || keys.keyLeft.isDown()
                || keys.keyRight.isDown() || keys.keyJump.isDown() || keys.keyShift.isDown()) {
            // Baritone and injected bindings can be held by the agent. Physical input
            // also arrives through the Forge key/mouse listeners.
            if (!ScriptEngine.get().isRunning() && !busy && !com.neurobridge.script.BaritoneBridge.isActiveInternal())
                manual();
        }
        boolean submerged = p.isEyeInFluid(FluidTags.WATER);
        state.tick(submerged, p.getAirSupply(), p.getMaxAirSupply());
        boolean starting = state.active && !busy;
        busy = state.active;
        if (!busy) { waypoint = null; return; }
        if (starting) {
            FlowGuard.emergency();
            ScriptEngine.get().abortForAir();
            AutoHunt.stop();
            FishingAction.get().cancel();
            PlayerController.get().stopAll();
        }
        if (mc.screen instanceof AbstractContainerScreen<?>) p.closeContainer();
        waypoint = null;
        if (submerged && !clearAbove(p, p.getBoundingBox())) {
            waypoint = escapeStep(p);
            state.reason = waypoint == null ? "overhead_blocked" : "bypass_ceiling";
        } else state.reason = submerged ? "surfacing" : "checking_air";
    }

    private static boolean clearAbove(LocalPlayer p, AABB box) {
        return p.level().noCollision(p, box.expandTowards(0, .8, 0));
    }

    /** Breadth-first first step under a low ceiling. Never mine or steer through solids. */
    private static Vec3 escapeStep(LocalPlayer p) {
        record Step(BlockPos pos, Vec3 first) {}
        var queue = new ArrayDeque<Step>();
        var seen = new HashSet<BlockPos>();
        var root = p.blockPosition();
        queue.add(new Step(root,null));
        seen.add(root);
        while (!queue.isEmpty()) {
            var step = queue.removeFirst();
            for (var dir : Direction.Plane.HORIZONTAL) {
                var cell = step.pos.relative(dir);
                if (root.distManhattan(cell) > 5 || !seen.add(cell) || !p.level().hasChunkAt(cell)) continue;
                Vec3 target = new Vec3(cell.getX()+.5, p.getY(), cell.getZ()+.5);
                var box = p.getBoundingBox().move(target.subtract(p.position()));
                if (!p.level().noCollision(p, box) || p.level().getFluidState(cell).is(FluidTags.LAVA)) continue;
                var first = step.first == null ? target : step.first;
                if (clearAbove(p, box)) return first;
                queue.addLast(new Step(cell, first));
            }
        }
        return null;
    }

    /** Post-keyboard event. The normal input sampler replaces these values on the next tick. */
    public static void steer(LocalPlayer p, Input input) {
        if (!busy || owner != p) return;
        input.jumping = true;
        input.shiftKeyDown = false;
        input.forwardImpulse = input.leftImpulse = 0;
        if (waypoint != null) {
            var dir = waypoint.subtract(p.position()).normalize();
            double yaw = Math.toRadians(p.getYRot());
            input.forwardImpulse = (float)(dir.z * Math.cos(yaw) - dir.x * Math.sin(yaw));
            input.leftImpulse = (float)(dir.x * Math.cos(yaw) + dir.z * Math.sin(yaw));
        }
    }

    public static JsonObject sample(LocalPlayer p) {
        var o = new JsonObject();
        o.addProperty("air",p.getAirSupply());
        o.addProperty("submerged",p.isEyeInFluid(FluidTags.WATER));
        o.addProperty("rescuing",busy);
        o.addProperty("rescue",state.reason);
        return o;
    }
}
