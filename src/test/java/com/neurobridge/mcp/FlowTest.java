package com.neurobridge.mcp;

import com.google.gson.*;
import com.neurobridge.script.ScriptTarget;
import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;

import static com.neurobridge.mcp.CollectCheckpoint.*;
import static com.neurobridge.mcp.FlowPlan.*;
import static org.junit.jupiter.api.Assertions.*;

class FlowTest {
    private static final Point A = new Point(1,2,3), B = new Point(4,5,6);
    private static final String PLAN = "[{\"op\":\"collect\",\"items\":{\"coal\":6}},{\"op\":\"verify\",\"idle\":true}]";
    @Test void missingStockRequiresPhysicalObservation() {
        var need = Map.of("coal", 4);
        assertEquals(need, pick(need, List.of()).missing());
        assertEquals(Map.of("coal", 2), pick(need, List.of(new Supply(A, Map.of("coal", 2)))).missing());
        assertTrue(pick(need, List.of(new Supply(A, need))).missing().isEmpty());
    }

    private static List<Action> parsePlan(String s) {
        return parse(JsonParser.parseString(s), id -> id.contains(":") ? id : "minecraft:" + id);
    }

    @Test void journalPinsEngineAndLegacyDefaultsToRhino(@TempDir Path dir) throws Exception {
        var id = UUID.randomUUID();
        var owner = UUID.randomUUID();
        var plan = JsonParser.parseString(PLAN).getAsJsonArray();
        var j = new FlowJournal(id,owner,"a",plan,0,null,null,"ready",null,null,null,ScriptTarget.GRAAL)
                .bind(plan).state("ready", null).plan(List.of()).releasePlan().next(A);
        var file = dir.resolve("flow.json");
        j.save(file);
        assertEquals(ScriptTarget.GRAAL,FlowJournal.read(file,id,owner,"a").target());
        var old = new Gson().toJsonTree(j).getAsJsonObject();
        old.remove("target");
        WorldMemoryFiles.write(file, old.toString());
        var legacy = FlowJournal.read(file,id,owner,"a").target();
        assertEquals(ScriptTarget.RHINO, legacy);
        assertEquals("engine_unavailable", assertThrows(ApiFailure.class, legacy::requireBackend).reason());
        assertEquals("engine_unavailable",assertThrows(ApiFailure.class,
                () -> new ScriptTarget("graaljs", 99).requireBackend()).reason());
    }

    @Test void reconcileRequiresMatchingDeficitsEvenAfterLastTransfer() {
        var j = new FlowJournal(UUID.randomUUID(), UUID.randomUUID(), "world", new JsonArray(),
                0, UUID.randomUUID(), List.of(new Step("coal",4,A), new Step("coal",2,B),
                new Step("log",1,B)), "pending", null);
        assertTrue(j.matchesRemaining(List.of(1,2,1), Map.of("coal",3,"log",1)));
        assertFalse(j.matchesRemaining(List.of(0,2,1), Map.of("coal",6,"log",1)));
        assertFalse(j.matchesRemaining(List.of(0,2,1), Map.of("coal",3)));
        assertFalse(j.matchesRemaining(List.of(0,0,0), Map.of("log",1)));
        assertTrue(j.matchesRemaining(List.of(0,0,0), Map.of()));
    }

    @Test void validatesWholePlanBeforeExecution() {
        for (String invalid : List.of("[]", "[{\"op\":\"goto\"}]", "[{\"op\":\"wait\",\"idle\":false}]",
                "[{\"op\":\"collect\",\"items\":{\"coal\":1.5}}]",
                "[{\"op\":\"craft\",\"items\":{\"coal\":1,\"minecraft:coal\":2}}]",
                PLAN.replace("verify","typo"), PLAN.replace("idle","idel"),
                PLAN.replace("true","1"), PLAN.replace("6","0")))
            assertThrows(IllegalArgumentException.class, () -> parsePlan(invalid), invalid);
    }

