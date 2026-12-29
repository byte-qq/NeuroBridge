package com.neurobridge.control;

import com.neurobridge.api.BlockPrediction;
import com.neurobridge.combat.CombatGuard;
import com.neurobridge.config.NeuroConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkStatus;

/**
 * Holds active script movement, look, breaking, and item-use state.
 * Applied deterministically on ClientTickEvent.START.
 */
public final class PlayerController {
    private static final PlayerController INSTANCE = new PlayerController();

    /** Max ticks to keep breaking before the target is treated as unreachable. */
    private static final int MAX_BREAK_TICKS = 20 * 30;
    private final MovementState movement = new MovementState();

    private record Breaking(ClientLevel level, LocalPlayer player, MultiPlayerGameMode gameMode,
                            BlockPos pos, Direction dir, BlockState original, MiningConfirmation confirmation) {}

    private Breaking breaking;
    private int breakingTicks;

    private volatile boolean usingItem;
    private volatile boolean useJustStarted;
    private volatile boolean useJustStopped;

    private Input savedOriginalInput;

    private PlayerController() {}

    public static PlayerController get() {
        return INSTANCE;
    }

    /** Throws when no world is loaded, so stale state cannot apply right after joining. */
    private static void requireWorld() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            throw new IllegalStateException("No world loaded: join a world before issuing player actions.");
        }
    }

    public MovementState.Snapshot snapshotMovement() {
        return movement.snapshot();
    }

    public void restoreMovement(MovementState.Snapshot state) {
        movement.restore(state);
    }

    public boolean isForward() { return movement.forward; }
    public boolean isBackward() { return movement.backward; }
    public boolean isLeft() { return movement.left; }
    public boolean isRight() { return movement.right; }
    public boolean isJumpHold() { return movement.jumpHold || movement.jumpOnce; }
    public boolean isSneakHold() { return movement.sneakHold; }
    public boolean isSprinting() { return movement.sprinting; }

    public void setForward(boolean v) { if (v) requireWorld(); movement.forward = v; }
    public void setBackward(boolean v) { if (v) requireWorld(); movement.backward = v; }
    public void setLeft(boolean v) { if (v) requireWorld(); movement.left = v; }
    public void setRight(boolean v) { if (v) requireWorld(); movement.right = v; }
    public void setJumpOnce() { requireWorld(); movement.jumpOnce = true; }
    public void setJumpHold(boolean v) { if (v) requireWorld(); movement.jumpHold = v; }
    public void setSneak(boolean v) { if (v) requireWorld(); movement.sneakHold = v; }
    public void setSprinting(boolean v) { if (v) requireWorld(); movement.sprinting = v; }

    public void setLook(float yaw, float pitch) {
        movement.targetYaw = yaw;
        movement.targetPitch = pitch;
    }

    public void setYaw(float yaw) { movement.targetYaw = yaw; }
    public void setPitch(float pitch) { movement.targetPitch = pitch; }

    public MiningConfirmation startBreaking(BlockPos pos, Direction dir, BlockState original) {
        Minecraft mc = Minecraft.getInstance();
        if (breaking != null || mc.gameMode == null || mc.player == null || mc.level == null
                || mc.screen != null || mc.isPaused() || !mc.player.isAlive() || mc.player.isUsingItem()
                || manualAttackHeld(mc) || CombatGuard.get().blocksActions()) return null;

        mc.gameMode.ensureHasSentCarriedItem();
        if (!mc.gameMode.startDestroyBlock(pos, dir)) return null;

        var confirmation = new MiningConfirmation();
        breaking = new Breaking(mc.level, mc.player, mc.gameMode, pos.immutable(), dir, original, confirmation);
        breakingTicks = 0;
        observeBreaking(breaking);
        return confirmation;
    }

    public boolean ownsBreakingInput() {
        return breaking != null;
    }

    public void stopBreaking(MiningConfirmation confirmation) {
        if (breaking != null && breaking.confirmation() == confirmation) stopBreaking();
    }

    public void stopBreaking() {
        Breaking action = breaking;
        if (action == null) return;
        breaking = null;
        breakingTicks = 0;
        action.confirmation().interrupt();

        Minecraft mc = Minecraft.getInstance();
        if (sameMiningSession(action.level(), action.player(), action.gameMode(), mc.level, mc.player, mc.gameMode)
                && mc.gameMode.isDestroying() && action.pos().equals(mc.gameMode.destroyBlockPos)) {
            mc.gameMode.stopDestroyBlock();
        }
    }

    static boolean sameMiningSession(Object level, Object player, Object mode,
                                     Object currentLevel, Object currentPlayer, Object currentMode) {
        return level == currentLevel && player == currentPlayer && mode == currentMode;
    }

    private static boolean manualAttackHeld(Minecraft mc) {
        return mc.options.keyAttack.isDown() && mc.mouseHandler.isMouseGrabbed();
    }

    private static void observeBreaking(Breaking action) {
        var state = action.level().getBlockState(action.pos());
        boolean pending = BlockPrediction.isPending(action.level(), action.pos());
        boolean originalBlock = state.is(action.original().getBlock());
        var fluid = action.original().getFluidState();
        boolean removed = state.isAir()
                || (!originalBlock && !fluid.isEmpty() && state.is(fluid.createLegacyBlock().getBlock()));
        action.confirmation().observe(removed, pending, originalBlock);
    }

    private void tickBreaking(Minecraft mc, LocalPlayer player) {
        Breaking action = breaking;
        if (action == null) return;
        if (!sameMiningSession(action.level(), action.player(), action.gameMode(), mc.level, player, mc.gameMode)
                || !NeuroConfig.get().allowBreak || manualAttackHeld(mc) || player.isUsingItem()
                || CombatGuard.get().blocksActions() || ++breakingTicks > MAX_BREAK_TICKS
                || !player.canReach(action.pos(), 0) || !loaded(action.level(), action.pos())) {
            stopBreaking();
            return;
        }
        observeBreaking(action);
        if (action.confirmation().canContinue()) {
            mc.gameMode.continueDestroyBlock(action.pos(), action.dir());
            player.swing(InteractionHand.MAIN_HAND);
            // Capture predicted removal before a server correction can arrive between ticks.
            observeBreaking(action);
        }
        if (action.confirmation().status() != MiningConfirmation.Status.PENDING) stopBreaking();
    }

    private static boolean loaded(ClientLevel level, BlockPos pos) {
        return level.getChunkSource().getChunk(
                SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getZ()),
                ChunkStatus.FULL, false) != null;
    }

    public void startUseItem() {
        requireWorld();
        if (CombatGuard.get().blocksActions()) return;
        this.usingItem = true;
        this.useJustStarted = true;
    }

    public void stopUseItem() {
        this.usingItem = false;
        this.useJustStopped = true;
    }

    public void releaseUseItemNow() {
        this.usingItem = false;
        this.useJustStarted = false;
        this.useJustStopped = false;
        Minecraft mc = Minecraft.getInstance();
        mc.options.keyUse.setDown(false);
        if (mc.player != null && mc.gameMode != null) mc.gameMode.releaseUsingItem(mc.player);
    }

    public boolean hasActiveMovement() {
        return movement.forward || movement.backward || movement.left || movement.right || movement.jumpOnce || movement.jumpHold || movement.sneakHold || movement.sprinting;
    }

    private boolean hasActiveState() {
        return hasActiveMovement() || this.breaking != null || this.usingItem
                || movement.targetYaw != null || movement.targetPitch != null;
    }

    public void ensureBotInput() {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return;
        if (!(player.input instanceof BotInput)) {
            this.savedOriginalInput = player.input;
            player.input = new BotInput();
        }
    }

    public void restoreOriginalInput() {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player != null && player.input instanceof BotInput && this.savedOriginalInput != null) {
            player.input = this.savedOriginalInput;
            this.savedOriginalInput = null;
        }
    }

    public void stopAll() { stopAll(true); }

    /** Discard stale controller state without changing the new player's input on respawn. */
    public void stopAll(boolean sameSession) {
        movement.forward = movement.backward = movement.left = movement.right = false;
        movement.jumpOnce = movement.jumpHold = false;
        movement.sneakHold = false;
        movement.sprinting = false;
        movement.targetYaw = null;
        movement.targetPitch = null;
        this.useJustStarted = false;
        stopBreaking();
        if (!sameSession) {
            usingItem = false;
            useJustStopped = false;
            savedOriginalInput = null;
            InputInjector.releaseAllInjected();
            return;
        }
        if (this.usingItem) {
            stopUseItem();
        }
        LocalPlayer player = Minecraft.getInstance().player;
        if (player != null) {
            player.setSprinting(false);
            player.setShiftKeyDown(false);
        }
        restoreOriginalInput();
        // Last line of defence for injected keys: an aborted script skips its own release,
        // and stopAll() is the only path that runs on the game thread in every abort case.
        InputInjector.releaseAllInjected();
    }

    public void onClientTick() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            stopBreaking();
            return;
        }

        // An open GUI, a singleplayer pause, death or spectator mode must block script actions.
        // Otherwise the bot keeps mining and swinging behind the inventory or chat screen, and
        // keeps working while the singleplayer pause menu is up.
        if (mc.screen != null || mc.isPaused() || !player.isAlive() || player.isSpectator()) {
            if (hasActiveState()) stopAll();
            return;
        }

        if (hasActiveMovement()) {
            ensureBotInput();
            player.setSprinting(movement.sprinting && movement.forward);
            player.setShiftKeyDown(movement.sneakHold);
            if (movement.jumpOnce) {
                if (player.onGround()) {
                    player.jumpFromGround();
                }
                movement.jumpOnce = false;
            }
        } else if (player.input instanceof BotInput) {
            restoreOriginalInput();
        }

        if (movement.targetYaw != null) {
            player.setYRot(movement.targetYaw);
            player.yHeadRot = movement.targetYaw;
            movement.targetYaw = null;
        }
        if (movement.targetPitch != null) {
            float p = Math.max(-90.0F, Math.min(90.0F, movement.targetPitch));
            player.setXRot(p);
            movement.targetPitch = null;
        }

        tickBreaking(mc, player);

        if (this.useJustStarted && mc.gameMode != null) {
            this.useJustStarted = false;
            mc.options.keyUse.setDown(true);
            mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        } else if (this.usingItem) {
            mc.options.keyUse.setDown(true);
        }
        if (this.useJustStopped && mc.gameMode != null) {
            this.useJustStopped = false;
            mc.options.keyUse.setDown(false);
            mc.gameMode.releaseUsingItem(player);
        }
    }
}
