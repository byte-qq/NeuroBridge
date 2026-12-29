package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Shapes an owned snapshot for display over MCP. */
public final class SnapshotPayload {
    public static final int AGENT_HOSTILE_LIMIT = 3;
    public static final Set<String> AGENT_WORLD_FIELDS = Set.of(
            "pos", "hp", "hunger", "biome", "timeOfDay", "phase", "lightLevel", "hostile", "more", "inventory", "combat");

    public record HostileEntry(String id, double distance) {}
    public record HostileSummary(List<HostileEntry> nearest, int totalCount) {}
    public record InventorySummary(int types, int count) {}

    public interface AgentStatusSource {
        JsonObject pos();
        double hp();
        int hunger();
        String biome();
        long dayTime();
        int lightLevel();
        HostileSummary hostiles(int limit);
        int hostileCount();
        InventorySummary inventory();
    }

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
        capHostiles(snapshot, AGENT_HOSTILE_LIMIT);
        JsonObject out = new JsonObject();
        for (String key : new String[]{"pos", "hp", "hunger", "biome","timeOfDay", "phase", "lightLevel", "hostile", "more"}) {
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

    public static JsonObject agent(Set<String> requestedFields, AgentStatusSource source,
                                   Supplier<JsonObject> combat, Supplier<JsonObject> chat) {
        Set<String> fields = requestedFields == null ? AGENT_WORLD_FIELDS : requestedFields;
        JsonObject out = new JsonObject();
        if (fields.contains("pos")) {
            JsonObject rawPos = source.pos();
            JsonObject pos = new JsonObject();
            for (String axis : new String[]{"x", "y", "z"}) {
                pos.addProperty(axis, StatusNumbers.oneDecimal(rawPos.get(axis).getAsDouble()));
            }
            out.add("pos", pos);
        }
        if (fields.contains("hp")) out.addProperty("hp", StatusNumbers.oneDecimal(source.hp()));
        if (fields.contains("hunger")) out.addProperty("hunger", source.hunger());
        if (fields.contains("biome")) {
            String biome = source.biome();
            if (biome != null) out.addProperty("biome", biome);
        }
        boolean needTime = fields.contains("timeOfDay");
        boolean needPhase = fields.contains("phase");
        if (needTime || needPhase) {
            long dayTime = source.dayTime();
            if (needTime) out.addProperty("timeOfDay", DayCycle.timeOfDay(dayTime));
            if (needPhase) out.addProperty("phase", DayCycle.phase(dayTime));
        }
        if (fields.contains("lightLevel")) out.addProperty("lightLevel", source.lightLevel());

        boolean needHostile = fields.contains("hostile");
        boolean needMore = fields.contains("more");
        if (needHostile) {
            HostileSummary summary = source.hostiles(AGENT_HOSTILE_LIMIT);
            if (!summary.nearest().isEmpty()) {
                JsonArray nearest = new JsonArray();
                int cap = Math.min(AGENT_HOSTILE_LIMIT, summary.nearest().size());
                for (int i = 0; i < cap; i++) {
                    HostileEntry entry = summary.nearest().get(i);
                    JsonObject mob = new JsonObject();
                    mob.addProperty("id", shortMinecraftId(entry.id()));
                    mob.addProperty("distance", StatusNumbers.oneDecimal(entry.distance()));
                    nearest.add(mob);
                }
                out.add("hostile", nearest);
            }
            if (needMore && summary.totalCount() > AGENT_HOSTILE_LIMIT) {
                out.addProperty("more", summary.totalCount() - AGENT_HOSTILE_LIMIT);
            }
        } else if (needMore) {
            int total = source.hostileCount();
            if (total > AGENT_HOSTILE_LIMIT) {
                out.addProperty("more", total - AGENT_HOSTILE_LIMIT);
            }
        }

        if (fields.contains("inventory")) {
            InventorySummary summary = source.inventory();
            JsonObject inventory = new JsonObject();
            inventory.addProperty("types", summary.types());
            inventory.addProperty("count", summary.count());
            out.add("inventory", inventory);
        }
        if (fields.contains("combat")) out.add("combat", combat.get());
        if (fields.contains("chat") && chat != null) {
            JsonObject chatSummary = chat.get();
            if (chatSummary != null) out.add("chat", chatSummary);
        }
        return out;
    }

    private static String shortMinecraftId(String id) {
        return id != null && id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
    }

    public static JsonObject playerState(JsonObject state) {
        roundPlayer(state);
        return state;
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
