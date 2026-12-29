package com.neurobridge.combat;

import com.neurobridge.api.StatusNumbers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.PlayerController;
import com.neurobridge.control.MovementState;
import com.neurobridge.script.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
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
 *   <li>Only ranged targets can trigger a bounded approach outside attack range.</li>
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
    private static final long BARITONE_RESUME_RETRY_MS = 500L;
    private static final double ATTACK_RANGE = 3.2;
    private static final double STEP_JUMP_LOOKAHEAD = 0.65D;
    private static final double STEP_JUMP_RISE = 1.25D;
    private static final double SCAN_PADDING = 3.0;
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
    private long nextBaritoneResumeMs;
    private Object observedWorld;
    private Object observedPlayer;
    private MovementState.Snapshot savedMovement;
    private int slotBeforeCombat = -1;
    private String chosenWeapon = "";
    private volatile int kills = 0;
    private volatile int dodges = 0;
    private volatile int projectiles = 0;

    private volatile List<CombatPolicy.Threat> lastThreats = List.of();
    private long manualCombatUntilMs = 0L;
    private long eatingSinceMs = 0L;
    private int slotBeforeEating = -1;
    private long lastEatMs = 0L;
    private long dodgeUntilMs = 0L;
    private boolean strafeRight = false;
    private volatile boolean shieldRaised = false;
    private boolean useKeyHeld = false;
    private int lastHurtStamp = -1;
    private boolean hurtStampKnown = false;
    private int lastHitTargetId = -1;
    private long lastHitMs = 0L;
    private long lastManualEventMs = 0L;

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

    /** Read on the client thread while sampling Baritone's current process. */
    public boolean holdsBaritonePause() {
        return baritonePaused;
    }

    public boolean isEnabled() {
        return !"off".equalsIgnoreCase(NeuroConfig.get().combatMode);
    }

    public void onClientTick(boolean scriptRunning) {
        try {
            tick(scriptRunning);
        } catch (Throwable failure) {
            fail(failure);
        }
    }

    private void tick(boolean scriptRunning) {
        Minecraft mc = Minecraft.getInstance();
        NeuroConfig config = NeuroConfig.get();
        long now = System.currentTimeMillis();

        if (mc.player == null || mc.level == null || mc.player.isDeadOrDying()) {
            if (mc.player != null && mc.player.isDeadOrDying() && observedPlayer != null) {
                synchronized (traceLock) { deathTrace = trace.deepCopy(); trace = new JsonArray(); }
            }
            reset();
            return;
        }
        if (observedWorld != null && (observedWorld != mc.level || observedPlayer != mc.player)) reset();
        observedWorld = mc.level;
        observedPlayer = mc.player;
        if (state == State.IDLE) releaseBaritonePause();
        if (!isEnabled()) {
            standDown("disabled");
            return;
        }
        if (com.neurobridge.control.AirRescue.active()) {
            savedMovement = null;
            standDown("low_air");
            return;
        }
        boolean manualNow = detectManualCombat(mc);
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
        // The reason says *why*, which is what a caller needs to tell an approach from a fight.
        lastDecision = decision.reason();
        noteKill(mc);

        if ("advisory".equalsIgnoreCase(config.combatMode)) {
            // Observe and report only; never take the controls away from the agent.
            standDown("advisory");
            return;
        }

        if (decision.action() == CombatPolicy.Action.IDLE) {
            if (state != State.IDLE) {
                // Keep the navigation lease during the quiet period, never the last movement.
                PlayerController.get().stopAll();
                dodgeUntilMs = 0;
                releaseShield();
                if (now - lastThreatMs >= DISENGAGE_QUIET_MS) standDown("clear");
            }
            if (state == State.IDLE && !scriptRunning) tickRecovery(mc, now);
            else if (scriptRunning) stopEating();
            return;
        }

        lastThreatMs = now;
        attackDecision = "retreat";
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
        recordTrace(mc, decision.target(), now);
    }

    private final Object traceLock = new Object();
    private JsonArray trace = new JsonArray(), deathTrace = new JsonArray();
    private String attackDecision;

    private void recordTrace(Minecraft mc, CombatPolicy.Threat target, long now) {
        var row = new JsonObject();
        var motion = PlayerController.get().snapshotMovement();
        row.addProperty("tick", mc.player.tickCount);
        row.addProperty("id", target.id());
        row.addProperty("reason", lastDecision);
        row.addProperty("hp", mc.player.getHealth());
        row.addProperty("distance", Math.round(target.distance()*100)/100.0);
        row.addProperty("move", (motion.forward()?"F":motion.backward()?"B":"-") +
                (motion.left()?"L":motion.right()?"R":"-"));
        row.addProperty("shield", shieldHand(mc) != null);
        row.addProperty("usingShield", mc.player.getUseItem().getItem() instanceof ShieldItem);
        row.addProperty("blocking", mc.player.isBlocking());
        row.addProperty("dodgeMs", Math.max(0, dodgeUntilMs-now));
        row.addProperty("attack", attackDecision);
        synchronized (traceLock) {
            if (trace.size() >= 120) trace.remove(0);
            trace.add(row);
        }
    }

    public JsonObject tracedStatus() {
        var result = statusJson(true);
        synchronized (traceLock) {
            result.add("ticks", trace.deepCopy());
            result.add("beforeDeath", deathTrace.deepCopy());
        }
        return result;
    }

    private void engage(Minecraft mc, NeuroConfig config, CombatPolicy.Threat threat, long now) {
        attackDecision = "unavailable";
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
        float yaw = face(mc, target);
        double distance = mc.player.distanceTo(target);
        if (distance > ATTACK_RANGE) {
            attackDecision = "range";
            // Out of reach: close the distance at full speed. A raised shield cuts movement to a
            // fifth, so it stays down while walking and incoming arrows are side-stepped instead.
            releaseShield();
            approach(mc, threat.ranged(), yaw);
            if (now > dodgeUntilMs) clearStrafe();
            dodge(mc, now);
            return;
        }
        approach(mc, false, yaw);
        if (now > dodgeUntilMs) clearStrafe();
        boolean dodging = dodge(mc, now);
        // A shield blocks melee from the front and does not stop us swinging, so it stays up for
        // the whole exchange rather than being dropped for every hit.
        tickShield(mc, config);
        attackDecision = dodging ? "dodge" : "cooldown";
        if (mc.player.getAttackStrengthScale(0.5F) >= 0.95F && !dodging) {
            attackDecision = "attempt";
            attack(mc, target);
        }
    }

    /** Moves along the heading queued for the next movement tick if the first step is safe. */
    private void approach(Minecraft mc, boolean go, float yaw) {
        PlayerController controller = PlayerController.get();
        if (go) {
            double safeFall = Math.max(0.0D, NeuroConfig.get().combatSafeFall);
            EscapeRoute.Candidate step = probe(mc, yaw, safeFall);
            if (!EscapeRoute.acceptable(step, safeFall)) {
                go = false;
                recordEventOnce(step.lethal() ? "held position: lava ahead" : "held position: drop ahead");
            }
        }
        controller.setForward(go);
        controller.setSprinting(go);
        controller.setBackward(false);
        if (go && canJumpStep(mc, yaw)) controller.setJumpOnce();
    }

    private static boolean canJumpStep(Minecraft mc, float yaw) {
        var player = mc.player;
        if (!player.onGround() || !player.horizontalCollision || player.isInWaterOrBubble()) return false;

        double dx = EscapeRoute.dirX(yaw) * STEP_JUMP_LOOKAHEAD;
        double dz = EscapeRoute.dirZ(yaw) * STEP_JUMP_LOOKAHEAD;
        AABB body = player.getBoundingBox();
        AABB ahead = body.expandTowards(dx, 0.0D, dz);
        AABB overStep = ahead.move(0.0D, 1.0D, 0.0D).expandTowards(0.0D, STEP_JUMP_RISE - 1.0D, 0.0D);
        return !mc.level.noCollision(player, ahead)
                && mc.level.noCollision(player, body.expandTowards(0.0D, STEP_JUMP_RISE, 0.0D))
                && mc.level.noCollision(player, overStep);
    }

    /**
     * Side-steps an incoming arrow, trident or fireball for a few ticks. Returns true while the
     * dodge is in progress, so the guard does not try to swing mid-step.
     */
    private boolean dodge(Minecraft mc, long now) {
        if (!NeuroConfig.get().combatDodgeProjectiles) return false;
        if (dodgeUntilMs > now) return true;
        int seen = 0;
        for (Entity entity : mc.level.getEntities(mc.player, mc.player.getBoundingBox().inflate(PROJECTILE_SCAN))) {
            boolean projectile = entity instanceof AbstractArrow
                    || entity instanceof ThrownTrident
                    || entity instanceof AbstractHurtingProjectile;
            if (!projectile) continue;
            seen++;
            Vec3 velocity = entity.getDeltaMovement();
            if (velocity.lengthSqr() < 1.0E-4D) continue;
            Vec3 toPlayer = mc.player.position().subtract(entity.position());
            if (!ProjectileAim.incoming(velocity.x, velocity.y, velocity.z,
                    toPlayer.x, toPlayer.y, toPlayer.z)) {
                continue;
            }
            projectiles = seen;
            dodgeUntilMs = now + DODGE_MS;
            strafeRight = !strafeRight;
            PlayerController controller = PlayerController.get();
            controller.setLeft(!strafeRight);
            controller.setRight(strafeRight);
            if (mc.player.onGround()) controller.setJumpOnce();
            dodges++;
            recordEvent("dodging");
            return true;
        }
        projectiles = seen;
        return false;
    }

    private void clearStrafe() {
        PlayerController controller = PlayerController.get();
        controller.setLeft(false);
        controller.setRight(false);
    }

    /**
     * Holds a shield up in melee range.
     *
     * <p>Two vanilla details make the naive version useless: {@code Minecraft#tick} releases any
     * item use whose use key is not held, so the key state has to be ours; and {@code useItem}
     * restarts the use timer, so it is called once instead of every tick — {@code isBlocking()}
     * only becomes true after five ticks of uninterrupted use.
     */
    private void tickShield(Minecraft mc, NeuroConfig config) {
        if (!config.combatUseShield || shieldHand(mc) == null) {
            releaseShield();
            return;
        }
        if (mc.player.isUsingItem()) {
            if (mc.player.getUseItem().getItem() instanceof ShieldItem) {
                mc.options.keyUse.setDown(true);
                useKeyHeld = true;
                shieldRaised = mc.player.isBlocking();
            } else {
                // Something else is in use, such as food: do not fight the controller over it.
                shieldRaised = false;
            }
            return;
        }
        mc.options.keyUse.setDown(true);
        useKeyHeld = true;
        if (mc.gameMode != null) mc.gameMode.useItem(mc.player, shieldHand(mc));
        shieldRaised = mc.player.isBlocking();
    }

    private static InteractionHand shieldHand(Minecraft mc) {
        if (mc.player.getOffhandItem().getItem() instanceof ShieldItem) return InteractionHand.OFF_HAND;
        if (mc.player.getMainHandItem().getItem() instanceof ShieldItem) return InteractionHand.MAIN_HAND;
        return null;
    }

    private void releaseShield() {
        shieldRaised = false;
        boolean wasHeld = useKeyHeld;
        // Cleared unconditionally, so a world unload cannot leave the use key stuck down.
        useKeyHeld = false;
        if (!wasHeld) return;
        Minecraft mc = Minecraft.getInstance();
        mc.options.keyUse.setDown(false);
        if (mc.player != null && mc.gameMode != null
                && mc.player.isUsingItem()
                && mc.player.getUseItem().getItem() instanceof ShieldItem) {
            mc.gameMode.releaseUsingItem(mc.player);
        }
    }

    private static boolean isRanged(Mob mob) {
        return mob instanceof AbstractSkeleton || mob instanceof Pillager
                || mob instanceof Witch || mob instanceof Blaze;
    }

    private void retreat(Minecraft mc, NeuroConfig config, CombatPolicy.Threat threat, long now) {
        if (state != State.RETREAT || targetId != threat.id()) {
            begin(State.RETREAT, threat, now, "retreat: " + threat.type());
        }
        // Backing off is faster with both hands free, and a shield does nothing against a blast.
        releaseShield();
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
        double safeFall = Math.max(0.0D, config.combatSafeFall);
        EscapeRoute.Candidate behind = probe(mc,
                EscapeRoute.offsetYaw(mc.player.getYRot(), 180.0D), safeFall);
        boolean canBackOff = EscapeRoute.acceptable(behind, safeFall);
        if (!canBackOff) {
            recordEventOnce(behind.lethal() ? "held position: lava behind" : "held position: drop behind");
        }
        controller.setBackward(canBackOff);
        controller.setForward(false);
        controller.setSprinting(false);
        face(mc, target);
        if (mc.player.distanceTo(target) <= ATTACK_RANGE && mc.player.getAttackStrengthScale(0.5F) >= 0.95F) {
            attack(mc, target);
        }
    }

    /** Sprint away from a creeper or a mob that threatens a low-health player. */
    private void flee(Minecraft mc, LivingEntity target) {
        PlayerController controller = PlayerController.get();
        NeuroConfig config = NeuroConfig.get();
        double safeFall = Math.max(0.0D, config.combatSafeFall);
        double riskyFall = EscapeRoute.riskyFall(mc.player.getHealth(),
                Math.max(safeFall, config.combatMaxFall));
        float away = awayYaw(mc, target);
        Float heading = escapeHeading(mc, away, safeFall, riskyFall);
        controller.setBackward(false);
        if (heading == null) {
            // Every way out is lethal or too deep. Standing still next to a mob is survivable;
            // a fall that cannot be survived is not, and neither is lava.
            controller.setForward(false);
            controller.setSprinting(false);
            face(mc, target);
            recordEventOnce(boxedIn(mc, away, safeFall) ? "held position: boxed in by lava"
                    : "held position: no survivable escape");
            return;
        }
        if (Math.abs(heading - away) > 0.5F) recordEventOnce("escape: detoured");
        controller.setForward(true);
        controller.setSprinting(true);
        controller.setLook(heading, 0.0F);
        if (canJumpStep(mc, heading)) controller.setJumpOnce();
    }

    /** Heading straight away from {@code target}, as a Minecraft yaw. */
    private static float awayYaw(Minecraft mc, LivingEntity target) {
        Vec3 eye = mc.player.getEyePosition();
        double dx = eye.x - target.getX();
        double dz = eye.z - target.getZ();
        return (float) (Math.toDegrees(Math.atan2(dz, dx))) - 90.0F;
    }

    /**
     * The away heading, then the two diagonals, then the sides - whatever the guard can actually
     * run along. Null when nothing is within reach of a survivable step.
     */
    private static Float escapeHeading(Minecraft mc, float awayYaw, double safeFall, double riskyFall) {
        List<EscapeRoute.Candidate> candidates = new ArrayList<>(EscapeRoute.OFFSETS.length);
        for (double offset : EscapeRoute.OFFSETS) {
            candidates.add(probe(mc, EscapeRoute.offsetYaw(awayYaw, offset), Math.max(safeFall, riskyFall)));
        }
        int index = EscapeRoute.pick(candidates, safeFall, riskyFall);
        return index < 0 ? null : (float) candidates.get(index).yaw();
    }

    /** True when every direction out is lava or fire, which is what the event text reports. */
    private static boolean boxedIn(Minecraft mc, float awayYaw, double safeFall) {
        for (double offset : EscapeRoute.OFFSETS) {
            if (!probe(mc, EscapeRoute.offsetYaw(awayYaw, offset), safeFall).lethal()) return false;
        }
        return true;
    }

    /** Reads the world the way the guard is about to walk into it. */
    private static EscapeRoute.Candidate probe(Minecraft mc, float yaw, double maxDrop) {
        double x = mc.player.getX() + EscapeRoute.dirX(yaw) * 1.2D;
        double z = mc.player.getZ() + EscapeRoute.dirZ(yaw) * 1.2D;
        BlockPos base = BlockPos.containing(x, mc.player.getY() + 0.1D, z);
        if (!mc.level.hasChunkAt(base)) {
            return new EscapeRoute.Candidate(yaw, false, Double.POSITIVE_INFINITY);
        }
        boolean lethal = deadly(mc.level.getBlockState(base)) || deadly(mc.level.getBlockState(base.above()));
        BlockPos.MutableBlockPos pos = base.below().mutable();
        double drop = Double.POSITIVE_INFINITY;
        for (int i = 0; i <= maxDrop && !mc.level.isOutsideBuildHeight(pos); i++) {
            BlockState state = mc.level.getBlockState(pos);
            if (deadly(state)) {
                lethal = true;
                drop = i;
                break;
            }
            if (state.getFluidState().is(FluidTags.WATER)
                    && state.getCollisionShape(mc.level, pos).isEmpty()) {
                // Landing in water is not a fall at all.
                drop = 0.0D;
                break;
            }
            if (!state.getFluidState().isEmpty() || !state.getCollisionShape(mc.level, pos).isEmpty()) {
                // A floor or another fluid: the fall ends here, whatever its depth.
                drop = i;
                break;
            }
            pos.move(0, -1, 0);
        }
        return new EscapeRoute.Candidate(yaw, lethal, drop);
    }

    private static boolean deadly(BlockState state) {
        return state.getFluidState().is(FluidTags.LAVA)
                || state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE);
    }

    private void attack(Minecraft mc, LivingEntity target) {
        mc.gameMode.attack(mc.player, target);
        // Remember the hit we made, so it is not mistaken for the agent's own swing below.
        lastHurtStamp = mc.player.getLastHurtMobTimestamp();
        lastHitTargetId = target.getId();
        lastHitMs = System.currentTimeMillis();
    }

    /**
     * The agent is fighting when it holds the attack key or lands a hit the guard did not make.
     *
     * <p>Attack cooldowns are deliberately not used as the signal: vanilla resets the ticker
     * whenever the main-hand item changes, so refilling a hotbar slot looks exactly like a swing.
     */
    private boolean detectManualCombat(Minecraft mc) {
        boolean key = mc.options.keyAttack.isDown();
        int stamp = mc.player.getLastHurtMobTimestamp();
        if (!hurtStampKnown) {
            // The first tick in a world must not compare against a stale stamp from the last one.
            hurtStampKnown = true;
            lastHurtStamp = stamp;
            return false;
        }
        boolean foreignHit = stamp != lastHurtStamp;
        if (foreignHit) lastHurtStamp = stamp;
        if (!key && !foreignHit) return false;
        long now = System.currentTimeMillis();
        // Report the hand-off once per entry, not once per tick while the key stays down.
        boolean fresh = manualCombatUntilMs <= now;
        manualCombatUntilMs = now + 3000L;
        return fresh;
    }

    /** Called by the script API before it attacks, so the guard does not swing at the same mob. */
    public void noteManualCombat() {
        long now = System.currentTimeMillis();
        manualCombatUntilMs = now + 3000L;
        // Visible in the event log too: a caller that took over should not look like the guard
        // doing nothing. Throttled so an attacking script does not flush the log every tick.
        if (now - lastManualEventMs >= 500L) {
            lastManualEventMs = now;
            recordEvent("manual combat (api)");
        }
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
        if (mc.screen != null || !mc.player.canEat(false) || mc.player.containerMenu != mc.player.inventoryMenu
                || !mc.player.inventoryMenu.getCarried().isEmpty()) return;
        int slot = foodSlot(mc);
        if (slot < 0) return;
        if (slot >= 9) {
            refillFood(mc, slot);
            return;
        }
        slotBeforeEating = mc.player.getInventory().selected;
        mc.player.getInventory().selected = slot;
        PlayerController.get().startUseItem();
        eatingSinceMs = now;
        recordEvent("eating");
    }

    private static int foodSlot(Minecraft mc) {
        int best = -1, score = -1;
        for (int slot = 0; slot < 36; slot++) {
            var stack = mc.player.getInventory().items.get(slot);
            if (stack.isEmpty() || !stack.isEdible()) continue;
            var food = stack.getItem().getFoodProperties(stack, mc.player);
            if (food == null) continue;
            int candidate = FoodChoice.score(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(),
                    food.getNutrition(), !food.getEffects().isEmpty(), mc.player.getFoodData().getFoodLevel(),
                    mc.player.getHealth(), NeuroConfig.get().combatFleeHealth);
            if (candidate > score) { best = slot; score = candidate; }
        }
        return best;
    }

    private static void refillFood(Minecraft mc, int source) {
        if (mc.gameMode == null || mc.player.containerMenu != mc.player.inventoryMenu || !mc.player.canEat(false)) return;
        var inventory = mc.player.getInventory();
        int destination = -1;
        for (int slot = 0; slot < 9; slot++) {
            if (inventory.getItem(slot).isEmpty()) { destination = slot; break; }
        }
        if (destination < 0) destination = (inventory.selected + 1) % 9;
        mc.gameMode.handleInventoryMouseClick(mc.player.inventoryMenu.containerId, source, destination,
                net.minecraft.world.inventory.ClickType.SWAP, mc.player);
    }

    private void stopEating() {
        if (eatingSinceMs == 0L) return;
        eatingSinceMs = 0L;
        PlayerController.get().releaseUseItemNow();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && slotBeforeEating >= 0) mc.player.getInventory().selected = slotBeforeEating;
        slotBeforeEating = -1;
    }

    private void begin(State next, CombatPolicy.Threat threat, long now, String message) {
        if (state == State.IDLE) {
            savedMovement = PlayerController.get().snapshotMovement();
            engagedSinceMs = now;
            chooseWeapon(Minecraft.getInstance());
        }
        dodgeUntilMs = 0L;
        state = next;
        targetId = threat.id();
        targetType = threat.type();
        lastThreatMs = now;
        PlayerController.get().stopAll();
        if (!baritonePaused && !BaritoneBridge.isPausedNow() && BaritoneBridge.isActiveInternal()) {
            // Pause instead of cancel: the task resumes where it left off.
            baritonePaused = BaritoneBridge.pauseTaskQuiet();
        }
        recordEvent(message);
    }

    private void chooseWeapon(Minecraft mc) {
        var player = mc.player;
        slotBeforeCombat = player.getInventory().selected;
        chosenWeapon = BuiltInRegistries.ITEM.getKey(player.getMainHandItem().getItem()).toString();
        if (player.isUsingItem() || player.swinging) return;
        double[] damage = new double[9];
        for (int i = 0; i < damage.length; i++) {
            var modifiers = player.getInventory().getItem(i).getAttributeModifiers(EquipmentSlot.MAINHAND).get(Attributes.ATTACK_DAMAGE);
            double base = player.getAttributeBaseValue(Attributes.ATTACK_DAMAGE);
            for (AttributeModifier modifier : modifiers) if (modifier.getOperation() == AttributeModifier.Operation.ADDITION) base += modifier.getAmount();
            double total = base;
            for (AttributeModifier modifier : modifiers) if (modifier.getOperation() == AttributeModifier.Operation.MULTIPLY_BASE) total += base * modifier.getAmount();
            for (AttributeModifier modifier : modifiers) if (modifier.getOperation() == AttributeModifier.Operation.MULTIPLY_TOTAL) total *= 1 + modifier.getAmount();
            damage[i] = total;
        }
        player.getInventory().selected = WeaponChoice.best(damage, slotBeforeCombat);
        chosenWeapon = BuiltInRegistries.ITEM.getKey(player.getMainHandItem().getItem()).toString();
    }

    private void restoreWeapon() {
        Minecraft mc = Minecraft.getInstance();
        if (slotBeforeCombat >= 0 && mc.player != null) mc.player.getInventory().selected = slotBeforeCombat;
        slotBeforeCombat = -1;
        chosenWeapon = "";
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
        releaseShield();
        restoreWeapon();
        dodgeUntilMs = 0L;
        projectiles = 0;
        if (state == State.IDLE) return;
        state = State.IDLE;
        targetId = -1;
        targetType = "";
        PlayerController.get().stopAll();
        if (savedMovement != null) PlayerController.get().restoreMovement(savedMovement);
        savedMovement = null;
        releaseBaritonePause();
        recordEvent("stand down: " + reason);
    }

    private void releaseBaritonePause() {
        if (!baritonePaused) return;
        long now = System.currentTimeMillis();
        // The pause process relinquishes control on a later Baritone tick.
        if (nextBaritoneResumeMs != 0L && !BaritoneBridge.isPausedNow()) {
            baritonePaused = false;
            nextBaritoneResumeMs = 0L;
        } else if (now >= nextBaritoneResumeMs) {
            BaritoneBridge.resumeTaskQuiet();
            nextBaritoneResumeMs = now + BARITONE_RESUME_RETRY_MS;
        }
    }

    private void reset() {
        observedWorld = null;
        observedPlayer = null;
        slotBeforeEating = -1;
        slotBeforeCombat = -1;
        chosenWeapon = "";
        savedMovement = null;
        stopEating();
        releaseShield();
        hurtStampKnown = false;
        if (state == State.IDLE && !baritonePaused) return;
        state = State.IDLE;
        targetId = -1;
        targetType = "";
        PlayerController.get().stopAll();
        if (baritonePaused) {
            // The world changed under the task; resuming it after a death would keep mining
            // at the respawn point, but leaving it paused wedges Baritone forever.
            baritonePaused = false;
            nextBaritoneResumeMs = 0L;
            BaritoneBridge.runQuietCommand("cancel");
        }
        engagedSinceMs = 0L;
        lastThreatMs = 0L;
    }

    private void fail(Throwable failure) {
        lastError = failure.getClass().getSimpleName()
                + (failure.getMessage() == null ? "" : ": " + failure.getMessage());
        restoreWeapon();
        savedMovement = null;
        LOGGER.error("Combat guard failed and released control", failure);
        state = State.ERROR;
        targetId = -1;
        try {
            releaseShield();
            PlayerController.get().stopAll();
            releaseBaritonePause();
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
        // The scan must reach as far as the approach rule, or a shooter outside swing range is
        // filtered out before the policy ever sees it.
        double radius = Math.max(NeuroConfig.get().combatCreeperRadius,
                Math.max(NeuroConfig.get().combatEngageRadius,
                        NeuroConfig.get().combatApproachRadius)) + SCAN_PADDING;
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

    private static float face(Minecraft mc, LivingEntity target) {
        Vec3 eye = mc.player.getEyePosition();
        Vec3 aim = target.getBoundingBox().getCenter();
        double dx = aim.x - eye.x;
        double dy = aim.y - eye.y;
        double dz = aim.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx))) - 90.0F;
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horizontal)));
        PlayerController.get().setLook(yaw, Math.max(-90.0F, Math.min(90.0F, pitch)));
        return yaw;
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

    /** Records {@code text} only when it differs from the last event, so a held state logs once. */
    private void recordEventOnce(String text) {
        if (!text.equals(lastEvent)) recordEvent(text);
    }

    public JsonObject lineJson() {
        JsonObject out = new JsonObject();
        out.addProperty("mode", NeuroConfig.get().combatMode);
        out.addProperty("state", state.name().toLowerCase(Locale.ROOT));
        if (targetId >= 0) out.addProperty("targetType", targetType);
        return out;
    }

    public JsonObject summaryJson() {
        JsonObject out = lineJson();
        out.addProperty("kills", kills);
        out.addProperty("threatCount", lastThreats.size());
        if (!lastEvent.isEmpty()) out.addProperty("lastEvent", lastEvent);
        return out;
    }

    /** Detailed status. The noncompact form preserves the control tools' response. */
    public JsonObject statusJson(boolean compact) {
        JsonObject out = new JsonObject();
        out.addProperty("mode", NeuroConfig.get().combatMode);
        out.addProperty("state", state.name().toLowerCase(Locale.ROOT));
        if (!chosenWeapon.isEmpty()) out.addProperty("weapon", chosenWeapon);
        if (targetId >= 0) {
            out.addProperty("targetId", targetId);
            out.addProperty("targetType", targetType);
        }
        if (!compact || baritonePaused) out.addProperty("baritonePaused", baritonePaused);
        out.addProperty("kills", kills);
        if (!compact || dodges != 0) out.addProperty("dodges", dodges);
        if (!compact || shieldRaised) out.addProperty("shieldRaised", shieldRaised);
        Minecraft mc = Minecraft.getInstance();
        boolean usingItem = mc.player != null && mc.player.isUsingItem();
        if (!compact || usingItem) out.addProperty("usingItem", usingItem);
        if (!compact || projectiles != 0) out.addProperty("projectiles", projectiles);
        out.addProperty("lastDecision", lastDecision);
        JsonArray threats = new JsonArray();
        for (CombatPolicy.Threat threat : lastThreats) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", threat.id());
            entry.addProperty("type", threat.type());
            entry.addProperty("distance", compact ? StatusNumbers.oneDecimal(threat.distance()) : Math.round(threat.distance() * 10.0D) / 10.0D);
            if (!compact || threat.targetingPlayer()) entry.addProperty("targeting", threat.targetingPlayer());
            if (!compact || threat.ranged()) entry.addProperty("ranged", threat.ranged());
            if (!compact || threat.lineOfSight()) entry.addProperty("lineOfSight", threat.lineOfSight());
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
            int skip = compact ? Math.max(0, events.size() - 3) : 0;
            for (Event event : events) {
                if (skip > 0) {
                    skip--;
                    continue;
                }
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
