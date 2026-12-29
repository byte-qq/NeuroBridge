package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.mcp.GatherBounds;
import com.neurobridge.script.ScriptUndefined;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/** Loaded palette traversal shared by script previews and native item orders. */
public final class GatherPreScan {
    public static final int DEFAULT_MAX_COUNT = 2000;
    public static final int MAX_RESULTS = 5000;
    public static final long MAX_SCAN_BLOCKS = 300_000L;
    private static final int MAX_SYNTAX_Y = 2048;
    private static final Set<String> ALLOWED_KEYS = Set.of(
            "id", "tag", "item", "maxRadius", "minY", "maxY", "maxCount", "includeId");

    public record Pos(int x, int y, int z) {
        public long distSqr(int ox, int oy, int oz) {
            long dx = (long) x - ox;
            long dy = (long) y - oy;
            long dz = (long) z - oz;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    public record Request(
            List<String> ids,
            String tag,
            String item,
            int maxRadius,
            Integer minY,
            Integer maxY,
            int maxCount,
            boolean includeId) {}

    /**
     * Outcome of a loaded-only, bounds-filtered pre-scan.
     * {@code complete} is true when no intersecting chunks were unloaded and {@code scanLimitHit} is false.
     * {@code truncated} is true when {@code scanLimitHit}, additional in-bounds matches exceeded
     * {@code maxCount} ({@code resultLimitHit}), or farther candidate sections were skipped after
     * filling {@code maxCount} ({@code skippedCandidateSections > 0}).
     */
    public record Outcome(
            List<Pos> blocks,
            boolean radiusTruncated,
            int effectiveRadius,
            boolean scanLimitHit,
            boolean resultLimitHit,
            int skippedCandidateSections,
            int unloadedChunks,
            long scannedBlocks) {
        public boolean complete() {
            return unloadedChunks == 0 && !scanLimitHit;
        }

        public boolean truncated() {
            return radiusTruncated || scanLimitHit || resultLimitHit || skippedCandidateSections > 0;
        }
    }

    private record CandidateSection(
            int minX, int maxX,
            int minY, int maxY,
            int minZ, int maxZ) {
        long distanceSquared(int x, int y, int z) {
            long dx = Math.max(0L, Math.max((long) minX - x, (long) x - maxX));
            long dy = Math.max(0L, Math.max((long) minY - y, (long) y - maxY));
            long dz = Math.max(0L, Math.max((long) minZ - z, (long) z - maxZ));
            return dx * dx + dy * dy + dz * dz;
        }
    }

    private static final Map<String,List<String>> SOURCES = Map.ofEntries(
            Map.entry("minecraft:cobblestone", List.of("minecraft:stone")),
            Map.entry("minecraft:gold_nugget", List.of("minecraft:nether_gold_ore")),
            Map.entry("minecraft:raw_iron", ores("iron")),
            Map.entry("minecraft:raw_copper", ores("copper")),
            Map.entry("minecraft:raw_gold", ores("gold")),
            Map.entry("minecraft:coal", ores("coal")),
            Map.entry("minecraft:diamond", ores("diamond")),
            Map.entry("minecraft:redstone", ores("redstone")),
            Map.entry("minecraft:emerald", ores("emerald")),
            Map.entry("minecraft:lapis_lazuli", ores("lapis")),
            Map.entry("minecraft:quartz", List.of("minecraft:nether_quartz_ore")));

    private static List<String> ores(String name) {
        return List.of("minecraft:"+name+"_ore","minecraft:deepslate_"+name+"_ore");
    }

    /** Default source IDs for a normalized item. Explicit IDs always override this mapping. */
    public static List<String> sources(String item) {
        return SOURCES.getOrDefault(item,List.of(item));
    }

    private GatherPreScan() {}

    public static Request parse(Object[] args) {
        if (args == null || args.length != 1 || !(args[0] instanceof Map<?, ?> options)) {
            throw new ApiFailure("invalid_argument", "Expected a single options object");
        }
        for (Object rawKey : options.keySet()) {
            String key = rawKey instanceof CharSequence cs ? cs.toString() : String.valueOf(rawKey);
            if (!ALLOWED_KEYS.contains(key)) {
                throw new ApiFailure("invalid_argument", "Unknown option: " + key);
            }
        }
        boolean hasId = isPresent(options, "id");
        boolean hasTag = isPresent(options, "tag");
        if (hasId && hasTag || !hasId && !hasTag && !isPresent(options,"item")) {
            throw new ApiFailure("invalid_argument", "Specify id, tag or item");
        }

        List<String> ids = List.of();
        String tag = null;
        if (hasId) {
            ids = parseIds(options.get("id"));
        } else if (hasTag) {
            Object rawTag = options.get("tag");
            if (!(rawTag instanceof CharSequence cs) || cs.toString().isBlank()) {
                throw new ApiFailure("invalid_argument", "tag must be a non-empty string");
            }
            tag = cs.toString().trim();
        }

        String item = null;
        if (isPresent(options, "item")) {
            Object rawItem = options.get("item");
            if (!(rawItem instanceof CharSequence cs) || cs.toString().isBlank()) {
                throw new ApiFailure("invalid_argument", "item must be a non-empty string");
            }
            if (hasTag || ids.size() > 1) {
                throw new ApiFailure("invalid_argument", "item accepts at most one explicit block id");
            }
            item = BlockIds.normalize(cs.toString());
            if (!item.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || item.equals("minecraft:air")) {
                throw new ApiFailure("invalid_argument", "Invalid item id: " + cs);
            }
        }

        if (ids.isEmpty() && item != null) ids = sources(item);
        int maxRadius = GatherBounds.DEFAULT_MAX_RADIUS;
        if (isPresent(options, "maxRadius")) {
            maxRadius = exactInt(options.get("maxRadius"), 1, GatherBounds.MAX_ALLOWED_RADIUS,
                    "maxRadius must be an integer from 1 to " + GatherBounds.MAX_ALLOWED_RADIUS);
        }

        Integer minY = isPresent(options, "minY")
                ? exactInt(options.get("minY"), -MAX_SYNTAX_Y, MAX_SYNTAX_Y, "minY must be an integer")
                : null;
        Integer maxY = isPresent(options, "maxY")
                ? exactInt(options.get("maxY"), -MAX_SYNTAX_Y, MAX_SYNTAX_Y, "maxY must be an integer")
                : null;
        if (minY != null && maxY != null && minY > maxY) {
            throw new ApiFailure("invalid_argument", "minY must be <= maxY");
        }

        int maxCount = DEFAULT_MAX_COUNT;
        if (isPresent(options, "maxCount")) {
            maxCount = exactInt(options.get("maxCount"), 1, MAX_RESULTS,
                    "maxCount must be an integer from 1 to " + MAX_RESULTS);
        }

        boolean includeId = false;
        if (isPresent(options, "includeId")) {
            Object rawIncludeId = options.get("includeId");
            if (!(rawIncludeId instanceof Boolean b)) {
                throw new ApiFailure("invalid_argument", "includeId must be a boolean");
            }
            includeId = b;
        }

        return new Request(ids, tag, item, maxRadius, minY, maxY, maxCount, includeId);
    }

    public static GatherBounds resolveBounds(Request request, int originX, int originY, int originZ,
                                             int minBuildHeight, int maxBuildHeightExclusive) {
        int top = maxBuildHeightExclusive - 1;
        if (request.minY() != null && (request.minY() < minBuildHeight || request.minY() > top)) {
            throw new ApiFailure("out_of_bounds", String.format(Locale.ROOT,
                    "minY %d is outside build height [%d, %d]", request.minY(), minBuildHeight, top));
        }
        if (request.maxY() != null && (request.maxY() < minBuildHeight || request.maxY() > top)) {
            throw new ApiFailure("out_of_bounds", String.format(Locale.ROOT,
                    "maxY %d is outside build height [%d, %d]", request.maxY(), minBuildHeight, top));
        }

        int floor = request.minY() == null ? Math.max(minBuildHeight, originY - 8) : request.minY();
        int ceiling = request.maxY() == null ? top : request.maxY();
        if (floor > ceiling) throw new ApiFailure("invalid_argument", "Effective minY exceeds maxY");
        return new GatherBounds(originX, originY, originZ, request.maxRadius(), floor, ceiling);
    }

    public static final int SLICE_UNITS = 4096;
    public static final long SLICE_NANOS = 1_000_000L;

    public static Pass preview(GatherBounds b, int limit, boolean air) {
        return new Pass(b, new Pos(b.originX(),b.originY(),b.originZ()), limit, Set.of(), air, MAX_SCAN_BLOCKS);
    }

    public static <S> Outcome search(
            GatherBounds bounds,
            boolean matchesAnyAir,
            Predicate<S> predicate,
            int maxCount,
            BoxScan.ChunkView<S> view) {
        return search(bounds, matchesAnyAir, predicate, maxCount, view, MAX_SCAN_BLOCKS);
    }

    public static <S> Outcome search(
            GatherBounds bounds,
            boolean matchesAnyAir,
            Predicate<S> predicate,
            int maxCount,
            BoxScan.ChunkView<S> view,
            long maxScanBlocks) {
        var pass = new Pass(bounds, new Pos(bounds.originX(), bounds.originY(), bounds.originZ()),
                maxCount, Set.of(), matchesAnyAir, maxScanBlocks);
        while (pass.step(view, predicate, Integer.MAX_VALUE, Long.MAX_VALUE, () -> false) == Status.PENDING) {
            // Drain the same traversal for synchronous callers.
        }
        return pass.result();
    }

    public enum Status { PENDING, COMPLETE, INCOMPLETE, CANCELLED }

    /** One client-thread pass. Only coordinates, counts and policy survive a slice. */
    public static final class Pass {
        private final GatherBounds bounds;
        private final Pos priority;
        private final int limit;
        private final long scanLimit;
        private final boolean air;
        private final Set<Pos> excluded;
        private final Comparator<Pos> order;
        private final PriorityQueue<Pos> matches;
        private final List<CandidateSection> sections = new ArrayList<>();
        private final Set<Long> missing = new java.util.HashSet<>();
        private int cx, cz, sy, index, x, y, z;
        private long scanned;
        private boolean indexed, started, capped;
        private Status status = Status.PENDING;
        private Outcome outcome;

        public Pass(GatherBounds bounds, Pos priority, int limit, Set<Pos> excluded) {
            this(bounds, priority, limit, excluded, false, MAX_SCAN_BLOCKS);
            if (limit > MAX_RESULTS) throw new IllegalArgumentException("page too large");
        }

        private Pass(GatherBounds bounds, Pos priority, int limit, Set<Pos> excluded, boolean air, long scanLimit) {
            if (limit <= 0) throw new ApiFailure("invalid_argument", "maxCount must be positive");
            this.bounds = bounds;
            this.priority = priority;
            this.limit = limit;
            this.scanLimit = scanLimit;
            this.air = air;
            this.excluded = Set.copyOf(excluded);
            order = Comparator.<Pos>comparingLong(this::distance)
                    .thenComparingInt(Pos::x).thenComparingInt(Pos::y).thenComparingInt(Pos::z);
            matches = new PriorityQueue<>(order.reversed());
            cx = (bounds.originX() - bounds.maxRadius()) >> 4;
            cz = (bounds.originZ() - bounds.maxRadius()) >> 4;
            sy = bounds.minY() >> 4;
        }

        private long distance(Pos pos) {
            return pos.distSqr(priority.x(), priority.y(), priority.z());
        }

        private long lowerBound(CandidateSection section) {
            return section.distanceSquared(priority.x(), priority.y(), priority.z());
        }

        private int observed;
        public int observed() { return observed; }

        public Outcome result() {
            if (outcome == null) throw new IllegalStateException(status.name());
            return outcome;
        }

        public void cancel() {
            status = Status.CANCELLED;
            outcome = null;
            sections.clear();
            matches.clear();
        }

        private Status finish(boolean budget) {
            int skipped = sections.size() - index - (started ? 1 : 0);
            outcome = new Outcome(NearestResults.ordered(matches, order, limit), false, bounds.maxRadius(),
                    budget, capped, skipped, missing.size(), scanned);
            return status = outcome.complete() ? Status.COMPLETE : Status.INCOMPLETE;
        }

        private static long key(int x, int z) {
            return ((long)x << 32) | (z & 0xffffffffL);
        }

        private <S> void indexSection(BoxScan.ChunkView<S> view, Predicate<S> predicate) {
            int ox = bounds.originX(), oz = bounds.originZ(), r = bounds.maxRadius();
            int bx = cx << 4, bz = cz << 4, by = sy << 4;
            if (minHorizDistSqr(bx, bx+15, bz, bz+15, ox, oz) <= (long)r*r) {
                if (view.isChunkLoaded(cx, cz)) {
                    var section = view.section(cx, cz, sy);
                    if (section != null && (air || !section.hasOnlyAir()) && section.maybeHas(predicate)) {
                        sections.add(new CandidateSection(Math.max(ox-r,bx), Math.min(ox+r,bx+15),
                                Math.max(bounds.minY(),by), Math.min(bounds.maxY(),by+15),
                                Math.max(oz-r,bz), Math.min(oz+r,bz+15)));
                    }
                    if (++sy <= (bounds.maxY() >> 4)) return;
                } else missing.add(key(cx,cz));
            }
            sy = bounds.minY() >> 4;
            if (++cz > ((oz+r) >> 4)) {
                cz = (oz-r) >> 4;
                if (++cx > ((ox+r) >> 4)) {
                    sections.sort(Comparator.comparingLong(this::lowerBound));
                    indexed = true;
                }
            }
        }

        /** Each unit indexes one section, skips one column or considers one cell.
         * Reopening the current section after yielding is included with its first cell. */
        public <S> Status step(BoxScan.ChunkView<S> view, Predicate<S> predicate, int units,
                               long nanos, java.util.function.BooleanSupplier cancelled) {
            if (status != Status.PENDING) return status;
            long start = System.nanoTime();
            BoxScan.SectionView<S> live = null;
            for (int i=0; i<units; i++) {
                if (cancelled.getAsBoolean()) {
                    cancel();
                    return status;
                }
                if (System.nanoTime()-start >= nanos) break;
                if (!indexed) {
                    indexSection(view, predicate);
                    continue;
                }
                if (index == sections.size()) return finish(false);
                var s = sections.get(index);
                if (!started) {
                    if (scanned >= scanLimit) return finish(true);
                    if (matches.size() == limit && lowerBound(s) > distance(matches.element())) return finish(false);
                    x = s.minX();
                    y = s.minY();
                    z = s.minZ();
                    started = true;
                }
                if (live == null) {
                    int chunkX = x >> 4, chunkZ = z >> 4;
                    if (view.isChunkLoaded(chunkX, chunkZ)) live = view.section(chunkX, chunkZ, y >> 4);
                    if (live == null) {
                        missing.add(key(chunkX, chunkZ));
                        matches.removeIf(pos -> (pos.x() >> 4) == chunkX && (pos.z() >> 4) == chunkZ);
                        started = false;
                        index++;
                        continue;
                    }
                }
                if (bounds.withinRadius(x,z)) {
                    if (scanned >= scanLimit) return finish(true);
                    scanned++;
                    var pos = new Pos(x,y,z);
                    boolean fits = matches.size() < limit || order.compare(pos, matches.element()) < 0;
                    boolean match = predicate.test(live.getBlockState(x & 15,y & 15,z & 15));
                    if (match) observed++;
                    if (match && (fits || !capped) && !excluded.contains(pos)) {
                        if (matches.size() == limit) {
                            capped = true;
                            if (fits) matches.remove();
                        }
                        if (fits) matches.add(pos);
                    }
                    if (++y <= s.maxY()) continue;
                    y = s.minY();
                }
                if (++z <= s.maxZ()) continue;
                z = s.minZ();
                if (++x <= s.maxX()) continue;
                live = null;
                started = false;
                index++;
            }
            return status;
        }
    }

    /** Local invalidation after a confirmed edit. Callers still revalidate before acting. */
    public static <S> List<Pos> neighbors(GatherBounds bounds, Pos changed, BoxScan.ChunkView<S> view,
                                           Predicate<S> predicate, Set<Pos> excluded) {
        List<Pos> result = new ArrayList<>(6);
        for (int axis=0; axis<3; axis++) for (int d : new int[]{-1,1}) {
            int x = changed.x() + (axis==0 ? d : 0);
            int y = changed.y() + (axis==1 ? d : 0);
            int z = changed.z() + (axis==2 ? d : 0);
            Pos pos = new Pos(x,y,z);
            if (!bounds.contains(x,y,z) || excluded.contains(pos) || !view.isChunkLoaded(x>>4,z>>4)) continue;
            var section = view.section(x>>4,z>>4,y>>4);
            if (section != null && predicate.test(section.getBlockState(x&15,y&15,z&15))) result.add(pos);
        }
        return List.copyOf(result);
    }


    public static JsonObject toJson(
            GatherBounds b,
            Outcome outcome,
            boolean includeId,
            Function<Pos, String> idLookup) {
        JsonArray blocks = new JsonArray();
        for (Pos pos : outcome.blocks()) {
            JsonObject p = new JsonObject();
            p.addProperty("x", pos.x());
            p.addProperty("y", pos.y());
            p.addProperty("z", pos.z());
            if (includeId && idLookup != null) {
                p.addProperty("id", idLookup.apply(pos));
            }
            blocks.add(p);
        }

        JsonArray origin = new JsonArray();
        origin.add(b.originX());
        origin.add(b.originY());
        origin.add(b.originZ());

        JsonObject res = new JsonObject();
        res.add("blocks", blocks);
        res.add("origin", origin);
        res.addProperty("effectiveRadius", outcome.effectiveRadius());
        res.addProperty("minY", b.minY());
        res.addProperty("maxY", b.maxY());
        res.addProperty("truncated", outcome.truncated());
        res.addProperty("complete", outcome.complete());
        res.addProperty("radiusTruncated", outcome.radiusTruncated());
        res.addProperty("scanLimitHit", outcome.scanLimitHit());
        res.addProperty("resultLimitHit", outcome.resultLimitHit());
        res.addProperty("skippedCandidateSections", outcome.skippedCandidateSections());
        res.addProperty("unloadedChunks", outcome.unloadedChunks());
        res.addProperty("scannedBlocks", outcome.scannedBlocks());
        res.addProperty("boundsOnly", true);
        return res;
    }

    static int[] floorOrigin(double x, double y, double z) {
        return new int[]{(int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)};
    }

    private static long minHorizDistSqr(int minX, int maxX, int minZ, int maxZ, int ox, int oz) {
        long dx = Math.max(0L, Math.max((long) minX - ox, (long) ox - maxX));
        long dz = Math.max(0L, Math.max((long) minZ - oz, (long) oz - maxZ));
        return dx * dx + dz * dz;
    }

    private static boolean isPresent(Map<?, ?> options, String key) {
        Object value = options.get(key);
        return value != null && value != ScriptUndefined.VALUE;
    }

    private static List<String> parseIds(Object raw) {
        List<String> values = new ArrayList<>();
        if (raw instanceof CharSequence cs) {
            values.add(cs.toString());
        } else if (raw instanceof List<?> list) {
            if (list.isEmpty()) {
                throw new ApiFailure("invalid_argument", "id array must not be empty");
            }
            for (Object entry : list) {
                if (!(entry instanceof CharSequence cs) || cs.toString().isBlank()) {
                    throw new ApiFailure("invalid_argument", "Each id entry must be a non-empty string");
                }
                values.add(cs.toString());
            }
        } else {
            throw new ApiFailure("invalid_argument", "id must be a string or non-empty string array");
        }
        List<String> parsed = BlockIds.parse(values);
        if (parsed.isEmpty()) {
            throw new ApiFailure("invalid_argument", "id must contain at least one non-empty block id");
        }
        for (String id : parsed) {
            if (id.endsWith(":")) {
                throw new ApiFailure("invalid_argument", "Invalid block id: " + id);
            }
        }
        return parsed;
    }

    private static int exactInt(Object value, int min, int max, String message) {
        try {
            return RegionBounds.exactInt(value, min, max, message);
        } catch (IllegalArgumentException e) {
            throw new ApiFailure("invalid_argument", e.getMessage());
        }
    }
}
