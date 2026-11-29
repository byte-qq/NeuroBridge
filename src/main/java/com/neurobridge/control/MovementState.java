package com.neurobridge.control;

/** Movement and pending look state that can be borrowed without restoring item use or breaking. */
public final class MovementState {
    volatile boolean forward, backward, left, right, jumpOnce, jumpHold, sneakHold, sprinting;
    volatile Float targetYaw, targetPitch;

    public record Snapshot(boolean forward, boolean backward, boolean left, boolean right,
                           boolean jumpHold, boolean sneak, boolean sprinting, Float yaw, Float pitch) {}

    public Snapshot snapshot() {
        return new Snapshot(forward, backward, left, right, jumpHold, sneakHold, sprinting, targetYaw, targetPitch);
    }

    public void restore(Snapshot state) {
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
}
