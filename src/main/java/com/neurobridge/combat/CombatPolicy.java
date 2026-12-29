package com.neurobridge.combat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Combat decision rules, deliberately free of Minecraft types so every branch can be unit
 * tested without a client.
 *
 * <p>The guard never chases: a mob further than {@link Limits#engageRadius()} is not a target,
 * it is a threat to keep an eye on. That single rule is what keeps the guard from walking into
 * walls after a zombie it cannot reach.
 */
public final class CombatPolicy {

    public enum Action { IDLE, ENGAGE, RETREAT }

    /** A mob visible this tick. Distances are player-to-hitbox, not eye-to-eye. */
    public record Threat(int id, String type, double distance, boolean targetingPlayer,
                         boolean creeper, boolean lineOfSight, boolean ranged) {}

    /** Tunables mirrored from the mod config. */
    public record Limits(double engageRadius, double creeperRadius, double fleeHealth,
                         double outnumberedHealth, int outnumberedCount, double approachRadius) {
        public static Limits defaults() {
            return new Limits(3.2, 4.5, 8.0, 16.0, 3, 12.0);
        }
    }

    public record Decision(Action action, Threat target, String reason) {
        static Decision idle(String reason) {
            return new Decision(Action.IDLE, null, reason);
        }

        static Decision engage(Threat target, String reason) {
            return new Decision(Action.ENGAGE, target, reason);
        }

        static Decision retreat(Threat target, String reason) {
            return new Decision(Action.RETREAT, target, reason);
        }
    }

    private CombatPolicy() {}

    public static Decision decide(List<Threat> threats, double health, Limits limits) {
        if (threats == null || threats.isEmpty()) return Decision.idle("no threats");

        List<Threat> hostile = new ArrayList<>();
        for (Threat threat : threats) {
            if (threat.targetingPlayer() || threat.distance() <= limits.engageRadius()) {
                hostile.add(threat);
            }
        }
        if (hostile.isEmpty()) {
            // Nothing is targeting us or standing in reach yet. A shooter that can see us is
            // still worth walking towards, which is the case a longer approach radius exposed.
            Threat shooter = approachTarget(threats, limits);
            // Leaving melee range must not flip low-health retreat into pursuit.
            if (shooter != null && health <= limits.fleeHealth())
                return Decision.retreat(shooter, "health " + decimal(health));
            return shooter == null ? Decision.idle("nothing hostile")
                    : Decision.engage(shooter, "approaching " + shooter.type() + " at " + decimal(shooter.distance()));
        }

        for (Threat threat : hostile) {
            if (threat.creeper() && threat.distance() <= limits.creeperRadius()) {
                return Decision.retreat(threat, "creeper at " + decimal(threat.distance()));
            }
        }
        if (health <= limits.fleeHealth()) {
            return Decision.retreat(nearest(hostile), "health " + decimal(health));
        }
        if (health <= limits.outnumberedHealth() && hostile.size() >= limits.outnumberedCount()) {
            return Decision.retreat(nearest(hostile), "outnumbered " + hostile.size());
        }

        List<Threat> reachable = new ArrayList<>();
        for (Threat threat : hostile) {
            if (threat.distance() <= limits.engageRadius() && threat.lineOfSight()) {
                reachable.add(threat);
            }
        }
        if (reachable.isEmpty()) {
            // A skeleton or pillager shooting from across the room is worth walking to,
            // but only within approachRadius; the guard still never chases melee mobs.
            Threat shooter = approachTarget(threats, limits);
            return shooter == null ? Decision.idle("no reachable threat")
                    : Decision.engage(shooter,
                    "approaching " + shooter.type() + " at " + decimal(shooter.distance()));
        }
        Threat target = nearest(reachable);
        return Decision.engage(target, "engaging " + target.type() + " at " + decimal(target.distance()));
    }

    private static Threat approachTarget(List<Threat> threats, Limits limits) {
        Threat best = null;
        for (Threat threat : threats) {
            if (threat.ranged() && threat.lineOfSight() && threat.distance() <= limits.approachRadius()) {
                if (best == null || threat.distance() < best.distance()) best = threat;
            }
        }
        return best;
    }

    private static Threat nearest(List<Threat> threats) {
        Threat best = threats.get(0);
        for (Threat threat : threats) {
            if (threat.distance() < best.distance()) best = threat;
        }
        return best;
    }

    private static String decimal(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}