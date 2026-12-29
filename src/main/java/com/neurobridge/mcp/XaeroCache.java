package com.neurobridge.mcp;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipFile;

/** Reads the leaf texture cache written by Xaero World Map 1.39.9. */
final class XaeroCache {
    static final int TEXTURE_FORMAT = 0x10018;
    private static final int END = 255;
    static final int NO_HEIGHT = 32767;
    private static final int SURFACE = Integer.MAX_VALUE;
    private static final int HEIGHT_WORDS = 1024;
    static final int MAX_CACHE_BYTES = 4 * 1024 * 1024;

    private XaeroCache() {}

    enum Status {
        OK,
        CACHE_MISSING,
        UNSUPPORTED_FORMAT,
        IO_OR_CORRUPT
    }

    record Outcome<T>(Status status, T value, Integer formatVersion, IOException error) {
        static <T> Outcome<T> ok(T value) {
            return new Outcome<>(Status.OK, value, null, null);
        }

        static <T> Outcome<T> missing() {
            return new Outcome<>(Status.CACHE_MISSING, null, null, null);
        }

        static <T> Outcome<T> unsupported(int formatVersion) {
            return new Outcome<>(Status.UNSUPPORTED_FORMAT, null, formatVersion, null);
        }

        static <T> Outcome<T> ioError(IOException error) {
            return new Outcome<>(Status.IO_OR_CORRUPT, null, null, error);
        }
    }

    record Layer(Integer topY, int y, Integer topBlockY) {}

    record Area(int minX, int minZ, int width, int[] values) {
        int height(int x, int z) {
            return values[(z - minZ) * width + x - minX];
        }
    }

    private static final class UnsupportedFormatException extends IOException {
        final int formatVersion;

        UnsupportedFormatException(int formatVersion) {
            super(String.format("Unsupported Xaero texture format 0x%x (expected 0x%x)", formatVersion, TEXTURE_FORMAT));
            this.formatVersion = formatVersion;
        }
    }

    private static final class BoundedInputStream extends FilterInputStream {
        private long remaining;

        BoundedInputStream(InputStream in, long limit) {
            super(in);
            this.remaining = limit;
        }

        private void consume(long count) throws IOException {
            if (count > remaining) throw new IOException("Xaero cache entry exceeds " + MAX_CACHE_BYTES + " bytes");
            remaining -= count;
        }

        @Override
        public int read() throws IOException {
            int value = in.read();
            if (value >= 0) consume(1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0) {
                int probe = in.read();
                if (probe == -1) return -1;
                throw new IOException("Xaero cache entry exceeds " + MAX_CACHE_BYTES + " bytes");
            }
            int read = in.read(buffer, offset, (int) Math.min(length, remaining));
            if (read > 0) consume(read);
            return read;
        }

        @Override
        public long skip(long requested) throws IOException {
            if (requested <= 0) return 0;
            long skipped = in.skip(Math.min(requested, remaining));
            if (skipped > 0) consume(skipped);
            return skipped;
        }
    }

    static Area area(Path dimension, int x, int z, int radius, Integer topY) throws IOException {
        Outcome<Area> outcome = readArea(dimension, x, z, radius, topY);
        return switch (outcome.status()) {
            case OK -> outcome.value();
            case CACHE_MISSING -> emptyArea(x, z, radius);
            case UNSUPPORTED_FORMAT -> throw new UnsupportedFormatException(outcome.formatVersion());
            case IO_OR_CORRUPT -> throw outcome.error();
        };
    }

    interface FileAccess {
        boolean isDirectory(Path path) throws IOException;
        boolean isRegularFile(Path path) throws IOException;
    }

    private static final FileAccess DEFAULT_FS = new FileAccess() {
        @Override
        public boolean isDirectory(Path path) throws IOException {
            try {
                return Files.readAttributes(path, BasicFileAttributes.class).isDirectory();
            } catch (NoSuchFileException missing) {
                return false;
            }
        }

        @Override
        public boolean isRegularFile(Path path) throws IOException {
            try {
                return Files.readAttributes(path, BasicFileAttributes.class).isRegularFile();
            } catch (NoSuchFileException missing) {
                return false;
            }
        }
    };

    static Outcome<Area> readArea(Path dimension, int x, int z, int radius, Integer topY) {
        return readArea(dimension, x, z, radius, topY, DEFAULT_FS);
    }

