package com.neurobridge.mcp;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ProductionGatherRestoreTest {
    @Test void neitherLegacyNorUnknownIntentMayBeRepeated() {
        var steps = JsonParser.parseString("[{op:gather,item:coal,gain:2}]").getAsJsonArray();
        var j = new FlowJournal(UUID.randomUUID(),UUID.randomUUID(),"world",steps,0,null,null,"ready",null);
        assertEquals("incompatible_gather",j.gatherBarrier());
        j.progress().addProperty("itemMineVersion",1);
        assertNull(j.gatherBarrier());
        assertEquals("gather_outcome_unknown",j.state("pending",null).gatherBarrier());
        j.progress().add("step:0",JsonParser.parseString("{gather:{pickupStage:inventory_wait,pickupReason:observation_lost}}"));
        assertEquals("gather_outcome_unknown",j.gatherBarrier());
        assertEquals("gather_outcome_unknown",j.state("blocked","exhausted").gatherBarrier());
    }

    @Test void oldExecutorCannotBeReinterpreted() {
        var steps = JsonParser.parseString("[{op:gather,item:coal,gain:2,executor:exact}]").getAsJsonArray();
        var j = new FlowJournal(UUID.randomUUID(),UUID.randomUUID(),"world",steps,0,null,null,"ready",null);
        j.progress().addProperty("itemMineVersion",1);
        assertEquals("incompatible_gather",j.gatherBarrier());
    }

    @Test void pendingCountCannotBeReplayedOrTreatedAsAnItem() {
        var steps=JsonParser.parseString("[{op:gather,block:stone,count:2}]").getAsJsonArray();
        var j=new FlowJournal(UUID.randomUUID(),UUID.randomUUID(),"world",steps,0,null,null,"ready",null);
        j.progress().addProperty("itemMineVersion",1);
        assertEquals("incompatible_gather",j.gatherBarrier());
        j.progress().addProperty("blockMineVersion",1);
        assertNull(j.gatherBarrier());
        assertEquals("gather_outcome_unknown",j.state("pending",null).gatherBarrier());
        j.progress().add("step:0",JsonParser.parseString("{gather:{broken:1}}"));
        assertEquals("gather_outcome_unknown",j.gatherBarrier());
    }
}
