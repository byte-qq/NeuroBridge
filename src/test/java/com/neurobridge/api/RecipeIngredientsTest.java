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
}
