package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

final class AgentLibrary {
    private static final Set<String> NAMES = Set.of("mine", "region", "deposit");
    private static final Gson JSON = new Gson();

    private AgentLibrary() {}

    private static String resource(String name) throws IOException {
        try (var stream = AgentLibrary.class.getResourceAsStream("/neurobridge/agent/play/" + name + ".js")) {
            if (stream == null) throw new IOException("Missing play script: " + name);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static String play(String name, com.google.gson.JsonObject args) throws IOException {
        if (!Set.of("build","fit","route","farm","iron","boat").contains(name))
            throw new IllegalArgumentException("Expected build, fit, route, farm, boat or iron");
        if (args.toString().length() > 16384) throw new IllegalArgumentException("Arguments too long");
        return "(function(a){\n" + resource("common") + "\n"
                + (name.equals("farm") ? "function gatherSeeds(ARGS){return " + resource("grass_seeds") + "\n}\n" : "")
                + resource(name)
                + "\nreturn finish(main());\n})(JSON.parse(" + JSON.toJson(args.toString()) + "))";
    }

    static String expand(String code) throws IOException {
        if (!code.startsWith("@nb/")) return code;
        int split = code.indexOf(' ');
        String name = split < 0 ? code.substring(4) : code.substring(4, split);
        if (!NAMES.contains(name)) throw new IllegalArgumentException("Unknown bundled script");
        String args = split < 0 ? "{}" : code.substring(split + 1);
        var parsed = JsonParser.parseString(args);
        if (!parsed.isJsonObject()) throw new IllegalArgumentException("Expected a JSON object");
        if (name.equals("region") && parsed.getAsJsonObject().has("region")) {
            var box = parsed.getAsJsonObject().get("region");
            if (box.isJsonPrimitive() && box.getAsString().startsWith("$region:")) {
                var world = LocalWorldMemory.current();
                var places = new ScriptPlaces(world.root(),world.dimension().location().toString());
                parsed.getAsJsonObject().add("region",places.resolve(box));
                args = parsed.toString();
            }
        }
        try (var stream = AgentLibrary.class.getResourceAsStream("/neurobridge/agent/" + name + ".js")) {
            if (stream == null) throw new IOException("Missing bundled script: " + name);
            // Keep arguments data even if they contain quotes or JavaScript expressions.
            return "var ARGS = JSON.parse(" + JSON.toJson(args) + ");\n"
                    + new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
