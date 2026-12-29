package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;
import java.util.function.UnaryOperator;

import static com.neurobridge.mcp.CollectCheckpoint.*;

final class FlowPlan {
    record Goal(Map<String,Integer> items, Point position, int radius, boolean idle, boolean chat,
                int maxDy, boolean allowWater) {
        Goal(Map<String,Integer> items, Point position, int radius, boolean idle, boolean chat) {
            this(items,position,radius,idle,chat,Math.min(1,radius),false);
        }

        boolean arrived(Point now) {
            long x = (long) now.x() - position.x(), z = (long) now.z() - position.z();
            return Math.abs((long)now.y()-position.y()) <= maxDy && x*x + z*z <= radius*radius;
        }

        Map<String,Integer> missing(Map<String,Integer> have) {
            var need = new LinkedHashMap<String,Integer>();
            items.forEach((id, n) -> {
                int remaining = n - have.getOrDefault(id, 0);
                if (remaining > 0) need.put(id, remaining);
            });
            return need;
        }

        boolean near(Point now) {
            if (position == null) return true;
            double x = now.x() - position.x(), y = now.y() - position.y(), z = now.z() - position.z();
            return x*x + y*y + z*z <= radius*radius;
        }
    }

    record Action(String op, Goal goal, WaitPlan waitPlan, boolean walk, boolean autoIntermediate,
                  String block, int fromStep) {
        Action at(List<Point> history) {
            if (fromStep<0) return this;
            Point point = history.get(fromStep);
            return new Action(op,new Goal(goal.items(),point,goal.radius(),goal.idle(),goal.chat(),goal.maxDy(),goal.allowWater()),
                    waitPlan,walk,autoIntermediate,block,-1);
        }
    }

    static JsonArray bind(JsonArray raw, String dimension, List<CheckpointStore.Checkpoint> points) {
        var plan = raw.deepCopy();
        for (var entry : plan) {
            if (!entry.isJsonObject()) throw new IllegalArgumentException("Expected step object");
            var o = entry.getAsJsonObject();
            if (!o.has("waypoint")) continue;
            if (o.has("position")) throw new IllegalArgumentException("Choose waypoint or position");
            String name = LocalWorldMemory.field(o,"waypoint",64,true);
            var p = points.stream().filter(c -> c.name().equals(name) && c.dimension().equals(dimension))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown waypoint in this dimension: "+name));
            o.remove("waypoint");
            JsonArray xyz = new JsonArray();
            xyz.add(p.x()); xyz.add(p.y()); xyz.add(p.z());
            o.add("position",xyz);
        }
        return plan;
    }
    record Supply(Point source, Map<String,Integer> counts) {}
    record Pick(List<Step> steps, Map<String,Integer> missing) {}

    static Pick pick(Map<String,Integer> missing, List<Supply> sources) {
        var need = new LinkedHashMap<>(missing);
        List<Step> steps = new ArrayList<>();
        for (var supply : sources) {
            for (var entry : need.entrySet()) {
                int n = Math.min(entry.getValue(), supply.counts.getOrDefault(entry.getKey(), 0));
                if (n <= 0) continue;
                steps.add(new Step(entry.getKey(), n, supply.source));
                entry.setValue(entry.getValue() - n);
            }
            need.values().removeIf(n -> n == 0);
            if (need.isEmpty()) break;
        }
        // Never start a partial plan when a requirement is already known to be unsatisfied.
        return new Pick(need.isEmpty() ? List.copyOf(steps) : List.of(), need);
    }

