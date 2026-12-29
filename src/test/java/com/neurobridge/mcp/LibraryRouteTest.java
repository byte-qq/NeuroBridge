package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.script.ScriptBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class LibraryRouteTest {
    @TempDir Path root;
    private ScriptLibrary lib;
    private ScriptPlaces places;
    private final JsonObject route = json("{name:'route'}");

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    @BeforeEach void setup() throws IOException {
        lib = new ScriptLibrary(root);
        places = new ScriptPlaces(root,"overworld");
        new CheckpointStore().save(root.resolve("neurobridge-checkpoints.json"),
                new CheckpointStore.Checkpoint("base","overworld",10,68,369,null));
    }

    private void saveRoute() throws IOException {
        var data = json("{description:'Custom route',params:{home:null}}");
        data.addProperty("code","JSON.stringify({ok:true,saved:ARGS.home})");
        lib.manage("save",route,data);
    }

    private static class AtGoal extends RouteProcedure.Navigation {
        int inspections;
        boolean active;
        @Override JsonObject enterWalk() {
            assertFalse(active);
            active = true;
            return json("{ok:true,token:34}");
        }
        @Override JsonObject exitWalk(int token) {
            assertEquals(34, token);
            assertTrue(active);
            active = false;
            return json("{ok:true,restored:true}");
        }
        @Override JsonObject settings() {
            assertTrue(active);
            return json("{allowBreak:'false',allowPlace:'false',allowBreakAnyway:'[]'}");
        }
        @Override boolean idle() { return true; }
        @Override boolean screen() { return false; }
        @Override JsonObject inspect(Point p, int radius, int dy, boolean swim, boolean search) {
            assertEquals(new Point(10,68,369),p);
            assertEquals(0,radius);
            assertEquals(0,dy);
            assertFalse(swim);
            inspections++;
            return json("{ok:true,pos:{x:10,y:68,z:369}}");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"play","playAsync"})
    void managedRouteExecutesJavaEvenWithSavedNamesake(String action) throws IOException {
        saveRoute();
        var nav = new AtGoal();
        var data = json("{args:{home:'$point:base',radius:0}}");
        var program = LibraryRuntime.select(action,route,data,lib,places,() -> nav);
        assertEquals(action.equals("playAsync"),program.async());
        assertNull(program.saved());
        assertNull(program.code());
        assertEquals(0,nav.inspections);
        var report = program.procedure().get();
        assertTrue(report.get("ok").getAsBoolean());
        assertEquals("verified",report.get("reason").getAsString());
        assertEquals(2,nav.inspections);
        assertFalse(nav.active);
        assertTrue(report.get("restored").getAsBoolean());
        assertEquals("$point:base",data.getAsJsonObject("args").get("home").getAsString());
    }

    @org.junit.jupiter.api.Test
    void routeClosesOnFailureAndReportsRestoreConflict() {
        var nav = new AtGoal() {
            @Override JsonObject settings() { throw new IllegalStateException("interrupted"); }
        };
        var args = json("{home:[10,68,369],radius:0}");
        assertThrows(IllegalStateException.class, () -> RouteProcedure.parse(args).play(nav));
        assertFalse(nav.active);
        var conflict = new AtGoal() {
            @Override JsonObject exitWalk(int token) { return json("{ok:false,restored:false}"); }
        };
        var result = RouteProcedure.parse(args).play(conflict);
        assertFalse(result.get("ok").getAsBoolean());
        assertEquals("settings_changed", result.get("reason").getAsString());
    }

    @ParameterizedTest @ValueSource(strings = {"play","playAsync"})
    void invalidRouteFailsBeforeStartWithoutFallback(String action) throws IOException {
        saveRoute();
        for (String args : new String[]{"{}", "{home:'bad'}", "{home:'$point:missing'}",
                "{home:[1,2,3],via:[4,5],attempts:1}", "{home:[1,2,3],allowWater:'true'}"}) {
            var data = json("{args:" + args + "}");
            assertThrows(IllegalArgumentException.class, () -> LibraryRuntime.select(
                    action,route,data,lib,places,() -> fail("Navigation started")),args);
        }
        var build = LibraryRuntime.select(action,json("{name:'build'}"),json("{args:{id:1}}"),
                lib,places,() -> fail("Unexpected navigation"));
        assertNull(build.procedure());
        assertEquals(AgentLibrary.play("build",json("{id:1}")),build.code());
        assertThrows(IllegalArgumentException.class, () -> LibraryRuntime.select(
                action,json("{name:'missing'}"),json("{}"),lib,places,AtGoal::new));
    }

    @ParameterizedTest @ValueSource(strings = {"run","runAsync"})
    void onlySavedRouteRunsAsScript(String action) throws Throwable {
        var data = json("{args:{home:'custom'}}");
        var missing = assertThrows(ApiFailure.class, () ->
                LibraryRuntime.select(action,route,data,lib,places,AtGoal::new));
        assertEquals("unknown_script",missing.reason());
        saveRoute();
        var program = LibraryRuntime.select(action,route,data,lib,places,AtGoal::new);
        assertEquals(action.equals("runAsync"),program.async());
        assertNull(program.procedure());
        assertEquals(1,program.saved().version());
        try (var session = ScriptBackend.DEFAULT.session(true, () -> {})) {
            var report = LibraryRuntime.checkedResult(session.evaluate(lib.expand(program.saved())));
            assertEquals(json("{ok:true,saved:'custom'}"),report);
        }
    }

    @Test void catalogAdvertisesPlayButOnlySavedScriptsAppearInList() throws IOException {
        assertTrue(ToolCatalog.build().asList().stream().map(e -> e.getAsJsonObject())
                .anyMatch(t -> t.get("name").getAsString().equals("script/library")
                        && t.get("description").getAsString().contains("playAsync route")));
        assertThrows(IllegalArgumentException.class, () -> AgentLibrary.expand("@nb/route {}"));
        assertTrue(lib.manage("list",json("{}"),json("{}")).getAsJsonObject().getAsJsonArray("scripts").isEmpty());
        saveRoute();
        var rows = lib.manage("list",json("{}"),json("{}")).getAsJsonObject().getAsJsonArray("scripts");
        assertEquals(1,rows.size());
        assertEquals("route",rows.get(0).getAsJsonObject().get("name").getAsString());
    }
}
