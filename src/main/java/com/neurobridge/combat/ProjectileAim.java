package com.neurobridge.combat;

/**
 * Whether a projectile is flying at the player. Pure numbers so the rule can be tested without
 * a client: the dot product of the projectile velocity and the direction to the player is the
 * cosine of the angle between them, so {@code >= 0.85} means "roughly at me".
 */
public final class ProjectileAim {

    public static final double INCOMING_THRESHOLD = 0.85D;

    private ProjectileAim() {}

    public static boolean incoming(double vx, double vy, double vz,
                                   double tx, double ty, double tz,
                                   double threshold) {
        double velocity = Math.sqrt(vx * vx + vy * vy + vz * vz);
        double toTarget = Math.sqrt(tx * tx + ty * ty + tz * tz);
        if (velocity < 1.0E-4D || toTarget < 1.0E-4D) return false;
        double dot = (vx * tx + vy * ty + vz * tz) / (velocity * toTarget);
        return dot >= threshold;
    }

    public static boolean incoming(double vx, double vy, double vz, double tx, double ty, double tz) {
        return incoming(vx, vy, vz, tx, ty, tz, INCOMING_THRESHOLD);
    }
}
