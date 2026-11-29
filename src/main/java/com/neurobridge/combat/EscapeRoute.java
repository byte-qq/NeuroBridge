package com.neurobridge.combat;

import java.util.List;

/**
 * Chooses which way the guard should step when it moves the player by hand.
 *
 * <p>Baritone finds a safe route for its own tasks, but the guard pauses it during a fight and
 * moves the player itself: a sprint away from a creeper is a straight line, and straight lines end
 * in lava. This rule is deliberately humble - it ranks a few candidate headings and never claims to
 * path-find - so it stays testable and cannot loop.
 *
 * <p>Preference order is "directly away", then the two diagonals, then the two sides. A heading is
 * acceptable when it is not instantly lethal and the drop below it is inside the safe limit.
 */
public final class EscapeRoute {

    /** Offsets in degrees tried from the away heading, most preferred first. */
    public static final double[] OFFSETS = {0.0D, 45.0D, -45.0D, 90.0D, -90.0D};

    /**
     * One heading as the guard sees it from the world.
     *
     * @param yaw     absolute heading to walk along
     * @param lethal  lava or fire in the cell the player would take
     * @param drop    blocks straight down to the first floor, clamped by the caller
     */
    public record Candidate(double yaw, boolean lethal, double drop) {}

    private EscapeRoute() {}

    /**
     * Index of the candidate to use, or {@code -1} when every heading is deadly.
     *
     * <p>The order of the preferences is what makes the result predictable: the guard keeps running
     * away from the mob unless the run is blocked. Small drops are preferred over large ones only
     * when nothing is fully safe, because a short fall the guard survives beats the blast it is
     * running from - but a long one does not.
     */
    public static int pick(List<Candidate> candidates, double safeFall) {
        if (candidates == null || candidates.isEmpty()) return -1;
        int best = -1;
        for (int i = 0; i < candidates.size(); i++) {
            Candidate candidate = candidates.get(i);
            if (candidate.lethal()) continue;
            if (candidate.drop() <= safeFall) return i;
            if (best < 0 || candidate.drop() < candidates.get(best).drop()) best = i;
        }
        return best;
    }

    /** True when the guard can take this step without dying or breaking its bones. */
    public static boolean acceptable(Candidate candidate, double safeFall) {
        return !candidate.lethal() && candidate.drop() <= safeFall;
    }

    /** The heading {@code offset} degrees off {@code yaw}, normalised to a Minecraft yaw. */
    public static float offsetYaw(float yaw, double offset) {
        float out = (float) (yaw + offset);
        while (out <= -180.0F) out += 360.0F;
        while (out > 180.0F) out -= 360.0F;
        return out;
    }

    /** Unit X of a heading; Minecraft yaw 0 faces +Z. */
    public static double dirX(float yaw) {
        return -Math.sin(Math.toRadians(yaw));
    }

    /** Unit Z of a heading. */
    public static double dirZ(float yaw) {
        return Math.cos(Math.toRadians(yaw));
    }
}
