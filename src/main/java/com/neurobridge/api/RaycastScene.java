package com.neurobridge.api;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

final class RaycastScene {
    static final int DEFAULT_RANGE = 24;
    private static final int MAX_SURFACES = 5;

    record Feature(String block, int[] pos) {}
    record Surface(String kind, String dir, double nearestDistance, int[] pos, int[][] observedBounds,
                   String face, int samples, List<String> blocks, List<Feature> features) {}
    record OpenDirection(String dir, List<Double> clearBearings, double clearTo) {}
    record DepthChange(double nearBearing, double farBearing, double nearDistance, Double farDistance,
                       Double farClearTo) {}
    record VisibleEntity(String type, String dir, double[] pos, double distance) {}
    record Result(double[] eye, double heading, double range, int rays, double scanMs,
                  List<Surface> surfaces, List<OpenDirection> openDirections, List<DepthChange> depthChanges,
                  List<String> unknownDirections, List<VisibleEntity> visibleEntities) {}

    private RaycastScene() {}

    static Result scan(double range, int layers, double[] eye, double yaw,
                       Function<RaycastScan.Ray, RaycastScan.Sample> cast,
                       Supplier<List<VisibleEntity>> entities) {
        long start = System.nanoTime();
        int[] pitches = RaycastScan.pitches(layers);
        List<RaycastGeometry.Bearing> horizon = new ArrayList<>();
        List<RaycastScan.Hit> hits = new ArrayList<>();
        for (int sector = 0; sector < 8; sector++) {
            for (int side = 0; side < 2; side++) {
                double bearing = RaycastScan.bearing(sector, side);
                for (int pitch : pitches) {
                    var sample = cast.apply(new RaycastScan.Ray(bearing, pitch));
                    if (pitch == 0) horizon.add(new RaycastGeometry.Bearing(bearing, sample));
                    if (sample.hit() != null) hits.add(sample.hit());
                }
            }
        }

        var changes = RaycastGeometry.changes(horizon, range).toList();
        for (var change : changes) {
            double near = change.near().heading();
            double turn = Math.IEEEremainder(change.far().heading() - near, 360);
            double middle = (near + turn / 2 + 360) % 360;
            var sample = cast.apply(new RaycastScan.Ray(middle, 0));
            horizon.add(new RaycastGeometry.Bearing(middle, sample));
            if (sample.hit() != null) hits.add(sample.hit());
        }
        horizon.sort(Comparator.comparingDouble(RaycastGeometry.Bearing::heading));

        Map<String, List<RaycastGeometry.Bearing>> byDirection = new LinkedHashMap<>();
        for (var bearing : horizon) {
            byDirection.computeIfAbsent(RaycastScan.direction(bearing.heading()), key -> new ArrayList<>()).add(bearing);
        }
        List<OpenDirection> open = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        byDirection.forEach((dir, bearings) -> {
            if (bearings.stream().anyMatch(bearing -> bearing.sample().unknown())) unknown.add(dir);
            if (bearings.stream().allMatch(bearing -> bearing.sample().equals(RaycastScan.MISS))) {
                open.add(new OpenDirection(dir, bearings.stream().map(RaycastGeometry.Bearing::heading).toList(), range));
            }
        });
        var edges = RaycastGeometry.changes(horizon, range).map(change -> {
            var far = change.far().sample().hit();
            return new DepthChange(change.near().heading(), change.far().heading(),
                    RaycastScan.round(change.near().sample().hit().distance()),
                    far == null ? null : RaycastScan.round(far.distance()), far == null ? range : null);
        }).toList();
        var surfaces = surfaces(hits, eye);
        var visible = entities.get();
        double ms = (System.nanoTime() - start) / 1_000_000.0;
        return new Result(eye, RaycastScan.heading(yaw), range, 16 * pitches.length + changes.size(),
                Math.round(ms * 100) / 100.0, surfaces, open, edges, unknown, visible);
    }

