package com.neurobridge.mcp;

import com.google.gson.*;
import com.neurobridge.api.RegionBounds;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

final class ScriptPlaces {
    private final Path root;
    private final String dimension;
    private List<CheckpointStore.Checkpoint> points;
    private JsonObject regions;
    private LocalWorldMemory world;
    private java.util.Map<String,String> checks;

    ScriptPlaces(LocalWorldMemory world) {
        this(world.root(),world.dimension().location().toString());
        this.world = world;
    }

    private java.util.Map<String,String> checks() throws IOException {
        if (checks == null) checks = world == null ? java.util.Map.of() : PointChecks.inspect(world,points());
        return checks;
    }

    void validate(String name) throws IOException {
        PointChecks.requireCurrent(name,checks().get(name));
    }

    ScriptPlaces(Path root, String dimension) {
        this.root = root;
        this.dimension = dimension;
    }

    private Path file() { return root.resolve("neurobridge-regions.json"); }

    private JsonObject read() throws IOException {
        String text = WorldMemoryFiles.read(file());
        return text==null ? new JsonObject() : JsonParser.parseString(text).getAsJsonObject();
    }

    private JsonObject regions() throws IOException {
        if (regions==null) regions = ScriptLibrary.object(read(),dimension);
        return regions;
    }

    static JsonArray box(JsonElement input) {
        if (input==null || !input.isJsonArray() || input.getAsJsonArray().size()!=6)
            throw new IllegalArgumentException("Expected [x1,y1,z1,x2,y2,z2]");
        var a = input.getAsJsonArray();
        var coords = new int[6];
        var out = new JsonArray();
        for (int i=0;i<6;i++) {
            int limit = RegionBounds.NAMED_REGION.axisLimit(i);
            coords[i] = FlowPlan.number(a.get(i),-limit,limit);
            out.add(coords[i]);
        }
        RegionBounds.validateOrderedBox(coords, RegionBounds.NAMED_REGION);
        return out;
    }

    JsonElement region(JsonObject request, JsonObject data) throws IOException {
        ScriptLibrary.only(data,"box");
        String id = ScriptLibrary.name(request);
        var bounds = box(data.get("box"));
        synchronized (ScriptPlaces.class) {
            var db = read();
            var updated = ScriptLibrary.object(db,dimension);
            if (updated.size()>=256 && !updated.has(id)) throw new IllegalArgumentException("Region limit reached");
            updated.add(id,bounds);
            db.add(dimension,updated);
            WorldMemoryFiles.write(file(),db.toString());
            regions = updated;
        }
        return bounds;
    }

    JsonObject list() throws IOException {
        var out = new JsonObject();
        out.addProperty("dimension",dimension);
        var xyz = new JsonObject();
        for (var p : points()) if (p.dimension().equals(dimension)) xyz.add(p.name(),point(p));
        out.add("points",xyz);
        var states = new JsonObject();
        checks().forEach(states::addProperty);
        if (states.size() > 0) out.add("checks",states);
        out.add("regions",regions());
        return out;
    }

    private List<CheckpointStore.Checkpoint> points() throws IOException {
        if (points==null) points = new CheckpointStore().list(root.resolve("neurobridge-checkpoints.json"));
        return points;
    }

    private static JsonArray point(CheckpointStore.Checkpoint p) {
        var a = new JsonArray();
        a.add(p.x()); a.add(p.y()); a.add(p.z());
        return a;
    }

    JsonElement resolve(JsonElement value) throws IOException {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return value;
        String s = value.getAsString();
        if (s.startsWith("$point:")) {
            for (var p : points()) if (p.dimension().equals(dimension) && p.name().equals(s.substring(7))) {
                validate(p.name());
                return point(p);
            }
        } else if (s.startsWith("$region:")) {
            var a = regions().get(s.substring(8));
            if (a!=null) return box(a);
        } else return value;
        throw new IllegalArgumentException("Unknown place in this dimension: "+s);
    }
}
