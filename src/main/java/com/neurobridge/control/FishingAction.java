package com.neurobridge.control;

import com.neurobridge.combat.CombatGuard;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** One non-blocking fishing action, owned by the client thread. */
public final class FishingAction {
    private static final FishingAction INSTANCE = new FishingAction();
    private static final int CAST_TICKS = 60;
    private static final int PICKUP_TICKS = 100;
    private static final int DROP_SPAWN_TICKS = 20;

    public record Result(boolean ok, boolean goalMet, boolean running, String reason, int casts, int bites,
                         Map<String, Integer> caught, String runId) {}

    public record Watch(Result initial, CompletableFuture<Result> completion) {}

    private static final class Run {
        final String id = UUID.randomUUID().toString();
        final CompletableFuture<Result> completion = new CompletableFuture<>();
        final LocalPlayer player;
        final Vec3 position;
        final int slot;
        final long deadline;
        final String item;
        final int count;
        final Map<String, Integer> caught = new LinkedHashMap<>();
        final List<ItemEntity> drops = new ArrayList<>();
        final Map<Integer, ItemStack> observedDrops = new LinkedHashMap<>();
        FishingHook hook;
        Vec3 reelPosition;
        Map<String, Integer> beforePickup;
        Map<String, Integer> pendingCatch = Map.of();
        boolean rodAtLastUse;
        int ticks;
        int casts;
        int bites;

        Run(LocalPlayer player, String item, int count, int seconds) {
            this.player = player;
            position = player.position();
            slot = player.getInventory().selected;
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            this.item = item;
            this.count = count;
        }

        String phase() {
            if (reelPosition != null) return "pickup";
            return hook == null ? "casting" : "waiting";
        }
    }

    private Run run;
    private Result last = new Result(false, false, false, "idle", 0, 0, Map.of(), null);

    public static FishingAction get() {
        return INSTANCE;
    }

    public boolean isRunning() {
        return run != null;
    }

    public Result start(String item, int count, int seconds) {
        Minecraft mc = Minecraft.getInstance();
        if (run != null || ScriptEngine.get().isRunning() || BaritoneBridge.isActuallyNavigatingFast()) {
            return failure("busy");
        }
        String blocked = blocked(mc);
        if (blocked != null) return failure(blocked);
        LocalPlayer player = mc.player;
        if (!player.getMainHandItem().is(Items.FISHING_ROD)) return failure("no_rod");
        if (player.fishing != null && !player.fishing.isRemoved()) return failure("hook_already_cast");
        run = new Run(player, item, count, seconds);
        cast(mc);
        return status();
    }

    public Result status() {
        return run == null ? last : result(run, true, true, run.phase());
    }

    public Watch observe(String id) {
        if (run != null && id.equals(run.id)) return new Watch(status(), run.completion);
        if (id.equals(last.runId())) return new Watch(last, CompletableFuture.completedFuture(last));
        Result missing = failure("run_not_found");
        return new Watch(missing, CompletableFuture.completedFuture(missing));
    }

    public Result cancel() {
        if (run != null) finish("cancelled");
        return status();
    }

    public void disconnected() {
        if (run != null) finish("world_changed");
    }

    public void onItemSpawn(ItemEntity item) {
        if (run == null || run.reelPosition == null || run.ticks > DROP_SPAWN_TICKS
                || item.level() != run.player.level() || run.drops.size() >= 32) return;
        if (item.position().distanceToSqr(run.reelPosition) <= 1.0) run.drops.add(item);
    }

    public void onClientTick() {
        if (run == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != run.player || mc.level == null) {
            disconnected();
            return;
        }
        String blocked = blocked(mc);
        if (blocked != null) {
            finish(blocked);
            return;
        }
        if (BaritoneBridge.isActuallyNavigatingFast() || run.player.distanceToSqr(run.position) > 1.0
                || run.player.getInventory().selected != run.slot) {
            finish("interrupted");
            return;
        }
        run.ticks++;
        if (run.reelPosition != null) {
            checkPickup(mc);
            return;
        }
        if (!run.player.getMainHandItem().is(Items.FISHING_ROD)) {
            finish("rod_changed");
            return;
        }
        if (expired()) {
            finish("timeout");
            return;
        }
        FishingHook hook = run.player.fishing;
        if (run.hook == null) {
            if (hook != null && !hook.isRemoved()) run.hook = hook;
            else if (run.ticks >= CAST_TICKS) finish("cast_unconfirmed");
        } else if (hook != run.hook || hook.isRemoved()) {
            finish("hook_lost");
        } else if (hook.getEntityData().get(FishingHook.DATA_BITING)) {
            ItemStack rod = run.player.getMainHandItem();
            run.rodAtLastUse = rod.isDamageableItem() && rod.getMaxDamage() - rod.getDamageValue() <= 1;
            run.beforePickup = inventory(run.player);
            run.reelPosition = hook.position();
            run.ticks = 0;
            run.bites++;
            useRod(mc);
        }
    }

