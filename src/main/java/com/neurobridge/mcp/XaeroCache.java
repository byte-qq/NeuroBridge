package com.neurobridge.mcp;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipFile;

/** Reads the leaf texture cache written by Xaero World Map 1.39.9. */
final class XaeroCache {
    private static final int TEXTURE_FORMAT = 0x10018;
    private static final int END = 255;
    static final int NO_HEIGHT = 32767;
    private static final int SURFACE = Integer.MAX_VALUE;
    private static final int HEIGHT_WORDS = 1024;
    private static final int MAX_CACHE_BYTES = 4 * 1024 * 1024;

    private XaeroCache() {}

    record Layer(Integer topY, int y, Integer topBlockY) {}

    record Area(int minX, int minZ, int width, int[] values) {
        int height(int x, int z) {
            return values[(z - minZ) * width + x - minX];
        }
    }

    static Area area(Path dimension, int x, int z, int radius, Integer topY) throws IOException {
        int width = radius * 2 + 1;
        int[] values = new int[width * width];
        Arrays.fill(values, NO_HEIGHT);
        Area area = new Area(x - radius, z - radius, width, values);
        List<Path> folders;
        if (topY == null) {
            folders = List.of(dimension);
        } else if (Files.isDirectory(dimension.resolve("caves"))) {
            try (var dirs = Files.list(dimension.resolve("caves"))) {
                folders = dirs.filter(path -> Files.isDirectory(path)
                        && path.getFileName().toString().matches("-?[0-9]{1,10}")).sorted().toList();
            }
        } else {
            return area;
        }

        for (int rz = (z - radius) >> 9; rz <= (z + radius) >> 9; rz++) {
            for (int rx = (x - radius) >> 9; rx <= (x + radius) >> 9; rx++) {
                for (Path folder : folders) {
                    Path file = folder.resolve("cache_1").resolve(rx + "_" + rz + ".xwmc");
                    if (!Files.isRegularFile(file)) continue;
                    int originX = rx << 9;
                    int originZ = rz << 9;
                    readArchive(file, input -> {
                        readArea(input, area, originX, originZ, topY);
                        return null;
                    });
                }
            }
        }
        return area;
    }