    @Test void onlyTakesDeficitAndSplitsAcrossSources() {
        var goal = parsePlan(PLAN).get(0).goal();
        var missing = goal.missing(Map.of("minecraft:coal", 2));
        var plan = pick(missing, List.of(new Supply(A, Map.of("minecraft:coal", 1)),
                new Supply(B, Map.of("minecraft:coal", 9))));
        assertEquals(List.of(new Step("minecraft:coal",1,A), new Step("minecraft:coal",3,B)), plan.steps());
        assertTrue(plan.missing().isEmpty());
        assertTrue(goal.missing(Map.of("minecraft:coal",7)).isEmpty());
    }

    @Test void insufficientPlanNeverStarts() {
        var plan = pick(Map.of("coal",4,"iron",2), List.of(new Supply(A, Map.of("coal",3,"iron",2))));
        assertEquals(Map.of("coal",1), plan.missing());
        assertTrue(plan.steps().isEmpty());
    }

    @Test void managedArrivalHasIndependentHeightAndWaterPolicy() {
        var route = parsePlan("[{\"op\":\"goto\",\"position\":[10,68,369],\"radius\":7}]").get(0).goal();
        assertFalse(route.arrived(new Point(7,62,367)));
        assertTrue(route.arrived(new Point(3,67,369)));
        assertFalse(route.allowWater());
        var swim = parsePlan("[{\"op\":\"goto\",\"position\":[10,68,369],\"radius\":7,\"maxDy\":6,\"allowWater\":true}]").get(0).goal();
        assertTrue(swim.allowWater());
        assertTrue(swim.arrived(new Point(7,62,367)));
    }

    @Test void distanceUsesAllAxes() {
        var goal = parsePlan("[{\"op\":\"goto\",\"position\":[1,2,3],\"radius\":2}]").get(0).goal();
        assertTrue(goal.near(new Point(1,4,3)));
        assertFalse(goal.near(new Point(1,4,4)));
    }

    @Test void persistedChildSurvivesRestartAndConflictsFailClosed(@TempDir Path temp) throws Exception {
        var id = UUID.randomUUID();
        var owner = UUID.randomUUID();
        Path file = temp.resolve("flow.json");
        var j = new FlowJournal(id, owner, "a", JsonParser.parseString(PLAN).getAsJsonArray(),
                0,null,null,"ready",null).plan(List.of(new Step("coal",1,A))).save(file);
        assertEquals(j, FlowJournal.read(file,id,owner,"a"));
        assertThrows(ApiFailure.class, () -> FlowJournal.read(file,id,owner,"b"));
        assertThrows(ApiFailure.class, () -> FlowJournal.read(file,id,UUID.randomUUID(),"a"));
        assertThrows(ApiFailure.class, () -> j.match(new JsonArray()));
        var done = j.next(A).next(B).save(file);
        assertNull(done.child());
        assertEquals("completed", FlowJournal.read(file,id,owner,"a").event());
    }

    @Test void shortStationAndBoatUseVanillaIds() {
        var steps=JsonParser.parseString("[{op:'visit',position:[1,64,3],block:'furnace'}]").getAsJsonArray();
        assertEquals("minecraft:furnace",FlowPlan.parse(steps,x->x).get(0).block());
        var travel=JsonParser.parseString("{home:[1,64,3],item:'oak_boat'}").getAsJsonObject();
        assertEquals("minecraft:oak_boat",TravelProcedure.parse(travel).item());
        travel.addProperty("item","mod:oak_boat");
        assertThrows(IllegalArgumentException.class,()->TravelProcedure.parse(travel));
    }

