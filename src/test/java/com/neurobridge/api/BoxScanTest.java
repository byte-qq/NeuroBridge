package com.neurobridge.api;

import com.neurobridge.script.ScriptUndefined;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

class BoxScanTest {

    private static final class FakeSection implements BoxScan.SectionView<String> {
        private final boolean onlyAir;
        private final String defaultBlock;
        private final Map<Integer, String> cells = new HashMap<>();
        private final Set<String> palette = new HashSet<>();

        FakeSection(boolean onlyAir, String defaultBlock) {
            this.onlyAir = onlyAir;
            this.defaultBlock = defaultBlock;
            palette.add(defaultBlock);
        }

        FakeSection set(int lx, int ly, int lz, String id) {
            cells.put((lx << 8) | (lz << 4) | ly, id);
            palette.add(id);
            return this;
        }

        @Override
        public boolean hasOnlyAir() {
            return onlyAir;
        }

        @Override
        public boolean maybeHas(Predicate<String> predicate) {
            for (String id : palette) {
                if (predicate.test(id)) return true;
            }
            return false;
        }

        @Override
        public String getBlockState(int lx, int ly, int lz) {
            return cells.getOrDefault((lx << 8) | (lz << 4) | ly, defaultBlock);
        }
    }

    private static final class FakeChunkView implements BoxScan.ChunkView<String> {
        private final Set<Long> loaded = new HashSet<>();
        private final Map<String, FakeSection> sections = new HashMap<>();
        private final Set<Long> queriedChunks = new HashSet<>();

        private static long chunkKey(int cx, int cz) {
            return ((long) cx << 32) | (cz & 0xffffffffL);
        }

        FakeChunkView loadChunk(int cx, int cz) {
            loaded.add(chunkKey(cx, cz));
            return this;
        }

        FakeChunkView putSection(int cx, int cz, int sy, FakeSection section) {
            loadChunk(cx, cz);
            sections.put(cx + "," + sy + "," + cz, section);
            return this;
        }

        @Override
        public boolean isChunkLoaded(int cx, int cz) {
            queriedChunks.add(chunkKey(cx, cz));
            return loaded.contains(chunkKey(cx, cz));
        }

        @Override
        public BoxScan.SectionView<String> section(int cx, int cz, int sy) {
            return sections.get(cx + "," + sy + "," + cz);
        }
    }

    @Test
    void parsesSingleIdNormalizesCornersAndEnforcesExactVolumeCap() {
        var req = BoxScan.parseScanBox(new Object[]{"DIRT_PATH", 10.0, 65.0, -5.0, 2.0, 64.0, -10.0, 5.0});
        assertEquals("minecraft:dirt_path", req.id());
        assertEquals(2, req.minX());
        assertEquals(10, req.maxX());
        assertEquals(64, req.minY());
        assertEquals(65, req.maxY());
        assertEquals(-10, req.minZ());
        assertEquals(-5, req.maxZ());
        assertEquals(5, req.limit());

        // Single-cell box and omitted / undefined limit default to 3.
        var single = BoxScan.parseScanBox(new Object[]{"mod:custom", 0.0, 64.0, 0.0, 0.0, 64.0, 0.0});
        assertEquals("mod:custom", single.id());
        assertEquals(BoxScan.DEFAULT_LIMIT, single.limit());
        var undefLimit = BoxScan.parseScanBox(new Object[]{"stone", 0, 64, 0, 0, 64, 0, ScriptUndefined.VALUE});
        assertEquals(BoxScan.DEFAULT_LIMIT, undefLimit.limit());

        // Exact volume cap (100 x 10 x 100 = 100_000) succeeds; 100_001 fails.
        assertDoesNotThrow(() -> BoxScan.parseScanBox(new Object[]{"stone", 0, 0, 0, 99, 9, 99}));
        assertEquals(100_000, BoxScan.validateVolume(0, 0, 0, 99, 9, 99));
        assertThrows(ApiFailure.class, () -> BoxScan.parseScanBox(new Object[]{"stone", 0, 0, 0, 100_000, 0, 0}));
        assertThrows(ApiFailure.class, () -> BoxScan.validateVolume(0, 0, 0, 100_000, 0, 0));
    }

