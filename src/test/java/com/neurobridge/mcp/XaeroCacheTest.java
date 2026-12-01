package com.neurobridge.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
