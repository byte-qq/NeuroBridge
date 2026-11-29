package com.neurobridge.control;

import com.neurobridge.combat.CombatGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;

/**
 * Holds active script movement, look, breaking, and item-use state.
 * Applied deterministically on ClientTickEvent.START.
 */
public final class PlayerController {
    private static final PlayerController INSTANCE = new PlayerController();

    /** Max ticks to keep breaking before the target is treated as unreachable. */
    private static final int MAX_BREAK_TICKS = 20 * 30;
    /** Squared max distance to a breaking target; past this we stop instead of mining air. */
    private static final double BREAK_REACH_SQR = 36.0;

    private volatile boolean forward;
    private volatile boolean backward;
    private volatile boolean left;
    private volatile boolean right;
    private volatile boolean jumpOnce;
    private volatile boolean jumpHold;
    private volatile boolean sneakHold;
    private volatile boolean sprinting;

    private volatile Float targetYaw;
    private volatile Float targetPitch;

    private volatile BlockPos breakingPos;
    private volatile Direction breakingDir;
    private volatile boolean breaking;
    private volatile int breakingTicks;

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

    public record MovementSnapshot(boolean forward, boolean backward, boolean left, boolean right,
                                   boolean jumpHold, boolean sneak, boolean sprinting, Float yaw, Float pitch) {}

    public MovementSnapshot snapshotMovement() {
        return new MovementSnapshot(forward, backward, left, right, jumpHold, sneakHold, sprinting, targetYaw, targetPitch);
    }

    public void restoreMovement(MovementSnapshot state) {
        forward = state.forward();
        backward = state.backward();
        left = state.left();
        right = state.right();
        jumpHold = state.jumpHold();
        sneakHold = state.sneak();
        sprinting = state.sprinting();
        targetYaw = state.yaw();
        targetPitch = state.pitch();
    }

    public boolean isForward() { return forward; }
    public boolean isBackward() { return backward; }
    public boolean isLeft() { return left; }
    public boolean isRight() { return right; }
    public boolean isJumpHold() { return jumpHold || jumpOnce; }
    public boolean isSneakHold() { return sneakHold; }
    public boolean isSprinting() { return sprinting; }

    public void setForward(boolean v) { if (v) requireWorld(); this.forward = v; }
    public void setBackward(boolean v) { if (v) requireWorld(); this.backward = v; }
    public void setLeft(boolean v) { if (v) requireWorld(); this.left = v; }
    public void setRight(boolean v) { if (v) requireWorld(); this.right = v; }
    public void setJumpOnce() { requireWorld(); this.jumpOnce = true; }
    public void setJumpHold(boolean v) { if (v) requireWorld(); this.jumpHold = v; }
    public void setSneak(boolean v) { if (v) requireWorld(); this.sneakHold = v; }
    public void setSprinting(boolean v) { if (v) requireWorld(); this.sprinting = v; }

    public void setLook(float yaw, float pitch) {
        this.targetYaw = yaw;
        this.targetPitch = pitch;
    }

    public void setYaw(float yaw) { this.targetYaw = yaw; }
    public void setPitch(float pitch) { this.targetPitch = pitch; }

    public void startBreaking(BlockPos pos, Direction dir) {
        requireWorld();
        // The combat guard owns rotation and attacks while it is fighting; a script must not
        // keep mining behind its back. The call reports blocked/timeout instead of desyncing.
        if (CombatGuard.get().blocksActions()) return;
        this.breakingPos = pos;
        this.breakingDir = dir;
        this.breaking = true;
        this.breakingTicks = 0;
    }

    public void stopBreaking() {
        this.breaking = false;
        this.breakingPos = null;
        this.breakingDir = null;
        this.breakingTicks = 0;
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
        return forward || backward || left || right || jumpOnce || jumpHold || sneakHold || sprinting;
    }

    private boolean hasActiveState() {
        return hasActiveMovement() || this.breaking || this.usingItem
                || this.targetYaw != null || this.targetPitch != null;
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

    public void stopAll() {
        this.forward = this.backward = this.left = this.right = false;
        this.jumpOnce = this.jumpHold = false;
        this.sneakHold = false;
        this.sprinting = false;
        this.targetYaw = null;
        this.targetPitch = null;
        this.useJustStarted = false;
        stopBreaking();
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
        if (player == null || mc.level == null) return;

        // An open GUI, a singleplayer pause, death or spectator mode must block script actions.
        // Otherwise the bot keeps mining and swinging behind the inventory or chat screen, and
        // keeps working while the singleplayer pause menu is up.
        if (mc.screen != null || mc.isPaused() || !player.isAlive() || player.isSpectator()) {
            if (hasActiveState()) stopAll();
            return;
        }

        if (hasActiveMovement()) {
            ensureBotInput();
            player.setSprinting(this.sprinting && this.forward);
            player.setShiftKeyDown(this.sneakHold);
            if (this.jumpOnce) {
                if (player.onGround()) {
                    player.jumpFromGround();
                }
                this.jumpOnce = false;
            }
        } else if (player.input instanceof BotInput) {
            restoreOriginalInput();
        }

        if (this.targetYaw != null) {
            player.setYRot(this.targetYaw);
            player.yHeadRot = this.targetYaw;
            this.targetYaw = null;
        }
        if (this.targetPitch != null) {
            float p = Math.max(-90.0F, Math.min(90.0F, this.targetPitch));
            player.setXRot(p);
            this.targetPitch = null;
        }

        if (this.breaking && this.breakingPos != null && mc.gameMode != null) {
            if (mc.level.getBlockState(this.breakingPos).isAir()) {
                stopBreaking();
            } else if (++this.breakingTicks > MAX_BREAK_TICKS
                    || player.distanceToSqr(this.breakingPos.getX() + 0.5D,
                            this.breakingPos.getY() + 0.5D, this.breakingPos.getZ() + 0.5D) > BREAK_REACH_SQR) {
                // Bedrock, a protected region, or a target we walked away from: without these
                // two checks continueDestroyBlock keeps sending destroy packets forever.
                stopBreaking();
            } else {
                mc.gameMode.continueDestroyBlock(this.breakingPos, this.breakingDir != null ? this.breakingDir : Direction.UP);
                player.swing(InteractionHand.MAIN_HAND);
            }
        }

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
