package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.neurobridge.script.GraalBackend;
import com.neurobridge.script.ScriptBackend;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ScriptCompatibilityTest {
    private static void validate(GraalBackend graal, String name, String code) {
        graal.validate(name, code);
    }

    @Test void validateBeforePublishingAnyRevision(@TempDir Path temp) throws Exception {
        var request = JsonParser.parseString("{name:'example'}").getAsJsonObject();
        var ops = List.of("save", "patch", "rollback");
        var data = List.of("{description:'v1',code:'throw Error(1)'}",
                "{base:1,find:'Error(1)',replace:'Error(2)'}", "{base:2,version:1}");
        var file = temp.resolve("neurobridge-library.json");
        try (var graal = new GraalBackend()) {
            var lib = new ScriptLibrary(temp, graal);
            var unavailable = new GraalBackend();
            unavailable.close();
            var broken = new ScriptLibrary(temp, unavailable);
            for (int i=0; i<ops.size(); i++) {
                String op = ops.get(i);
                var input = JsonParser.parseString(data.get(i)).getAsJsonObject();
                String before = Files.exists(file) ? Files.readString(file) : null;
                assertThrows(IllegalStateException.class, () -> broken.manage(op, request, input));
                assertEquals(before, Files.exists(file) ? Files.readString(file) : null);
                var result = lib.manage(op, request, input).getAsJsonObject();
                assertEquals(i+1, result.get("version").getAsInt());
                assertEquals("[\"graaljs\"]", result.get("validated").toString());
            }
        }
        var versions = JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonArray("example");
        assertEquals(3, versions.size());
        assertEquals(versions.get(0), versions.get(2));
        assertNotEquals(versions.get(0), versions.get(1));
    }

    @Test void pinnedWrapperKeepsArgsAsDataAndUsesFreshGlobals(@TempDir Path temp) throws Throwable {
        var lib = new ScriptLibrary(temp);
        var request = JsonParser.parseString("{name:'example'}").getAsJsonObject();
        var input = JsonParser.parseString("{description:'echo',params:{label:null,n:42}}").getAsJsonObject();
        input.addProperty("code", "JSON.stringify([ARGS, typeof Java, typeof leaked])");
        lib.manage("save", request, input);
        var args = new JsonObject();
        args.addProperty("label", "ёж \n'\\\");globalThis.leaked=true;//");
        var data = new JsonObject();
        data.add("args", args);
        var pinned = lib.bind(request, data, new ScriptPlaces(temp,"minecraft:overworld"));
        var expected = new com.google.gson.JsonArray();
        args.addProperty("n",42);
        expected.add(args);
        expected.add("undefined");
        expected.add("undefined");
        try (var run = ScriptBackend.DEFAULT.session(true, () -> {})) {
            assertEquals(expected, JsonParser.parseString(run.evaluate(lib.expand(pinned))));
        }
    }

    @Test void packagedPrograms() throws Exception {
        try (var graal = new GraalBackend()) {
            var args = new JsonObject();
            args.addProperty("sample", "ёж ' \" \\");
            for (var name : List.of("build","fit","route","farm","iron","boat"))
                validate(graal, name, AgentLibrary.play(name, args));
            for (var name : List.of("mine","region","deposit"))
                validate(graal, name, AgentLibrary.expand("@nb/" + name + " " + args));
        }
    }

    @Test void parseEveryPinnedRevisionWithoutExecution(@TempDir Path temp) throws Exception {
        var path = temp.resolve("neurobridge-library.json");
        var external = System.getenv("NB_QA_LIBRARY");
        if (external == null) {
            Files.writeString(path, """
                    {"demo":[{"description":"v1","params":{},"code":"throw Error('never run')"},
                             {"description":"v2","params":{"a":1},"code":"ARGS.a"}]}
                    """);
        } else {
            Files.copy(Path.of(external), path);
        }
        var original = Files.readString(path);
        var library = new ScriptLibrary(temp);
        var db = JsonParser.parseString(original).getAsJsonObject();
        int count = 0;
        try (var graal = new GraalBackend()) {
            for (var name : db.keySet()) {
                int version = 0;
                for (var entry : db.getAsJsonArray(name)) {
                    var rev = entry.getAsJsonObject();
                    var code = rev.get("code").getAsString();
                    var digest = MessageDigest.getInstance("SHA-256").digest(code.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    var pinned = new ScriptLibrary.Bound(name, ++version, rev.getAsJsonObject("params"), HexFormat.of().formatHex(digest));
                    validate(graal, name, code);
                    validate(graal, name, library.expand(pinned));
                    count++;
                }
            }
        }
        assertTrue(count > 0);
        assertEquals(original, Files.readString(path));
        System.out.printf("NB-LIBRARY PASS %d scripts %d revisions%n", db.size(), count);
    }
}
