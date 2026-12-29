package com.neurobridge.mcp;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class FlowCraftRecoveryTest {
    private static JsonObject ensureCraftFailure(String reason, Number crafted, boolean interrupted) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        if (reason != null) out.addProperty("reason", reason);
        out.addProperty("item", "minecraft:torch");
        if (crafted != null) out.addProperty("crafted", crafted);
        out.addProperty("have", 0);
        out.addProperty("remaining", 4);
        if (interrupted) out.addProperty("interrupted", true);
        return out;
    }

    @Test
    void postDispatchEnsureCraftFailureWithZeroOutputRetainsIntent() {
        // Without via, crafted=0 and reason != not_verified must NOT clear intent once dispatch may have happened.
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure("menu_changed", 0, true), false));
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure("blocked", 0, false), false));
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure("world_changed", 0, true), false));
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure("manual_input", 0, true), false));
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure("blocked", 0, false), false));
    }

    @Test
    void provenPreMutationRefusalReleasesIntentWithoutRelyingOnViaOrInterrupted() {
        // Any non-not_verified failure with crafted=0 and proven no mutation is retryable.
        assertTrue(Flow.shouldReleaseCraftIntent(ensureCraftFailure("blocked", 0, false), true));
        assertTrue(Flow.shouldReleaseCraftIntent(ensureCraftFailure("menu_changed", 0, true), true));
        assertTrue(Flow.shouldReleaseCraftIntent(ensureCraftFailure("missing_materials", 0, false), true));

        // Presence of via must not suppress release when pre-mutation proof says no dispatch occurred.
        JsonObject withVia = ensureCraftFailure("blocked", 0, false);
        withVia.addProperty("via", "grid");
        assertTrue(Flow.shouldReleaseCraftIntent(withVia, true));
    }

    @Test
    void notVerifiedPartialProgressUnknownOutcomeAndLegacyViaNullRetainIntent() {
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure("not_verified", 0, false), true));
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure("not_verified", 0, true), false));
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure("blocked", 1, false), true));
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure("blocked", null, false), true));
        assertFalse(Flow.shouldReleaseCraftIntent(ensureCraftFailure(null, 0, false), true));

        JsonObject okTrue = new JsonObject();
        okTrue.addProperty("ok", true);
        okTrue.addProperty("reason", "");
        okTrue.addProperty("crafted", 0);
        assertFalse(Flow.shouldReleaseCraftIntent(okTrue, true));

        JsonObject craftedNull = ensureCraftFailure("blocked", null, false);
        craftedNull.add("crafted", JsonNull.INSTANCE);
        assertFalse(Flow.shouldReleaseCraftIntent(craftedNull, true));

        // Legacy craftRecipe always writes "via": null (ActionResult.jsonResult) and is treated conservatively.
        JsonObject legacy = new JsonObject();
        legacy.addProperty("ok", false);
        legacy.addProperty("reason", "blocked");
        legacy.addProperty("crafted", 0);
        legacy.add("via", JsonNull.INSTANCE);
        assertFalse(Flow.shouldReleaseCraftIntent(legacy, false));
    }

    @Test
    void persistedIntentBlocksRetryOnUnchangedDeficitOrDirtyGrid(@TempDir Path dir) throws Exception {
        UUID id = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        Path file = dir.resolve("flow.json");
        var steps = JsonParser.parseString("[{\"op\":\"craft\",\"items\":{\"minecraft:torch\":4},\"autoIntermediate\":true}]")
                .getAsJsonArray();

        // Persist intent, then encounter a post-dispatch failure with crafted=0.
        FlowJournal journal = new FlowJournal(id, owner, "minecraft:overworld", steps, 0, null, null, "pending", null);
        journal.progress().addProperty("craft:0", 4);
        journal.save(file);

        JsonObject failure = ensureCraftFailure("menu_changed", 0, true);
        if (Flow.shouldReleaseCraftIntent(failure, false)) {
            journal.progress().remove("craft:0");
            journal.save(file);
        }

        // On resume, intent is still saved and unchanged deficit triggers craft_uncertain even with a clean grid.
        FlowJournal reloaded = FlowJournal.read(file, id, owner, "minecraft:overworld");
        assertTrue(reloaded.progress().has("craft:0"));
        int savedDeficit = reloaded.progress().get("craft:0").getAsInt();
        assertEquals(4, savedDeficit);
        assertFalse(Flow.isCraftRecoveryConfirmed(true, Map.of("minecraft:torch", 4), savedDeficit));
        assertFalse(Flow.isCraftRecoveryConfirmed(false, Map.of("minecraft:torch", 2), savedDeficit));
        assertTrue(Flow.isCraftRecoveryConfirmed(true, Map.of("minecraft:torch", 2), savedDeficit));
        assertTrue(Flow.isCraftRecoveryConfirmed(true, Map.of(), savedDeficit));
    }

    @Test
    void craftPlanRejectsMultipleOrZeroTargets() {
        var normalize = (java.util.function.UnaryOperator<String>) s -> s.contains(":") ? s : "minecraft:" + s;
        for (String invalid : List.of(
                "[{\"op\":\"craft\",\"items\":{\"coal\":1,\"stick\":2}}]",
                "[{\"op\":\"craft\",\"items\":{}}]",
                "[{\"op\":\"craft\"}]")) {
            assertThrows(IllegalArgumentException.class,
                    () -> FlowPlan.parse(JsonParser.parseString(invalid), normalize), invalid);
        }
    }
}
