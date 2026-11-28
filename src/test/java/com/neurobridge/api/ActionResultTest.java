package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the reason vocabulary shared by every action result.
 *
 * <p>Two branches implemented the same contract independently once; the codes matched by
 * luck. This test makes a future divergence fail here instead of reaching a script.
 */
class ActionResultTest {

    private static final Set<String> EXPECTED = Set.of(
            "no_world",
            "chunk_not_loaded",
            "unknown_id",
            "out_of_reach",
            "blocked",
            "config_disabled",
            "timeout",
            "not_verified",
            "invalid_argument"
    );

    @Test
    void successReasonIsEmpty() {
        assertEquals("", ActionResult.OK, "an empty reason is what makes ok true");
    }

    @Test
    void vocabularyMatchesTheDocumentedSet() {
        Set<String> actual = Set.of(
                ActionResult.NO_WORLD,
                ActionResult.CHUNK_NOT_LOADED,
                ActionResult.UNKNOWN_ID,
                ActionResult.OUT_OF_REACH,
                ActionResult.BLOCKED,
                ActionResult.CONFIG_DISABLED,
                ActionResult.TIMEOUT,
                ActionResult.NOT_VERIFIED,
                ActionResult.INVALID_ARGUMENT
        );
        assertEquals(EXPECTED, actual);
    }

    @Test
    void noCodeIsEmptyOrBlank() {
        for (String code : EXPECTED) {
            assertTrue(!code.isBlank(), "reason codes must be non-blank");
        }
    }

    @Test
    void codesAreLowerCaseSnakeCase() {
        for (String code : EXPECTED) {
            assertTrue(code.matches("[a-z][a-z_]*"), "unexpected reason code format: " + code);
        }
    }
}
