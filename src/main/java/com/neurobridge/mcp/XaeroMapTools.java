package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class XaeroMapTools {
    private XaeroMapTools() {}

    record Sample(Integer topY, int y, Integer topBlockY, String block, String source) {}
    public record Column(int x, int z, String dimension, List<Sample> layers) {}
    private record BlocksAtColumn(Map<Integer, String> live, CompletableFuture<Optional<CompoundTag>> saved) {}

    public static Column column(int x, int z, Integer topY) {
        LocalWorldMemory world = current();
        ResourceLocation dimension = world.dimension().location();
        List<XaeroCache.Layer> layers = unwrap(XaeroCache.readLayers(cache(world), x, z, topY));
        if (layers.isEmpty()) return new Column(x, z, dimension.toString(), List.of());

        BlocksAtColumn blocks = readBlocks(world, layers, x, z);
        Map<Integer, String> ids = blocks.live();
        String source = ids == null ? "saved" : "live";
        if (ids == null) {
            var saved = await(blocks.saved());
            ids = saved.map(tag -> savedBlocks(tag, layers, x, z)).orElseGet(Map::of);
        }
        Map<Integer, String> found = ids;
        List<Sample> result = layers.stream().map(layer -> {
            String block = found.get(layer.y());
            return new Sample(layer.topY(), layer.y(), layer.topBlockY(), block, block == null ? "unknown" : source);
        }).toList();
        return new Column(x, z, dimension.toString(), result);
    }

    static LocalWorldMemory current() {
        if (!ModList.get().isLoaded("xaeroworldmap")) {
            throw new ApiFailure("xaero_unavailable", "Xaero's World Map is not loaded");
        }
        return LocalWorldMemory.current();
    }

    static <T> T unwrap(XaeroCache.Outcome<T> outcome) {
        return unwrap(outcome, LocalWorldMemory::logFailure);
    }

    static <T> T unwrap(XaeroCache.Outcome<T> outcome, java.util.function.BiConsumer<String, IOException> reporter) {
        return switch (outcome.status()) {
            case OK -> outcome.value();
            case CACHE_MISSING -> throw new ApiFailure("cache_missing",
                    "Xaero World Map cache not found for current save and dimension");
            case UNSUPPORTED_FORMAT -> throw new ApiFailure("unsupported_format",
                    String.format("Unsupported Xaero World Map cache format 0x%x (expected 0x%x)",
                            outcome.formatVersion(), XaeroCache.TEXTURE_FORMAT));
            case IO_OR_CORRUPT -> throw LocalWorldMemory.failure("Xaero World Map cache", outcome.error(), reporter);
        };
    }

    static Path cache(LocalWorldMemory world) {
        return cacheRoot(FMLPaths.GAMEDIR.get(), world.root(), world.dimension().location().toString());
    }

    static Path cacheRoot(Path gameDir, Path worldRoot, String dimension) {
        return gameDir.resolve("xaero/world-map")
                .resolve(worldRoot.normalize().getFileName())
                .resolve(dimensionFolder(dimension));
    }

    static Path regionFolder(LocalWorldMemory world) {
        return DimensionType.getStorageFolder(world.dimension(), world.root()).resolve("region");
    }

    static Path regionFile(Path folder, ChunkPos position) {
        return folder.resolve("r." + position.getRegionX() + "." + position.getRegionZ() + ".mca");
    }

    private static BlocksAtColumn readBlocks(LocalWorldMemory world, List<XaeroCache.Layer> layers, int x, int z) {
        ChunkPos position = new ChunkPos(x >> 4, z >> 4);
        boolean stored = Files.isRegularFile(regionFile(regionFolder(world), position));
        return world.onServer(() -> {
            var level = world.server().getLevel(world.dimension());
            if (level == null) throw new ApiFailure("no_world", "The map dimension is unavailable");
            var chunks = level.getChunkSource();
            var chunk = chunks.getChunkNow(position.x, position.z);
            if (chunk != null) {
                Map<Integer, String> blocks = new HashMap<>();
                for (XaeroCache.Layer layer : layers) {
                    int y = layer.y();
                    if (!level.isOutsideBuildHeight(y)) {
                        blocks.put(y, blockId(chunk.getBlockState(new BlockPos(x, y, z))));
                    }
                }
                return new BlocksAtColumn(blocks, null);
            }
            // Read through the server's I/O worker so pending chunk saves and reads stay ordered.
            // A missing region has no saved chunk, so avoid opening it through RegionFileStorage.
            return new BlocksAtColumn(null, stored
                    ? chunks.chunkMap.read(position) : CompletableFuture.completedFuture(Optional.empty()));
        });
    }

    static Optional<CompoundTag> await(CompletableFuture<Optional<CompoundTag>> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ApiFailure("interrupted", "Saved chunk read was interrupted");
        } catch (TimeoutException error) {
            throw new ApiFailure("timeout", "Saved chunk read timed out");
        } catch (ExecutionException error) {
            throw LocalWorldMemory.failure("saved Minecraft chunk", new IOException(error.getCause()));
        }
    }

    static Map<Integer, String> savedBlocks(CompoundTag chunk, List<XaeroCache.Layer> layers, int x, int z) {
        SavedChunk saved = new SavedChunk(chunk, new ChunkPos(x >> 4, z >> 4));
        Map<Integer, String> blocks = new HashMap<>();
        for (XaeroCache.Layer layer : layers) {
            blocks.computeIfAbsent(layer.y(), y -> saved.block(new BlockPos(x, y, z)));
        }
        return blocks;
    }

    static final class SavedChunk {
        private final Map<Integer, CompoundTag> sections = new HashMap<>();
        private final Map<Integer, Optional<SavedSection>> decoded = new HashMap<>();

        SavedChunk(CompoundTag chunk, ChunkPos position) {
            String status = chunk.getString("Status");
            if (!chunk.contains("sections", Tag.TAG_LIST) || chunk.getInt("xPos") != position.x
                    || chunk.getInt("zPos") != position.z || !(status.equals("full") || status.equals("minecraft:full"))) {
                return;
            }
            var stored = chunk.getList("sections", Tag.TAG_COMPOUND);
            for (int i = 0; i < stored.size(); i++) {
                var section = stored.getCompound(i);
                if (section.contains("block_states", Tag.TAG_COMPOUND)) {
                    sections.put(section.getInt("Y"), section.getCompound("block_states"));
                }
            }
        }

        String block(BlockPos pos) {
            int y = pos.getY();
            int sectionY = y >> 4;
            var section = decoded.computeIfAbsent(sectionY, key ->
                    Optional.ofNullable(sections.get(key)).map(SavedSection::read)).orElse(null);
            if (section == null) return null;
            int index = PalettedContainer.Strategy.SECTION_STATES.getIndex(pos.getX() & 15, y & 15, pos.getZ() & 15);
            int entry = section.storage() == null ? 0 : section.storage().get(index);
            if (entry >= section.palette().size()) return null;
            String name = section.palette().getCompound(entry).getString("Name");
            return name.isEmpty() ? null : name;
        }
    }

    private record SavedSection(ListTag palette, SimpleBitStorage storage) {
        static SavedSection read(CompoundTag states) {
            var palette = states.getList("palette", Tag.TAG_COMPOUND);
            int size = palette.size();
            if (size == 0 || size > 4096) return null;
            if (size == 1) return new SavedSection(palette, null);
            // Saved sections use a local palette and pack whole entries into each long.
            int bits = Math.max(4, Integer.SIZE - Integer.numberOfLeadingZeros(size - 1));
            int entriesPerLong = Long.SIZE / bits;
            long[] data = states.getLongArray("data");
            if (data.length != (4096 + entriesPerLong - 1) / entriesPerLong) return null;
            return new SavedSection(palette, new SimpleBitStorage(bits, 4096, data));
        }
    }

    static String dimensionFolder(ResourceLocation key) {
        return dimensionFolder(key.toString());
    }

    static String dimensionFolder(String key) {
        return switch (key) {
            case "minecraft:overworld" -> "null";
            case "minecraft:the_nether" -> "DIM-1";
            case "minecraft:the_end" -> "DIM1";
            default -> key.replace(':', '$').replace('/', '%');
        };
    }

    static String blockId(BlockState block) {
        return BuiltInRegistries.BLOCK.getKey(block.getBlock()).toString();
    }

}
