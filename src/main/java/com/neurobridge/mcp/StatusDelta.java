package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.lang.ref.WeakReference;
import java.util.*;

/** A cursor names an immutable projection, not a mutable global reader position. */
final class StatusDelta {
    static final Set<String> FIELDS = Set.of("pos","hp","hunger","biome","timeOfDay","phase","lightLevel",
            "hostile","more","inventory","combat","chat");
    private record Entry(String stream, Set<String> fields, JsonObject data) {}
    private final Map<String,Entry> history = new LinkedHashMap<>();
    private WeakReference<Object> session = new WeakReference<>(null);
    private final String prefix = UUID.randomUUID().toString().substring(0, 8);
    private long revision;

    static Set<String> requestedFields(JsonObject args) {
        if (args == null || !args.has("fields")) return FIELDS;
        String fields = textField(args, "fields", 160);
        Set<String> keys = new LinkedHashSet<>(Arrays.asList(fields.split(",", -1)));
        if (!FIELDS.containsAll(keys)) throw new IllegalArgumentException("Unknown status field");
        return Collections.unmodifiableSet(keys);
    }

    static void validateSince(JsonObject args) {
        if (args != null && args.has("since")) {
            textField(args, "since", 64);
        }
    }

    synchronized JsonObject project(Object world, JsonObject status, JsonObject args) {
        Set<String> keys = requestedFields(args);
        validateSince(args);
        if ((args == null || (!args.has("since") && !args.has("fields")))) return status;
        return project(world, status, keys, args);
    }

    synchronized JsonObject project(Object world, JsonObject status, Set<String> keys, JsonObject args) {
        if ((args == null || (!args.has("since") && !args.has("fields"))) && keys.equals(FIELDS)) {
            return status;
        }
        var data = new JsonObject();
        status.entrySet().forEach(e -> {
            if (keys.contains(e.getKey())) data.add(e.getKey(), e.getValue());
        });
        if (args == null || !args.has("since")) return data;
        return changes(world,"status",keys,data,args);
    }

    synchronized JsonObject stream(Object world, String stream, JsonObject data, JsonObject args) {
        if (!args.has("since")) return data;
        var delta = changes(world,stream,Set.of(),data,args);
        if ("script/status".equals(stream) && data.has("startedAtMs")) {
            delta.add("startedAtMs",data.get("startedAtMs"));
        }
        return delta;
    }

    private JsonObject changes(Object world,String stream,Set<String> fields,JsonObject data,JsonObject args) {
        String since = textField(args, "since", 64);
        if (world != session.get()) {
            history.clear();
            session = new WeakReference<>(world);
        }
        Entry previous = history.get(since);
        boolean reset = previous == null || !previous.stream.equals(stream) || !previous.fields.equals(fields);
        var keys = new LinkedHashSet<>(data.keySet());
        if (!reset) keys.addAll(previous.data.keySet());
        var out = new JsonObject();
        for (String key : keys) {
            if (reset) {
                if (data.has(key)) out.add(key, data.get(key));
            } else if (!Objects.equals(data.get(key), previous.data.get(key))) {
                out.add(key, data.has(key) ? data.get(key) : JsonNull.INSTANCE);
            }
        }
        if (reset) out.addProperty("reset", true);
        if (out.size() > 0) {
            since = prefix + "-" + (++revision);
            if (history.size() >= 64) history.remove(history.keySet().iterator().next());
            history.put(since, new Entry(stream, Set.copyOf(fields), data.deepCopy()));
        }
        out.addProperty("rev", since);
        return out;
    }

    private static String textField(JsonObject args, String key, int max) {
        JsonElement value = args.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(key + " must be a string");
        }
        String text = value.getAsString().strip();
        if (text.isBlank()) throw new IllegalArgumentException(key + " cannot be empty");
        if (text.length() > max) throw new IllegalArgumentException(key + " exceeds " + max + " characters");
        return text;
    }
}
