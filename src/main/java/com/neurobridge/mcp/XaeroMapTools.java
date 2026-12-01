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
        if (!ModList.get().isLoaded("xaeroworldmap")) {
            throw new ApiFailure("xaero_unavailable", "Xaero's World Map is not loaded");
        }
        LocalWorldMemory world = LocalWorldMemory.current();
        ResourceLocation dimension = world.dimension().location();
        List<XaeroCache.Layer> layers;
        Path cache = FMLPaths.GAMEDIR.get().resolve("xaero/world-map")
                .resolve(world.root().normalize().getFileName())
                .resolve(dimensionFolder(dimension));
        try {
            layers = XaeroCache.layers(cache, x, z, topY);
        } catch (IOException error) {
            throw LocalWorldMemory.failure("Xaero World Map cache", error);
        }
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

    private static BlocksAtColumn readBlocks(LocalWorldMemory world, List<XaeroCache.Layer> layers, int x, int z) {
        ChunkPos position = new ChunkPos(x >> 4, z >> 4);
        Path region = DimensionType.getStorageFolder(world.dimension(), world.root()).resolve("region")
                .resolve("r." + position.getRegionX() + "." + position.getRegionZ() + ".mca");
        boolean stored = Files.isRegularFile(region);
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

    private static Optional<CompoundTag> await(CompletableFuture<Optional<CompoundTag>> future) {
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
        String status = chunk.getString("Status");
        if (!chunk.contains("sections", Tag.TAG_LIST) || chunk.getInt("xPos") != x >> 4
                || chunk.getInt("zPos") != z >> 4 || !(status.equals("full") || status.equals("minecraft:full"))) {
            return Map.of();
        }
        var sections = chunk.getList("sections", Tag.TAG_COMPOUND);
        Map<Integer, CompoundTag> byY = new HashMap<>();
        for (int i = 0; i < sections.size(); i++) {
            var section = sections.getCompound(i);
            byY.put(section.getInt("Y"), section.getCompound("block_states"));
        }
        Map<Integer, SavedSection> decoded = new HashMap<>();
        Map<Integer, String> blocks = new HashMap<>();
        for (XaeroCache.Layer layer : layers) {
            int y = layer.y();
            int sectionY = y >> 4;
            if (blocks.containsKey(y) || !byY.containsKey(sectionY)) continue;
            var section = decoded.computeIfAbsent(sectionY, key -> SavedSection.read(byY.get(key)));
            if (section == null) continue;
            int index = PalettedContainer.Strategy.SECTION_STATES.getIndex(x & 15, y & 15, z & 15);
            int entry = section.storage() == null ? 0 : section.storage().get(index);
            if (entry >= section.palette().size()) continue;
            String name = section.palette().getCompound(entry).getString("Name");
            if (!name.isEmpty()) blocks.put(y, name);
        }
        return blocks;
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
        return switch (key.toString()) {
            case "minecraft:overworld" -> "null";
            case "minecraft:the_nether" -> "DIM-1";
            case "minecraft:the_end" -> "DIM1";
            default -> key.toString().replace(':', '$').replace('/', '%');
        };
    }

    private static String blockId(BlockState block) {
        return BuiltInRegistries.BLOCK.getKey(block.getBlock()).toString();
    }

}
