package com.neurobridge.api;

import com.google.gson.JsonObject;
import com.neurobridge.mcp.GatherBounds;
import com.neurobridge.script.ScriptUndefined;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

class GatherPreScanTest {
    private static final int MIN_BUILD = -64;
    private static final int MAX_BUILD_EXCL = 320;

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

        @Override public boolean hasOnlyAir() { return onlyAir; }

        @Override public boolean maybeHas(Predicate<String> predicate) {
            for (String id : palette) {
                if (predicate.test(id)) return true;
            }
            return false;
        }

        int reads;
        @Override public String getBlockState(int lx, int ly, int lz) {
            reads++;
            return cells.getOrDefault((lx << 8) | (lz << 4) | ly, defaultBlock);
        }
    }

    private static final class FakeWorld implements BoxScan.ChunkView<String> {
        private final Set<Long> loaded = new HashSet<>();
        private final Map<String, FakeSection> sections = new HashMap<>();
        private final Set<Long> queriedChunks = new HashSet<>();
        private final Map<GatherPreScan.Pos, String> blocks = new HashMap<>();

        int reads() { return sections.values().stream().mapToInt(s -> s.reads).sum(); }
        static long chunkKey(int cx, int cz) {
            return ((long) cx << 32) | (cz & 0xffffffffL);
        }

        FakeWorld loadChunk(int cx, int cz) {
            loaded.add(chunkKey(cx, cz));
            return this;
        }

        FakeWorld loadRect(int minX, int maxX, int minZ, int maxZ) {
            for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
                for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                    loadChunk(cx, cz);
                }
            }
            return this;
        }

        FakeWorld put(int x, int y, int z, String id) {
            int cx = x >> 4, sy = y >> 4, cz = z >> 4;
            loadChunk(cx, cz);
            FakeSection section = sections.computeIfAbsent(cx + "," + sy + "," + cz,
                    k -> new FakeSection(false, "minecraft:air"));
            section.set(x & 15, y & 15, z & 15, id);
            blocks.put(new GatherPreScan.Pos(x, y, z), id);
            return this;
        }

        FakeWorld putSection(int cx, int cz, int sy, FakeSection section) {
            loadChunk(cx, cz);
            sections.put(cx + "," + sy + "," + cz, section);
            return this;
        }

        String idAt(GatherPreScan.Pos p) {
            return blocks.getOrDefault(p, "minecraft:air");
        }

        boolean wasQueried(int cx, int cz) {
            return queriedChunks.contains(chunkKey(cx, cz));
        }

        @Override public boolean isChunkLoaded(int cx, int cz) {
            queriedChunks.add(chunkKey(cx, cz));
            return loaded.contains(chunkKey(cx, cz));
        }

        @Override public BoxScan.SectionView<String> section(int cx, int cz, int sy) {
            return sections.get(cx + "," + sy + "," + cz);
        }
    }

    /** Reference mirror of legacy WorldApi.findMatchingBlocks cube search (unfiltered by disk/floor). */
    private static List<GatherPreScan.Pos> legacyCubeFind(
            FakeWorld world, int ox, int oy, int oz, int radius, int maxCount, Predicate<String> predicate) {
        int r = Math.max(1, Math.min(radius, 96));
        int minX = ox - r, maxX = ox + r;
        int minY = Math.max(MIN_BUILD, oy - r), maxY = Math.min(MAX_BUILD_EXCL - 1, oy + r);
        int minZ = oz - r, maxZ = oz + r;
        Comparator<GatherPreScan.Pos> nearest = Comparator
                .<GatherPreScan.Pos>comparingLong(p -> p.distSqr(ox, oy, oz))
                .thenComparingInt(GatherPreScan.Pos::x)
                .thenComparingInt(GatherPreScan.Pos::y)
                .thenComparingInt(GatherPreScan.Pos::z);
        PriorityQueue<GatherPreScan.Pos> pq = new PriorityQueue<>(nearest.reversed());
        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                if (!world.isChunkLoaded(cx, cz)) continue;
                for (int sy = minY >> 4; sy <= maxY >> 4; sy++) {
                    var sec = world.section(cx, cz, sy);
                    if (sec == null || sec.hasOnlyAir() || !sec.maybeHas(predicate)) continue;
                    for (int x = Math.max(minX, cx << 4); x <= Math.min(maxX, (cx << 4) + 15); x++) {
                        for (int y = Math.max(minY, sy << 4); y <= Math.min(MAX_BUILD_EXCL - 1, Math.min(maxY, (sy << 4) + 15)); y++) {
                            for (int z = Math.max(minZ, cz << 4); z <= Math.min(maxZ, (cz << 4) + 15); z++) {
                                if (!predicate.test(sec.getBlockState(x & 15, y & 15, z & 15))) continue;
                                var pos = new GatherPreScan.Pos(x, y, z);
                                if (pq.size() == maxCount && nearest.compare(pos, pq.element()) >= 0) continue;
                                if (pq.size() == maxCount) pq.remove();
                                pq.add(pos);
                            }
                        }
                    }
                }
            }
        }
        List<GatherPreScan.Pos> out = new ArrayList<>(pq);
        out.sort(nearest);
        return out;
    }

    @Test
    void rawCapBeforeFloorLosesBetaSevenNeighbor() {
        var world = new FakeWorld().loadRect(92,100,-28,-20);
        var raw = new ArrayList<GatherPreScan.Pos>();
        for (int i=0; i<512; i++) {
            var low = new GatherPreScan.Pos(96+i%16,48+i/256,-32+i/16%16);
            raw.add(low);
            world.put(low.x(), low.y(), low.z(), "stone");
        }
        var near = new GatherPreScan.Pos(94,62,-27);
        var bounds = new GatherBounds(96,65,-24,4,62,319);
        assertTrue(GatherPreScan.search(bounds,false,"stone"::equals,1,world).blocks().isEmpty());
        raw.add(near);
        world.put(94,62,-27,"stone");
        // Model FasterWorldScanner.limit before MineProcess.prune, not a game trace.
        assertEquals(0, raw.stream().limit(256).filter(pos -> pos.y()>=62).count());
        assertEquals(List.of(near), GatherPreScan.search(bounds,false,"stone"::equals,1,world).blocks());
        for (var other : List.of(new GatherBounds(96,65,-24,3,62,319), new GatherBounds(96,65,-24,4,63,319)))
            assertTrue(GatherPreScan.search(other,false,"stone"::equals,1,world).blocks().isEmpty());
    }

    private static GatherPreScan.Outcome drain(FakeWorld world, GatherPreScan.Pass pass, int units) {
        for (int ticks=0; ticks<100000; ticks++) {
            int before = world.reads();
            var state = pass.step(world, "coal"::equals, units, Long.MAX_VALUE, () -> false);
            assertTrue(world.reads()-before <= units);
            if (state != GatherPreScan.Status.PENDING) return pass.result();
        }
        throw new AssertionError("no progress");
    }

    @Test
    void slicedPriorityAndRefillKeepPinnedDisk() {
        var req = GatherPreScan.parse(new Object[]{Map.of("id","minecraft:coal_ore","maxRadius",16)});
        var bounds = GatherPreScan.resolveBounds(req,0,77,0,-64,320);
        assertEquals(69,bounds.minY());
        var world = new FakeWorld().loadRect(-16,16,-16,16).put(0,7,0,"coal").put(0,68,0,"coal")
                .put(17,77,0,"coal").put(4,76,0,"coal").put(11,77,0,"coal").put(-5,77,0,"coal").put(0,69,0,"coal");
        var origin = new GatherPreScan.Pos(0,77,0);
        var feet = new GatherPreScan.Pos(4,76,0);
        var first = drain(world,new GatherPreScan.Pass(bounds,origin,1,Set.of()),7);
        assertEquals(List.of(feet),first.blocks());
        assertTrue(first.truncated());
        var excluded = new HashSet<>(first.blocks());
        var next = drain(world,new GatherPreScan.Pass(bounds,feet,1,excluded),5);
        assertEquals(List.of(new GatherPreScan.Pos(11,77,0)),next.blocks());
        excluded.addAll(next.blocks());
        var last = drain(world,new GatherPreScan.Pass(bounds,feet,8,excluded),9);
        assertEquals(Set.of(new GatherPreScan.Pos(-5,77,0), new GatherPreScan.Pos(0,69,0)), Set.copyOf(last.blocks()));
        assertFalse(last.truncated());
        world.put(5,76,0,"coal");
        assertEquals(List.of(new GatherPreScan.Pos(5,76,0)),
                GatherPreScan.neighbors(bounds,feet,world,"coal"::equals,excluded));
    }

    @Test
    void boundedTicksReacquireAndCancel() {
        var bounds = new GatherBounds(0,70,0,16,64,79);
        var origin = new GatherPreScan.Pos(0,70,0);
        var world = new FakeWorld().loadRect(-16,16,-16,16);
        for (int density : List.of(0,1,2)) {
            if (density>0) world.putSection(density-1,0,4,new FakeSection(false,"coal"));
            var expected = GatherPreScan.search(bounds,false,"coal"::equals,5,world);
            assertEquals(expected, drain(world,new GatherPreScan.Pass(bounds,origin,5,Set.of()),3));
        }
        var pass = new GatherPreScan.Pass(bounds,origin,5,Set.of());
        int before = world.reads();
        while (world.reads()==before)
            assertEquals(GatherPreScan.Status.PENDING,pass.step(world,"coal"::equals,1,Long.MAX_VALUE,()->false));
        world.loaded.remove(FakeWorld.chunkKey(0,0));
        var end = drain(world,pass,2);
        assertFalse(end.complete());
        assertEquals(1,end.unloadedChunks());
        assertTrue(end.blocks().stream().allMatch(pos -> pos.x()>=16));
        var stale = new GatherPreScan.Pass(bounds,origin,1,Set.of());
        assertEquals(GatherPreScan.Status.CANCELLED,stale.step(world,"coal"::equals,1,1,()->true));
        assertThrows(IllegalStateException.class,stale::result);
    }

    @Test
    void reproducesLegacyDisagreementAndFiltersBeforeTruncation() {
        FakeWorld world = new FakeWorld().loadRect(-24, 24, -24, 24);
        // At radius 24: (23, 0, -9) has horiz distSqr=610 > 576 (OUTSIDE disk), 3D distSqr=610.
        // (24, 10, 0) has horiz distSqr=576 <= 576 (INSIDE disk), 3D distSqr=676.
        world.put(23, 64, -9, "minecraft:oak_log");
        world.put(24, 74, 0, "minecraft:oak_log");

        // Legacy cube search with maxCount=1 returns the out-of-circle log and hides the valid one.
        List<GatherPreScan.Pos> legacy = legacyCubeFind(world, 0, 64, 0, 24, 1, "minecraft:oak_log"::equals);
        assertEquals(List.of(new GatherPreScan.Pos(23, 64, -9)), legacy);

        // GatherPreScan filters out (23, 64, -9) BEFORE truncation, returning (24, 74, 0).
        var req = GatherPreScan.parse(new Object[]{Map.of("id", "minecraft:oak_log", "maxRadius", 24, "maxCount", 1)});
        var resolved = GatherPreScan.resolveBounds(
                req, 0, 64, 0, MIN_BUILD, MAX_BUILD_EXCL);
        var out = GatherPreScan.search(resolved, false, "minecraft:oak_log"::equals, req.maxCount(), world);
        assertEquals(List.of(new GatherPreScan.Pos(24, 74, 0)), out.blocks());
        assertTrue(out.complete());
        assertFalse(out.truncated());
        assertFalse(out.resultLimitHit());
        assertEquals(0, out.unloadedChunks());

    }

    @Test
    void matchesGatherBoundsInclusiveDiskAtRadius24AndNegativeFractionalOrigin() {
        FakeWorld world = new FakeWorld().loadRect(-26, 26, -26, 26);
        GatherBounds ref = new GatherBounds(0, 64, 0, 24, 56, 319);
        world.put(24, 64, 0, "minecraft:oak_log");   // 576 <= 576 IN
        world.put(0, 64, -24, "minecraft:oak_log");  // 576 <= 576 IN
        world.put(23, 64, -9, "minecraft:oak_log");  // 610 > 576 OUT
        world.put(-24, 64, -1, "minecraft:oak_log"); // 577 > 576 OUT
        assertTrue(ref.withinRadius(24, 0));
        assertTrue(ref.withinRadius(0, -24));
        assertFalse(ref.withinRadius(23, -9));
        assertFalse(ref.withinRadius(-24, -1));

        var req = GatherPreScan.parse(new Object[]{Map.of("id", "oak_log", "maxRadius", 24)});
        var resolved = GatherPreScan.resolveBounds(
                req, 0, 64, 0, MIN_BUILD, MAX_BUILD_EXCL);
        var out = GatherPreScan.search(resolved, false, "minecraft:oak_log"::equals, req.maxCount(), world);
        assertEquals(List.of(
                new GatherPreScan.Pos(0, 64, -24),
                new GatherPreScan.Pos(24, 64, 0)), out.blocks());

        // Negative fractional origin (-0.1, 64.0, -0.9) floors to (-1, 64, -1), NOT (0, 64, 0).
        int[] origin = GatherPreScan.floorOrigin(-0.1, 64.0, -0.9);
        assertArrayEquals(new int[]{-1, 64, -1}, origin);

        FakeWorld negWorld = new FakeWorld().loadRect(-28, 28, -28, 28);
        negWorld.put(23, 64, -1, "minecraft:oak_log");  // dx from -1 is 24 -> IN (dx from 0 would be 23)
        negWorld.put(24, 64, -1, "minecraft:oak_log");  // dx from -1 is 25 -> OUT (dx from 0 would be 24)
        negWorld.put(-25, 64, -1, "minecraft:oak_log"); // dx from -1 is -24 -> IN
        negWorld.put(-26, 64, -1, "minecraft:oak_log"); // dx from -1 is -25 -> OUT
        negWorld.put(22, 64, -10, "minecraft:oak_log"); // offset (23, -9) from (-1,-1) -> OUT

        var negResolved = GatherPreScan.resolveBounds(
                req, origin[0], origin[1], origin[2], MIN_BUILD, MAX_BUILD_EXCL);
        var negOut = GatherPreScan.search(
                negResolved, false, "minecraft:oak_log"::equals, req.maxCount(), negWorld);
        assertEquals(List.of(
                new GatherPreScan.Pos(-25, 64, -1),
                new GatherPreScan.Pos(23, 64, -1)), negOut.blocks());
    }

    @Test
    void rejectsMalformedOptionsAndLimits() {
        List<Object[]> badCalls = new ArrayList<>();
        badCalls.add(null);
        badCalls.add(new Object[]{});
        badCalls.add(new Object[]{Map.of("id", "stone"), Map.of()});
        badCalls.add(new Object[]{"stone"});
        badCalls.add(new Object[]{Map.of("id", "stone", "unknown", 1)});
        badCalls.add(new Object[]{Map.of()});
        badCalls.add(new Object[]{Map.of("id", "stone", "tag", "logs")});
        badCalls.add(new Object[]{Map.of("id", "")});
        badCalls.add(new Object[]{Map.of("id", List.of())});
        badCalls.add(new Object[]{Map.of("id", List.of("stone", 42))});
        badCalls.add(new Object[]{Map.of("id", "minecraft:")});
        badCalls.add(new Object[]{Map.of("tag", "   ")});
        badCalls.add(new Object[]{Map.of("tag", "#minecraft:logs", "item", "oak_log")});
        badCalls.add(new Object[]{Map.of("id", List.of("stone", "cobblestone"), "item", "cobblestone")});
        badCalls.add(new Object[]{Map.of("id", "stone", "item", "")});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxRadius", 0)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxRadius", -1)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxRadius", 33)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxRadius", 96)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxRadius", 16.5)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxRadius", Double.NaN)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxRadius", Double.POSITIVE_INFINITY)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxRadius", "16")});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxRadius", true)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxCount", 0)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxCount", -5)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxCount", 5001)});
        badCalls.add(new Object[]{Map.of("id", "stone", "maxCount", 1.5)});
        badCalls.add(new Object[]{Map.of("id", "stone", "minY", 1.5)});
        badCalls.add(new Object[]{Map.of("id", "stone", "minY", "72")});
        badCalls.add(new Object[]{Map.of("id", "stone", "minY", 80, "maxY", 70)});
        badCalls.add(new Object[]{Map.of("id", "stone", "includeId", "true")});

        for (Object[] bad : badCalls) {
            ApiFailure ex = assertThrows(ApiFailure.class, () -> GatherPreScan.parse(bad),
                    () -> "Expected invalid_argument for " + java.util.Arrays.toString(bad));
            assertEquals("invalid_argument", ex.reason());
        }

        // Valid optional undefined/null fields, comma-separated ids, and tag form.
        Map<String, Object> withUndef = new LinkedHashMap<>();
        withUndef.put("id", "STONE, cobblestone");
        withUndef.put("minY", ScriptUndefined.VALUE);
        withUndef.put("maxY", null);
        var parsedIds = GatherPreScan.parse(new Object[]{withUndef});
        assertEquals(List.of("minecraft:stone", "minecraft:cobblestone"), parsedIds.ids());
        assertEquals(GatherBounds.DEFAULT_MAX_RADIUS, parsedIds.maxRadius());
        assertEquals(GatherPreScan.DEFAULT_MAX_COUNT, parsedIds.maxCount());
        assertFalse(parsedIds.includeId());

        var parsedTag = GatherPreScan.parse(new Object[]{Map.of("tag", " #minecraft:logs ", "includeId", true)});
        assertEquals("#minecraft:logs", parsedTag.tag());
        assertTrue(parsedTag.includeId());
    }

    @Test
    void handlesUnloadedChunksDiskPruningScanBudgetResultCapsAndEmptyWorld() {
        // Chunk (-2, -2) is completely outside the radius-16 disk centered at (0,0) -> never queried or counted!
        // Chunk (1, 0) intersects disk and is unloaded -> counted once, complete=false.
        FakeWorld sparse = new FakeWorld();
        sparse.put(0, 64, 0, "minecraft:oak_log");
        var bounds16 = new GatherBounds(0, 64, 0, 16, 56, 319);
        var sparseOut = GatherPreScan.search(bounds16, false, "minecraft:oak_log"::equals, 10, sparse);
        assertEquals(List.of(new GatherPreScan.Pos(0, 64, 0)), sparseOut.blocks());
        assertFalse(sparseOut.complete());
        assertFalse(sparseOut.scanLimitHit());
        assertTrue(sparseOut.unloadedChunks() > 0);
        assertFalse(sparse.wasQueried(-2, -2));

        // Scan budget hit inside a section sets scanLimitHit=true, complete=false, truncated=true.
        FakeWorld dense = new FakeWorld();
        dense.putSection(0, 0, 4, new FakeSection(false, "minecraft:stone"));
        dense.putSection(1, 0, 4, new FakeSection(false, "minecraft:stone"));
        var budgetOut = GatherPreScan.search(
                new GatherBounds(0, 64, 0, 16, 64, 79), false, "minecraft:stone"::equals, 10, dense, 5L);
        assertTrue(budgetOut.scanLimitHit());
        assertFalse(budgetOut.complete());
        assertTrue(budgetOut.truncated());
        assertEquals(5L, budgetOut.scannedBlocks());
        assertEquals(1, budgetOut.skippedCandidateSections());

        // maxCount=1 with two valid matches in the same section sets resultLimitHit=true, truncated=true, complete=true.
        FakeWorld twoSame = new FakeWorld().loadRect(-16, 16, -16, 16);
        twoSame.put(1, 64, 0, "minecraft:oak_log");
        twoSame.put(3, 64, 0, "minecraft:oak_log");
        var sameOut = GatherPreScan.search(bounds16, false, "minecraft:oak_log"::equals, 1, twoSame);
        assertEquals(List.of(new GatherPreScan.Pos(1, 64, 0)), sameOut.blocks());
        assertTrue(sameOut.resultLimitHit());
        assertTrue(sameOut.truncated());
        assertTrue(sameOut.complete());

        // maxCount=1 with valid matches in separate sections: tie-break replaces match; strictly farther section is skipped.
        FakeWorld twoSections = new FakeWorld().loadRect(-16, 16, -16, 16);
        twoSections.put(1, 64, 0, "minecraft:oak_log");
        twoSections.put(-1, 64, 0, "minecraft:oak_log");
        var secOut = GatherPreScan.search(bounds16, false, "minecraft:oak_log"::equals, 1, twoSections);
        assertEquals(List.of(new GatherPreScan.Pos(-1, 64, 0)), secOut.blocks());
        assertTrue(secOut.resultLimitHit());
        assertTrue(secOut.truncated());
        assertTrue(secOut.complete());

        FakeWorld farSection = new FakeWorld().loadRect(-16, 16, -16, 16);
        farSection.put(0, 64, 0, "minecraft:oak_log");
        farSection.put(-2, 64, 0, "minecraft:oak_log");
        var farOut = GatherPreScan.search(bounds16, false, "minecraft:oak_log"::equals, 1, farSection);
        assertEquals(List.of(new GatherPreScan.Pos(0, 64, 0)), farOut.blocks());
        assertEquals(1, farOut.skippedCandidateSections());
        assertTrue(farOut.truncated());
        assertTrue(farOut.complete());

        // Empty fully-loaded world.
        FakeWorld empty = new FakeWorld().loadRect(-16, 16, -16, 16);
        var emptyOut = GatherPreScan.search(bounds16, false, "minecraft:oak_log"::equals, 10, empty);
        assertTrue(emptyOut.blocks().isEmpty());
        assertTrue(emptyOut.complete());
        assertFalse(emptyOut.truncated());
        assertEquals(0, emptyOut.unloadedChunks());
        assertFalse(emptyOut.scanLimitHit());
        assertFalse(emptyOut.resultLimitHit());

        // Mixed air section honours matchesAnyAir.
        FakeWorld airWorld = new FakeWorld().loadRect(-16, 16, -16, 16);
        airWorld.putSection(0, 0, 4, new FakeSection(true, "minecraft:cave_air").set(1, 0, 0, "minecraft:air"));
        var airOut = GatherPreScan.search(
                new GatherBounds(0, 64, 0, 1, 64, 64), true, "minecraft:air"::equals, 10, airWorld);
        assertEquals(List.of(new GatherPreScan.Pos(1, 64, 0)), airOut.blocks());

        // includeId=true attaches block id; includeId=false omits it; boundsOnly=true always set.
        var incReq = GatherPreScan.parse(new Object[]{Map.of("id", "oak_log", "maxRadius", 16, "includeId", true)});
        var incRes = GatherPreScan.resolveBounds(
                incReq, 0, 64, 0, MIN_BUILD, MAX_BUILD_EXCL);
        JsonObject withId = GatherPreScan.toJson(incRes,
                new GatherPreScan.Outcome(List.of(new GatherPreScan.Pos(1, 64, 0)), false, 16, false, false, 0, 0, 1),
                true, p -> "minecraft:oak_log");
        assertEquals("minecraft:oak_log", withId.getAsJsonArray("blocks").get(0).getAsJsonObject().get("id").getAsString());
        assertTrue(withId.get("boundsOnly").getAsBoolean());

        JsonObject withoutId = GatherPreScan.toJson(incRes,
                new GatherPreScan.Outcome(List.of(new GatherPreScan.Pos(1, 64, 0)), false, 16, false, false, 0, 0, 1),
                false, p -> "minecraft:oak_log");
        assertFalse(withoutId.getAsJsonArray("blocks").get(0).getAsJsonObject().has("id"));
    }


    @Test void freeSlotDoesNotLoseNeighborSuffix() {
        var world = new FakeWorld().loadRect(-8,8,-8,8);
        var bounds = new GatherBounds(0,64,0,8,64,70);
        var pages = new GatherPages<String>(bounds,"ore"::equals);
        var center = new GatherPreScan.Pos(0,64,0);
        world.put(0,64,0,"ore");
        for (int i=0;i<63;i++) world.put(i%9-4,66,i/9-3,"ore");
        var first = new ArrayList<GatherPreScan.Pos>();
        for (int i=0; i<100 && first.size()<64; i++) first.addAll(pages.poll(world,64,List.of()).getValue());
        assertEquals(64,first.size());
        assertTrue(first.remove(center));
        world.put(0,64,0,"air").put(1,64,0,"ore").put(-1,64,0,"ore").put(0,64,1,"ore").put(0,64,-1,"ore");
        var delivered = new HashSet<GatherPreScan.Pos>();
        for (int i=0; i<4; i++) {
            var next = pages.poll(world,1,i==0?List.of(center):List.of());
            assertEquals(1,next.getValue().size());
            assertTrue(delivered.add(next.getValue().get(0)));
            assertEquals(i==3?"exhausted":"more",next.getKey());
        }
        assertEquals(68,pages.delivered());
    }

    @Test void explicitBoundsAreSharedAcrossResourceTypes() {
        for (String id : List.of("oak_log","stone","iron_ore","custom:ore")) {
            var req = GatherPreScan.parse(new Object[]{Map.of("id",id,"minY",40,"maxRadius",32)});
            var b = GatherPreScan.resolveBounds(req,94,79,-2,-64,320);
            assertTrue(b.contains(93,65,-1));
            assertTrue(b.contains(95,70,-14));
            assertTrue(b.contains(126,40,-2));
            assertFalse(b.contains(126,40,-1));
            assertFalse(b.contains(94,39,-2));
            assertThrows(ApiFailure.class,()->GatherPreScan.resolveBounds(req,94,79,-2,50,320));
        }
    }

    @Test void implicitAndExplicitSourcesMatchItemOrder() {
        var both = GatherPreScan.parse(new Object[]{Map.of("item","raw_iron")});
        assertEquals(List.of("minecraft:iron_ore","minecraft:deepslate_iron_ore"),both.ids());
        var one = GatherPreScan.parse(new Object[]{Map.of("item","raw_iron","id","example:iron")});
        assertEquals(List.of("example:iron"),one.ids());
        assertEquals(List.of("minecraft:oak_log"),GatherPreScan.sources("minecraft:oak_log"));
    }
}
