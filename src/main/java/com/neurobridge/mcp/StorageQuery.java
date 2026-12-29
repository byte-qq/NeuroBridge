package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

record StorageQuery(boolean batch, List<String> items, int limit) {
    static final int MAX_ITEMS = 32;
    static final int MAX_MATCHES = 5;

    static StorageQuery parse(JsonObject args) {
        StorageInput.rejectUnknownKeys(args, StorageInput.FIND_KEYS, "find");
        StorageInput.checkActionIfPresent(args, Set.of("find"), "find");
        StorageInput.parseCompact(args);
        boolean batch = args.has("items");
        int limit = limit(args, batch ? 1 : MAX_MATCHES);
        if (!batch) {
            return new StorageQuery(false, List.of(StorageInput.requiredString(args, "item", 160)), limit);
        }
        if (args.has("item")) throw new IllegalArgumentException("Provide either item or items");
        JsonElement values = args.get("items");
        if (!values.isJsonArray() || values.getAsJsonArray().isEmpty() || values.getAsJsonArray().size() > MAX_ITEMS) {
            throw new IllegalArgumentException("items must be an array of 1 to " + MAX_ITEMS + " item IDs");
        }
        List<String> items = new ArrayList<>();
        for (JsonElement value : values.getAsJsonArray()) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("items must contain only strings");
            }
            items.add(StorageInput.nonEmptyText(value.getAsString(), "item ID", 160));
        }
        return new StorageQuery(true, List.copyOf(items), limit);
    }

    private static int limit(JsonObject args, int fallback) {
        if (!args.has("limit")) return fallback;
        JsonElement value = args.get("limit");
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int count = value.getAsBigDecimal().intValueExact();
                if (count >= 1 && count <= MAX_MATCHES) return count;
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Use the same error for fractional, out-of-range and nonnumeric limits.
            }
        }
        throw new IllegalArgumentException("limit must be an integer from 1 to " + MAX_MATCHES);
    }
}
