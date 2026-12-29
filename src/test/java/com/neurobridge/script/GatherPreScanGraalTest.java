package com.neurobridge.script;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.api.BoxScan;
import com.neurobridge.api.GatherPreScan;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class GatherPreScanGraalTest {
    private static final int MIN_BUILD = -64;
    private static final int MAX_BUILD_EXCL = 320;

    private static JsonObject evalJson(GraalBackend backend, String code) throws Throwable {
        try (var session = backend.session(true, () -> {})) {
            return JsonParser.parseString(session.evaluate(code)).getAsJsonObject();
        }
    }

    private record Facts(String id, boolean isAir) {}

    private static List<Facts> stubMembers(
            GatherPreScan.Request req,
            Map<String, Facts> registry,
            Map<String, List<String>> tags) {
        if (req.tag() != null) {
            List<String> tagIds = tags.get(req.tag());
            if (tagIds == null || tagIds.isEmpty()) {
                throw new ApiFailure("unknown_id", "Unknown block tag: " + req.tag());
            }
            return tagIds.stream().map(registry::get).toList();
        }
        return req.ids().stream().map(id -> {
            var facts = registry.get(id);
            if (facts == null) throw new ApiFailure("unknown_id", "Unknown block id: " + id);
            return facts;
        }).toList();
    }

    @Test
    void mixedTagsShareBoundsAndLegacySignaturesArePreserved() throws Throwable {
        Map<String, Facts> registry = Map.of(
                "minecraft:stone", new Facts("minecraft:stone", false),
                "minecraft:cobblestone", new Facts("minecraft:cobblestone", false),
                "minecraft:iron_ore", new Facts("minecraft:iron_ore", false),
                "minecraft:oak_log", new Facts("minecraft:oak_log", false),
                "minecraft:air", new Facts("minecraft:air", true)
        );
        Map<String, List<String>> tags = Map.of(
                "#custom:stone_like", List.of("minecraft:stone", "minecraft:cobblestone"),
                "#custom:stone_and_ore", List.of("minecraft:stone", "minecraft:iron_ore"),
                "#custom:only_iron_ore", List.of("minecraft:iron_ore"),
                "#custom:empty", List.of(),
                "#minecraft:logs", List.of("minecraft:oak_log")
        );

        Map<GatherPreScan.Pos, String> blocks = new HashMap<>();
        blocks.put(new GatherPreScan.Pos(23, 64, -9), "minecraft:oak_log");   // outside r=24
        blocks.put(new GatherPreScan.Pos(24, 64, 0), "minecraft:oak_log");    // inside r=24
        blocks.put(new GatherPreScan.Pos(0, 60, 0), "minecraft:stone");
        blocks.put(new GatherPreScan.Pos(5, 64, 0), "minecraft:cobblestone");

        BoxScan.ChunkView<String> world = new BoxScan.ChunkView<>() {
            @Override public boolean isChunkLoaded(int cx, int cz) { return true; }

            @Override public BoxScan.SectionView<String> section(int cx, int cz, int sy) {
                return new BoxScan.SectionView<>() {
                    @Override public boolean hasOnlyAir() {
                        return blocks.keySet().stream().noneMatch(p ->
                                (p.x() >> 4) == cx && (p.y() >> 4) == sy && (p.z() >> 4) == cz);
                    }

                    @Override public boolean maybeHas(Predicate<String> predicate) {
                        return blocks.entrySet().stream().anyMatch(e ->
                                (e.getKey().x() >> 4) == cx && (e.getKey().y() >> 4) == sy
                                        && (e.getKey().z() >> 4) == cz && predicate.test(e.getValue()));
                    }

                    @Override public String getBlockState(int lx, int ly, int lz) {
                        return blocks.getOrDefault(
                                new GatherPreScan.Pos((cx << 4) + lx, (sy << 4) + ly, (cz << 4) + lz),
                                "minecraft:air");
                    }
                };
            }
        };

        try (var backend = new GraalBackend(Map.of(
                "mc.world.findGatherBlocks", args -> {
                    var req = GatherPreScan.parse(args);
                    var members = stubMembers(req, registry, tags);
                    Set<String> matchIds = members.stream()
                            .map(Facts::id)
                            .collect(Collectors.toSet());
                    var resolved = GatherPreScan.resolveBounds(
                            req, 0, 64, 0, MIN_BUILD, MAX_BUILD_EXCL);
                    var out = GatherPreScan.search(
                            resolved, members.stream().anyMatch(Facts::isAir),
                            matchIds::contains, req.maxCount(), world);
                    return GatherPreScan.toJson(resolved, out, req.includeId(),
                            pos -> blocks.getOrDefault(pos, "minecraft:air"));
                },
                "mc.world.findBlocks", args -> Map.of(
                        "arg0", args[0], "arg1", args[1], "arg2", args[2]),
                "mc.world.findBlocksByTag", args -> Map.of(
                        "arg0", args[0], "arg1", args[1], "arg2", args[2])
        ), 10_000)) {
            backend.initialize();

            JsonObject ok = evalJson(backend, """
                    JSON.stringify(mc.world.findGatherBlocks({
                      id: 'oak_log', maxRadius: 24, maxCount: 1, includeId: true
                    }))
                    """);
            assertEquals(1, ok.getAsJsonArray("blocks").size());
            JsonObject hit = ok.getAsJsonArray("blocks").get(0).getAsJsonObject();
            assertEquals(24, hit.get("x").getAsInt());
            assertEquals(64, hit.get("y").getAsInt());
            assertEquals(0, hit.get("z").getAsInt());
            assertEquals("minecraft:oak_log", hit.get("id").getAsString());
            assertTrue(ok.get("boundsOnly").getAsBoolean());
            assertEquals(24, ok.get("effectiveRadius").getAsInt());
            assertTrue(ok.get("complete").getAsBoolean());
            assertFalse(ok.get("truncated").getAsBoolean());
            assertFalse(ok.get("resultLimitHit").getAsBoolean());
            assertEquals(0, ok.get("skippedCandidateSections").getAsInt());

            for (String query : List.of("id:['stone','iron_ore']", "tag:'#custom:stone_and_ore'")) {
                var mixed = evalJson(backend,"JSON.stringify(mc.world.findGatherBlocks({"+query+"}))");
                assertEquals(56,mixed.get("minY").getAsInt());
                assertEquals(1,mixed.getAsJsonArray("blocks").size());
            }

            // Empty and absent tags both fail registry lookup.
            for (String badTag : List.of("#custom:empty", "#custom:missing")) {
                JsonObject missingRes = evalJson(backend,
                        "JSON.stringify(mc.world.findGatherBlocks({tag: '" + badTag + "'}))");
                assertFalse(missingRes.get("ok").getAsBoolean(), badTag);
                assertEquals("unknown_id", missingRes.get("reason").getAsString(), badTag);
                assertEquals("Unknown block tag: " + badTag, missingRes.get("detail").getAsString(), badTag);
            }

            // Valid non-empty tag with zero matching blocks inside loaded bounds succeeds with empty hits.
            JsonObject noMatchTag = evalJson(backend, """
                    JSON.stringify(mc.world.findGatherBlocks({tag: '#custom:only_iron_ore', maxRadius: 16, maxCount: 1}))
                    """);
            assertEquals(56, noMatchTag.get("minY").getAsInt());
            assertEquals(0, noMatchTag.getAsJsonArray("blocks").size());
            assertTrue(noMatchTag.get("complete").getAsBoolean());
            assertFalse(noMatchTag.get("truncated").getAsBoolean());
            assertEquals(0, noMatchTag.get("unloadedChunks").getAsInt());

            JsonObject logTag = evalJson(backend, """
                    JSON.stringify(mc.world.findGatherBlocks({tag: '#minecraft:logs', maxRadius: 24, maxCount: 1}))
                    """);
            assertEquals(56, logTag.get("minY").getAsInt());
            assertEquals(1, logTag.getAsJsonArray("blocks").size());
            assertEquals(24, logTag.getAsJsonArray("blocks").get(0).getAsJsonObject().get("x").getAsInt());

            JsonObject bad = evalJson(backend, """
                    JSON.stringify(mc.world.findGatherBlocks({id: 'oak_log', maxRadius: 33}))
                    """);
            assertFalse(bad.get("ok").getAsBoolean());
            assertEquals("invalid_argument", bad.get("reason").getAsString());

            // Legacy positional findBlocks / findBlocksByTag coercion remains unchanged.
            JsonObject legacy = evalJson(backend, """
                    JSON.stringify(mc.world.findBlocks(['oak_log'], 24, 1))
                    """);
            assertEquals("[\"oak_log\"]", legacy.get("arg0").toString());
            assertEquals(24, legacy.get("arg1").getAsInt());
            assertEquals(1, legacy.get("arg2").getAsInt());

            JsonObject legacyTag = evalJson(backend, """
                    JSON.stringify(mc.world.findBlocksByTag(123, 16, 5))
                    """);
            assertEquals("123", legacyTag.get("arg0").getAsString());
            assertEquals(16, legacyTag.get("arg1").getAsInt());
            assertEquals(5, legacyTag.get("arg2").getAsInt());
        }
    }
}
