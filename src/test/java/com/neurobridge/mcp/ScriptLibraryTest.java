package com.neurobridge.mcp;

import com.google.gson.*;
import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ScriptLibraryTest {
    @TempDir Path root;
    private static JsonObject obj(String s) { return JsonParser.parseString(s).getAsJsonObject(); }
    private static final String CODE = "JSON.stringify({ok:true,n:ARGS.n})";
    private static final JsonObject ID = obj("{name:'example'}");

    @Test void checkedScriptResultsRequireBooleanOutcome() {
        assertTrue(LibraryRuntime.checkedResult("{\"ok\":true}").get("ok").getAsBoolean());
        assertFalse(LibraryRuntime.checkedResult("{\"ok\":false}").get("ok").getAsBoolean());
        for (String invalid : new String[]{"", "null", "[]", "{}", "{\"ok\":1}", "{\"ok\":\"true\"}", "log\n{}"})
            assertThrows(ApiFailure.class, () -> LibraryRuntime.checkedResult(invalid));
    }

    private ScriptLibrary create() throws Exception {
        var lib = new ScriptLibrary(root);
        var d = obj("{description:'Visit warehouse',params:{n:2,p:null}}");
        d.addProperty("code",CODE);
        lib.manage("save",ID,d);
        return lib;
    }

    @Test void versionIndexIncludesEntriesAfterFirstPage() throws Exception {
        var lib = create();
        var data = obj("{description:'Only index versions',params:{n:2}}");
        data.addProperty("code",CODE);
        for (int i=0;i<20;i++) lib.manage("save",obj("{name:'example"+i+"'}"),data);
        assertEquals(21,lib.versions().size());
        assertEquals(1,lib.versions().get("example19").getAsInt());
    }

    @Test void catalogVersioningAndStats() throws Exception {
        var lib = create();
        var info = lib.manage("info",ID,obj("{}")).getAsJsonObject();
        assertFalse(info.has("code"));
        assertTrue(info.getAsJsonObject("params").get("p").isJsonNull());
        assertTrue(lib.manage("list",obj("{}"),obj("{query:'HOUSE'}")).toString().contains("example"));
        assertFalse(lib.manage("list",obj("{}"),obj("{query:'farm'}")).toString().contains("example"));
        var places = new ScriptPlaces(root,"overworld");
        var old = lib.bind(ID,obj("{args:{p:[1,2,3]}}"),places);
        assertEquals(2,old.args().get("n").getAsInt());
        lib.manage("patch",ID,obj("{base:1,find:'ARGS.n',replace:'ARGS.n+1'}"));
        assertThrows(ApiFailure.class,()->lib.manage("patch",ID,obj("{base:1,description:'stale'}")));
        assertThrows(ApiFailure.class,()->lib.manage("patch",ID,obj("{base:2,find:'n',replace:'x'}")));
        assertThrows(IllegalArgumentException.class,()->lib.manage("patch",ID,obj("{base:2,find:'ARGS.n',replace:'('}")));
        assertTrue(lib.expand(old).endsWith(CODE));
        var mismatched = new ScriptLibrary.Bound(old.name(),old.version(),old.args(),"wrong");
        assertThrows(ApiFailure.class,()->lib.expand(mismatched));
        assertTrue(lib.manage("source",ID,obj("{}")).toString().contains("ARGS.n+1"));
        lib.manage("rollback",ID,obj("{base:2,version:1}"));
        assertEquals(3,new ScriptLibrary(root).bind(ID,obj("{args:{p:1}}"),places).version());
        assertEquals(CODE,lib.manage("source",ID,obj("{}")).getAsJsonObject().get("code").getAsString());
        lib.record(old,true,10);
        lib.record(old,false,11);
        assertEquals(obj("{runs:2,successes:1,totalMs:21}"),
                lib.manage("info",ID,obj("{version:1}")).getAsJsonObject().get("stats"));
        assertThrows(IllegalArgumentException.class,()->lib.bind(ID,obj("{}"),places));
        assertThrows(IllegalArgumentException.class,()->lib.bind(ID,obj("{args:{p:1,w:2}}"),places));
    }

    @Test void bindBeforeExecutionAndIsolateWorldAndDimension() throws Exception {
        var lib = create();
        var world = new ScriptPlaces(root,"overworld");
        var store = new CheckpointStore();
        var file = root.resolve("neurobridge-checkpoints.json");
        store.save(file,new CheckpointStore.Checkpoint("base","overworld",1,2,3,null));
        world.region(ID,obj("{box:[1,2,3,4,5,6]}"));
        var ref = new JsonPrimitive("$region:example");
        assertThrows(IllegalArgumentException.class,()->new ScriptPlaces(root,"nether").resolve(ref));
        assertThrows(IllegalArgumentException.class,()->new ScriptPlaces(root.resolve("other"),"overworld").resolve(ref));
        assertThrows(IllegalArgumentException.class,()->world.region(ID,obj("{box:[1,2,3,0,5,6]}")));
        var plan = JsonParser.parseString("[{op:'script',name:'example',args:{p:'$point:base'}},"
                +"{op:'script',name:'example',args:{p:'$region:example'}}]").getAsJsonArray();
        LibraryRuntime.bindSteps(plan,lib,world);
        FlowPlan.parse(plan,s->s);
        store.save(file,new CheckpointStore.Checkpoint("base","overworld",4,5,6,null));
        var step = plan.get(0).getAsJsonObject();
        assertEquals("[1,2,3]",LibraryRuntime.bound(step).args().get("p").toString());
        assertEquals("[4,5,6]",new ScriptPlaces(root,"overworld").resolve(new JsonPrimitive("$point:base")).toString());
        assertEquals("[1,2,3,4,5,6]",LibraryRuntime.bound(plan.get(1).getAsJsonObject()).args().get("p").toString());
        var j = new FlowJournal(UUID.randomUUID(),UUID.randomUUID(),"overworld",plan,0,null,null,"pending",null);
        assertTrue(j.uncertainScript());
        assertTrue(j.state("needs_check","damage").uncertainScript());
        assertFalse(j.state("ready",null).uncertainScript());
    }

    @Test void scanVillageManifestBindsValidatesAndReturnsCheckedResult() throws Exception {
        var repoRoot = Path.of("").toAbsolutePath();
        var code = java.nio.file.Files.readString(repoRoot.resolve("skills/neurobridge-play/scripts/scan_village.js"));
        var manifest = JsonParser.parseString(java.nio.file.Files.readString(
                repoRoot.resolve("skills/neurobridge-play/scripts/survival.json"))).getAsJsonObject()
                .getAsJsonObject("scan_village");
        var lib = new ScriptLibrary(root);
        var save = new JsonObject();
        save.addProperty("description", manifest.get("description").getAsString());
        save.add("params", manifest.getAsJsonObject("params"));
        save.addProperty("code", code);
        var id = obj("{name:'scan_village'}");
        lib.manage("save", id, save);

        var places = new ScriptPlaces(root, "minecraft:overworld");
        var defaults = lib.bind(id, obj("{}"), places);
        assertEquals(48, defaults.args().get("radius").getAsInt());
        assertEquals(0, defaults.args().get("seconds").getAsInt());
        assertEquals(false, defaults.args().get("exclude").getAsBoolean());
        assertEquals(32, defaults.args().get("excludeRadius").getAsInt());

        var custom = lib.bind(id, obj("{args:{radius:64,seconds:5,exclude:[10,20],excludeRadius:40}}"), places);
        assertEquals("[10,20]", custom.args().get("exclude").toString());
        assertThrows(IllegalArgumentException.class, () -> lib.bind(id, obj("{args:{exclude:null}}"), places));
        assertThrows(IllegalArgumentException.class, () -> lib.bind(id, obj("{args:{explore:true}}"), places));

        var wrapped = lib.expand(defaults);
        assertTrue(wrapped.startsWith("var ARGS = JSON.parse("));
        assertTrue(LibraryRuntime.checkedResult("{\"ok\":true,\"candidate\":null,\"reason\":\"no_candidate\"}").get("ok").getAsBoolean());
        assertFalse(LibraryRuntime.checkedResult("{\"ok\":false,\"candidate\":null,\"reason\":\"dimension_changed\"}").get("ok").getAsBoolean());
    }
}
