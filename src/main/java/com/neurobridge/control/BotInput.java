package com.neurobridge.control;

import net.minecraft.client.player.Input;

/**
 * Script-driven movement input synced on each tick without clobbering user KeyboardInput permanently.
 */
public class BotInput extends Input {
    @Override
    public void tick(boolean isSneaking, float f) {
        PlayerController ctrl = PlayerController.get();
        this.forwardImpulse = 0.0F;
        this.leftImpulse = 0.0F;

        if (ctrl.isForward()) this.forwardImpulse += 1.0F;
        if (ctrl.isBackward()) this.forwardImpulse -= 1.0F;
        if (ctrl.isLeft()) this.leftImpulse += 1.0F;
        if (ctrl.isRight()) this.leftImpulse -= 1.0F;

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
}
