package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XaeroCacheTest {
    private static final String REGION = "-2_0.xwmc";
    private static final int X = -984;
    private static final int Z = 473;

    @TempDir Path dimension;

    @Test
    void readsSurfaceAndSavedCaveAtTheSameNegativeCoordinate() throws IOException {
        writeLayer(dimension, Integer.MAX_VALUE, 70, 70);
        writeLayer(dimension.resolve("caves/4"), 66, -11, -9);

        var surface = new XaeroCache.Layer(null, 70, null);
        var cave = new XaeroCache.Layer(66, -11, -9);
        assertEquals(List.of(surface, cave), XaeroCache.layers(dimension, X, Z, null));
        assertEquals(List.of(cave), XaeroCache.layers(dimension, X, Z, 66));
        assertTrue(XaeroCache.layers(dimension, X, Z, 65).isEmpty());
        assertTrue(XaeroCache.layers(dimension, X + 1, Z, null).isEmpty());
    }

    @Test
    void doesNotReadAnUnrelatedRegionOrAnUnrecognizedArchive() throws IOException {
        writeLayer(dimension, Integer.MAX_VALUE, 70, 70);
        assertTrue(XaeroCache.layers(dimension, X - 512, Z, null).isEmpty());

        try (ZipOutputStream zip = archive(dimension)) {
            zip.putNextEntry(new ZipEntry("cache.xaero"));
            new DataOutputStream(zip).writeInt(0x10017);
        }
        assertThrows(IOException.class, () -> XaeroCache.layers(dimension, X, Z, null));
    }

    @Test
    void readsAnAreaAcrossNegativeRegionBoundariesForOnlyTheSelectedLayer() throws IOException {
        writeLayer(dimension, Integer.MAX_VALUE, 70, 70, -513, -1);
        writeLayer(dimension, Integer.MAX_VALUE, 71, 72, -512, -1);
        writeLayer(dimension.resolve("caves/4"), 66, -11, -9, -512, -1);
        var surface = XaeroCache.area(dimension, -512, -1, 2, null);
        assertEquals(70, surface.height(-513, -1));
        assertEquals(71, surface.height(-512, -1));
        assertEquals(XaeroCache.NO_HEIGHT, surface.height(-511, -1));
        var cave = XaeroCache.area(dimension, -512, -1, 2, 66);
        assertEquals(-11, cave.height(-512, -1));
        assertEquals(XaeroCache.NO_HEIGHT, cave.height(-513, -1));
        assertEquals(XaeroCache.NO_HEIGHT, XaeroCache.area(dimension, -512, -1, 2, 65).height(-512, -1));
    }

    @Test
    void distinguishesMissingCacheRootAndEmptyDirectoryFromUnmappedArea() throws IOException {
        Path absent = dimension.resolve("does-not-exist");
        assertEquals(XaeroCache.Status.CACHE_MISSING, XaeroCache.readLayers(absent, X, Z, null).status());
        assertEquals(XaeroCache.Status.CACHE_MISSING, XaeroCache.readArea(absent, X, Z, 2, null).status());
        assertEquals(XaeroCache.Status.CACHE_MISSING, XaeroCache.readArea(absent, X, Z, 2, 66).status());

        ApiFailure missingPoint = assertThrows(ApiFailure.class,
                () -> XaeroMapTools.unwrap(XaeroCache.readLayers(absent, X, Z, null), (f, e) -> {}));
        assertEquals("cache_missing", missingPoint.reason());
        ApiFailure missingArea = assertThrows(ApiFailure.class,
                () -> XaeroMapTools.unwrap(XaeroCache.readArea(absent, X, Z, 2, null), (f, e) -> {}));
        assertEquals("cache_missing", missingArea.reason());

        // Existing dimension directory without cache_1 or numeric caves is still cache_missing.
        assertEquals(XaeroCache.Status.CACHE_MISSING, XaeroCache.readLayers(dimension, X, Z, null).status());
        assertEquals(XaeroCache.Status.CACHE_MISSING, XaeroCache.readArea(dimension, X, Z, 2, null).status());

        // Existing cache_1 without the requested region/tile is OK with empty/unmapped result.
        Files.createDirectories(dimension.resolve("cache_1"));
        var emptyLayers = XaeroCache.readLayers(dimension, X, Z, null);
        assertEquals(XaeroCache.Status.OK, emptyLayers.status());
        assertTrue(emptyLayers.value().isEmpty());
        var emptyArea = XaeroCache.readArea(dimension, X, Z, 2, null);
        assertEquals(XaeroCache.Status.OK, emptyArea.status());
        assertEquals(XaeroCache.NO_HEIGHT, emptyArea.value().height(X, Z));
        // Cave layer absent when surface cache exists is unmapped (OK), not cache_missing.
        var emptyCaveArea = XaeroCache.readArea(dimension, X, Z, 2, 66);
        assertEquals(XaeroCache.Status.OK, emptyCaveArea.status());
        assertEquals(XaeroCache.NO_HEIGHT, emptyCaveArea.value().height(X, Z));
    }

    @Test
    void bindsStrictlyToCurrentSaveAndDimensionWithoutReadingNeighbors() throws IOException {
        Path gameDir = dimension.resolve("game");
        Path currentWorld = dimension.resolve("saves/world-a");
        Path neighborWorld = dimension.resolve("saves/world-b");
        String overworld = "minecraft:overworld";
        String nether = "minecraft:the_nether";

        Path expected = XaeroMapTools.cacheRoot(gameDir, currentWorld, overworld);
        assertEquals(gameDir.resolve("xaero/world-map/world-a/null"), expected);
        assertEquals(gameDir.resolve("xaero/world-map/world-a/DIM-1"),
                XaeroMapTools.cacheRoot(gameDir, currentWorld, nether));

        // Populate neighboring save and neighboring dimension with valid archives.
        writeLayer(XaeroMapTools.cacheRoot(gameDir, neighborWorld, overworld), Integer.MAX_VALUE, 70, 70);
        writeLayer(XaeroMapTools.cacheRoot(gameDir, currentWorld, nether), Integer.MAX_VALUE, 80, 80);

        assertEquals(XaeroCache.Status.CACHE_MISSING, XaeroCache.readLayers(expected, X, Z, null).status());
        assertEquals(XaeroCache.Status.CACHE_MISSING, XaeroCache.readArea(expected, X, Z, 2, null).status());
    }

    @Test
    void reportsOkForKnownGoodAndAbsentTileWithinValidArchive() throws IOException {
        writeLayer(dimension, Integer.MAX_VALUE, 70, 70);
        writeLayer(dimension.resolve("caves/4"), 66, -11, -9);

        var okPoint = XaeroCache.readLayers(dimension, X, Z, null);
        assertEquals(XaeroCache.Status.OK, okPoint.status());
        assertEquals(List.of(new XaeroCache.Layer(null, 70, null), new XaeroCache.Layer(66, -11, -9)), okPoint.value());

        var absentTilePoint = XaeroCache.readLayers(dimension, X + 64, Z, null);
        assertEquals(XaeroCache.Status.OK, absentTilePoint.status());
        assertTrue(absentTilePoint.value().isEmpty());

        var okArea = XaeroCache.readArea(dimension, X, Z, 2, null);
        assertEquals(XaeroCache.Status.OK, okArea.status());
        assertEquals(70, okArea.value().height(X, Z));
        assertEquals(XaeroCache.NO_HEIGHT, okArea.value().height(X + 1, Z));
    }

    @Test
    void separatesWrongMagicFromTruncatedAndCorruptArchives() throws IOException {
        // Wrong magic -> UNSUPPORTED_FORMAT
        try (ZipOutputStream zip = archive(dimension)) {
            zip.putNextEntry(new ZipEntry("cache.xaero"));
            new DataOutputStream(zip).writeInt(0x10017);
        }
        var badPoint = XaeroCache.readLayers(dimension, X, Z, null);
        assertEquals(XaeroCache.Status.UNSUPPORTED_FORMAT, badPoint.status());
        assertEquals(0x10017, badPoint.formatVersion());
        var badArea = XaeroCache.readArea(dimension, X, Z, 2, null);
        assertEquals(XaeroCache.Status.UNSUPPORTED_FORMAT, badArea.status());
        assertEquals(0x10017, badArea.formatVersion());
        List<String> logged = new ArrayList<>();
        ApiFailure unsupported = assertThrows(ApiFailure.class,
                () -> XaeroMapTools.unwrap(badPoint, (f, e) -> logged.add(f)));
        assertEquals("unsupported_format", unsupported.reason());
        assertTrue(logged.isEmpty());

        // Truncated before full magic -> IO_OR_CORRUPT (must not guess unsupported_format)
        try (ZipOutputStream zip = archive(dimension)) {
            zip.putNextEntry(new ZipEntry("cache.xaero"));
            zip.write(new byte[]{0x00, 0x01});
        }
        assertIoOrCorrupt(dimension, logged);

        // Valid magic, truncated body -> IO_OR_CORRUPT
        try (ZipOutputStream zip = archive(dimension)) {
            zip.putNextEntry(new ZipEntry("cache.xaero"));
            new DataOutputStream(zip).writeInt(XaeroCache.TEXTURE_FORMAT);
        }
        assertIoOrCorrupt(dimension, logged);

        // Missing cache.xaero entry -> IO_OR_CORRUPT
        try (ZipOutputStream zip = archive(dimension)) {
            zip.putNextEntry(new ZipEntry("other.bin"));
            zip.write(new byte[]{1, 2, 3, 4});
        }
        assertIoOrCorrupt(dimension, logged);

        // Corrupt zip file -> IO_OR_CORRUPT
        Files.write(dimension.resolve("cache_1").resolve(REGION), new byte[]{0x50, 0x4b, 0x00, 0x00});
        assertIoOrCorrupt(dimension, logged);
    }

    @Test
    void reportsAccessErrorsAsIoOrCorruptInsteadOfMissingOrUnmapped() throws IOException {
        writeLayer(dimension, Integer.MAX_VALUE, 70, 70);
        writeLayer(dimension.resolve("caves/4"), 66, -11, -9);

        Path surfaceCache = dimension.resolve("cache_1");
        Path caves = dimension.resolve("caves");
        Path regionFile = surfaceCache.resolve(REGION);

        for (Path denied : List.of(dimension, surfaceCache, caves, regionFile)) {
            XaeroCache.FileAccess fs = new XaeroCache.FileAccess() {
                @Override
                public boolean isDirectory(Path path) throws IOException {
                    if (path.equals(denied)) throw new AccessDeniedException(path.toString());
                    return Files.isDirectory(path);
                }

                @Override
                public boolean isRegularFile(Path path) throws IOException {
                    if (path.equals(denied)) throw new AccessDeniedException(path.toString());
                    return Files.isRegularFile(path);
                }
            };
            var point = XaeroCache.readLayers(dimension, X, Z, null, fs);
            assertEquals(XaeroCache.Status.IO_OR_CORRUPT, point.status(), denied.toString());
            assertTrue(point.error() instanceof AccessDeniedException, denied.toString());

            Integer layer = denied.equals(caves) ? 66 : null;
            var area = XaeroCache.readArea(dimension, X, Z, 2, layer, fs);
            assertEquals(XaeroCache.Status.IO_OR_CORRUPT, area.status(), denied.toString());
            assertTrue(area.error() instanceof AccessDeniedException, denied.toString());
        }
    }

    private void assertIoOrCorrupt(Path dir, List<String> logged) {
        logged.clear();
        var point = XaeroCache.readLayers(dir, X, Z, null);
        assertEquals(XaeroCache.Status.IO_OR_CORRUPT, point.status());
        assertNotNull(point.error());
        var area = XaeroCache.readArea(dir, X, Z, 2, null);
        assertEquals(XaeroCache.Status.IO_OR_CORRUPT, area.status());
        assertNotNull(area.error());
        ApiFailure failure = assertThrows(ApiFailure.class, () -> XaeroMapTools.unwrap(point, (f, e) -> logged.add(f)));
        assertEquals("memory_io_error", failure.reason());
        assertEquals(1, logged.size());
    }

    private static void writeLayer(Path folder, int caveStart, int y, int topY) throws IOException {
        writeLayer(folder, caveStart, y, topY, X, Z);
    }

    private static void writeLayer(Path folder, int caveStart, int y, int topY, int x, int z) throws IOException {
        try (ZipOutputStream zip = archive(folder, (x >> 9) + "_" + (z >> 9) + ".xwmc")) {
            zip.putNextEntry(new ZipEntry("cache.xaero"));
            var data = new DataOutputStream(zip);
            data.writeInt(0x10018);
            data.writeInt(0);
            data.writeInt(0);
            data.writeInt(0);
            data.writeInt(caveStart);
            data.writeInt(30);
            data.writeByte(255); // No per-tile cache versions.
            data.writeInt(0); // No region biomes.
            writeTileHeader(data, 0); // Exercise skipping a stored tile before the target.
            data.write(new byte[16_384]);
            data.writeInt(0);
            writeTileHeader(data, ((x & 511) >> 6) << 4 | ((z & 511) >> 6));
            int position = (x & 63) + ((z & 63) << 6);
            writeHeights(data, y, position);
            writeHeights(data, topY, position);
            data.writeInt(0);
            data.writeByte(255);
        }
    }

    private static void writeTileHeader(DataOutputStream data, int tile) throws IOException {
        data.writeByte(tile);
        data.writeByte(0);
        data.writeInt(0);
        data.writeInt(0);
        data.writeBoolean(false);
    }

    private static void writeHeights(DataOutputStream data, int height, int position) throws IOException {
        for (int i = 0; i < 1024; i++) {
            long packed = i == position >> 2 ? (0x1000L | (height & 4095)) << ((position & 3) * 16) : 0;
            data.writeLong(packed);
        }
    }

    private static ZipOutputStream archive(Path folder) throws IOException {
        return archive(folder, REGION);
    }

    private static ZipOutputStream archive(Path folder, String region) throws IOException {
        return new ZipOutputStream(Files.newOutputStream(Files.createDirectories(folder.resolve("cache_1")).resolve(region)));
    }
}
