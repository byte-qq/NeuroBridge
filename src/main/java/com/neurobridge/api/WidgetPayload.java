package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

final class WidgetPayload {
    private WidgetPayload() {}

    static JsonArray compact(JsonArray widgets) {
        JsonArray out = new JsonArray();
        append(widgets, out);
        return out;
    }

    private static void append(JsonArray widgets, JsonArray out) {
        for (var element : widgets) {
            JsonObject widget = element.getAsJsonObject();
            JsonObject row = new JsonObject();
            row.addProperty("index", out.size());
            row.add("type", widget.get("type"));
            row.addProperty("text", widget.has("text") ? widget.get("text").getAsString() : "");
            out.add(row);
            if (widget.has("children")) append(widget.getAsJsonArray("children"), out);
        }
    }
}