    @Test
    void rejectsMalformedIdsCoordinatesLimitsAndExtremeNumbers() {
        for (Object[] bad : new Object[][]{
                null,
                {"stone", 0, 0, 0, 0, 0},
                {"stone", 0, 0, 0, 0, 0, 0, 1, 2},
                {123, 0, 0, 0, 0, 0, 0},
                {"", 0, 0, 0, 0, 0, 0},
                {"stone,dirt", 0, 0, 0, 0, 0, 0},
                {"minecraft:", 0, 0, 0, 0, 0, 0},
                {"stone", 30_000_001, 0, 0, 30_000_001, 0, 0},
                {"stone", -30_000_001, 0, 0, -30_000_001, 0, 0},
                {"stone", Integer.MIN_VALUE, 0, 0, Integer.MAX_VALUE, 0, 0},
                {"stone", Double.NaN, 0, 0, 0, 0, 0},
                {"stone", Double.POSITIVE_INFINITY, 0, 0, 0, 0, 0},
                {"stone", 1.5, 0, 0, 2, 0, 0},
                {"stone", "1", 0, 0, 2, 0, 0},
                {"stone", 0, 0, 0, 0, 0, 0, 0},
                {"stone", 0, 0, 0, 0, 0, 0, 25},
                {"stone", 0, 0, 0, 0, 0, 0, 1.5},
                {"stone", 0, 0, 0, 0, 0, 0, "3"},
                {"stone", 0, 0, 0, 0, 0, 0, Boolean.TRUE},
        }) {
            ApiFailure ex = assertThrows(ApiFailure.class, () -> BoxScan.parseScanBox(bad));
            assertEquals("invalid_argument", ex.reason());
        }
    }

    @Test
    void rejectsOutOfBuildHeightBoxesInsteadOfClaimingComplete() {
        assertDoesNotThrow(() -> BoxScan.requireBuildHeight(-64, 319, -64, 320));
        assertEquals("out_of_bounds", assertThrows(ApiFailure.class,
                () -> BoxScan.requireBuildHeight(-65, 64, -64, 320)).reason());
        assertEquals("out_of_bounds", assertThrows(ApiFailure.class,
                () -> BoxScan.requireBuildHeight(64, 320, -64, 320)).reason());
    }

    @Test
    void handlesNegativeChunkBoundariesSampleFullVsTruncatedAndMissingChunks() {
        FakeChunkView view = new FakeChunkView();
        FakeSection cNeg2 = new FakeSection(false, "minecraft:stone").set(15, 0, 15, "minecraft:dirt_path");
        FakeSection cZero = new FakeSection(false, "minecraft:stone").set(0, 0, 0, "minecraft:dirt_path");
        view.putSection(-2, -2, 4, cNeg2);
        view.putSection(0, 0, 4, cZero);
        // Chunks (-1, -2), (-2, -1), etc. remain unloaded.

        var fullSample = BoxScan.traverse(-17, 64, -17, 0, 64, 0,
                false, "minecraft:dirt_path"::equals, 2, false, view, () -> {});
        assertEquals(2L, fullSample.count());
        assertEquals(2, fullSample.sample().size());
        assertArrayEquals(new int[]{-17, 64, -17}, fullSample.sample().get(0));
        assertArrayEquals(new int[]{0, 64, 0}, fullSample.sample().get(1));
        assertFalse(fullSample.truncated());
        assertFalse(fullSample.complete());
        assertEquals(7, fullSample.unloadedChunks()); // 3x3 = 9 chunks, 2 loaded, 7 distinct missing

        var truncated = BoxScan.traverse(-17, 64, -17, 0, 64, 0,
                false, "minecraft:dirt_path"::equals, 1, false, view, () -> {});
        assertEquals(2L, truncated.count());
        assertEquals(1, truncated.sample().size());
        assertTrue(truncated.truncated());
        assertFalse(truncated.complete());
        assertEquals(7, truncated.unloadedChunks());

        // Missing chunk with zero matches must still report complete=false.
        FakeChunkView emptyMissing = new FakeChunkView();
        var zero = BoxScan.traverse(0, 64, 0, 16, 64, 0,
                false, "minecraft:dirt_path"::equals, 3, false, emptyMissing, () -> {});
        assertEquals(0L, zero.count());
        assertTrue(zero.sample().isEmpty());
        assertFalse(zero.truncated());
        assertFalse(zero.complete());
        assertEquals(2, zero.unloadedChunks());
    }

