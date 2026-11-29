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
}
