package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RecipeIngredientsTest {
    private static final String OAK = "minecraft:oak_planks";
    private static final String SPRUCE = "minecraft:spruce_planks";
    private static final RecipeIngredients.Ingredient PLANKS =
            new RecipeIngredients.Ingredient("minecraft:planks", true, List.of(OAK, SPRUCE));
    private static final RecipeIngredients.Ingredient OAK_ONLY =
            new RecipeIngredients.Ingredient(OAK, false, List.of(OAK));

    @Test
    void assignmentKeepsTheOnlyOakAvailableForTheExactIngredient() {
        var result = RecipeIngredients.match(new RecipeIngredients.Ingredient[]{PLANKS, OAK_ONLY, null, null},
                Map.of(OAK, 1, SPRUCE, 1));
        assertTrue(result.missing().isEmpty());
        assertArrayEquals(new String[]{SPRUCE, OAK, "", ""}, result.grid());
    }

    @Test
    void countsSeparatePlankTypesTogetherWithoutDoubleCounting() {
        var result = RecipeIngredients.match(new RecipeIngredients.Ingredient[]{PLANKS, PLANKS, PLANKS, PLANKS},
                Map.of(OAK, 1, SPRUCE, 2));
        assertEquals(List.of(new RecipeIngredients.Missing("minecraft:planks", true, 4, 3)), result.missing());
    }

    @Test
    void placesTheSecondRecipeRowAfterTheWholeTableRow() {
        assertEquals(3, RecipeIngredients.gridIndex(2, 2, 3));
        assertEquals(4, RecipeIngredients.gridIndex(3, 2, 3));
        assertEquals(6, RecipeIngredients.gridIndex(2, 1, 3));
    }

    @Test
    void plansLogsBeforePlanksAndPlanksBeforeSticks() {
        String log = "minecraft:spruce_log";
        String stick = "minecraft:stick";
        var plankRecipe = new RecipeIngredients.Recipe("spruce_planks", SPRUCE, 4, new RecipeIngredients.Ingredient[]{
                new RecipeIngredients.Ingredient(log, false, List.of(log))});
        var stickRecipe = new RecipeIngredients.Recipe("stick", stick, 4, new RecipeIngredients.Ingredient[]{PLANKS, PLANKS});
        var torchRecipe = new RecipeIngredients.Recipe("torch", "minecraft:torch", 4, new RecipeIngredients.Ingredient[]{
                new RecipeIngredients.Ingredient(stick, false, List.of(stick)),
                new RecipeIngredients.Ingredient("minecraft:coal", false, List.of("minecraft:coal"))});
        var sources = Map.of(SPRUCE, List.of(plankRecipe), stick, List.of(stickRecipe));
        var steps = RecipeIngredients.plan(List.of(torchRecipe), Map.of(log, 1, "minecraft:coal", 1), sources);
        assertEquals(List.of(SPRUCE, stick, "minecraft:torch"), steps.stream().map(RecipeIngredients.Step::output).toList());
        assertEquals(List.of("spruce_planks", "stick", "torch"), steps.stream().map(RecipeIngredients.Step::recipeId).toList());
        assertTrue(RecipeIngredients.plan(List.of(torchRecipe), Map.of(log, 1), sources).isEmpty());
    }

    @Test
    void planChainBuildsStonePickaxeFromLogAndCobblestoneWhenTableAvailable() {
        String log = "minecraft:oak_log";
        String planks = "minecraft:oak_planks";
        String stick = "minecraft:stick";
        String cobble = "minecraft:cobblestone";
        String pick = "minecraft:stone_pickaxe";

        var plank2 = new RecipeIngredients.RecipeEntry("oak_planks_2", planks, 4, 2, true,
                new RecipeIngredients.Ingredient[]{new RecipeIngredients.Ingredient(log, false, List.of(log)), null, null, null}, 64);
        var plank3 = new RecipeIngredients.RecipeEntry("oak_planks_3", planks, 4, 3, true,
                new RecipeIngredients.Ingredient[]{new RecipeIngredients.Ingredient(log, false, List.of(log)), null, null,
                        null, null, null, null, null, null}, 64);
        var stick2 = new RecipeIngredients.RecipeEntry("stick_2", stick, 4, 2, true,
                new RecipeIngredients.Ingredient[]{PLANKS, null, PLANKS, null}, 64);
        var stick3 = new RecipeIngredients.RecipeEntry("stick_3", stick, 4, 3, true,
                new RecipeIngredients.Ingredient[]{PLANKS, null, null, PLANKS, null, null, null, null, null}, 64);
        var cobbleIng = new RecipeIngredients.Ingredient(cobble, false, List.of(cobble));
        var stickIng = new RecipeIngredients.Ingredient(stick, false, List.of(stick));
        var pick3 = new RecipeIngredients.RecipeEntry("stone_pickaxe", pick, 1, 3, true,
                new RecipeIngredients.Ingredient[]{cobbleIng, cobbleIng, cobbleIng,
                        null, stickIng, null,
                        null, stickIng, null}, 1);

        List<RecipeIngredients.SlotItem> slots = List.of(
                new RecipeIngredients.SlotItem(log, 1, 64),
                new RecipeIngredients.SlotItem(cobble, 3, 64)
        );
        var plan = RecipeIngredients.planChain(pick, 1, slots, List.of(plank2, stick2), List.of(plank3, stick3, pick3), true, false);
        assertTrue(plan.ok());
        assertTrue(plan.needsTable());
        assertEquals(List.of(planks, stick, pick), plan.steps().stream().map(RecipeIngredients.Step::output).toList());

        var noTable = RecipeIngredients.planChain(pick, 1, slots, List.of(plank2, stick2), List.of(plank3, stick3, pick3), false, false);
        assertFalse(noTable.ok());
        assertEquals("need_crafting_table", noTable.reason());

        List<RecipeIngredients.SlotItem> shortCobble = List.of(
                new RecipeIngredients.SlotItem(log, 1, 64),
                new RecipeIngredients.SlotItem(cobble, 1, 64)
        );
        var missing = RecipeIngredients.planChain(pick, 1, shortCobble, List.of(plank2, stick2), List.of(plank3, stick3, pick3), true, false);
        assertFalse(missing.ok());
        assertEquals("missing_materials", missing.reason());
        assertEquals(Map.of(cobble, 2), missing.missing());
    }

    @Test
    void planChainHandlesBatchSizesCyclesAndSpaceLimits() {
        String iron = "minecraft:iron_ingot";
        String block = "minecraft:iron_block";
        var ironIng = new RecipeIngredients.Ingredient(iron, false, List.of(iron));
        var blockIng = new RecipeIngredients.Ingredient(block, false, List.of(block));
        var toBlock = new RecipeIngredients.RecipeEntry("iron_block", block, 1, 3, true,
                new RecipeIngredients.Ingredient[]{ironIng, ironIng, ironIng, ironIng, ironIng, ironIng, ironIng, ironIng, ironIng}, 64);
        var toIngot = new RecipeIngredients.RecipeEntry("iron_ingot_from_block", iron, 9, 2, true,
                new RecipeIngredients.Ingredient[]{blockIng, null, null, null}, 64);

        var cyclicFail = RecipeIngredients.planChain(iron, 1, List.of(new RecipeIngredients.SlotItem(iron, 1, 64)),
                List.of(toIngot), List.of(toBlock, toIngot), true, false);
        assertFalse(cyclicFail.ok());
        assertEquals("missing_materials", cyclicFail.reason());

        var torch2 = new RecipeIngredients.RecipeEntry("torch", "minecraft:torch", 4, 2, true,
                new RecipeIngredients.Ingredient[]{
                        new RecipeIngredients.Ingredient("minecraft:coal", false, List.of("minecraft:coal")),
                        null,
                        new RecipeIngredients.Ingredient("minecraft:stick", false, List.of("minecraft:stick")),
                        null}, 64);
        var twoBatches = RecipeIngredients.planChain("minecraft:torch", 5,
                List.of(new RecipeIngredients.SlotItem("minecraft:coal", 2, 64),
                        new RecipeIngredients.SlotItem("minecraft:stick", 2, 64)),
                List.of(torch2), List.of(), false, false);
        assertTrue(twoBatches.ok());
        assertEquals(2, twoBatches.steps().size());

        // Full 36-slot inventory with 1-stack items leaves no room for a new non-stackable output when ingredients do not free a slot.
        List<RecipeIngredients.SlotItem> full = new java.util.ArrayList<>();
        full.add(new RecipeIngredients.SlotItem("minecraft:coal", 5, 64));
        full.add(new RecipeIngredients.SlotItem("minecraft:stick", 5, 64));
        for (int i = 2; i < 36; i++) full.add(new RecipeIngredients.SlotItem("minecraft:stone", 1, 64));
        var noSpace = RecipeIngredients.planChain("minecraft:torch", 4, full, List.of(torch2), List.of(), false, false);
        assertFalse(noSpace.ok());
        assertEquals("no_space", noSpace.reason());
    }
}
