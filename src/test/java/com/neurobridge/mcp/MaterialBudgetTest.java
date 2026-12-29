package com.neurobridge.mcp;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.neurobridge.mcp.CollectCheckpoint.*;
import static com.neurobridge.mcp.FlowPlan.Supply;

class MaterialBudgetTest {
    private final MaterialBudget.Batch iron = new MaterialBudget.Batch("ore",16,"coal",200,1600,"iron");
    private final Supply a = new Supply(new Point(1,2,3),Map.of("coal",1));
    private final Supply b = new Supply(new Point(3,2,1),Map.of("coal",1));

    @Test void storeUsesOutputOnceAndNeverAutoCollects() {
        var budget = new MaterialBudget(Map.of("ore",16,"coal",2));
        budget.smelt(iron,0,Map.of(),List.of());
        budget.store(Map.of("iron",15),Map.of("iron",1));
        assertTrue(budget.missing.isEmpty());
        budget.store(Map.of("iron",2,"coal",1),Map.of("iron",1));
        assertEquals(Map.of("iron",2,"coal",1),budget.missing);
        assertTrue(budget.picks.isEmpty());
        assertEquals(1,budget.gather("iron",2,false));
    }

    @Test void splitAndSpent() {
        var budget = new MaterialBudget(Map.of("ore",32));
        budget.smelt(iron,0,Map.of(),List.of(a,b));
        assertEquals(List.of(new Step("coal",1,a.source()),new Step("coal",1,b.source())),budget.picks);
        assertTrue(budget.missing.isEmpty());
        assertTrue(budget.mining.isEmpty());
        budget.smelt(iron,0,Map.of(),List.of(a,b));
        budget.collect(Map.of("iron",32),List.of());
        assertEquals(Map.of("coal",2),budget.missing);
    }

    @Test void unavailableAndReserved() {
        var budget = new MaterialBudget(Map.of("ore",16,"coal",1));
        budget.smelt(iron,0,Map.of("coal",1,"ore",2),List.of(a,a));
        assertEquals(Map.of("coal",1,"ore",2),budget.missing);
        assertEquals(1,budget.picks.size());
    }

    @Test void storedFuelOnce() {
        var budget = new MaterialBudget(Map.of("ore",32));
        int left = budget.smelt(iron,3,Map.of(),List.of(a));
        assertEquals(1,left);
        assertTrue(budget.picks.isEmpty());
        assertEquals(0,budget.smelt(iron,left,Map.of(),List.of(a)));
        assertEquals(1,budget.picks.size());
        assertTrue(budget.missing.isEmpty());
    }

    @Test void gatherModes() {
        var budget = new MaterialBudget(Map.of("ore",14));
        assertEquals(2,budget.gather("ore",16,false));
        assertEquals(0,budget.gather("ore",16,false));
        assertEquals(16,budget.gather("ore",16,true));
        assertEquals(Map.of("ore",18),budget.mining);
    }

    @Test void helpExamplesParseAsFlows() throws java.io.IOException {
        var doc = java.nio.file.Files.readString(java.nio.file.Path.of("docs/gameplay.md"));
        for (String section : List.of("Production preview","Split smelting")) {
            String sample = doc.split("## "+section)[1].split("```json")[1].split("```")[0]
                    .replace("\"$point:furnace\"","[0,64,0]");
            var steps = com.google.gson.JsonParser.parseString(sample).getAsJsonObject().getAsJsonArray("steps");
            assertEquals(steps.size(),FlowPlan.parse(steps,x->x).size());
        }
    }

    @Test void strictSupply() {
        for (String invalid:List.of("true","{walk:1}","{reserve:{coal:0}}","{reserve:{stick:1}}","{auto:true}"))
            assertThrows(IllegalArgumentException.class,()->FlowPlan.parse(com.google.gson.JsonParser.parseString(
                    "[{op:smelt,station:[0,1,2],input:ore,fuel:coal,count:2,supply:"+invalid+"}]"),x->x));
    }

    @Test void countDoesNotSupplyItems() {
        var budget=new MaterialBudget(Map.of());
        var line=new com.google.gson.JsonObject();
        SupplyPlan.previewGather(com.google.gson.JsonParser.parseString("{block:stone,count:4}").getAsJsonObject(),line,budget);
        assertEquals("minecraft:stone",line.get("block").getAsString());
        assertFalse(line.has("item"));
        budget.store(Map.of("minecraft:stone",4),Map.of());
        assertEquals(Map.of("minecraft:stone",4),budget.missing);
    }
}
