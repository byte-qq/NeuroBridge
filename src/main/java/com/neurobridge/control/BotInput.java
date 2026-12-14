package com.neurobridge.control;

import net.minecraft.client.player.Input;

/**
 * Script-driven movement input synced on each tick without clobbering user KeyboardInput permanently.
 */
public class BotInput extends Input {
    @Override
    public void tick(boolean isSneaking, float f) {
        PlayerController ctrl = PlayerController.get();
        directions(ctrl.isForward(), ctrl.isBackward(), ctrl.isLeft(), ctrl.isRight());

        this.jumping = ctrl.isJumpHold();
        this.shiftKeyDown = ctrl.isSneakHold();

        if (ctrl.isSprinting() && this.forwardImpulse > 0) {
            this.forwardImpulse *= 1.3F;
        }
        if (isSneaking) {
            this.leftImpulse *= f;
            this.forwardImpulse *= f;
        }
    }

    // LocalPlayer.rideTick reads the four keys, while walking uses the impulses.
    void directions(boolean forward, boolean backward, boolean left, boolean right) {
        this.up = forward;
        this.down = backward;
        this.left = left;
        this.right = right;
        this.forwardImpulse = forward == backward ? 0 : forward ? 1 : -1;
        this.leftImpulse = left == right ? 0 : left ? 1 : -1;
    }
}
