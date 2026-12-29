package com.neurobridge.script;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MenuLeaseTest {
    @Test void cancellationOnlyClosesAnOwnedEmptyMenuInTheOriginalLiveSession() {
        assertNull(MenuLease.refusal(true, true, true, true));
        assertEquals("session_or_input_changed", MenuLease.refusal(false, true, true, true));
        assertEquals("menu_unconfirmed", MenuLease.refusal(true, false, true, true));
        assertEquals("cursor_occupied", MenuLease.refusal(true, true, false, true));
        assertEquals("craft_grid_occupied", MenuLease.refusal(true, true, true, false));
    }

    @Test void simultaneousFailuresFollowStrictRefusalPriority() {
        assertEquals("session_or_input_changed", MenuLease.refusal(false, false, false, false));
        assertEquals("menu_unconfirmed", MenuLease.refusal(true, false, false, false));
        assertEquals("cursor_occupied", MenuLease.refusal(true, true, false, false));
        assertEquals("craft_grid_occupied", MenuLease.refusal(true, true, true, false));
    }
}
