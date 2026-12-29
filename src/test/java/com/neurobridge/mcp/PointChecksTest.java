package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.CheckpointStore.Checkpoint;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PointChecksTest {
    private Checkpoint p(String name,String note) {
        return new Checkpoint(name,"overworld",0,64,0,note);
    }

    @Test void onlyStationsAreCheckedAndNoGuessForUnloadedChunks() {
        var points = List.of(p("shore_furnace",null),p("home",null),p("mine_chest","waypoint"),
            p("shop","block=mod:bench custom"),p("blast_furnace",null),
            new Checkpoint("other_chest","nether",0,64,0,null));
        var result = PointChecks.inspect(points,"overworld",point -> switch(point.name()) {
            case "shore_furnace" -> "minecraft:air";
            case "shop" -> "mod:bench";
            case "blast_furnace" -> null;
            default -> throw new AssertionError();
        });
        assertEquals(3,result.size());
        assertEquals("ok",result.get("shop"));
        assertEquals("unloaded",result.get("blast_furnace"));
        assertEquals("minecraft:blast_furnace",PointChecks.expected(points.get(4)));
        assertThrows(ApiFailure.class,()->PointChecks.requireCurrent("shore_furnace",result.get("shore_furnace")));
        PointChecks.requireCurrent("blast_furnace",result.get("blast_furnace"));
    }
}