    static List<Layer> layers(Path dimension, int x, int z, Integer topY) throws IOException {
        String region = (x >> 9) + "_" + (z >> 9) + ".xwmc";
        List<Layer> result = new ArrayList<>();
        Path caves = dimension.resolve("caves");
        if (topY == null) add(result, dimension.resolve("cache_1").resolve(region), x, z, null);
        if (Files.isDirectory(caves)) {
            try (var dirs = Files.list(caves)) {
                for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                    if (dir.getFileName().toString().matches("-?[0-9]{1,10}")) {
                        add(result, dir.resolve("cache_1").resolve(region), x, z, topY);
                    }
                }
            }
        }
        result.sort(Comparator.comparing(Layer::topY, Comparator.nullsFirst(Comparator.reverseOrder())));
        return result;
    }

    private static void add(List<Layer> result, Path file, int x, int z, Integer topY) throws IOException {
        if (!Files.isRegularFile(file)) return;
        Layer layer = readArchive(file, input -> read(input, x, z, topY));
        if (layer != null && !result.contains(layer)) result.add(layer);
    }

    @FunctionalInterface
    private interface CacheReader<T> {
        T read(DataInputStream input) throws IOException;
    }

    private static <T> T readArchive(Path file, CacheReader<T> reader) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            var entry = zip.getEntry("cache.xaero");
            if (entry == null || entry.getSize() < 0 || entry.getSize() > MAX_CACHE_BYTES) {
                throw new IOException("Invalid Xaero texture archive: " + file.getFileName());
            }
            try (var input = new DataInputStream(new BufferedInputStream(zip.getInputStream(entry)))) {
                return reader.read(input);
            }
        }
    }

    static Layer read(DataInputStream input, int x, int z, Integer requestedTopY) throws IOException {
        int start = readStart(input);
        Integer topY = start == SURFACE ? null : start;
        if (requestedTopY != null && !requestedTopY.equals(topY)) return null;
        skipRegionPalette(input);

        int targetTile = ((x & 511) >> 6) << 4 | ((z & 511) >> 6);
        int index = (x & 63) + ((z & 63) << 6);
        for (int tile; (tile = input.readUnsignedByte()) != END;) {
            skipColours(input);
            if (tile == targetTile) {
                input.skipNBytes(8L * (index >> 2));
                int y = height(input.readLong(), index);
                input.skipNBytes(8L * (HEIGHT_WORDS - 1));
                int top = height(input.readLong(), index);
                return y == NO_HEIGHT ? null : new Layer(topY, y, top == NO_HEIGHT || top == y ? null : top);
            }
            input.skipNBytes(16L * HEIGHT_WORDS);
            skipTilePalette(input);
        }
        return null;
    }

    private static void readArea(DataInputStream input, Area area, int x, int z, Integer topY) throws IOException {
        if (readStart(input) != (topY == null ? SURFACE : topY)) return;
        skipRegionPalette(input);
        for (int tile; (tile = input.readUnsignedByte()) != END;) {
            int tileX = x + ((tile >> 4) << 6);
            int tileZ = z + ((tile & 15) << 6);
            int fromX = Math.max(tileX, area.minX());
            int fromZ = Math.max(tileZ, area.minZ());
            int toX = Math.min(tileX + 64, area.minX() + area.width());
            int toZ = Math.min(tileZ + 64, area.minZ() + area.width());
            skipColours(input);
            if (fromX >= toX || fromZ >= toZ) {
                input.skipNBytes(8L * HEIGHT_WORDS);
            } else {
                for (int dz = 0; dz < 64; dz++) {
                    for (int dx = 0; dx < 64; dx += 4) {
                        long packed = input.readLong();
                        int worldZ = tileZ + dz;
                        if (worldZ < fromZ || worldZ >= toZ) continue;
                        for (int i = 0; i < 4; i++) {
                            int worldX = tileX + dx + i;
                            if (worldX < fromX || worldX >= toX) continue;
                            int y = height(packed, i);
                            if (y != NO_HEIGHT) {
                                area.values()[(worldZ - area.minZ()) * area.width() + worldX - area.minX()] = y;
                            }
                        }
                    }
                }
            }
            input.skipNBytes(8L * HEIGHT_WORDS);
            skipTilePalette(input);
        }
    }

    private static int readStart(DataInputStream input) throws IOException {
        if (input.readInt() != TEXTURE_FORMAT) throw new IOException("Unsupported Xaero texture format");
        input.skipNBytes(12);
        int start = input.readInt();
        input.readInt(); // Cave depth.
        return start;
    }

    private static void skipRegionPalette(DataInputStream input) throws IOException {
        while (input.readUnsignedByte() != END) input.readInt();
        int biomes = bounded(input.readInt(), 4096);
        for (int i = 0; i < biomes; i++) {
            if (input.readUnsignedByte() != END) input.readUTF();
        }
    }

    private static void skipColours(DataInputStream input) throws IOException {
        input.readUnsignedByte(); // Colour buffer compression flag.
        input.readInt(); // Colour buffer format.
        input.skipNBytes(bounded(input.readInt(), 16_384));
        input.readBoolean(); // Colour buffer includes light.
    }

    private static void skipTilePalette(DataInputStream input) throws IOException {
        int palette = bounded(input.readInt(), 4096);
        for (int i = 0; i < palette; i++) {
            if (input.readInt() != -1) input.readUnsignedShort();
        }
        if (palette > 0 && input.readUnsignedByte() == 1) input.skipNBytes(8L * HEIGHT_WORDS);
    }

    private static int height(long packed, int index) {
        int value = ((int) (packed >>> ((index & 3) * 16))) & 0xFFFF;
        return value >>> 12 == 0 ? NO_HEIGHT : ((short) (value << 4)) >> 4;
    }

    private static int bounded(int size, int max) throws IOException {
        if (size < 0 || size > max) throw new IOException("Invalid size in Xaero texture");
        return size;
    }
}
