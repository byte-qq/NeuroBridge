package com.neurobridge.api;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

record RaycastGeometry(List<String> hitColumns, List<Object[]> hits,
                       List<String> changeColumns, List<double[]> changes) {
    private static final int MAX_HITS = 4;
    private static final int MAX_CHANGES = 3;
    private static final double MIN_CHANGE = 4;

    record Bearing(double heading, RaycastScan.Sample sample) {}
    record Change(Bearing near, Bearing far, double gap) {}

    static RaycastGeometry summarize(List<Bearing> bearings, double range) {
        List<Bearing> selected = new ArrayList<>();
        var sortedHits = bearings.stream().filter(bearing -> bearing.sample().hit() != null)
                .sorted(Comparator.comparingDouble(bearing -> bearing.sample().hit().distance())).toList();
        for (Bearing bearing : sortedHits) {
            if (selected.stream().noneMatch(best -> sameSurface(bearing.sample().hit(), best.sample().hit()))) {
                selected.add(bearing);
                if (selected.size() == MAX_HITS) break;
            }
        }
        var hits = selected.stream().map(bearing -> {
            var hit = bearing.sample().hit();
            return new Object[]{bearing.heading(), RaycastScan.round(hit.distance()),
                    hit.x(), hit.y(), hit.z(), hit.id(), hit.face()};
        }).toList();

        var ranked = changes(bearings, range)
                .map(change -> new double[]{change.near().heading(), change.far().heading(), RaycastScan.round(change.gap())})
                .toList();
        return new RaycastGeometry(List.of("heading", "distance", "x", "y", "z", "block", "face"), hits,
                List.of("nearHeading", "farHeading", "distanceGain"), ranked);
    }

    static java.util.stream.Stream<Change> changes(List<Bearing> bearings, double range) {
        List<Change> changes = new ArrayList<>();
        for (int i = 0; i < bearings.size(); i++) {
            Bearing a = bearings.get(i);
            Bearing b = bearings.get((i + 1) % bearings.size());
            if (a.sample().unknown() || b.sample().unknown()) continue;
            double da = distanceOrRange(a.sample(), range);
            double db = distanceOrRange(b.sample(), range);
            double gap = Math.abs(da - db);
            if (gap >= MIN_CHANGE) {
                changes.add(da < db ? new Change(a, b, gap) : new Change(b, a, gap));
            }
        }
        return changes.stream().sorted(Comparator.comparingDouble(Change::gap).reversed()).limit(MAX_CHANGES);
    }

    private static double distanceOrRange(RaycastScan.Sample sample, double range) {
        return sample.hit() == null ? range : sample.hit().distance();
    }

    private static boolean sameSurface(RaycastScan.Hit a, RaycastScan.Hit b) {
        if (!a.id().equals(b.id()) || !a.face().equals(b.face()) || Math.abs(a.y() - b.y()) > 1) return false;
        return switch (a.face()) {
            case "east", "west" -> a.x() == b.x() && Math.abs(a.z() - b.z()) <= 3;
            case "north", "south" -> a.z() == b.z() && Math.abs(a.x() - b.x()) <= 3;
            default -> a.x() == b.x() && a.y() == b.y() && a.z() == b.z();
        };
    }
}
