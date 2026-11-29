package com.neurobridge.combat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.PlayerController;
import com.neurobridge.script.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Automatic self-defence that runs on the client tick, independently of any script.
 *
 * <p>It exists because an agent that is mining, building or simply thinking cannot react to a
 * mob in the 50 ms a tick allows. The guard takes over rotation and attacks, pauses Baritone so
 * the task survives, and hands control back when the area is clear.
 *
 * <p>Invariants, in the order they matter:
 * <ul>
 *   <li>It never touches the script engine, so MCP calls keep working during a fight.</li>
 *   <li>It never chases: only mobs within reach are fought, which is what stops it walking into
 *       walls after something it cannot hit.</li>
 *   <li>Every engagement is bounded by {@code combatMaxSeconds}; after that it stands down.</li>
 *   <li>Any failure leaves no keys held and no Baritone task paused.</li>
 * </ul>
 */
public final class CombatGuard {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final CombatGuard INSTANCE = new CombatGuard();

    private static final int EVENT_LIMIT = 5;
    private static final long DISENGAGE_QUIET_MS = 2000L;
    private static final long ENGAGE_COOLDOWN_MS = 3000L;
    private static final double ATTACK_RANGE = 3.2;
    private static final double SCAN_PADDING = 3.0;

    public enum State { IDLE, ENGAGE, RETREAT, ERROR }

    private record Event(long tsMs, String text) {}

    private volatile State state = State.IDLE;
    private final Deque<Event> events = new ArrayDeque<>();

    private volatile String lastEvent = "";
    private volatile long lastEventMs = 0L;
    private volatile String lastDecision = "";
    private volatile String lastError = "";

    private int targetId = -1;
    private String targetType = "";
    private long engagedSinceMs = 0L;
    private long lastThreatMs = 0L;
    private long cooldownUntilMs = 0L;
    private boolean baritonePaused = false;
    private volatile int kills = 0;

    private CombatGuard() {}

    public static CombatGuard get() {
        return INSTANCE;
    }

    public State state() {
        return state;
    }

    /** True while the guard owns rotation and attack; scripts must not start world actions. */
    public boolean blocksActions() {
        State current = state;
        return current == State.ENGAGE || current == State.RETREAT;
    }

    public boolean isEnabled() {
        return !"off".equalsIgnoreCase(NeuroConfig.get().combatMode);
    }

    public void onClientTick() {
        try {
            tick();
        } catch (Throwable failure) {
            fail(failure);
        }
    }

    private void tick() {
        Minecraft mc = Minecraft.getInstance();
        NeuroConfig config = NeuroConfig.get();
        long now = System.currentTimeMillis();

        if (mc.player == null || mc.level == null || mc.player.isDeadOrDying()) {
            reset();
            return;
        }
        if (!isEnabled()) {
            standDown("disabled");
            return;
        }
        if (now < cooldownUntilMs) return;

        List<CombatPolicy.Threat> threats = scan(mc);
        CombatPolicy.Limits limits = new CombatPolicy.Limits(
                config.combatEngageRadius, config.combatCreeperRadius,
                config.combatFleeHealth, config.combatOutnumberedHealth, 3);
        CombatPolicy.Decision decision = CombatPolicy.decide(threats, mc.player.getHealth(), limits);
        lastDecision = decision.action().name().toLowerCase(Locale.ROOT) + (decision.target() == null
                ? "" : " " + decision.target().type());
        noteKill(mc);

        if ("advisory".equalsIgnoreCase(config.combatMode)) {
            // Observe and report only; never take the controls away from the agent.
            standDown("advisory");
            return;
        }

        if (decision.action() == CombatPolicy.Action.IDLE) {
            if (state != State.IDLE && now - lastThreatMs >= DISENGAGE_QUIET_MS) standDown("clear");
            return;
        }

        lastThreatMs = now;
        if (mc.screen != null) {
            // An open container or pause menu makes rotation and attacks impossible; the agent
            // asked for the screen to be closed whenever a threat is close enough to matter.
            mc.setScreen(null);
            recordEvent("closed " + (mc.screen == null ? "screen" : "gui"));
        }
        if (decision.action() == CombatPolicy.Action.ENGAGE) {
            engage(mc, config, decision.target(), now);
        } else {
            retreat(mc, config, decision.target(), now);
        }
    }

