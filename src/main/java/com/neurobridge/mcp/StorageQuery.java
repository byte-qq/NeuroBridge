package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

record StorageQuery(boolean batch, List<String> items) {
    static final int MAX_ITEMS = 32;

    static StorageQuery parse(JsonObject args) {
        if (!args.has("items")) {
            return new StorageQuery(false, List.of(LocalWorldMemory.field(args, "item", 160, true)));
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
            items.add(LocalWorldMemory.text(value.getAsString().strip(), "item ID", 160, true));
        }
        return new StorageQuery(true, List.copyOf(items));
    }
}
