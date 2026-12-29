package com.neurobridge.mcp;

import com.google.gson.*;
import java.util.*;
import java.util.function.UnaryOperator;
import static com.neurobridge.mcp.FlowPlan.number;

/** Validate before acquiring any station or starting a mine. */
final class ProductionPlan {
    static final Set<String> OPS = Set.of("gather","travel","smelt","store");

    static String gatherId(JsonObject step, String key) {
        String raw = id(step,key);
        if (!raw.matches("(?:[a-z0-9_.-]+:)?[a-z0-9_./-]+") || raw.equals("air") || raw.equals("minecraft:air"))
            throw new IllegalArgumentException("Invalid "+key);
        return com.neurobridge.api.BlockIds.normalize(raw);
    }

    static List<String> sources(JsonObject step) {
        return step.has("block") ? List.of(gatherId(step,"block"))
                : com.neurobridge.api.GatherPreScan.sources(gatherId(step,"item"));
    }

    static int itemTarget(JsonObject step, int before) {
        return step.has("gain") ? before + step.get("gain").getAsInt() : step.get("until").getAsInt();
    }

    static JsonObject args(JsonObject step) {
        var a = step.deepCopy();
        a.remove("op");
        return a;
    }

    static Map<String,Integer> counts(JsonObject o, String key, UnaryOperator<String> normalize) {
        if (!o.has(key) || !o.get(key).isJsonObject()) throw new IllegalArgumentException("Expected "+key);
        var map = new LinkedHashMap<String,Integer>();
        for (var e : o.getAsJsonObject(key).entrySet())
            if (map.put(normalize.apply(e.getKey()),number(e.getValue(),1,2304)) != null)
                throw new IllegalArgumentException("Duplicate item");
        if (map.isEmpty() || map.size()>32) throw new IllegalArgumentException("Expected 1-32 items");
        return map;
    }

    static String id(JsonObject o, String key) {
        return LocalWorldMemory.field(o,key,128,true);
    }

    static void validate(String op, JsonObject o, UnaryOperator<String> normalize) {
        var keys = switch (op) {
            case "gather" -> Set.of("op","item","count","gain","until","block","seconds","minY","maxRadius");
            case "smelt" -> Set.of("op","station","input","count","fuel","phase","batch","supply");
            case "store" -> Set.of("op","station","items","keep");
            case "travel" -> { TravelProcedure.parse(args(o)); yield o.keySet(); }
            default -> throw new IllegalArgumentException("Unknown production operation");
        };
        if (!keys.containsAll(o.keySet())) throw new IllegalArgumentException("Unknown option for "+op);
        if (op.equals("gather")) {
            if (o.has("count")) {
                if (!o.has("block") || o.has("item") || o.has("gain") || o.has("until"))
                    throw new IllegalArgumentException("Use block and count alone");
                number(o.get("count"),1,2304);
            } else {
                normalize.apply(gatherId(o,"item"));
                if (o.has("gain")==o.has("until")) throw new IllegalArgumentException("Choose gain or until");
                number(o.get(o.has("gain")?"gain":"until"),1,2304);
            }
            if (o.has("seconds")) number(o.get("seconds"),1,280);
            if (o.has("minY")) number(o.get("minY"),-64,319);
            if (o.has("maxRadius")) number(o.get("maxRadius"),1,GatherBounds.MAX_ALLOWED_RADIUS);
            if (o.has("block")) gatherId(o,"block");
        }
        if (op.equals("store") || op.equals("smelt")) RouteProcedure.point(o.get("station"));
        if (op.equals("store")) {
            var items=counts(o,"items",normalize);
            if (o.has("keep") && !items.keySet().containsAll(counts(o,"keep",normalize).keySet()))
                throw new IllegalArgumentException("Reserve must refer to a stored item");
        }
        if (op.equals("smelt")) {
            String input = normalize.apply(id(o,"input"));
            String fuel = normalize.apply(id(o,"fuel"));
            if (o.has("supply")) {
                if (input.equals(fuel)) throw new IllegalArgumentException("Supply requires separate input and fuel");
                if (!o.get("supply").isJsonObject()) throw new IllegalArgumentException("Expected supply object");
                var supply=o.getAsJsonObject("supply");
                if (!Set.of("walk","reserve").containsAll(supply.keySet()))
                    throw new IllegalArgumentException("Unknown supply field");
                FlowPlan.flag(supply,"walk");
                if (supply.has("reserve")) {
                    var reserve = counts(supply,"reserve",normalize);
                    if (!Set.of(input,fuel).containsAll(reserve.keySet()))
                        throw new IllegalArgumentException("Reserve must refer to input or fuel");
                    if (reserve.values().stream().anyMatch(n -> n>2240))
                        throw new IllegalArgumentException("Leave room for a stack in the supply target");
                }
            }
            number(o.get("count"),1,64);
            if (o.has("phase") || o.has("batch")) {
                if (!Set.of("load","take").contains(id(o,"phase")) || !id(o,"batch").matches("[a-zA-Z0-9_-]{1,32}"))
                    throw new IllegalArgumentException("Expected phase load/take and batch name");
            }
        }
    }

    static void batches(JsonArray plan) {
        var pending=new HashMap<String,JsonObject>();
        var seen=new HashSet<String>();
        for (var element : plan) {
            var step=element.getAsJsonObject();
            if (!new JsonPrimitive("smelt").equals(step.get("op")) || !step.has("phase")) continue;
            var spec=step.deepCopy();
            String batch=id(step,"batch");
            if (spec.remove("phase").getAsString().equals("load")) {
                if (!seen.add(batch)) throw new IllegalArgumentException("Duplicate batch");
                pending.put(batch,spec);
            } else if (!spec.equals(pending.remove(batch))) throw new IllegalArgumentException("Missing matching load");
        }
        if (!pending.isEmpty()) throw new IllegalArgumentException("Missing batch take");
    }
}
