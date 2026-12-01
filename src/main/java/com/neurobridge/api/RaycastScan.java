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

    record Query(double range, int layers, int sector) {}
    record Ray(double heading, int pitch) {}
    record Hit(double distance, int x, int y, int z, String id, String face) {}
    record Sample(Hit hit, boolean unknown) {
        Object distance() {
            if (hit != null) return round(hit.distance());
            return unknown ? "?" : null;
        }
    }

    record Result(double[] eye, double heading, double range, int rays, double scanMs,
                  List<String> columns, List<Object[]> rows) {}

    private RaycastScan() {}

    static int sector(String name) {
        int index = SECTORS.indexOf(name.toUpperCase(Locale.ROOT));
        if (index < 0) throw new ApiFailure("invalid_argument", "sector must be N, NE, E, SE, S, SW, W or NW");
        return index;
    }

    static Result scan(Query query, double[] eye, double yaw, Function<Ray, Sample> cast) {
        long start = System.nanoTime();
        int[] pitches = query.layers() == 2 ? PITCHES_2 : PITCHES_5;
        boolean detail = query.sector() >= 0;
        int first = detail ? query.sector() : 0;
        int last = detail ? first + 1 : SECTORS.size();
        List<Object[]> rows = new ArrayList<>();
        for (int sector = first; sector < last; sector++) {
            Sample ahead = MISS;
            Sample up = query.layers() == 2 ? UNKNOWN : MISS;
            Sample down = MISS;
            for (double offset : HEADING_OFFSETS) {
                double heading = (sector * 45 + offset + 360) % 360;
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
                    }
                }
            }
            if (!detail) {
                Hit hit = ahead.hit();
                rows.add(new Object[]{SECTORS.get(sector), ahead.distance(), up.distance(), down.distance(),
                        hit == null ? null : hit.id()});
            }
        }
        double ms = (System.nanoTime() - start) / 1_000_000.0;
        // Convert Minecraft yaw to the north-clockwise convention used for ray headings.
        double heading = Math.floorMod(Math.round((yaw + 180) * 10), 3600) / 10.0;
        return new Result(eye, heading, query.range(), (last - first) * 2 * pitches.length,
                Math.round(ms * 100) / 100.0,
                detail ? List.of("heading", "pitch", "distance", "x", "y", "z", "block", "face")
                        : List.of("dir", "ahead", "up", "down", "block"), rows);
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