    private static List<Surface> surfaces(List<RaycastScan.Hit> hits, double[] eye) {
        List<SurfaceGroup> groups = new ArrayList<>();
        hits.sort(Comparator.comparingDouble(RaycastScan.Hit::distance));
        for (var hit : hits) {
            var group = groups.stream().filter(candidate -> candidate.matches(hit)).findFirst().orElse(null);
            if (group == null) groups.add(new SurfaceGroup(hit));
            else group.add(hit);
        }
        Set<String> horizontalKinds = new HashSet<>();
        List<Surface> result = new ArrayList<>();
        for (var group : groups) {
            Surface surface = group.describe(eye);
            if ((surface.kind().equals("floor") || surface.kind().equals("ceiling"))
                    && !horizontalKinds.add(surface.kind())) continue;
            result.add(surface);
            if (result.size() == MAX_SURFACES) break;
        }
        return result;
    }

    private record Point(int x, int y, int z) {
        Point(RaycastScan.Hit hit) { this(hit.x(), hit.y(), hit.z()); }
    }

    private record Plane(String face, int coordinate, String kind) {
        static Plane of(RaycastScan.Hit hit) {
            int coordinate = switch (hit.face()) {
                case "east", "west" -> hit.x();
                case "north", "south" -> hit.z();
                default -> hit.y();
            };
            String kind;
            if (hit.fluid()) kind = "fluid";
            else if (hit.id().endsWith("_stairs")) kind = "stairs";
            else if (hit.face().equals("up")) kind = "floor";
            else if (hit.face().equals("down")) kind = "ceiling";
            else kind = "obstacle";
            return new Plane(hit.face(), coordinate, kind);
        }
    }

    private static final class SurfaceGroup {
        private final RaycastScan.Hit nearest;
        private final Plane plane;
        private final Map<Point, RaycastScan.Hit> points = new LinkedHashMap<>();
        private final int[] min;
        private final int[] max;

        SurfaceGroup(RaycastScan.Hit hit) {
            nearest = hit;
            plane = Plane.of(hit);
            min = coordinates(hit);
            max = min.clone();
            add(hit);
        }

        boolean matches(RaycastScan.Hit hit) {
            if (!plane.equals(Plane.of(hit))) return false;
            if ((hit.fluid() || plane.kind().equals("stairs")) && !nearest.id().equals(hit.id())) return false;
            for (Point point : points.keySet()) {
                if (Math.abs(point.x() - hit.x()) <= 3 && Math.abs(point.y() - hit.y()) <= 3
                        && Math.abs(point.z() - hit.z()) <= 3) return true;
            }
            return false;
        }

        void add(RaycastScan.Hit hit) {
            if (points.putIfAbsent(new Point(hit), hit) != null) return;
            int[] position = coordinates(hit);
            for (int i = 0; i < position.length; i++) {
                min[i] = Math.min(min[i], position[i]);
                max[i] = Math.max(max[i], position[i]);
            }
        }

        Surface describe(double[] eye) {
            String kind = plane.kind();
            if (kind.equals("obstacle") && points.size() >= 3 && max[1] > min[1]
                    && (max[0] > min[0] || max[2] > min[2])) kind = "wall";
            String dir = kind.equals("floor") || kind.equals("ceiling") ? null
                    : RaycastScan.direction(nearest.x() + 0.5 - eye[0], nearest.z() + 0.5 - eye[2]);
            var blocks = points.values().stream().map(RaycastScan.Hit::id).distinct().limit(3).toList();
            var features = points.values().stream().filter(hit -> {
                String path = hit.id().substring(hit.id().indexOf(':') + 1);
                return path.equals("glass") || path.endsWith("_glass") || path.endsWith("glass_pane");
            }).limit(1).map(hit -> new Feature(hit.id(), coordinates(hit))).toList();
            return new Surface(kind, dir, RaycastScan.round(nearest.distance()), coordinates(nearest),
                    points.size() > 1 ? new int[][]{min, max} : null, plane.face(), points.size(),
                    blocks, features.isEmpty() ? null : features);
        }
    }

    private static int[] coordinates(RaycastScan.Hit hit) {
        return new int[]{hit.x(), hit.y(), hit.z()};
    }
}