    static Outcome<Area> readArea(Path dimension, int x, int z, int radius, Integer topY, FileAccess fs) {
        Area area = emptyArea(x, z, radius);
        List<Path> folders;
        try {
            if (!fs.isDirectory(dimension)) return Outcome.missing();
            if (topY == null) {
                if (!fs.isDirectory(dimension.resolve("cache_1"))) return Outcome.missing();
                folders = List.of(dimension);
            } else {
                Path caves = dimension.resolve("caves");
                if (fs.isDirectory(caves)) {
                    folders = numericDirs(caves, fs);
                    if (!anyHasCache(folders, fs) && !fs.isDirectory(dimension.resolve("cache_1"))) {
                        return Outcome.missing();
                    }
                } else if (fs.isDirectory(dimension.resolve("cache_1"))) {
                    return Outcome.ok(area);
                } else {
                    return Outcome.missing();
                }
            }

            for (int rz = (z - radius) >> 9; rz <= (z + radius) >> 9; rz++) {
                for (int rx = (x - radius) >> 9; rx <= (x + radius) >> 9; rx++) {
                    for (Path folder : folders) {
                        Path file = folder.resolve("cache_1").resolve(rx + "_" + rz + ".xwmc");
                        if (!fs.isRegularFile(file)) continue;
                        int originX = rx << 9;
                        int originZ = rz << 9;
                        readArchive(file, input -> {
                            readAreaData(input, area, originX, originZ, topY);
                            return null;
                        });
                    }
                }
            }
            return Outcome.ok(area);
        } catch (UnsupportedFormatException unsupported) {
            return Outcome.unsupported(unsupported.formatVersion);
        } catch (IOException error) {
            return Outcome.ioError(error);
        }
    }

    static List<Layer> layers(Path dimension, int x, int z, Integer topY) throws IOException {
        Outcome<List<Layer>> outcome = readLayers(dimension, x, z, topY);
        return switch (outcome.status()) {
            case OK -> outcome.value();
            case CACHE_MISSING -> List.of();
            case UNSUPPORTED_FORMAT -> throw new UnsupportedFormatException(outcome.formatVersion());
            case IO_OR_CORRUPT -> throw outcome.error();
        };
    }

    static Outcome<List<Layer>> readLayers(Path dimension, int x, int z, Integer topY) {
        return readLayers(dimension, x, z, topY, DEFAULT_FS);
    }

    static Outcome<List<Layer>> readLayers(Path dimension, int x, int z, Integer topY, FileAccess fs) {
        String region = (x >> 9) + "_" + (z >> 9) + ".xwmc";
        List<Layer> result = new ArrayList<>();
        Path surfaceCache = dimension.resolve("cache_1");
        Path caves = dimension.resolve("caves");
        try {
            if (!fs.isDirectory(dimension)) return Outcome.missing();
            boolean hasSurface = fs.isDirectory(surfaceCache);
            List<Path> caveDirs = fs.isDirectory(caves) ? numericDirs(caves, fs) : List.of();
            boolean hasCaveCache = anyHasCache(caveDirs, fs);
            if (!hasSurface && !hasCaveCache) return Outcome.missing();

            if (topY == null && hasSurface) {
                add(result, surfaceCache.resolve(region), x, z, null, fs);
            }
            for (Path dir : caveDirs) {
                add(result, dir.resolve("cache_1").resolve(region), x, z, topY, fs);
            }
            result.sort(Comparator.comparing(Layer::topY, Comparator.nullsFirst(Comparator.reverseOrder())));
            return Outcome.ok(result);
        } catch (UnsupportedFormatException unsupported) {
            return Outcome.unsupported(unsupported.formatVersion);
        } catch (IOException error) {
            return Outcome.ioError(error);
        }
    }

    private static Area emptyArea(int x, int z, int radius) {
        int width = radius * 2 + 1;
        int[] values = new int[width * width];
        Arrays.fill(values, NO_HEIGHT);
        return new Area(x - radius, z - radius, width, values);
    }

    private static boolean anyHasCache(List<Path> folders, FileAccess fs) throws IOException {
        for (Path folder : folders) {
            if (fs.isDirectory(folder.resolve("cache_1"))) return true;
        }
        return false;
    }

    private static List<Path> numericDirs(Path caves, FileAccess fs) throws IOException {
        List<Path> matched = new ArrayList<>();
        try (var dirs = Files.list(caves)) {
            for (Path path : dirs.toList()) {
                if (path.getFileName().toString().matches("-?[0-9]{1,10}") && fs.isDirectory(path)) {
                    matched.add(path);
                }
            }
        }
        matched.sort(Comparator.naturalOrder());
        return matched;
    }

    private static void add(List<Layer> result, Path file, int x, int z, Integer topY, FileAccess fs) throws IOException {
        if (!fs.isRegularFile(file)) return;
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
            try (var input = new DataInputStream(new BufferedInputStream(
                    new BoundedInputStream(zip.getInputStream(entry), MAX_CACHE_BYTES)))) {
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

    private static void readAreaData(DataInputStream input, Area area, int x, int z, Integer topY) throws IOException {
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
        int magic = input.readInt();
        if (magic != TEXTURE_FORMAT) throw new UnsupportedFormatException(magic);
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
