package com.neurobridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.Landing;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.Set;

import static com.neurobridge.mcp.FlowPlan.number;
import static com.neurobridge.script.ScriptEngine.submitToGameThread;

/** One protected walk per worker. The caller owns the input lease and travel overrides. */
final class RouteProcedure {
    private static final Set<String> RETRY = Set.of("stalled","timeout","goal_unmet","baritone_not_started","goal_not_reached");
    private final Point home, via;
    private final int radius, maxDy, seconds;
    private final boolean swim;
    private final JsonObject out = new JsonObject();
    private long start;
    private boolean retryLanding = true;

    private RouteProcedure(Point home, Point via, int radius, int maxDy, int seconds, boolean swim) {
        this.home = home;
        this.via = via;
        this.radius = radius;
        this.maxDy = maxDy;
        this.seconds = seconds;
        this.swim = swim;
    }

    static RouteProcedure dry(Point goal,int radius,int seconds) {
        return new RouteProcedure(goal,null,radius,Math.min(1,radius),seconds,false);
    }

    static RouteProcedure forGoal(FlowPlan.Goal goal) {
        return new RouteProcedure(goal.position(),null,Math.min(8,goal.radius()),goal.maxDy(),280,goal.allowWater());
    }

    static RouteProcedure parse(JsonObject a) {
        if (a.toString().length() > 16384) throw new IllegalArgumentException("Arguments too long");
        for (String key : Set.of("allowWater","inventory"))
            if (a.has(key) && (!a.get(key).isJsonPrimitive() || !a.getAsJsonPrimitive(key).isBoolean()))
                throw new IllegalArgumentException("Expected boolean " + key);
        var via = a.has("via") && !a.get("via").isJsonNull() ? point(a.get("via")) : null;
        boolean retry = !a.has("attempts") || number(a.get("attempts"),1,2)>1;
        var route = new RouteProcedure(point(a.get("home")),retry ? via : null,
                a.has("radius") ? number(a.get("radius"),0,8) : 1,
                a.has("maxDy") ? number(a.get("maxDy"),0,8) : -1,
                a.has("seconds") ? number(a.get("seconds"),1,280) : 90,
                a.has("allowWater") && a.get("allowWater").getAsBoolean());
        route.retryLanding = retry;
        return route;
    }

