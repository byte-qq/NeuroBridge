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
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
        JsonObject storage = null;
        for (var entry : catalog) {
            if ("storage".equals(entry.getAsJsonObject().get("name").getAsString())) {
                storage = entry.getAsJsonObject();
                break;
            }
        }
        assertNotNull(storage);
        int storageChars = ToolCatalog.GSON.toJson(storage).length();
        System.out.println("tool catalog: " + catalog.size() + " tools, " + chars + " chars (storage=" + storageChars + ")");
        assertEquals(44, catalog.size());
        assertTrue(names(catalog).contains("script/library"));
        assertEquals(catalog.size(), new HashSet<>(names(catalog)).size(), "duplicate tool name");
        assertTrue(chars <= 14_000, "catalog is " + chars + " chars, budget is 14000");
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

        JsonObject nonString = new JsonObject();
        nonString.add("action", com.google.gson.JsonNull.INSTANCE);
        ApiFailure nullAction = assertThrows(ApiFailure.class,
                () -> ToolCatalog.resolveToolName("storage", nonString));
        assertEquals("invalid_argument", nullAction.reason());
    }

    @Test
    void storageSchemaEncodesPerActionRequirementsWithinBudget() {
        JsonObject storage = null;
        for (var entry : ToolCatalog.build()) {
            if ("storage".equals(entry.getAsJsonObject().get("name").getAsString())) {
                storage = entry.getAsJsonObject();
                break;
            }
        }
        assertNotNull(storage);
        JsonObject schema = storage.getAsJsonObject("inputSchema");
        String desc = storage.get("description").getAsString().toLowerCase();
        assertTrue(desc.contains("stale"));
        assertTrue(desc.contains("scanid"));
        assertTrue(desc.contains("summary"));
        assertTrue(desc.contains("runid"));
        assertTrue(desc.contains("reject"));

        JsonObject props = schema.getAsJsonObject("properties");
        assertTrue(props.has("summary"));
        assertTrue(props.has("seconds"));
        for (String key : List.of("item", "items", "scanId", "runId", "walk", "timeout", "seconds", "summary", "x", "y", "z")) {
            assertTrue(props.getAsJsonObject(key).has("description"), key + " missing flat description");
        }

        JsonArray variants = schema.getAsJsonArray("oneOf");
        assertEquals(3, variants.size());

        JsonObject findVariant = variants.get(0).getAsJsonObject();
        assertEquals("find", findVariant.getAsJsonObject("properties").getAsJsonObject("action").get("const").getAsString());
        assertEquals(StorageQuery.MAX_MATCHES, findVariant.getAsJsonObject("properties").getAsJsonObject("limit").get("maximum").getAsInt());
        assertEquals(2, findVariant.getAsJsonArray("oneOf").size());

        JsonObject inspectVariant = variants.get(1).getAsJsonObject();
        assertTrue(inspectVariant.getAsJsonObject("properties").getAsJsonObject("action")
                .getAsJsonArray("enum").toString().contains("scan"));
        assertEquals(StorageInput.INSPECT_MAX_RADIUS, inspectVariant.getAsJsonObject("properties").getAsJsonObject("radius").get("maximum").getAsInt());
        assertEquals(StorageInput.INSPECT_MAX_LIMIT, inspectVariant.getAsJsonObject("properties").getAsJsonObject("limit").get("maximum").getAsInt());
        assertTrue(inspectVariant.getAsJsonObject("dependentRequired").has("x"));

        JsonObject takeVariant = variants.get(2).getAsJsonObject();
        assertEquals("take", takeVariant.getAsJsonObject("properties").getAsJsonObject("action").get("const").getAsString());
        assertTrue(takeVariant.getAsJsonArray("required").toString().contains("scanId"));
        assertTrue(takeVariant.getAsJsonArray("required").toString().contains("items"));
        JsonObject takeItems = takeVariant.getAsJsonObject("properties").getAsJsonObject("items");
        assertEquals(StorageQuery.MAX_ITEMS, takeItems.get("maxProperties").getAsInt());
        assertEquals(StorageInput.MAX_TAKE_ITEM_COUNT, takeItems.getAsJsonObject("additionalProperties").get("maximum").getAsInt());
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

    @Test
    void invRefillExposesOptionalExpectedIdAndExchange() {
        JsonObject refill = null;
        for (var entry : ToolCatalog.build()) {
            if ("inv/refill".equals(entry.getAsJsonObject().get("name").getAsString())) {
                refill = entry.getAsJsonObject();
                break;
            }
        }
        assertNotNull(refill);
        var props = refill.getAsJsonObject("inputSchema").getAsJsonObject("properties");
        assertEquals("integer", props.getAsJsonObject("slot").get("type").getAsString());
        assertEquals("string", props.getAsJsonObject("item").get("type").getAsString());
        assertEquals("string", props.getAsJsonObject("expectedId").get("type").getAsString());
        assertEquals("boolean", props.getAsJsonObject("exchange").get("type").getAsString());
        assertFalse(props.getAsJsonObject("exchange").get("default").getAsBoolean());
    }
}