    private void engage(Minecraft mc, NeuroConfig config, CombatPolicy.Threat threat, long now) {
        if (state != State.ENGAGE || targetId != threat.id()) {
            begin(State.ENGAGE, threat, now, "engaging " + threat.type());
        }
        if (now - engagedSinceMs > Math.max(1, config.combatMaxSeconds) * 1000L) {
            abandon("engagement timeout");
            return;
        }
        LivingEntity target = living(mc, threat.id());
        if (target == null) {
            targetLost("target gone");
            return;
        }
        face(mc, target);
        if (mc.player.distanceTo(target) <= ATTACK_RANGE && mc.player.getAttackStrengthScale(0.5F) >= 0.95F) {
            mc.gameMode.attack(mc.player, target);
        }
    }

    private void retreat(Minecraft mc, NeuroConfig config, CombatPolicy.Threat threat, long now) {
        if (state != State.RETREAT || targetId != threat.id()) {
            begin(State.RETREAT, threat, now, "retreat: " + threat.type());
        }
        if (now - engagedSinceMs > Math.max(1, config.combatMaxSeconds) * 1000L) {
            abandon("retreat timeout");
            return;
        }
        LivingEntity target = living(mc, threat.id());
        if (target == null) {
            targetLost("target gone");
            return;
        }
        // Back away while still watching the mob, so it can be hit if it closes the distance.
        PlayerController controller = PlayerController.get();
        controller.setBackward(true);
        controller.setForward(false);
        face(mc, target);
        if (mc.player.distanceTo(target) <= ATTACK_RANGE && mc.player.getAttackStrengthScale(0.5F) >= 0.95F) {
            mc.gameMode.attack(mc.player, target);
        }
    }

    private void begin(State next, CombatPolicy.Threat threat, long now, String message) {
        state = next;
        targetId = threat.id();
        targetType = threat.type();
        engagedSinceMs = now;
        lastThreatMs = now;
        PlayerController.get().stopAll();
        if (!baritonePaused && BaritoneBridge.isActiveInternal()) {
            // Pause instead of cancel: the task resumes where it left off.
            BaritoneBridge.pauseTaskQuiet();
            baritonePaused = true;
        }
        recordEvent(message);
    }

    private void targetLost(String reason) {
        targetId = -1;
        targetType = "";
        standDown(reason);
    }

    private void abandon(String reason) {
        // A fight that cannot be finished must not loop forever.
        cooldownUntilMs = System.currentTimeMillis() + ENGAGE_COOLDOWN_MS;
        standDown(reason);
    }

    private void standDown(String reason) {
        if (state == State.IDLE && !baritonePaused) return;
        boolean wasActive = state != State.IDLE;
        state = State.IDLE;
        targetId = -1;
        targetType = "";
        PlayerController.get().stopAll();
        if (baritonePaused) {
            baritonePaused = false;
            BaritoneBridge.resumeTaskQuiet();
        }
        if (wasActive) recordEvent("stand down: " + reason);
    }

    private void reset() {
        if (state == State.IDLE && !baritonePaused) return;
        state = State.IDLE;
        targetId = -1;
        targetType = "";
        PlayerController.get().stopAll();
        baritonePaused = false;
        engagedSinceMs = 0L;
        lastThreatMs = 0L;
    }

    private void fail(Throwable failure) {
        lastError = failure.getClass().getSimpleName()
                + (failure.getMessage() == null ? "" : ": " + failure.getMessage());
        LOGGER.error("Combat guard failed and released control", failure);
        state = State.ERROR;
        targetId = -1;
        try {
            PlayerController.get().stopAll();
            if (baritonePaused) {
                baritonePaused = false;
                BaritoneBridge.resumeTaskQuiet();
            }
        } catch (Throwable ignored) {
        }
        cooldownUntilMs = System.currentTimeMillis() + ENGAGE_COOLDOWN_MS;
        recordEvent("error: " + lastError);
        state = State.IDLE;
    }

