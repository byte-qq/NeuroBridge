package com.neurobridge.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;

/** Evaluates one bounded grid of observed columns on the script worker. */
final class TerrainScan {
    private static final int MAX_COORDINATE = 30_000_000;
    private static final int[][] NEIGHBORS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    record Query(int x, int y, int z, int radius, int depth, int width, int length, int maxRise, int limit, boolean map) {
        int side() { return radius * 2 + 1; }
        int worldX(int column) { return x - radius + column; }
        int worldZ(int row) { return z - radius + row; }
    }

    enum Kind { DRY, WATER, BLOCKED, NO_SURFACE, UNLOADED, UNVERIFIED }

    record Column(Kind kind, int y, String id, boolean vegetation) {
        static Column unknown(Kind kind) { return new Column(kind, 0, null, false); }
    }

    record Feature(int count, int[] nearest) {}
    record Features(Feature shore, Feature slope, Feature cliff, Feature water) {}
    record Site(int x, int y, int z, int width, int length, int rise,
                Map<String, Integer> coverage, int vegetation, double distance) {}
    record Result(Features features, List<Site> candidates, int unknown, int unverified, int noSurface,
                  List<String> palette, List<List<int[]>> rows) {}

    private record Plot(int column, int row, int floor, int rise, int vegetation, double distance) {}

    private static final Comparator<Plot> SITE_ORDER = Comparator.comparingInt(Plot::rise)
            .thenComparingInt(Plot::vegetation)
            .thenComparingDouble(Plot::distance)
            .thenComparingInt(Plot::row)
            .thenComparingInt(Plot::column);

    private TerrainScan() {}

    static Query parse(String json) {
        if (json.length() > 4096) throw invalid("Terrain settings are too long");
        JsonElement element;
        try {
            element = JsonParser.parseString(json);
        } catch (JsonParseException e) {
            throw invalid("Terrain settings must be valid JSON");
        }
        if (!element.isJsonObject()) throw invalid("Expected a terrain settings object");
        JsonObject options = element.getAsJsonObject();
        int radius = integer(options.get("radius"), 8, 0, 32, "radius");
        int side = radius * 2 + 1;
        if (!(options.get("origin") instanceof JsonArray origin) || origin.size() != 3) {
            throw invalid("origin must contain three integer coordinates");
        }
        int x = integer(origin.get(0), null, -MAX_COORDINATE + radius, MAX_COORDINATE - radius, "origin[0]");
        int y = integer(origin.get(1), null, -MAX_COORDINATE, MAX_COORDINATE, "origin[1]");
        int z = integer(origin.get(2), null, -MAX_COORDINATE + radius, MAX_COORDINATE - radius, "origin[2]");
        int depth = integer(options.get("depth"), 48, 1, 64, "depth");
        int width = integer(options.get("width"), Math.min(side, 5), 1, side, "width");
        int length = integer(options.get("length"), Math.min(side, 5), 1, side, "length");
        int maxRise = integer(options.get("maxRise"), 0, 0, 63, "maxRise");
        int limit = integer(options.get("limit"), 3, 1, 10, "limit");
        JsonElement map = options.get("map");
        if (map != null && (!map.isJsonPrimitive() || !map.getAsJsonPrimitive().isBoolean())) {
            throw invalid("map must be boolean");
        }
        return new Query(x, y, z, radius, depth, width, length, maxRise, limit, map != null && map.getAsBoolean());
    }

    private static int integer(JsonElement element, Integer fallback, int min, int max, String field) {
        if (element == null && fallback != null) return fallback;
        if (element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()) {
            try {
                var decimal = element.getAsBigDecimal();
                if (decimal.compareTo(java.math.BigDecimal.valueOf(min)) >= 0
                        && decimal.compareTo(java.math.BigDecimal.valueOf(max)) <= 0) return decimal.intValueExact();
            } catch (NumberFormatException | ArithmeticException e) {
                throw invalid(field + " must be an integer from " + min + " to " + max);
            }
        }
        throw invalid(field + " must be an integer from " + min + " to " + max);
    }

    private static ApiFailure invalid(String detail) {
        return new ApiFailure("invalid_argument", detail);
    }

