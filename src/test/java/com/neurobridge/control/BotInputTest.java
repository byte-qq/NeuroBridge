package com.neurobridge.control;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BotInputTest {
    @Test
    void boatKeysAndWalkingImpulsesAgreeAndRelease() {
        BotInput input = new BotInput();
        for (int mask = 15; mask >= 0; mask--) {
            input.directions((mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0, (mask & 8) != 0);
            assertEquals(mask, (input.up ? 1 : 0) | (input.down ? 2 : 0)
                    | (input.left ? 4 : 0) | (input.right ? 8 : 0));
            assertEquals((mask & 1) - ((mask >> 1) & 1), input.forwardImpulse);
            assertEquals(((mask >> 2) & 1) - ((mask >> 3) & 1), input.leftImpulse);
        }
    }
}
