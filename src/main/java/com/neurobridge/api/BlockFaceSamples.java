package com.neurobridge.api;

import java.util.ArrayList;
import java.util.List;

final class BlockFaceSamples {
    private static final double[] FACE_OFFSETS = {0.5, 0.12, 0.88};
    static final List<Point> POINTS = points();

    record Point(double x, double y, double z) {}

    private BlockFaceSamples() {}

    private static List<Point> points() {
        List<Point> samples = new ArrayList<>(55);
        samples.add(new Point(0.5, 0.5, 0.5));
        // End rays just inside each face, so the ray crosses the outline even at a block boundary.
        for (double face : new double[]{0.02, 0.98}) {
            for (double u : FACE_OFFSETS) {
                for (double v : FACE_OFFSETS) {
                    samples.add(new Point(face, u, v));
                    samples.add(new Point(u, face, v));
                    samples.add(new Point(u, v, face));
                }
            }
        }
        return List.copyOf(samples);
    }
}
