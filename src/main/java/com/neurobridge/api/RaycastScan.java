package com.neurobridge.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

final class RaycastScan {
    static final int DEFAULT_RANGE = 16;
    static final int MAX_RANGE = 32;
    static final int DEFAULT_LAYERS = 5;
    static final Sample MISS = new Sample(null, false);
    static final Sample UNKNOWN = new Sample(null, true);

    private static final List<String> SECTORS = List.of("N", "NE", "E", "SE", "S", "SW", "W", "NW");
    private static final double[] HEADING_OFFSETS = {-11.25, 11.25};
    private static final int[] PITCHES_2 = {0, 35};
    private static final int[] PITCHES_5 = {-35, -15, 0, 15, 35};

    record Query(double range, int layers, int sector, boolean geometry) {}
    record Ray(double heading, int pitch) {}
    record Hit(double distance, int x, int y, int z, String id, String face, boolean fluid) {}
    record Sample(Hit hit, boolean unknown) {
        Object distance() {
            if (hit != null) return round(hit.distance());
            return unknown ? "?" : null;
        }
    }

    record Result(double[] eye, double heading, double range, int rays, double scanMs,
                  List<String> columns, List<Object[]> rows, RaycastGeometry geometry) {}

    private RaycastScan() {}

    static final int SIGHT_RANGE = 8;

    // One horizontal ray per compass direction. A miss says nothing about footing.
    static com.google.gson.JsonObject sight(Function<Ray, Sample> cast) {
        var result = new com.google.gson.JsonObject();
        for (int i = 0; i < SECTORS.size(); i++) {
            Sample sample = cast.apply(new Ray(i * 45, 0));
            Hit hit = sample.hit();
            String value = sample.unknown() ? "?" : "clear@" + SIGHT_RANGE;
            if (hit != null) {
                String id = hit.id();
                if (id.startsWith("minecraft:")) id = id.substring("minecraft:".length());
                value = id + "@" + round(hit.distance());
            }
            result.addProperty(SECTORS.get(i), value);
        }
        return result;
    }

    static int sector(String name) {
        int index = SECTORS.indexOf(name.toUpperCase(Locale.ROOT));
        if (index < 0) throw new ApiFailure("invalid_argument", "sector must be N, NE, E, SE, S, SW, W or NW");
        return index;
    }

    static int[] pitches(int layers) {
        return layers == 2 ? PITCHES_2 : PITCHES_5;
    }

    static double bearing(int sector, int side) {
        return (sector * 45 + HEADING_OFFSETS[side] + 360) % 360;
    }

    static double heading(double yaw) {
        return Math.floorMod(Math.round((yaw + 180) * 10), 3600) / 10.0;
    }

    static String direction(double bearing) {
        return SECTORS.get(Math.floorMod(Math.round(bearing / 45), SECTORS.size()));
    }

    static String direction(double dx, double dz) {
        return direction(Math.toDegrees(Math.atan2(dx, -dz)));
    }

    static Result scan(Query query, double[] eye, double yaw, Function<Ray, Sample> cast) {
        long start = System.nanoTime();
        int[] pitches = pitches(query.layers());
        boolean detail = query.sector() >= 0;
        int first = detail ? query.sector() : 0;
        int last = detail ? first + 1 : SECTORS.size();
        List<Object[]> rows = new ArrayList<>();
        List<RaycastGeometry.Bearing> bearings = query.geometry() ? new ArrayList<>(16) : List.of();
        for (int sector = first; sector < last; sector++) {
            Sample ahead = MISS;
            Sample up = query.layers() == 2 ? UNKNOWN : MISS;
            Sample down = MISS;
            for (int side = 0; side < 2; side++) {
                double heading = bearing(sector, side);
                for (int pitch : pitches) {
                    Sample sample = cast.apply(new Ray(heading, pitch));
                    if (detail) {
                        Hit hit = sample.hit();
                        rows.add(hit == null
                                ? new Object[]{heading, pitch, sample.distance()}
                                : new Object[]{heading, pitch, sample.distance(), hit.x(), hit.y(), hit.z(), hit.id(), hit.face()});
                    } else if (pitch < 0) {
                        up = closest(up, sample);
                    } else if (pitch > 0) {
                        down = closest(down, sample);
                    } else {
                        ahead = closest(ahead, sample);
                        if (query.geometry()) bearings.add(new RaycastGeometry.Bearing(heading, sample));
                    }
                }
            }
            if (query.geometry()) {
                int size = bearings.size();
                rows.add(new Object[]{SECTORS.get(sector), bearings.get(size - 2).sample().distance(),
                        bearings.get(size - 1).sample().distance(), up.distance(), down.distance()});
            } else if (!detail) {
                Hit hit = ahead.hit();
                rows.add(new Object[]{SECTORS.get(sector), ahead.distance(), up.distance(), down.distance(),
                        hit == null ? null : hit.id()});
            }
        }
        RaycastGeometry geometry = query.geometry() ? RaycastGeometry.summarize(bearings, query.range()) : null;
        double ms = (System.nanoTime() - start) / 1_000_000.0;
        List<String> columns;
        if (detail) columns = List.of("heading", "pitch", "distance", "x", "y", "z", "block", "face");
        else if (query.geometry()) columns = List.of("dir", "left", "right", "up", "down");
        else columns = List.of("dir", "ahead", "up", "down", "block");
        return new Result(eye, heading(yaw), query.range(), (last - first) * 2 * pitches.length,
                Math.round(ms * 100) / 100.0, columns, rows, geometry);
    }

    private static Sample closest(Sample a, Sample b) {
        if (b.hit() != null && (a.hit() == null || b.hit().distance() < a.hit().distance())) return b;
        if (a.hit() == null && b.unknown()) return UNKNOWN;
        return a;
    }

    static double round(double value) {
        return Math.round(value * 10) / 10.0;
    }
}
