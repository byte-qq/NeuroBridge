package com.neurobridge.mcp;

import com.google.gson.JsonParser;
import java.util.BitSet;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WaitPlanTest {
    private static WaitPlan parse(String json) {
        return WaitPlan.parse(JsonParser.parseString(json).getAsJsonObject(), id -> id);
    }
    @Test void groupsRequireOneConsistentSnapshot() {
        var plan = parse("""
            {"anyOf":[{"allOf":[{"items":{"iron_ingot":32}},{"idle":true}]},{"event":"chat_received"}]}
            """);
        var sample = new BitSet();
        sample.set(1);
        assertFalse(plan.condition().test(sample));
        sample.set(0);
        assertTrue(plan.condition().test(sample));
        sample.clear();
        sample.set(2);
        assertTrue(plan.condition().test(sample));
        assertEquals(32,plan.leaves().get(0).goal().items().get("iron_ingot"));
    }

    @Test void boundedStrictConditions() {
        for (String invalid : new String[]{"{allOf:[]}","{anyOf:[{}]}","{event:'stuck',seconds:0}",
                "{event:'region_changed',region:[0,0,0,8,7,7]}","{event:'block_changed',position:[1,2]}",
                "{event:'chat_received',idle:true}","{event:'unknown'}",
                "{anyOf:["+"{idle:true},".repeat(16)+"{idle:true}]}"})
            assertThrows(IllegalArgumentException.class, () -> parse(invalid), invalid);
        assertArrayEquals(new int[]{1,2,3,1,2,3},parse("{event:'block_changed',position:[1,2,3]}").leaves().get(0).box());
    }

    @Test void movementAndPausesResetStallTimer() {
        var m = new WaitPlan.Motion();
        assertFalse(m.stalled(true,0,0,0,0,2));
        assertFalse(m.stalled(true,1,0,0,2_000_000_000L,2));
        assertTrue(m.stalled(true,1.1,0,0,4_000_000_000L,2));
        assertFalse(m.stalled(false,1,0,0,5_000_000_000L,2));
        assertFalse(m.stalled(true,1,0,0,15_000_000_000L,2));
    }

    @Test void supportsWaitStepButRejectsEventVerify() {
        var steps = JsonParser.parseString("[{op:'wait',event:'furnace_finished'}]");
        assertNotNull(FlowPlan.parse(steps,id->id).get(0).waitPlan());
        assertThrows(IllegalArgumentException.class, () -> FlowPlan.parse(
                JsonParser.parseString("[{op:'verify',event:'inventory_changed'}]"),id->id));
    }
}
