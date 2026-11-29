package com.neurobridge.script;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verb classification behind {@code baritone/command}. Pure logic, so it runs without a client.
 */
class BaritoneVerbsTest {

    @Test
    void normalisesLeadingHashAndWhitespace() {
        assertEquals("mine diamond_ore", BaritoneVerbs.normalize("  #mine diamond_ore  "));
        assertEquals("mine diamond_ore", BaritoneVerbs.normalize("mine diamond_ore"));
        assertEquals("", BaritoneVerbs.normalize(null));
        assertEquals("", BaritoneVerbs.normalize("   "));
    }

    @Test
    void extractsTheLowercaseVerb() {
        assertEquals("mine", BaritoneVerbs.verb("MINE diamond_ore"));
        assertEquals("goto", BaritoneVerbs.verb("goto 10 64 -3"));
        assertEquals("", BaritoneVerbs.verb(""));
        assertEquals("", BaritoneVerbs.verb(null));
    }

    @Test
    void cancellationIsIdleTerminal() {
        assertTrue(BaritoneVerbs.isIdleTerminal("stop"));
        assertTrue(BaritoneVerbs.isIdleTerminal("Cancel"));
        assertTrue(BaritoneVerbs.isIdleTerminal("forcecancel"));
        assertFalse(BaritoneVerbs.isIdleTerminal("mine"));
        assertFalse(BaritoneVerbs.isIdleTerminal(null));
    }

    @Test
    void openEndedVerbsMapToTheirProcess() {
        assertEquals("getMineProcess", BaritoneVerbs.processGetter("mine"));
        assertEquals("getFarmProcess", BaritoneVerbs.processGetter("FARM"));
        assertEquals("getExploreProcess", BaritoneVerbs.processGetter("explore"));
        assertEquals("getBuilderProcess", BaritoneVerbs.processGetter("build"));
        assertEquals("getBuilderProcess", BaritoneVerbs.processGetter("tunnel"));
        assertEquals("getFollowProcess", BaritoneVerbs.processGetter("follow"));
        assertEquals("getCustomGoalProcess", BaritoneVerbs.processGetter("goto"));
        assertEquals("getCustomGoalProcess", BaritoneVerbs.processGetter("surface"));
    }

    @Test
    void verbsWithoutAProcessHaveNoGetter() {
        assertNull(BaritoneVerbs.processGetter("cancel"));
        assertNull(BaritoneVerbs.processGetter("set"));
        assertNull(BaritoneVerbs.processGetter("pause"));
        assertNull(BaritoneVerbs.processGetter(null));
    }
}
