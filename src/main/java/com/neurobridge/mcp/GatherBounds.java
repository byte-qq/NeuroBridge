package com.neurobridge.mcp;

/** Frozen resource cylinder. Movement and incidental terrain edits are native decisions. */
public record GatherBounds(int originX, int originY, int originZ, int maxRadius, int minY, int maxY) {
    public static final int DEFAULT_MAX_RADIUS = 16;
    public static final int MAX_ALLOWED_RADIUS = 32;

    public GatherBounds {
        if (maxRadius < 1 || maxRadius > MAX_ALLOWED_RADIUS || minY > maxY)
            throw new IllegalArgumentException("Invalid gather bounds");
    }

    public boolean withinRadius(int x, int z) {
        long dx = (long)x-originX, dz = (long)z-originZ;
        return dx*dx + dz*dz <= (long)maxRadius*maxRadius;
    }

    public boolean contains(int x, int y, int z) {
        return y >= minY && y <= maxY && withinRadius(x,z);
    }
}