    @Test
    void distinguishesAirCaveAirAndVoidAirInsideOnlyAirSections() {
        FakeChunkView view = new FakeChunkView();
        FakeSection mixed = new FakeSection(true, "minecraft:cave_air")
                .set(0, 0, 0, "minecraft:air")
                .set(1, 0, 0, "minecraft:void_air");
        view.putSection(0, 0, 0, mixed);

        var air = BoxScan.traverse(0, 0, 0, 3, 0, 0,
                true, "minecraft:air"::equals, 10, false, view, () -> {});
        assertEquals(1L, air.count());
        assertArrayEquals(new int[]{0, 0, 0}, air.sample().get(0));

        var cave = BoxScan.traverse(0, 0, 0, 3, 0, 0,
                true, "minecraft:cave_air"::equals, 10, false, view, () -> {});
        assertEquals(2L, cave.count());

        var voidAir = BoxScan.traverse(0, 0, 0, 3, 0, 0,
                true, "minecraft:void_air"::equals, 10, false, view, () -> {});
        assertEquals(1L, voidAir.count());
        assertArrayEquals(new int[]{1, 0, 0}, voidAir.sample().get(0));

        var solid = BoxScan.traverse(0, 0, 0, 3, 0, 0,
                false, "minecraft:dirt_path"::equals, 10, false, view, () -> {});
        assertEquals(0L, solid.count());
        assertTrue(solid.complete());
    }

    @Test
    void countsDenseMatchesPast5000WhileLegacyStopsEarly() {
        FakeChunkView view = new FakeChunkView();
        // Two full 16x16x16 sections = 8192 cells, all matching stone.
        view.putSection(0, 0, 4, new FakeSection(false, "minecraft:stone"));
        view.putSection(1, 0, 4, new FakeSection(false, "minecraft:stone"));

        var scan = BoxScan.traverse(0, 64, 0, 31, 79, 15,
                false, "minecraft:stone"::equals, 2, false, view, () -> {});
        assertEquals(8192L, scan.count());
        assertEquals(2, scan.sample().size());
        assertTrue(scan.truncated());
        assertTrue(scan.complete());
        assertEquals(0, scan.unloadedChunks());

        var legacy = BoxScan.traverse(0, 64, 0, 31, 79, 15,
                false, "minecraft:stone"::equals, BoxScan.MAX_LEGACY_RESULTS, true, view, () -> {});
        assertEquals(BoxScan.MAX_LEGACY_RESULTS, legacy.sample().size());
        assertEquals(BoxScan.MAX_LEGACY_RESULTS, legacy.count());
    }

    @Test
    void checksCancellationDuringTraversal() {
        FakeChunkView view = new FakeChunkView();
        view.putSection(0, 0, 4, new FakeSection(false, "minecraft:stone"));
        AtomicInteger checks = new AtomicInteger();
        ApiFailure ex = assertThrows(ApiFailure.class, () -> BoxScan.traverse(
                0, 64, 0, 15, 79, 15, false, "minecraft:stone"::equals, 3, false, view,
                () -> {
                    if (checks.incrementAndGet() >= 3) {
                        throw new ApiFailure("interrupted", "Box scan interrupted");
                    }
                }));
        assertEquals("interrupted", ex.reason());
    }
}
