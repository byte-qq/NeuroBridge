package com.neurobridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The catalog is paid for by every client on every request, so its size is a budget, not a taste.
 */
class ToolCatalogTest {

    private static List<String> names(JsonArray catalog) {
        List<String> names = new ArrayList<>();
        for (var entry : catalog) names.add(entry.getAsJsonObject().get("name").getAsString());
        return names;
    }

    @Test
    void catalogStaysWithinItsBudgetAndHasNoDuplicateNames() {
        JsonArray catalog = ToolCatalog.build();
        int chars = ToolCatalog.GSON.toJson(catalog).length();
        System.out.println("tool catalog: " + catalog.size() + " tools, " + chars + " chars");
        assertEquals(42, catalog.size());
        assertTrue(names(catalog).contains("script/library"));
        assertEquals(catalog.size(), new HashSet<>(names(catalog)).size(), "duplicate tool name");
        assertTrue(chars <= 11_000, "catalog is " + chars + " chars, budget is 11000");
    }

    @Test
    void legacySingleVerbNamesAreGone() {
        List<String> names = names(ToolCatalog.build());
        for (String legacy : List.of("combat/on", "combat/off", "baritone/stop", "baritone/pause",
                "baritone/resume", "simulate/click", "simulate/pressKey", "gui/close", "gui/clickButton")) {
            assertFalse(names.contains(legacy), legacy + " is still advertised");
        }
        assertTrue(names.contains("baritone/goto"), "goto has real parameters and stays its own tool");
        assertTrue(names.contains("gui/screenshot"), "screenshot stays its own tool");
    }

    @Test
    void groupedToolsAdvertiseTheirChoices() {
        JsonArray catalog = ToolCatalog.build();
        for (String name : List.of("combat", "baritone/control", "simulate", "gui", "storage", "task", "player/fish", "procedure/smeltIron", "procedure/collect")) {
            JsonObject tool = null;
            for (var entry : catalog) {
                if (entry.getAsJsonObject().get("name").getAsString().equals(name)) tool = entry.getAsJsonObject();
            }
            assertTrue(tool != null, name + " is missing");
            var properties = tool.getAsJsonObject("inputSchema").getAsJsonObject("properties");
            boolean hasEnum = false;
            for (var property : properties.entrySet()) {
                hasEnum |= property.getValue().getAsJsonObject().has("enum");
            }
            assertTrue(hasEnum, name + " does not advertise its choices");
        }
    }

    @Test
    void aGroupedToolWithoutItsSelectorIsInvalidArgument() {
        ApiFailure missing = assertThrows(ApiFailure.class,
                () -> ToolCatalog.resolveToolName("combat", new JsonObject()));
        assertEquals("invalid_argument", missing.reason());

        JsonObject wrong = new JsonObject();
        wrong.addProperty("mode", "sometimes");
        ApiFailure unknown = assertThrows(ApiFailure.class,
                () -> ToolCatalog.resolveToolName("combat", wrong));
        assertEquals("invalid_argument", unknown.reason());
    }

    @Test
    void aGroupedToolResolvesToTheVerbTheDispatcherKnows() {
        JsonObject args = new JsonObject();
        args.addProperty("mode", "off");
        assertEquals("combat/off", ToolCatalog.resolveToolName("combat", args));

        JsonObject action = new JsonObject();
        action.addProperty("action", "pause");
        assertEquals("baritone/pause", ToolCatalog.resolveToolName("baritone/control", action));
        assertEquals("status", ToolCatalog.resolveToolName("status", new JsonObject()));
    }
}