    static Result analyze(Query query, Column[][] grid, Runnable checkCancelled) {
        PriorityQueue<Plot> best = new PriorityQueue<>(query.limit(), SITE_ORDER.reversed());
        var shore = new FeatureCounter(query);
        var slope = new FeatureCounter(query);
        var cliff = new FeatureCounter(query);
        var water = new FeatureCounter(query);
        var palette = query.map() ? new LinkedHashMap<String, Integer>() : null;
        var rows = query.map() ? new ArrayList<List<int[]>>(query.side()) : null;
        int noSurface = 0, unloaded = 0, unverified = 0;
        for (int z = 0; z < query.side(); z++) {
            checkCancelled.run();
            var row = rows == null ? null : new ArrayList<int[]>(query.side());
            for (int x = 0; x < query.side(); x++) {
                Column column = grid[z][x];
                switch (column.kind()) {
                    case WATER -> water.record(x, column.y(), z);
                    case DRY -> {
                        inspectEdges(grid, x, z, shore, slope, cliff);
                        if (x + query.width() <= query.side() && z + query.length() <= query.side()) {
                            offer(best, query.limit(), plot(query, grid, x, z));
                        }
                    }
                    case NO_SURFACE -> noSurface++;
                    case UNLOADED -> unloaded++;
                    case UNVERIFIED -> unverified++;
                    case BLOCKED -> { }
                }
                if (row != null) {
                    row.add(column.id() == null ? null
                            : new int[]{column.y(), palette.computeIfAbsent(column.id(), id -> palette.size())});
                }
            }
            if (rows != null) rows.add(row);
        }
        List<Site> sites = best.stream()
                .sorted(SITE_ORDER)
                .map(plot -> describe(query, grid, plot))
                .toList();
        return new Result(new Features(shore.result(), slope.result(), cliff.result(), water.result()), sites,
                noSurface + unloaded + unverified, unverified, noSurface,
                palette == null ? null : List.copyOf(palette.keySet()), rows);
    }

    private static void inspectEdges(Column[][] grid, int x, int z, FeatureCounter shore, FeatureCounter slope,
                                     FeatureCounter cliff) {
        boolean nearWater = false, onSlope = false, atCliff = false;
        int y = grid[z][x].y();
        for (int[] offset : NEIGHBORS) {
            int nx = x + offset[0], nz = z + offset[1];
            if (nz < 0 || nz >= grid.length || nx < 0 || nx >= grid[nz].length) continue;
            Column neighbor = grid[nz][nx];
            if (neighbor.kind() == Kind.WATER && Math.abs(y - neighbor.y()) <= 1) nearWater = true;
            if (neighbor.kind() == Kind.DRY) {
                int rise = Math.abs(y - neighbor.y());
                if (rise >= 4) atCliff = true;
                else if (rise >= 1) onSlope = true;
            }
        }
        if (nearWater) shore.record(x, y, z);
        if (onSlope) slope.record(x, y, z);
        if (atCliff) cliff.record(x, y, z);
    }

    private static Plot plot(Query query, Column[][] grid, int x, int z) {
        int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE, vegetation = 0;
        for (int row = z; row < z + query.length(); row++) {
            for (int col = x; col < x + query.width(); col++) {
                Column sample = grid[row][col];
                if (sample.kind() != Kind.DRY) return null;
                low = Math.min(low, sample.y());
                high = Math.max(high, sample.y());
                if (high - low > query.maxRise()) return null;
                if (sample.vegetation()) vegetation++;
            }
        }
        double centerX = x + (query.width() - 1) / 2.0;
        double centerZ = z + (query.length() - 1) / 2.0;
        return new Plot(x, z, high, high - low, vegetation,
                Math.hypot(centerX - query.radius(), centerZ - query.radius()));
    }

    private static void offer(PriorityQueue<Plot> best, int limit, Plot candidate) {
        if (candidate == null) return;
        if (best.size() < limit) {
            best.add(candidate);
        } else if (SITE_ORDER.compare(candidate, best.element()) < 0) {
            best.remove();
            best.add(candidate);
        }
    }

    private static Site describe(Query query, Column[][] grid, Plot plot) {
        Map<String, Integer> coverage = new TreeMap<>();
        for (int row = plot.row(); row < plot.row() + query.length(); row++) {
            for (int col = plot.column(); col < plot.column() + query.width(); col++) {
                coverage.merge(grid[row][col].id(), 1, Integer::sum);
            }
        }
        return new Site(query.worldX(plot.column()), plot.floor() + 1, query.worldZ(plot.row()), query.width(),
                query.length(), plot.rise(), coverage, plot.vegetation(), Math.round(plot.distance() * 100) / 100.0);
    }

    private static final class FeatureCounter {
        private final Query query;
        private int count;
        private int[] nearest;
        private int bestDistance = Integer.MAX_VALUE;

        FeatureCounter(Query query) {
            this.query = query;
        }

        void record(int x, int y, int z) {
            count++;
            int dx = x - query.radius(), dz = z - query.radius();
            int squared = dx * dx + dz * dz;
            if (squared < bestDistance) {
                nearest = new int[]{query.worldX(x), y, query.worldZ(z)};
                bestDistance = squared;
            }
        }

        Feature result() { return new Feature(count, nearest); }
    }
}
