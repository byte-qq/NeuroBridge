package com.neurobridge.combat;

import com.mojang.logging.LogUtils;
import com.neurobridge.control.FishingAction;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.TelemetryTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

/** Session-local manual mode. Runs only on the client thread. */
public final class AutoHunt {
    private static final Set<Integer> skipped = new HashSet<>();
    private static Vec3 origin;
    private static Mob target;
    private static BaritoneBridge.HuntFollow follow;
    private static int remaining, stale, scan;
    private static boolean open;
    static int radius = 16;
    static boolean all;

    private AutoHunt() {}

    public static void menu() { open = true; }

    static void start() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        if (!mc.hasSingleplayerServer() || busy(mc) || !BaritoneBridge.idleForFlow()) {
            message("Нужен одиночный мир и свободный Baritone");
            return;
        }
        origin = mc.player.position();
        remaining = 1200;
        scan = 0;
        message("Автоохота включена на 60 с. Любая клавиша или клик — стоп");
    }

    private static void message(String text) {
        var player = Minecraft.getInstance().player;
        if (player != null) player.displayClientMessage(Component.literal(text), true);
    }

    private static void release() {
        if (follow != null) follow.close();
        follow = null;
        target = null;
    }

    public static void stop() {
        if (origin != null) message("Автоохота выключена");
        skipped.clear();
        origin = null;
        open = false;
        release();
    }

    private static boolean busy(Minecraft mc) {
        return mc.player == null || !mc.player.isAlive() || mc.player.isSpectator()
                || mc.player.isUsingItem() || mc.player.getHealth() <= 6 || mc.player.hurtTime > 0
                || ScriptEngine.get().isRunning() || FishingAction.get().isRunning()
                || CombatGuard.get().blocksActions() || CombatGuard.get().holdsBaritonePause();
    }

    private static boolean eligible(Mob mob) {
        return !skipped.contains(mob.getId()) && mob.isAlive() && !mob.isRemoved() && !mob.isInvulnerable() && mob.isAttackable()
                && !mob.isPassenger() && !mob.isVehicle() && !mob.isLeashed()
                && !(mob instanceof TamableAnimal pet && pet.isTame())
                && !(mob instanceof AbstractHorse horse && horse.isTamed())
                && HuntPolicy.accepts(all, mob instanceof Enemy, mob.position().distanceToSqr(origin), radius);
    }

    public static void tick() {
        Minecraft mc = Minecraft.getInstance();
        if (open) {
            open = false;
            if (mc.player != null) mc.setScreen(new HuntScreen());
        }
        if (origin == null) return;
        try {
            if (mc.level == null || mc.gameMode == null || mc.screen != null || busy(mc)
                    || --remaining <= 0 || mc.player.position().distanceToSqr(origin) > radius * radius) {
                stop();
                return;
            }
            if (target != null && (!eligible(target) || target.level() != mc.level)) {
                release();
                scan = 5;
            }
            if (target == null) {
                if (scan-- > 0) return;
                scan = 5;
                target = mc.level.getEntitiesOfClass(Mob.class, mc.player.getBoundingBox().inflate(2 * radius),
                                AutoHunt::eligible).stream()
                        .min(Comparator.comparingDouble(m -> mc.player.distanceToSqr(m))).orElse(null);
                if (target == null) return;
                follow = BaritoneBridge.huntFollow(target);
                stale = 0;
                if (follow == null) {
                    stop();
                    message("Проверь Baritone и запреты на копку и установку блоков");
                    return;
                }
            }
            if (!follow.valid()) { stop(); return; }
            if (++stale > 200) {
                skipped.add(target.getId());
                release();
                scan = 5;
                return;
            }
            if (target.hurtTime > 0 || mc.player.getAttackStrengthScale(0) < 1.0F) return;
            Vec3 eye = mc.player.getEyePosition();
            Vec3 center = target.getBoundingBox().getCenter();
            Vec3 delta = center.subtract(eye);
            if (delta.lengthSqr() > 9 || !mc.player.hasLineOfSight(target)) return;
            var hit = mc.level.clip(new net.minecraft.world.level.ClipContext(eye, center,
                    net.minecraft.world.level.ClipContext.Block.COLLIDER,
                    net.minecraft.world.level.ClipContext.Fluid.NONE, mc.player));
            if (hit.getType() != net.minecraft.world.phys.HitResult.Type.MISS) return;
            mc.player.setYRot((float)Math.toDegrees(Math.atan2(-delta.x, delta.z)));
            mc.player.setXRot((float)-Math.toDegrees(Math.atan2(delta.y, delta.horizontalDistance())));
            TelemetryTracker.get().markCombatAttack();
            mc.gameMode.attack(mc.player, target);
            mc.player.swing(InteractionHand.MAIN_HAND);
            stale = 0;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LogUtils.getLogger().warn("Auto hunt stopped", e);
            stop();
        }
    }
}