    @Test void biomeChangesAndClears() {
        var d = new StatusDelta();
        Object world = new Object();
        var args = JsonParser.parseString("{since:'0',fields:'biome'}").getAsJsonObject();
        var data = JsonParser.parseString("{biome:'minecraft:plains',hp:20}").getAsJsonObject();
        var first = d.project(world,data,args);
        assertFalse(first.has("hp"));
        args.add("since",first.get("rev"));
        assertFalse(d.project(world,data,args).has("biome"));
        data.addProperty("biome","mod:cave");
        var changed = d.project(world,data,args);
        assertEquals("mod:cave",changed.get("biome").getAsString());
        args.add("since",changed.get("rev"));
        data.remove("biome");
        assertTrue(d.project(world,data,args).get("biome").isJsonNull());
    }

    @Test void pinnedScriptKeepsIdentityEvenWhenUnchanged() {
        var d = new StatusDelta();
        Object world = new Object();
        var args = JsonParser.parseString("{since:'0'}").getAsJsonObject();
        var data = JsonParser.parseString("{startedAtMs:42,running:true}").getAsJsonObject();
        args.add("since", d.stream(world,"script/status",data,args).get("rev"));
        var same = d.stream(world,"script/status",data,args);
        assertEquals(42,same.get("startedAtMs").getAsInt());
        assertEquals(args.get("since"),same.get("rev"));
        assertFalse(same.has("running"));
    }

    @Test void streamsIsolateRevisionsAndReportRemovedFields() {
        var d = new StatusDelta();
        Object world = new Object();
        var args = JsonParser.parseString("{since:'0'}").getAsJsonObject();
        var data = JsonParser.parseString("{running:true,warning:1}").getAsJsonObject();
        args.add("since", d.stream(world,"script",data,args).get("rev"));
        assertTrue(d.stream(world,"combat",data,args).has("reset"));
        assertEquals(1,d.stream(world,"script",data,args).size());
        data.remove("warning");
        assertTrue(d.stream(world,"script",data,args).get("warning").isJsonNull());
        assertTrue(d.stream(new Object(),"script",data,args).has("reset"));
    }

    @Test void deltaHasIndependentReadersAndDeletesAndResets() {
        var delta = new StatusDelta();
        Object world = new Object();
        var args = JsonParser.parseString("{\"fields\":\"hp,hostile\",\"since\":\"0\"}").getAsJsonObject();
        var data = JsonParser.parseString("{\"hp\":20,\"hostile\":[1],\"hunger\":10}").getAsJsonObject();
        var first = delta.project(world,data,args);
        assertTrue(first.has("reset"));
        assertFalse(first.has("hunger"));
        args.add("since",first.get("rev"));
        assertEquals(1,delta.project(world,data,args).size());
        data.remove("hostile");
        for (int reader=0; reader<2; reader++) {
            var diff = delta.project(world,data,args);
            assertTrue(diff.get("hostile").isJsonNull());
            assertFalse(diff.has("hp"));
        }
        assertTrue(delta.project(new Object(),data,args).has("reset"));
        assertSame(data,delta.project(world,data,new JsonObject()));
    }

    @Test void incompatibleGatherDoesNotReachExecution() {
        for (String fields : java.util.List.of("executor:exact","count:1","seconds:281","minY:320",
                "maxRadius:33","block:'bad id'","block:air","maxRadius:1.5")) {
            var input = com.google.gson.JsonParser.parseString("[{op:gather,item:raw_iron,gain:2,"+fields+"}]");
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->FlowPlan.parse(input,x->x));
        }
    }


    @Test void pickupIsInternalToGather() {
        var steps=com.google.gson.JsonParser.parseString("[{op:gather,item:raw_iron,gain:2,seconds:30}]");
        assertEquals(1,FlowPlan.parse(steps,id->id).size());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->FlowPlan.parse(
                com.google.gson.JsonParser.parseString("[{op:pickup}]"),id->id));
    }

    @Test void countIsOneStepWithoutAnItemGoal() {
        var steps=com.google.gson.JsonParser.parseString("[{op:gather,block:stone,count:2}]");
        var plan=FlowPlan.parse(steps,id->{ throw new AssertionError("unexpected item lookup"); });
        assertEquals(1,plan.size());
        assertTrue(plan.get(0).goal().items().isEmpty());
    }
}
