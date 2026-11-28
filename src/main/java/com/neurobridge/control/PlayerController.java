package com.neurobridge.control;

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

    private volatile boolean usingItem;
    private volatile boolean useJustStarted;
    private volatile boolean useJustStopped;

    private Input savedOriginalInput;

    private PlayerController() {}

    public static PlayerController get() {
        return INSTANCE;
    }

    public boolean isForward() { return forward; }
    public boolean isBackward() { return backward; }
    public boolean isLeft() { return left; }
    public boolean isRight() { return right; }
    public boolean isJumpHold() { return jumpHold || jumpOnce; }
    public boolean isSneakHold() { return sneakHold; }
    public boolean isSprinting() { return sprinting; }

    public void setForward(boolean v) { this.forward = v; }
    public void setBackward(boolean v) { this.backward = v; }
    public void setLeft(boolean v) { this.left = v; }
    public void setRight(boolean v) { this.right = v; }
    public void setJumpOnce() { this.jumpOnce = true; }
    public void setJumpHold(boolean v) { this.jumpHold = v; }
    public void setSneak(boolean v) { this.sneakHold = v; }
    public void setSprinting(boolean v) { this.sprinting = v; }

    public void setLook(float yaw, float pitch) {
        this.targetYaw = yaw;
        this.targetPitch = pitch;
    }

    public void setYaw(float yaw) { this.targetYaw = yaw; }
    public void setPitch(float pitch) { this.targetPitch = pitch; }

    public void startBreaking(BlockPos pos, Direction dir) {
        this.breakingPos = pos;
        this.breakingDir = dir;
        this.breaking = true;
    }

    public void stopBreaking() {
        this.breaking = false;
        this.breakingPos = null;
        this.breakingDir = null;
    }

    public void startUseItem() {
        this.usingItem = true;
        this.useJustStarted = true;
    }

    public void stopUseItem() {
        this.usingItem = false;
        this.useJustStopped = true;
    }

    public boolean hasActiveMovement() {
        return forward || backward || left || right || jumpOnce || jumpHold || sneakHold || sprinting;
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
