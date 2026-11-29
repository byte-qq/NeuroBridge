package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.Map;

/** Shapes an owned snapshot for display over MCP. */
final class SnapshotPayload {
    private SnapshotPayload() {}

    static JsonObject world(JsonObject snapshot) {
        roundPlayer(snapshot);
        // lightLevel already folds in sky and block light; the raw layers were diagnostics.
        snapshot.remove("skyLight");
        snapshot.remove("blockLight");
        snapshot.remove("skyDarkening");
        snapshot.add("passive", groupPassive(snapshot.getAsJsonArray("passive")));
        capHostiles(snapshot, 5);
        shortenIds(snapshot.getAsJsonArray("inventory"));
        omitEmptyArrays(snapshot, "hostile", "passive", "blocks", "inventory");
        return snapshot;
    }

    static JsonObject agent(JsonObject snapshot, JsonObject combat) {
        roundPlayer(snapshot);
        capHostiles(snapshot, 3);
        JsonObject out = new JsonObject();
        for (String key : new String[]{"pos", "hp", "hunger", "timeOfDay", "phase", "lightLevel", "hostile", "more"}) {
            if (snapshot.has(key)) out.add(key, snapshot.get(key));
        }
        JsonArray items = snapshot.getAsJsonArray("inventory");
        JsonObject inventory = new JsonObject();
        inventory.addProperty("types", items.size());
        int count = 0;
        for (var item : items) count += item.getAsJsonObject().get("count").getAsInt();
        inventory.addProperty("count", count);
        out.add("inventory", inventory);
        out.add("combat", combat);
        omitEmptyArrays(out, "hostile");
        return out;
    }

    private static void roundPlayer(JsonObject snapshot) {
        JsonObject pos = snapshot.getAsJsonObject("pos");
        for (String axis : new String[]{"x", "y", "z"}) {
            pos.addProperty(axis, StatusNumbers.oneDecimal(pos.get(axis).getAsDouble()));
        }
        snapshot.addProperty("hp", StatusNumbers.oneDecimal(snapshot.get("hp").getAsDouble()));
    }

    private static void capHostiles(JsonObject snapshot, int limit) {
        JsonArray mobs = snapshot.getAsJsonArray("hostile");
        JsonArray nearest = new JsonArray();
        for (int i = 0; i < Math.min(limit, mobs.size()); i++) {
            JsonObject mob = mobs.get(i).getAsJsonObject();
            mob.addProperty("distance", StatusNumbers.oneDecimal(mob.get("distance").getAsDouble()));
            nearest.add(mob);
        }
        shortenIds(nearest);
        snapshot.add("hostile", nearest);
        if (mobs.size() > limit) snapshot.addProperty("more", mobs.size() - limit);
    }

    private static JsonArray groupPassive(JsonArray mobs) {
        Map<String, JsonObject> groups = new LinkedHashMap<>();
        for (var item : mobs) {
            JsonObject mob = item.getAsJsonObject();
            String id = mob.get("id").getAsString();
            double distance = mob.get("distance").getAsDouble();
            JsonObject group = groups.get(id);
            if (group == null) {
                group = new JsonObject();
                group.addProperty("id", id);
                group.addProperty("count", 1);
                group.addProperty("nearest", distance);
                groups.put(id, group);
            } else {
                group.addProperty("count", group.get("count").getAsInt() + 1);
                group.addProperty("nearest", Math.min(distance, group.get("nearest").getAsDouble()));
            }
        }
        JsonArray out = new JsonArray();
        for (JsonObject group : groups.values()) {
            group.addProperty("nearest", StatusNumbers.oneDecimal(group.get("nearest").getAsDouble()));
            out.add(group);
        }
        shortenIds(out);
        return out;
    }

    private static void shortenIds(JsonArray entries) {
        for (var item : entries) {
            JsonObject entry = item.getAsJsonObject();
            String id = entry.get("id").getAsString();
            if (id.startsWith("minecraft:")) entry.addProperty("id", id.substring("minecraft:".length()));
        }
    }

    private static void omitEmptyArrays(JsonObject snapshot, String... keys) {
        for (String key : keys) {
            if (snapshot.getAsJsonArray(key).isEmpty()) snapshot.remove(key);
        }
    }
}