    private void noteKill(Minecraft mc) {
        if (targetId < 0 || state == State.IDLE) return;
        Entity entity = mc.level.getEntity(targetId);
        if (entity == null || !entity.isAlive()) {
            kills++;
            recordEvent("killed " + (targetType.isEmpty() ? "target" : targetType));
            targetId = -1;
            targetType = "";
        }
    }

    private List<CombatPolicy.Threat> scan(Minecraft mc) {
        double radius = Math.max(NeuroConfig.get().combatCreeperRadius,
                NeuroConfig.get().combatEngageRadius) + SCAN_PADDING;
        AABB box = mc.player.getBoundingBox().inflate(radius);
        // Mob + Enemy, not Monster: slimes and phantoms are hostile but do not extend Monster.
        List<Mob> mobs = mc.level.getEntitiesOfClass(Mob.class, box,
                mob -> mob.isAlive() && !mob.isSpectator() && mob instanceof Enemy);
        List<CombatPolicy.Threat> threats = new ArrayList<>(mobs.size());
        for (Mob mob : mobs) {
            double distance = mc.player.distanceTo(mob) - mob.getBbWidth() * 0.5D;
            threats.add(new CombatPolicy.Threat(
                    mob.getId(),
                    typeName(mob),
                    Math.max(0.0D, distance),
                    mob.getTarget() == mc.player,
                    mob instanceof Creeper,
                    mc.player.hasLineOfSight(mob)));
        }
        return threats;
    }

    private static String typeName(Mob mob) {
        try {
            return BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).getPath();
        } catch (RuntimeException ignored) {
            return mob.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        }
    }

    private static LivingEntity living(Minecraft mc, int id) {
        Entity entity = mc.level.getEntity(id);
        return entity instanceof LivingEntity livingEntity && livingEntity.isAlive() ? livingEntity : null;
    }

    private static void face(Minecraft mc, LivingEntity target) {
        Vec3 eye = mc.player.getEyePosition();
        Vec3 aim = target.getBoundingBox().getCenter();
        double dx = aim.x - eye.x;
        double dy = aim.y - eye.y;
        double dz = aim.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx))) - 90.0F;
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horizontal)));
        PlayerController.get().setLook(yaw, Math.max(-90.0F, Math.min(90.0F, pitch)));
    }

    private void recordEvent(String text) {
        long now = System.currentTimeMillis();
        lastEvent = text;
        lastEventMs = now;
        synchronized (events) {
            if (events.size() >= EVENT_LIMIT) events.removeFirst();
            events.addLast(new Event(now, text));
        }
    }

    /** Status for {@code health} and {@code combat/status}. */
    public JsonObject statusJson() {
        JsonObject out = new JsonObject();
        out.addProperty("mode", NeuroConfig.get().combatMode);
        out.addProperty("state", state.name().toLowerCase(Locale.ROOT));
        if (targetId >= 0) {
            out.addProperty("targetId", targetId);
            out.addProperty("targetType", targetType);
        }
        out.addProperty("baritonePaused", baritonePaused);
        out.addProperty("kills", kills);
        out.addProperty("lastDecision", lastDecision);
        if (!lastEvent.isEmpty()) {
            out.addProperty("lastEvent", lastEvent);
            out.addProperty("lastEventAgeMs", Math.max(0L, System.currentTimeMillis() - lastEventMs));
        }
        if (!lastError.isEmpty()) out.addProperty("lastError", lastError);
        JsonArray log = new JsonArray();
        synchronized (events) {
            long now = System.currentTimeMillis();
            for (Event event : events) {
                JsonObject entry = new JsonObject();
                entry.addProperty("ageMs", Math.max(0L, now - event.tsMs()));
                entry.addProperty("text", event.text());
                log.add(entry);
            }
        }
        out.add("events", log);
        return out;
    }
}
