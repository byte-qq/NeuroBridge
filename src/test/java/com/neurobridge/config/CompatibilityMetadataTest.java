package com.neurobridge.config;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class CompatibilityMetadataTest {
    @Test
    void compatibilityRangesAreCentralizedAndBothBaritoneIdsArePreserved() throws Exception {
        Properties props = new Properties();
        try (var reader = Files.newBufferedReader(Path.of("gradle.properties"))) {
            props.load(reader);
        }
        assertEquals("[47,)", props.getProperty("compat.forge.loader"));
        assertEquals("[47,)", props.getProperty("compat.forge.range"));
        assertEquals("[1.20,1.20.2)", props.getProperty("compat.minecraft.range"));
        assertEquals("[1.9,)", props.getProperty("compat.baritone.range"));

        String modsToml = Files.readString(Path.of("src/main/resources/META-INF/mods.toml"));
        assertTrue(modsToml.contains("loaderVersion = \"${loader_version}\""));
        assertTrue(modsToml.contains("versionRange = \"${forge_version_range}\""));
        assertTrue(modsToml.contains("versionRange = \"${minecraft_version_range}\""));
        assertTrue(modsToml.contains("versionRange = \"${baritone_version_range}\""));
        assertTrue(modsToml.contains("modId = \"baritone\""));
        assertTrue(modsToml.contains("modId = \"baritones\""));
        assertTrue(modsToml.contains("unverified compatibility"));
    }

    @Test
    void forgeIdentityMatchesTheEntrypoint() throws Exception {
        Properties props = new Properties();
        try (var reader = Files.newBufferedReader(Path.of("gradle.properties"))) {
            props.load(reader);
        }
        assertEquals("neurobridge_mc", props.getProperty("mod.id"));
        assertEquals(com.neurobridge.NeuroBridgeMod.MOD_ID, props.getProperty("mod.id"));
    }
}
