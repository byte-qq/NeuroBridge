package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Block id normalisation. Pure logic, so it runs without a Minecraft client.
 */
class BlockIdsTest {
    @Test
    void parsesAndDeduplicatesLists() {
        assertEquals(java.util.List.of("minecraft:iron_ore", "minecraft:coal_ore"),
                BlockIds.parse(java.util.List.of("iron_ore, minecraft:coal_ore", "minecraft:iron_ore")));
    }


    @Test
    void addsTheMinecraftNamespaceWhenMissing() {
        assertEquals("minecraft:stone", BlockIds.normalize("stone"));
    }

    @Test
    void keepsAnExplicitNamespace() {
        assertEquals("create:zinc_ore", BlockIds.normalize("create:zinc_ore"));
    }

    @Test
    void lowercasesTheResult() {
        assertEquals("minecraft:stone", BlockIds.normalize("STONE"));
        assertEquals("minecraft:stone", BlockIds.normalize("minecraft:STONE"));
        assertEquals("create:zinc_ore", BlockIds.normalize("Create:Zinc_Ore"));
    }

    @Test
    void trimsSurroundingWhitespace() {
        assertEquals("minecraft:stone", BlockIds.normalize("  STONE  "));
        assertEquals("minecraft:oak_log", BlockIds.normalize("\tminecraft:OAK_LOG\n"));
    }

    @Test
    void handlesIdsThatAlreadyLookNormalized() {
        assertEquals("minecraft:air", BlockIds.normalize("minecraft:air"));
        assertEquals("minecraft:air", BlockIds.normalize("air"));
    }

    @Test
    void lowercasesTheNamespaceToo() {
        assertEquals("minecraft:stone", BlockIds.normalize("MINECRAFT:STONE"));
    }

    @Test
    void idsThatAlreadyContainAColonAreLeftAlone() {
        assertEquals("foo:bar", BlockIds.normalize("foo:bar"));
        assertEquals("foo:bar:baz", BlockIds.normalize("foo:bar:baz"));
    }
}
