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
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.AbstractSkeleton;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Pillager;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.entity.projectile.AbstractHurtingProjectile;
import net.minecraft.world.entity.projectile.ThrownTrident;
import net.minecraft.world.item.ShieldItem;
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
    private static final double SHIELD_RANGE = 5.0;
    private static final double PROJECTILE_SCAN = 6.0;
    private static final long DODGE_MS = 400L;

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
    private volatile int dodges = 0;
    private volatile boolean shieldUp = false;

    private volatile List<CombatPolicy.Threat> lastThreats = List.of();
    private long manualCombatUntilMs = 0L;
    private float lastAttackScale = 1.0F;
    private long lastGuardAttackMs = 0L;
    private long eatingSinceMs = 0L;
    private long lastEatMs = 0L;
    private long dodgeUntilMs = 0L;
    private boolean strafeRight = false;
    private boolean shieldRaised = false;
    private boolean attackScaleSampled = false;
    private boolean wasUsingItem = false;
    private int lastHitTargetId = -1;
    private long lastHitMs = 0L;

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
        boolean manualNow = detectManualCombat(mc, now);
        if (manualNow) {
            // The agent is fighting on its own; two attackers on one mob only look like
            // cheating to the server, so the guard watches instead.
            if (state != State.IDLE) standDown("manual combat");
            recordEvent("manual combat");
            return;
        }
        if (now < manualCombatUntilMs) return;
        if (now < cooldownUntilMs) return;

        List<CombatPolicy.Threat> threats = scan(mc);
        CombatPolicy.Limits limits = new CombatPolicy.Limits(
                config.combatEngageRadius, config.combatCreeperRadius,
                config.combatFleeHealth, config.combatOutnumberedHealth, 3, config.combatApproachRadius);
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
            if (state == State.IDLE) tickRecovery(mc, now);
            return;
        }

        lastThreatMs = now;
        stopEating();
        if (mc.player.isSleeping()) {
            mc.player.stopSleeping();
            recordEvent("woke up");
        }
        closeScreen(mc);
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
        double distance = mc.player.distanceTo(target);
        if (distance > ATTACK_RANGE && threat.ranged()) {
            // Close the gap on a shooter instead of standing in the open and eating arrows.
            approach(mc, target);
            tickShield(mc, config, true);
            return;
        }
        approach(mc, null);
        if (now > dodgeUntilMs) clearStrafe();
        boolean dodged = config.combatDodgeProjectiles && dodge(mc, now);
        boolean ready = distance <= ATTACK_RANGE && mc.player.getAttackStrengthScale(0.5F) >= 0.95F && !dodged;
        tickShield(mc, config, !ready && distance <= SHIELD_RANGE);
        if (ready) {
            releaseShield(mc);
            attack(mc, target);
        }
    }

    /** Walks towards {@code target}, or stops when it is null. */
    private void approach(Minecraft mc, LivingEntity target) {
        PlayerController controller = PlayerController.get();
        controller.setForward(target != null);
        controller.setSprinting(target != null);
        controller.setBackward(false);
    }

    /**
     * Side-steps an incoming arrow, trident or fireball for a few ticks. Returns true while the
     * dodge is in progress, so the guard does not try to swing mid-step.
     */
    private boolean dodge(Minecraft mc, long now) {
        if (dodgeUntilMs > now) return true;
        for (Entity entity : mc.level.getEntities(mc.player, mc.player.getBoundingBox().inflate(PROJECTILE_SCAN))) {
            boolean projectile = entity instanceof AbstractArrow
                    || entity instanceof ThrownTrident
                    || entity instanceof AbstractHurtingProjectile;
            if (!projectile) continue;
            Vec3 velocity = entity.getDeltaMovement();
            if (velocity.lengthSqr() < 1.0E-4D) continue;
            Vec3 toPlayer = mc.player.position().subtract(entity.position());
            if (!ProjectileAim.incoming(velocity.x, velocity.y, velocity.z,
                    toPlayer.x, toPlayer.y, toPlayer.z)) {
                continue;
            }
            dodgeUntilMs = now + DODGE_MS;
            strafeRight = !strafeRight;
            PlayerController controller = PlayerController.get();
            controller.setLeft(!strafeRight);
            controller.setRight(strafeRight);
            if (mc.player.onGround()) controller.setJumpOnce();
            recordEvent("dodging");
            return true;
        }
        return false;
    }

    private void clearStrafe() {
        PlayerController controller = PlayerController.get();
        controller.setLeft(false);
        controller.setRight(false);
    }

    /** Holds a shield up while a threat is close but a swing is not ready yet. */
    private void tickShield(Minecraft mc, NeuroConfig config, boolean want) {
        if (!config.combatUseShield || !want) {
            releaseShield(mc);
            return;
        }
        if (mc.player.isBlocking()) return;
        InteractionHand hand = shieldHand(mc);
        if (hand == null) return;
        mc.gameMode.useItem(mc.player, hand);
        shieldRaised = true;
    }

    private static InteractionHand shieldHand(Minecraft mc) {
        if (mc.player.getOffhandItem().getItem() instanceof ShieldItem) return InteractionHand.OFF_HAND;
        if (mc.player.getMainHandItem().getItem() instanceof ShieldItem) return InteractionHand.MAIN_HAND;
        return null;
    }

    private void releaseShield(Minecraft mc) {
        if (!shieldRaised) return;
        shieldRaised = false;
        if (mc.player != null && mc.player.isBlocking()) mc.gameMode.releaseUsingItem(mc.player);
    }

    private static boolean isRanged(Mob mob) {
        return mob instanceof AbstractSkeleton || mob instanceof Pillager
                || mob instanceof Witch || mob instanceof Blaze;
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
        if (threat.creeper() || mc.player.getHealth() <= config.combatFleeHealth) {
            // A creeper explodes before backpedalling clears the blast, and at low health
            // running away beats trading hits that will kill us.
            flee(mc, target);
            return;
        }
        // Back away while still watching the mob, so it can be hit if it closes the distance.
        PlayerController controller = PlayerController.get();
        controller.setBackward(true);
        controller.setForward(false);
        controller.setSprinting(false);
        face(mc, target);
        if (mc.player.distanceTo(target) <= ATTACK_RANGE && mc.player.getAttackStrengthScale(0.5F) >= 0.95F) {
            attack(mc, target);
        }
    }

    /** Turn away from the mob and run; no attack, because health is gone. */
    private void flee(Minecraft mc, LivingEntity target) {
        PlayerController controller = PlayerController.get();
        controller.setBackward(false);
        controller.setForward(true);
        controller.setSprinting(true);
        Vec3 eye = mc.player.getEyePosition();
        double dx = eye.x - target.getX();
        double dz = eye.z - target.getZ();
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx))) - 90.0F;
        controller.setLook(yaw, 0.0F);
    }

    private void attack(Minecraft mc, LivingEntity target) {
        mc.gameMode.attack(mc.player, target);
        lastGuardAttackMs = System.currentTimeMillis();
        lastHitTargetId = target.getId();
        lastHitMs = lastGuardAttackMs;
    }

    /**
     * The attack cooldown scale drops to zero on every swing. A drop the guard did not cause
     * means the agent is fighting, so the guard steps aside for a few seconds.
     *
     * <p>Two false positives had to be ruled out: the first sample after joining a world (the
     * ticker starts at zero, so the very first value is a "drop"), and using an item such as
     * food or a shield, which pauses the ticker and produces the same shape.
     */
    private boolean detectManualCombat(Minecraft mc, long now) {
        float scale = mc.player.getAttackStrengthScale(0.5F);
        boolean usingItem = mc.player.isUsingItem();
        if (!attackScaleSampled || usingItem || wasUsingItem) {
            attackScaleSampled = true;
            wasUsingItem = usingItem;
            lastAttackScale = scale;
            return false;
        }
        boolean dropped = scale + 0.35F < lastAttackScale && now - lastGuardAttackMs > 600L;
        lastAttackScale = scale;
        if (dropped) {
            manualCombatUntilMs = now + 3000L;
            return true;
        }
        return false;
    }

    /** Called by the script API before it attacks, so the guard does not swing at the same mob. */
    public void noteManualCombat() {
        manualCombatUntilMs = System.currentTimeMillis() + 3000L;
    }

    /** Eat between fights: only when nothing is close, never while the agent is using an item. */
    private void tickRecovery(Minecraft mc, long now) {
        if (eatingSinceMs > 0L) {
            boolean finished = !mc.player.isUsingItem() && now - eatingSinceMs > 400L;
            if (finished || now - eatingSinceMs > 4000L) {
                stopEating();
                lastEatMs = now;
            }
            return;
        }
        if (mc.player.getHealth() > NeuroConfig.get().combatEatHealth
                && mc.player.getFoodData().getFoodLevel() >= 18) {
            return;
        }
        if (mc.player.isUsingItem()) return;
        if (now - lastEatMs < 4000L) return;
        int slot = foodSlot(mc);
        if (slot < 0) return;
        mc.player.getInventory().selected = slot;
        PlayerController.get().startUseItem();
        eatingSinceMs = now;
        recordEvent("eating");
    }

    private static int foodSlot(Minecraft mc) {
        for (int slot = 0; slot < 9; slot++) {
            var stack = mc.player.getInventory().items.get(slot);
            if (!stack.isEmpty() && stack.isEdible() && mc.player.canEat(false)) return slot;
        }
        return -1;
    }

    private void stopEating() {
        if (eatingSinceMs == 0L) return;
        eatingSinceMs = 0L;
        PlayerController.get().stopUseItem();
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
        stopEating();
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
        stopEating();
        if (state == State.IDLE && !baritonePaused) return;
        state = State.IDLE;
        targetId = -1;
        targetType = "";
        PlayerController.get().stopAll();
        if (baritonePaused) {
            // The world changed under the task; resuming it after a death would keep mining
            // at the respawn point, but leaving it paused wedges Baritone forever.
            baritonePaused = false;
            BaritoneBridge.runQuietCommand("cancel");
        }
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
            long now = System.currentTimeMillis();
            boolean ours = targetId == lastHitTargetId && now - lastHitMs < 5000L;
            String label = targetType.isEmpty() ? "target" : targetType;
            if (ours) {
                kills++;
                recordEvent("killed " + label);
            } else {
                // A creeper that blew itself up is not our kill.
                recordEvent(label + " died");
            }
            targetId = -1;
            targetType = "";
        }
    }

    /** Closes whatever screen is open, including container screens the server still tracks. */
    private void closeScreen(Minecraft mc) {
        if (mc.screen == null) return;
        String name = mc.screen.getClass().getSimpleName();
        if (mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
            // setScreen(null) alone leaves the container open server-side, which let a
            // craftGrid call keep clicking slots while the guard was fighting.
            mc.player.closeContainer();
        }
        if (mc.screen != null) mc.setScreen(null);
        recordEvent("closed " + name);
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
                    mc.player.hasLineOfSight(mob),
                    isRanged(mob)));
        }
        lastThreats = List.copyOf(threats);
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
        out.addProperty("dodges", dodges);
        out.addProperty("shieldRaised", shieldUp);
        out.addProperty("lastDecision", lastDecision);
        JsonArray threats = new JsonArray();
        for (CombatPolicy.Threat threat : lastThreats) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", threat.id());
            entry.addProperty("type", threat.type());
            entry.addProperty("distance", Math.round(threat.distance() * 10.0D) / 10.0D);
            entry.addProperty("targeting", threat.targetingPlayer());
            threats.add(entry);
        }
        out.add("threats", threats);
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
