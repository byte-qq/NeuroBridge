package com.neurobridge.control;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MovementStateTest {
    @Test
    void restoresMovementAndLookAfterBorrowingControls() {
        MovementState movement = new MovementState();
        movement.forward = true;
        movement.left = true;
        movement.jumpHold = true;
        movement.sneakHold = true;
        movement.sprinting = true;
        movement.targetYaw = 34f;
        movement.targetPitch = -12f;
        MovementState.Snapshot before = movement.snapshot();
        movement.forward = false;
        movement.backward = true;
        movement.left = false;
        movement.right = true;
        movement.jumpHold = false;
        movement.sneakHold = false;
        movement.sprinting = false;
        movement.targetYaw = 120f;
        movement.targetPitch = 45f;
        movement.restore(before);
        assertEquals(before, movement.snapshot());
        assertFalse(movement.backward);
        assertFalse(movement.right);
    }

    @Test
    void snapshotDoesNotRecreateOneShotJump() {
        MovementState movement = new MovementState();
        movement.jumpOnce = true;
        MovementState.Snapshot before = movement.snapshot();
        movement.jumpOnce = false;
        movement.restore(before);
        assertFalse(movement.jumpOnce);
    }
}