    private void checkPickup(Minecraft mc) {
        for (ItemEntity entity : run.drops) {
            ItemStack stack = entity.getItem();
            if (!stack.isEmpty()) run.observedDrops.computeIfAbsent(entity.getId(), id -> stack.copy());
        }
        Map<String, Integer> launched = new LinkedHashMap<>();
        run.observedDrops.values().forEach(stack -> addStack(launched, stack));
        Map<String, Integer> inventory = inventory(run.player);
        Map<String, Integer> pickedUp = new LinkedHashMap<>();
        launched.forEach((id, count) -> {
            int gain = inventory.getOrDefault(id, 0) - run.beforePickup.getOrDefault(id, 0);
            if (gain > 0) pickedUp.put(id, Math.min(gain, count));
        });
        run.pendingCatch = pickedUp;
        boolean allPickedUp = run.ticks >= DROP_SPAWN_TICKS && !launched.isEmpty() && pickedUp.equals(launched);
        if (!allPickedUp && run.ticks < PICKUP_TICKS && !expired()) return;

        recordCatch();
        if (run.count > 0 && targetCount() >= run.count) {
            finish("target_reached");
        } else if (!run.player.getMainHandItem().is(Items.FISHING_ROD)) {
            finish(run.rodAtLastUse ? "rod_broken" : "rod_changed");
        } else if (expired()) {
            finish("timeout");
        } else if (run.player.fishing != null && !run.player.fishing.isRemoved()) {
            finish("reel_unconfirmed");
        } else {
            cast(mc);
        }
    }

    private int targetCount() {
        return countCaught(run.item, run.caught);
    }

    static int countCaught(String item, Map<String, Integer> caught) {
        if (item != null) return caught.getOrDefault(item, 0);
        return caught.values().stream().mapToInt(Integer::intValue).sum();
    }

    /**
     * Reports whether the fishing goal itself was satisfied, separately from {@code ok} (which
     * remains {@code true} for clean {@code timeout} and {@code cancelled} completions).
     */
    public static boolean isGoalMet(String item, int count, Map<String, Integer> caught, String reason, boolean running) {
        if (count > 0) {
            return countCaught(item, caught) >= count;
        }
        return !running && "timeout".equals(reason);
    }

    private void cast(Minecraft mc) {
        run.ticks = 0;
        run.casts++;
        run.hook = null;
        run.drops.clear();
        run.observedDrops.clear();
        run.reelPosition = null;
        run.beforePickup = null;
        useRod(mc);
    }

    private void finish(String reason) {
        recordCatch();
        boolean ok = reason.equals("target_reached") || reason.equals("timeout") || reason.equals("cancelled");
        Run finished = run;
        last = result(finished, ok, false, reason);
        run = null;
        finished.completion.complete(last);
    }

    private void recordCatch() {
        run.pendingCatch.forEach((id, count) -> run.caught.merge(id, count, Integer::sum));
        run.pendingCatch = Map.of();
    }

    private boolean expired() {
        return System.nanoTime() - run.deadline >= 0;
    }

    private static void useRod(Minecraft mc) {
        mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
    }

    private static String blocked(Minecraft mc) {
        if (mc.player == null || mc.level == null || mc.gameMode == null) return "no_world";
        if (CombatGuard.get().blocksActions()) return "combat_guard";
        if (mc.player.isSpectator() || mc.player.isDeadOrDying() || mc.player.isSleeping()
                || mc.screen != null || mc.isPaused()) return "blocked";
        return null;
    }

    private static Map<String, Integer> inventory(LocalPlayer player) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ItemStack stack : player.getInventory().items) addStack(counts, stack);
        return counts;
    }

    private static void addStack(Map<String, Integer> counts, ItemStack stack) {
        if (!stack.isEmpty()) counts.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(),
                stack.getCount(), Integer::sum);
    }

    private static Result result(Run run, boolean ok, boolean running, String reason) {
        boolean goalMet = isGoalMet(run.item, run.count, run.caught, reason, running);
        return new Result(ok, goalMet, running, reason, run.casts, run.bites, Map.copyOf(run.caught), run.id);
    }

    private static Result failure(String reason) {
        return new Result(false, false, false, reason, 0, 0, Map.of(), null);
    }
}