    static Point point(JsonElement value) {
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size()!=3)
            throw new IllegalArgumentException("Expected [x,y,z]");
        var p = value.getAsJsonArray();
        return new Point(number(p.get(0),-30000000,30000000),number(p.get(1),-30000000,30000000),
                number(p.get(2),-30000000,30000000));
    }

    private double left() { return seconds - (System.nanoTime()-start)/1e9; }

    JsonObject run() { return run(new Navigation()); }

    JsonObject exit() { return run(new Navigation(),true); }

    JsonObject play(Navigation nav) {
        var scope = nav.enterWalk();
        if (!scope.get("ok").getAsBoolean()) return scope;
        JsonObject restored;
        try {
            run(nav);
        } finally {
            restored = nav.exitWalk(scope.get("token").getAsInt());
        }
        out.addProperty("restored", restored.get("restored").getAsBoolean());
        if (!restored.get("restored").getAsBoolean()) {
            out.addProperty("ok", false);
            out.addProperty("reason", "settings_changed");
            out.add("restore", restored);
        }
        return out;
    }

    JsonObject run(Navigation nav) { return run(nav,false); }

    JsonObject run(Navigation nav, boolean excavate) {
        start = System.nanoTime();
        String reason = walk(nav,home,radius,excavate ? 90 : 45,excavate);
        if (reason != null) {
            out.addProperty("routeStop",reason);
            out.add("constraints",nav.settings());

            if (via != null && RETRY.contains(reason)) {
                out.addProperty("detour",true);
                reason = walk(nav,via,1,15,false);
                if (reason == null) reason = walk(nav,home,radius,45,false);
            }
        }
        var end = inspect(nav,home,radius,false);
        boolean reached = end.get("ok").getAsBoolean(), idle = nav.idle();
        if (reason == null && !reached) reason = end.get("reason").getAsString();
        if (needsSnapshot(reason)) {
            out.add("nearby", nav.diagnostics());
            if (end.has("targetColumn")) out.add("targetColumn",end.get("targetColumn"));
        } else out.remove("lastPath");
        out.addProperty("reached",reached);
        out.addProperty("idle",idle);
        out.addProperty("ok",reason == null && idle);
        out.addProperty("reason",reason != null ? reason : idle ? "verified" : "navigation_busy");
        out.addProperty("elapsedMs",(System.nanoTime()-start)/1_000_000);
        return out;
    }

    private static boolean needsSnapshot(String reason) {
        return reason != null && (RETRY.contains(reason) || "baritone_warning".equals(reason)
                || "navigation_failed".equals(reason) || "no_safe_landing".equals(reason));
    }

    private JsonObject inspect(Navigation nav, Point t, int r, boolean search) {
        var v = nav.inspect(t,r,maxDy < 0 ? Math.min(1,r) : maxDy,swim,search);
        out.add("pos",v.get("pos"));
        if (v.has("footing")) out.add("footing",v.get("footing"));
        else out.remove("footing");
        return v;
    }

    private boolean shortLanding(JsonObject before, JsonObject after, Point target, int r) {
        if (after.has("footing") || !"goal_unmet".equals(field(after,"reason"))) return false;
        var pos = after.getAsJsonObject("pos");
        var from = before.getAsJsonObject("pos");
        int x = (int)Math.floor(pos.get("x").getAsDouble()) - target.x();
        int y = (int)Math.floor(pos.get("y").getAsDouble());
        int z = (int)Math.floor(pos.get("z").getAsDouble()) - target.z();
        int dy = maxDy < 0 ? Math.min(1,r) : maxDy;
        return Math.floor(from.get("y").getAsDouble()) > y && Math.abs(y-target.y()) <= dy
                && (long)x*x+(long)z*z <= (r+1)*(r+1);
    }

    private String walk(Navigation nav, Point t, int r, double cap, boolean excavate) {
        out.remove("lastPath");
        var settings = nav.settings();
        if (!protectedSettings(settings)) return "unsafe_navigation_settings";
        if (!nav.idle()) return "navigation_busy";
        if (left() <= 0) return "timeout";
        if (nav.screen()) return "screen_open";
        var before = inspect(nav,t,r,true);
        if (before.get("ok").getAsBoolean()) return null;
        boolean unloaded = before.has("unloaded") && before.get("unloaded").getAsBoolean();
        if (excavate && !before.has("target") && unloaded) return "exit_unloaded";
        if (!before.has("target") && !unloaded) {
            String reason = field(before,"reason");
            // A wider search is advisory only. Never change the caller's acceptance bounds.
            if ("no_safe_landing".equals(reason) && !swim && (r < 3 || maxDy == 0)) {
                var hint = nav.inspect(t,Math.max(3,r),Math.max(1,maxDy),false,true);
                if (hint.has("target")) out.add("suggestedLanding",hint.get("target"));
                else if (hint.get("ok").getAsBoolean()) {
                    // inspect returns early when already standing in the wider area.
                    var cell = new JsonArray();
                    var pos = hint.getAsJsonObject("pos");
                    for (String axis : new String[]{"x","y","z"})
                        cell.add((int)Math.floor(pos.get(axis).getAsDouble()));
                    out.add("suggestedLanding",cell);
                }
            }
            return reason;
        }
        Point dest = before.has("target") ? point(before.get("target")) : t;
        if (left() < .5) return "timeout";
        if (!dest.equals(t)) out.add("alternative",before.get("target"));
        // Flow owns protectTravel for this step only. Never enable edits for the home leg.
        if (excavate && !nav.enableExcavation()) return "settings_changed";
        String denied = nav.begin(dest,unloaded ? r : 0,t,unloaded || swim ? 0 : r,
                maxDy<0 ? Math.min(1,r) : maxDy);
        if (denied != null) return denied;
        JsonObject result;
        nav.trace = new JsonObject();
        try {
            result = nav.await(Math.min(cap,left()));
        } finally {
            if (!nav.idle()) nav.stopOwned();
        }
        if (!nav.idle()) return "navigation_busy";
        var after = inspect(nav,t,r,false);
        if (after.get("ok").getAsBoolean()) return null;
        if (retryLanding && !excavate && !swim && !unloaded && t.equals(home) && left()>1
                && (result.get("ok").getAsBoolean() || "goal_not_reached".equals(field(result,"reason")))
                && shortLanding(before,after,t,r)) {
            retryLanding = false;
            out.add("landingRetry",after.get("pos"));
            return walk(nav,t,r,6,false);
        }
        if (unloaded && left()>1 && !out.has("retargeted")
                && (after.has("footing") || "height_mismatch".equals(field(after,"reason")))) {
            out.addProperty("retargeted",true);
            return walk(nav,t,r,Math.min(cap,left()),excavate);
        }
        if (nav.trace.has("lastPath")) out.add("lastPath",nav.trace.get("lastPath"));
        String detail = field(result,"detail");
        if (!detail.isEmpty()) out.addProperty("routeDetail",detail.substring(0,Math.min(160,detail.length())));
        if (result.get("ok").getAsBoolean()) return field(after,"reason");
        return result.has("reason") ? field(result,"reason") : "navigation_failed";
    }

    static boolean protectedSettings(JsonObject settings) {
        return "false".equals(field(settings,"allowBreak")) && "false".equals(field(settings,"allowPlace"))
                && "[]".equals(field(settings,"allowBreakAnyway"));
    }

    private static String field(JsonObject v, String key) {
        return v.has(key) ? v.get(key).getAsString() : "";
    }

    /** Low-level MCP tool. Unlike play route it can intentionally leave a goal running. */
    static JsonObject direct(int x, int y, int z, int radius, double timeout, double stall, boolean keepRunning) {
        var result = new JsonObject();
        boolean available = BaritoneBridge.isAnyAvailable();
        if (!available || !BaritoneBridge.gotoNearInternal(x,y,z,radius)) {
            result.addProperty("ok",false);
            result.addProperty("reason",available ? "baritone_not_started" : "baritone_unavailable");
            result.addProperty("detail",available ? "pathing did not start" : "Baritone is not installed");
            result.addProperty("elapsedMs",0);
        } else if (keepRunning) {
            result.addProperty("ok",true);
            result.addProperty("reason","started");
            result.addProperty("stopped",false);
        } else {
            result = BaritoneBridge.waitUntil(new Object[]{timeout,stall,true});
            if (!result.get("ok").getAsBoolean()) {
                BaritoneBridge.cancelOwned(new Object[0]);
                result.addProperty("stopped",BaritoneBridge.idle());
            } else {
                result.addProperty("idle", BaritoneBridge.idle());
            }
            var end = submitToGameThread(() -> {
                var player = Minecraft.getInstance().player;
                if (player == null) return null;
                var obj = new JsonObject();
                var p = new JsonObject();
                p.addProperty("x", com.neurobridge.api.StatusNumbers.oneDecimal(player.getX()));
                p.addProperty("y", com.neurobridge.api.StatusNumbers.oneDecimal(player.getY()));
                p.addProperty("z", com.neurobridge.api.StatusNumbers.oneDecimal(player.getZ()));
                obj.add("pos", p);
                int dx = player.getBlockX() - x, dy = Math.abs(player.getBlockY() - y), dz = player.getBlockZ() - z;
                obj.addProperty("reached", dy <= Math.max(1, radius) && dx * dx + dz * dz <= radius * radius);
                return obj;
            });
            if (end != null) {
                result.add("pos", end.get("pos"));
                result.addProperty("reached", end.get("reached").getAsBoolean());
            }
        }
        if (needsSnapshot(field(result,"reason"))) result.add("nearby", BaritoneBridge.pathReport());
        return result;
    }

    static class Navigation {
        private JsonObject trace;
        JsonObject enterWalk() { return BaritoneBridge.enterScopedSettings(new Object[]{"protected_walk"}); }
        JsonObject exitWalk(int token) { return BaritoneBridge.exitScopedSettings(new Object[]{token}); }
        JsonObject diagnostics() { return BaritoneBridge.pathReport(); }
        JsonObject settings() { return BaritoneBridge.settings(new Object[]{"allowBreak","allowPlace","allowBreakAnyway"}); }
        boolean idle() { return BaritoneBridge.idleForFlow(); }
        boolean screen() { return GuiApi.isOpen(); }
        JsonObject inspect(Point p, int r, int dy, boolean swim, boolean search) {
            return submitToGameThread(() -> Landing.inspect(Minecraft.getInstance().player,
                    new BlockPos(p.x(),p.y(),p.z()),r,dy,swim,search));
        }
        boolean enableExcavation() { return BaritoneBridge.enableMineExit(); }
        String begin(Point dest, int r,Point center,int choices,int dy) {
            return submitToGameThread(() -> {
                var mc = Minecraft.getInstance();
                var player = mc.player;
                if (player == null) return "no_world";
                if (mc.screen != null) return "screen_open";
                if (!idle()) return "navigation_busy";
                String handProblem = com.neurobridge.api.HandSafety.prepareForRoute(player);
                if (handProblem != null) return handProblem;
                if (choices>0) {
                    var goal=new BlockPos(center.x(),center.y(),center.z());
                    var cells=Landing.alternatives(player,goal,choices,dy);
                    if (cells.isEmpty()) return "no_safe_landing";
                    if (BaritoneBridge.gotoAnyDry(goal,cells)) return null;
                }
                return BaritoneBridge.gotoNearInternal(dest.x(),dest.y(),dest.z(),r) ? null : "navigation_not_started";
            });
        }
        JsonObject await(double timeout) { return BaritoneBridge.waitWithTrace(new Object[]{timeout,6,true},trace); }
        void stopOwned() {
            BaritoneBridge.cancelOwned(new Object[0]);
            ScriptEngine.waitTicks(3);
        }
    }
}