    static int number(JsonElement e, int min, int max) {
        if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) {
            try {
                int n = e.getAsBigDecimal().intValueExact();
                if (n >= min && n <= max) return n;
            } catch (ArithmeticException | NumberFormatException ignored) {}
        }
        throw new IllegalArgumentException("Expected integer " + min + ".." + max);
    }

    static boolean flag(JsonObject o, String name) {
        if (!o.has(name)) return false;
        var v = o.get(name);
        if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException(name + " must be boolean");
        return v.getAsBoolean();
    }

    static List<Action> parse(JsonElement input, UnaryOperator<String> normalize) {
        if (input == null || !input.isJsonArray() || input.getAsJsonArray().isEmpty()
                || input.getAsJsonArray().size() > 32) throw new IllegalArgumentException("Expected 1-32 steps");
        List<Action> actions = new ArrayList<>();
        for (var step : input.getAsJsonArray()) {
            if (!step.isJsonObject()) throw new IllegalArgumentException("Expected step object");
            var o = step.getAsJsonObject();
            String op = LocalWorldMemory.field(o, "op", 16, true);
            if (op.equals("wait") && (o.has("event") || o.has("anyOf") || o.has("allOf"))) {
                var root = o.deepCopy();
                root.remove("op");
                actions.add(new Action(op,null,WaitPlan.parse(root,normalize),false,false,null,-1));
                continue;
            }
            if (ProductionPlan.OPS.contains(op)) {
                ProductionPlan.validate(op,o,normalize);
                actions.add(new Action(op,new Goal(Map.of(),null,0,false,false),null,false,false,null,-1));
                continue;
            }
            var allowed = switch (op) {
                case "script" -> Set.of("op","name","version","args","digest","items","position","radius","idle");
                case "collect" -> Set.of("op","items","walk");
                case "craft" -> Set.of("op","items","autoIntermediate");
                case "take" -> Set.of("op","scanId","items","timeout");
                case "visit" -> Set.of("op","position","block");
                case "mine_exit" -> Set.of("op","position");
                case "goto" -> Set.of("op", "position", "radius","fromStep","maxDy","allowWater");
                case "verify", "wait" -> Set.of("op", "items", "position", "radius", "idle", "chat", "fromStep");
                default -> throw new IllegalArgumentException("Unknown step " + op);
            };
            if (!allowed.containsAll(o.keySet())) throw new IllegalArgumentException("Unexpected field in " + op);
            if (op.equals("take")) {
                LocalWorldMemory.field(o, "scanId", 32, true);
                if (o.has("timeout")) number(o.get("timeout"), 1, 280);
                if (!o.has("items") || !o.get("items").isJsonObject() || o.getAsJsonObject("items").size() == 0
                        || o.getAsJsonObject("items").size() > 32) {
                    throw new IllegalArgumentException("Expected 1-32 items");
                }
                for (var e : o.getAsJsonObject("items").entrySet()) {
                    normalize.apply(e.getKey());
                    number(e.getValue(), 1, 2304);
                }
                actions.add(new Action(op, new Goal(Map.of(), null, 0, false, false), null, false, false, null, -1));
                continue;
            }
            var items = new LinkedHashMap<String,Integer>();
            if (o.has("items")) {
                if (!o.get("items").isJsonObject() || o.getAsJsonObject("items").size() < 1
                        || o.getAsJsonObject("items").size() > 32) throw new IllegalArgumentException("Expected 1-32 items");
                for (var e : o.getAsJsonObject("items").entrySet()) {
                    if (items.put(normalize.apply(e.getKey()), number(e.getValue(), 1, 2304)) != null)
                        throw new IllegalArgumentException("Duplicate item");
                }
            }
            if (op.equals("craft") && items.size() != 1) throw new IllegalArgumentException("Craft expects one target");
            Point pos = null;
            if (o.has("position")) {
                if (!o.get("position").isJsonArray() || o.getAsJsonArray("position").size() != 3)
                    throw new IllegalArgumentException("Expected [x,y,z]");
                var a = o.getAsJsonArray("position");
                pos = new Point(number(a.get(0), -30000000, 30000000), number(a.get(1), -2048, 2048),
                        number(a.get(2), -30000000, 30000000));
            }
            int ref = -1;
            if (o.has("fromStep")) {
                if (pos != null) throw new IllegalArgumentException("Choose fromStep or position");
                ref = number(o.get("fromStep"),0,actions.size()-1);
                pos = new Point(0,0,0); // replaced with the verified position at execution
            }
            String block = op.equals("visit") ? LocalWorldMemory.field(o,"block",128,true) : null;
            if (block != null && !block.contains(":")) block="minecraft:"+block;
            if (block != null && !Set.of("minecraft:chest","minecraft:barrel","minecraft:crafting_table",
                    "minecraft:furnace","minecraft:smoker","minecraft:blast_furnace").contains(block))
                throw new IllegalArgumentException("Unsupported station block");
            if (pos == null && o.has("radius")) throw new IllegalArgumentException("radius needs position");
            boolean idle = flag(o, "idle"), chat = flag(o, "chat");
            if (op.equals("script")) LibraryRuntime.bound(o);
            else if (items.isEmpty() && pos == null && !idle) throw new IllegalArgumentException("Empty goal");
            int radius = op.equals("mine_exit") ? 1 : o.has("radius") ? number(o.get("radius"), 0, 64) : 2;
            int maxDy = o.has("maxDy") ? number(o.get("maxDy"),0,8) : Math.min(radius,1);
            actions.add(new Action(op, new Goal(Collections.unmodifiableMap(items), pos,
                    radius,idle,chat,maxDy,flag(o,"allowWater")), null,
                    flag(o,"walk"),flag(o,"autoIntermediate"),block,ref));
        }
        ProductionPlan.batches(input.getAsJsonArray());
        return List.copyOf(actions);
    }
}
