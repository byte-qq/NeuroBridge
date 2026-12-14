package com.neurobridge.mcp;

import com.google.gson.JsonParser;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FlowRouteTest {
    @TempDir Path root;
    private static final CheckpointStore.Checkpoint depot =
            new CheckpointStore.Checkpoint("depot","world",4,5,6,null);

    @Test void routePinsTargetsAndUsesActualArrivalAfterReload() throws Exception {
        var request = JsonParser.parseString("[{op:'goto',waypoint:'depot'},{op:'goto',fromStep:0}]").getAsJsonArray();
        assertThrows(IllegalArgumentException.class, () -> FlowPlan.bind(request,"other",List.of(depot)));
        var bound = FlowPlan.bind(request,"world",List.of(depot));
        var player = UUID.randomUUID();
        var id = UUID.randomUUID();
        var arrived = new CollectCheckpoint.Point(3,5,6);
        Path file = root.resolve("journal.json");
        new FlowJournal(id,player,"world",request,0,null,null,"ready",null)
                .bind(bound).next(arrived).save(file);
        var saved = FlowJournal.read(file,id,player,"world");
        saved.match(request);
        assertTrue(request.get(0).getAsJsonObject().has("waypoint"));
        var route = FlowPlan.parse(saved.planSteps(),x->x);
        assertEquals(4,route.get(0).goal().position().x());
        assertEquals(arrived,route.get(1).at(saved.positions()).goal().position());
    }

    @Test void mineExitRequiresExplicitPointAndFixedDryBounds() {
        var goal=FlowPlan.parse(JsonParser.parseString("[{op:mine_exit,position:[70,66,383]}]"),x->x).get(0).goal();
        assertEquals(1,goal.radius());
        assertEquals(1,goal.maxDy());
        assertFalse(goal.allowWater());
        for (String extra : List.of(",allowWater:true",",radius:8",",fromStep:0"))
            assertThrows(IllegalArgumentException.class, () -> FlowPlan.parse(
                    JsonParser.parseString("[{op:mine_exit,position:[70,66,383]"+extra+"}]"),x->x));
    }

    @Test void rejectsBadReferencesAndUnsafeStations() {
        for (String invalid : List.of("{op:'goto',fromStep:0}", "{op:'visit',position:[1,2,3],block:'minecraft:lever'}",
                "{op:'collect',items:{coal:1},walk:1}", "{op:'craft',items:{coal:1},autoIntermediate:'true'}"))
            assertThrows(IllegalArgumentException.class, () -> FlowPlan.parse(JsonParser.parseString("["+invalid+"]"),x->x));
    }

    @Test void optionalFeaturesDefaultOff() {
        var actions = FlowPlan.parse(JsonParser.parseString("""
          [{op:'collect',items:{coal:2}},{op:'collect',items:{coal:3},walk:true},
           {op:'craft',items:{torch:4},autoIntermediate:true},{op:'craft',items:{torch:8}}]
          """),x->x);
        assertFalse(actions.get(0).walk());
        assertTrue(actions.get(1).walk());
        assertTrue(actions.get(2).autoIntermediate());
        assertFalse(actions.get(3).autoIntermediate());
    }

    @Test void combinedSaveImportsOldPointsAndPreservesIndependentUpdates() throws Exception {
        var store = new CheckpointStore();
        Path points = root.resolve("neurobridge-checkpoints.json");
        Path task = root.resolve("neurobridge-task.json");
        var old = new CheckpointStore.Checkpoint("home","world",1,2,3,null);
        store.save(points,old);
        var mission = new TaskMemory.Task("build",null,"collect","depot");
        TaskMemory.saveTogether(root,mission,depot);
        assertEquals(mission,TaskMemory.access(task,null,false).task());
        assertEquals(List.of(depot,old),store.list(points));
        assertThrows(IllegalArgumentException.class,()->TaskMemory.saveTogether(root,mission,old));
        store.save(points,old);
        assertEquals(mission,TaskMemory.access(task,null,false).task());
        TaskMemory.access(task,null,true);
        assertFalse(TaskMemory.access(task,null,false).active());
        assertEquals(List.of(old,depot),store.list(points));
        Files.writeString(TaskMemory.bundleFile(task),"{}");
        assertThrows(java.io.IOException.class,()->store.save(points,old));
        assertEquals("{}",Files.readString(TaskMemory.bundleFile(task)));
    }
}
