package com.neurobridge.mcp;

import com.google.gson.*;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.script.ScriptBackend;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import static com.neurobridge.mcp.LocalWorldMemory.field;

/** One atomic profile catalog. Never take executable source from a world save. */
final class ScriptLibrary {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private final Path file;
    private final Path stats;
    private final ScriptBackend validator;

    ScriptLibrary(Path directory) {
        this(directory, ScriptBackend.DEFAULT);
    }

    ScriptLibrary(Path directory, ScriptBackend validator) {
        this.validator = validator;
        file = directory.resolve("neurobridge-library.json");
        stats = directory.resolve("neurobridge-library-stats.json");
    }

    record Revision(String description, JsonObject params, String code) {}
    record Bound(String name, int version, JsonObject args, String digest) {}

    private static String digest(String code) {
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(hash.digest(code.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
    record Counts(long runs, long successes, long totalMs) {}

    static String name(JsonObject o) {
        String name = field(o,"name",48,true);
        if (!name.matches("[a-z][a-z0-9_-]*")) throw new IllegalArgumentException("Expected lowercase script ID");
        return name;
    }

    static JsonObject object(JsonObject o, String key) {
        if (!o.has(key)) return new JsonObject();
        if (!o.get(key).isJsonObject()) throw new IllegalArgumentException("Expected object: " + key);
        return o.getAsJsonObject(key);
    }

    static void only(JsonObject o, String... allowed) {
        if (!Set.of(allowed).containsAll(o.keySet())) throw new IllegalArgumentException("Expected fields " + Arrays.toString(allowed));
    }

    private static JsonObject read(Path path) throws IOException {
        String text = WorldMemoryFiles.read(path);
        return text == null ? new JsonObject() : JsonParser.parseString(text).getAsJsonObject();
    }

    private static JsonArray history(JsonObject db, String id) {
        if (!db.has(id)) throw new ApiFailure("unknown_script",id);
        return db.getAsJsonArray(id);
    }

    private static Revision revision(JsonArray versions, int v) {
        if (v < 1 || v > versions.size()) throw new IllegalArgumentException("Unknown version");
        return JSON.fromJson(versions.get(v-1), Revision.class);
    }

    private static int version(JsonObject data, JsonArray versions) {
        return data.has("version") ? FlowPlan.number(data.get("version"),1,versions.size()) : versions.size();
    }

    private static String raw(JsonObject o, String key, boolean empty) {
        var e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()
                || (!empty && e.getAsString().isBlank()) || e.getAsString().length()>65536)
            throw new IllegalArgumentException("Invalid "+key);
        return e.getAsString();
    }

    private static Revision edit(String action, JsonObject d, JsonArray versions) {
        int base = d.has("base") ? FlowPlan.number(d.get("base"),0,Integer.MAX_VALUE) : 0;
        if (base != versions.size()) throw new ApiFailure("version_conflict","Current version " + versions.size());
        if (action.equals("rollback")) {
            only(d,"base","version");
            return revision(versions, FlowPlan.number(d.get("version"),1,base));
        }
        String code, description;
        JsonObject params;
        if (action.equals("save")) {
            only(d,"base","description","params","code");
            description = field(d,"description",180,true);
            code = raw(d,"code",false);
            params = object(d,"params");
        } else {
            only(d,"base","find","replace","description","params");
            Revision old = revision(versions,base);
            code = old.code;
            if (d.has("find") || d.has("replace")) {
                String find = raw(d,"find",false);
                int start = code.indexOf(find);
                if (start<0 || start!=code.lastIndexOf(find))
                    throw new ApiFailure("patch_conflict","Expected exactly one literal match");
                code = code.replace(find, raw(d,"replace",true));
            } else if (!d.has("params") && !d.has("description")) throw new IllegalArgumentException("Empty patch");
            description = d.has("description") ? field(d,"description",180,true) : old.description;
            params = d.has("params") ? object(d,"params") : old.params;
        }
        if (code.isBlank() || code.length()>65536 || params.size()>64 || params.toString().length()>8192)
            throw new IllegalArgumentException("Invalid script or parameter size");
        for (String key : params.keySet()) if (!key.matches("[a-zA-Z][a-zA-Z0-9_]{0,47}"))
            throw new IllegalArgumentException("Invalid parameter name");
        return new Revision(description,params,code);
    }

    JsonObject versions() throws IOException {
        synchronized (ScriptLibrary.class) {
            var db = read(file);
            var versions = new JsonObject();
            for (String id : db.keySet()) versions.addProperty(id,history(db,id).size());
            return versions;
        }
    }

    JsonElement manage(String action, JsonObject request, JsonObject data) throws IOException {
        synchronized (ScriptLibrary.class) {
            var db = read(file);
            if (action.equals("list")) {
                only(data,"query","offset");
                String query = Objects.toString(field(data,"query",120,false),"").toLowerCase(Locale.ROOT);
                int skip = data.has("offset") ? FlowPlan.number(data.get("offset"),0,Integer.MAX_VALUE) : 0;
                var out = new JsonObject();
                var entries = new JsonArray();
                for (String id : db.keySet()) {
                    var all = history(db,id);
                    String text = revision(all,all.size()).description;
                    if (!(id+" "+text).toLowerCase(Locale.ROOT).contains(query) || skip-- > 0) continue;
                    if (entries.size()==20) { out.addProperty("more",true); break; }
                    var row = summary(id,all.size());
                    row.addProperty("description",text);
                    entries.add(row);
                }
                out.add("scripts",entries);
                return out;
            }
            String id = name(request);
            if (Set.of("mine","deposit","region").contains(id)) throw new IllegalArgumentException("Reserved bundled name");
            if (Set.of("save","patch","rollback").contains(action)) {
                if (!db.has(id)) db.add(id,new JsonArray());
                var all = history(db,id);
                var rev = edit(action,data,all);
                validator.validate(id, rev.code);
                validator.validate(id, wrap(rev.params, rev.code));
                all.add(JSON.toJsonTree(rev));
                String json = db.toString();
                if (json.length()>8_388_608) throw new IllegalArgumentException("Library exceeds 8388608 characters");
                WorldMemoryFiles.write(file,json);
                var saved = summary(id,all.size());
                saved.add("validated", JSON.toJsonTree(List.of("graaljs")));
                return saved;
            }
            if (!action.equals("info") && !action.equals("source")) throw new IllegalArgumentException("Unknown action");
            only(data,"version");
            var all = history(db,id);
            int v = version(data,all);
            var rev = revision(all,v);
            var out = summary(id,v);
            out.addProperty("description",rev.description);
            out.add("params",rev.params);
            out.add("stats",JSON.toJsonTree(counts(read(stats),id,v)));
            if (action.equals("source")) out.addProperty("code",rev.code);
            return out;
        }
    }

    private static JsonObject summary(String id, int v) {
        var out = new JsonObject();
        out.addProperty("name",id);
        out.addProperty("version",v);
        return out;
    }

    Bound bind(JsonObject request, JsonObject data, ScriptPlaces places) throws IOException {
        only(data,"args","version");
        String id = name(request);
        var all = history(read(file),id);
        int v = version(data,all);
        var rev = revision(all,v);
        var params = rev.params.deepCopy();
        var args = object(data,"args");
        if (!params.keySet().containsAll(args.keySet())) throw new IllegalArgumentException("Undeclared parameter");
        for (var entry : args.entrySet()) params.add(entry.getKey(),entry.getValue());
        for (String key : params.keySet()) {
            var value = params.get(key);
            if (value.isJsonNull()) throw new IllegalArgumentException("Missing parameter "+key);
            params.add(key,places.resolve(value));
        }
        if (params.toString().length()>16384) throw new IllegalArgumentException("Arguments too long");
        return new Bound(id,v,params,digest(rev.code));
    }

    String expand(Bound b) throws IOException {
        var rev = revision(history(read(file),b.name),b.version);
        if (!digest(rev.code).equals(b.digest)) throw new ApiFailure("script_changed","Pinned code is unavailable");
        return wrap(b.args, rev.code);
    }

    private static String wrap(JsonObject args, String code) {
        return "var ARGS = JSON.parse("+JSON.toJson(args.toString())+");\n"+code;
    }

    private static Counts counts(JsonObject db,String id,int v) {
        String key = id+":"+v;
        return db.has(key) ? JSON.fromJson(db.get(key),Counts.class) : new Counts(0,0,0);
    }

    void record(Bound b, boolean success, long ms) throws IOException {
        synchronized (ScriptLibrary.class) {
            var db = read(stats);
            var old = counts(db,b.name,b.version);
            db.add(b.name+":"+b.version,JSON.toJsonTree(new Counts(old.runs+1,
                    old.successes+(success?1:0),old.totalMs+ms)));
            WorldMemoryFiles.write(stats,db.toString());
        }
    }
}
