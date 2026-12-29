package com.neurobridge.mcp;

import com.neurobridge.script.ScriptTarget;

import com.google.gson.*;
import com.neurobridge.NeuroBridgeMod;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import static com.neurobridge.mcp.ScriptLibrary.*;

final class LibraryRuntime {
    private static final Gson JSON = new Gson();

    // Keep diagnostic metadata separate from the durable engine/contract identity.
    private static final class Version {
        static final String VALUE = selectedVersion();

        private static String selectedVersion() {
            // Forge may report "Development Build" for the nested Polyglot module.
            try (var in = LibraryRuntime.class.getResourceAsStream("/META-INF/neurobridge-graal.version")) {
                return in == null ? "unknown" : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            } catch (IOException ignored) {
                return "unknown";
            }
        }
    }

    static void describeRuntime(JsonObject out) {
        var target = ScriptTarget.selected();
        out.add("target", JSON.toJsonTree(target));
        var runtime = new JsonObject();
        runtime.addProperty("version", Version.VALUE);
        runtime.addProperty("mode", "restricted");
        runtime.addProperty("dualValidation", false);
        try {
            target.requireBackend();
            runtime.addProperty("available", true);
        } catch (ApiFailure unavailable) {
            runtime.addProperty("available", false);
        }
        out.add("runtime", runtime);
    }

    static ScriptLibrary library() {
        return library(Minecraft.getInstance().gameDirectory.toPath().resolve("config"));
    }

    static ScriptLibrary library(java.nio.file.Path directory) {
        return new ScriptLibrary(directory);
    }

    private record Completed(long startedAtMs,CompletableFuture<JsonObject> delta) {}
    private static volatile Completed latest;
    static void attachDelta(JsonObject status) {
        var result=latest;
        if (result!=null && !status.get("running").getAsBoolean()
                && status.get("startedAtMs").getAsLong()==result.startedAtMs())
            try {
                status.add("delta",result.delta().get(2,TimeUnit.SECONDS).deepCopy());
            } catch (Exception unavailable) {
                if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
                status.add("delta",OperationDelta.between(null,null,false));
            }
    }

    record Program(String name, Bound saved, String code, Supplier<JsonObject> procedure, boolean async) {}

    // Resolve and validate before scheduling. Navigation belongs to the worker.
    static Program select(String action, JsonObject request, JsonObject data, ScriptLibrary lib,
                          ScriptPlaces places, Supplier<RouteProcedure.Navigation> navigation) throws IOException {
        boolean async = action.equals("runAsync") || action.equals("playAsync");
        if (action.equals("run") || action.equals("runAsync")) {
            Bound bound = lib.bind(request,data,places);
            return new Program(bound.name(),bound,null,null,async);
        }
        if (!action.equals("play") && !action.equals("playAsync"))
            throw new IllegalArgumentException("Expected play or run action");
        only(data,"args");
        var args = object(data,"args").deepCopy();
        for (var entry : args.entrySet()) entry.setValue(places.resolve(entry.getValue()));
        String name = name(request);
        if (name.equals("route")) {
            var route = RouteProcedure.parse(args);
            return new Program(name,null,null,() -> route.play(navigation.get()),async);
        }
        return name.equals("travel") ? new Program(name,null,null,TravelProcedure.parse(args)::run,async)
                : new Program(name,null,AgentLibrary.play(name,args),null,async);
    }

    static JsonElement call(JsonObject request) throws Exception {
        only(request,"action","name","data");
        String action = LocalWorldMemory.field(request,"action",16,true);
        var data = object(request,"data");
        var lib = library();
        if (!Set.of("start","places","region","run","runAsync","play","playAsync").contains(action)) return lib.manage(action,request,data);
        var world = LocalWorldMemory.current();
        var places = new ScriptPlaces(world);
        if (action.equals("start")) {
            only(data);
            var current = places.list();
            var out = new JsonObject();
            out.addProperty("world",world.server().getWorldData().getLevelName());
            out.add("dimension",current.get("dimension"));
            var names = new JsonArray();
            current.getAsJsonObject("points").keySet().forEach(names::add);
            out.add("points",names);
            if (current.has("checks")) out.add("checks",current.get("checks"));
            out.add("scripts",lib.versions());
            describeRuntime(out);
            return out;
        }
        if (action.equals("places")) {
            only(data);
            return places.list();
        }
        if (action.equals("region")) return places.region(request,data);
        data=data.deepCopy();
        String delta=data.has("delta")?LocalWorldMemory.field(data,"delta",10,true):"off";
        if (!Set.of("off","brief","full").contains(delta)) throw new IllegalArgumentException("Expected off/brief/full");
        data.remove("delta");
        var program = select(action,request,data,lib,places,RouteProcedure.Navigation::new);
        if (program.async()) {
            var started = new CompletableFuture<JsonObject>();
            // A ReentrantLock must be released by its owner. Keep the guard and input
            // lease on this thread until the script worker actually finishes.
            Thread owner = new Thread(() -> {
                try {
                    guarded(world,program,started,delta);
                } catch (Throwable failure) {
                    if (!started.completeExceptionally(failure))
                        NeuroBridgeMod.LOGGER.warn("Library supervisor failed",failure);
                }
            }, "NeuroBridge-Library");
            owner.setDaemon(true);
            owner.start();
            try {
                return started.get();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Exception cause) throw cause;
                throw e;
            }
        }
        return guarded(world,program,null,delta);
    }

    private static JsonObject guarded(LocalWorldMemory world, Program program, CompletableFuture<JsonObject> started,String delta)
            throws Exception {
        if (!SmeltProcedure.INPUT.tryLock()) throw new ApiFailure("procedure_busy","Input already in use");
        try (var guard = new FlowGuard(UUID.randomUUID(),300)) {
            guard.register();
            if (world.server()!=LocalWorldMemory.current().server() || guard.level.dimension()!=world.dimension())
                throw new ApiFailure("world_changed","World changed");
            if (BaritoneBridge.isAnyAvailable() && !BaritoneBridge.idleForFlow())
                throw new ApiFailure("navigation_busy","Existing navigation");
            return execute(program,guard,started,ScriptTarget.selected(),delta);
        } finally {
            SmeltProcedure.INPUT.unlock();
        }
    }

    static void bindSteps(JsonArray steps, ScriptLibrary lib, ScriptPlaces places) throws IOException {
        for (var entry : steps) {
            var step = entry.getAsJsonObject();
            if (!new JsonPrimitive("script").equals(step.get("op"))) continue;
            var data = new JsonObject();
            if (step.has("version")) data.add("version",step.get("version"));
            if (step.has("args")) data.add("args",step.get("args"));
            Bound bound = lib.bind(step,data,places);
            step.addProperty("name",bound.name());
            step.addProperty("version",bound.version());
            step.add("args",bound.args());
            step.addProperty("digest",bound.digest());
        }
    }

    static Bound bound(JsonObject step) {
        return new Bound(name(step), FlowPlan.number(step.get("version"),1,Integer.MAX_VALUE),object(step,"args"),
                LocalWorldMemory.field(step,"digest",64,true));
    }

    static JsonObject execute(Bound b, FlowGuard guard, ScriptTarget target) throws Exception {
        return execute(new Program(b.name(),b,null,null,false),guard,null,target,"off");
    }

    static JsonObject checkedResult(String text) {
        JsonElement value;
        try {
            value = JsonParser.parseString(text);
        } catch (JsonParseException e) {
            throw new ApiFailure("invalid_result","Expected JSON.stringify({ok:true/false,...})");
        }
        if (!value.isJsonObject() || !value.getAsJsonObject().has("ok")
                || !value.getAsJsonObject().get("ok").isJsonPrimitive()
                || !value.getAsJsonObject().getAsJsonPrimitive("ok").isBoolean())
            throw new ApiFailure("invalid_result","Expected JSON.stringify({ok:true/false,...})");
        return value.getAsJsonObject();
    }

    private static JsonObject execute(Program program, FlowGuard guard, CompletableFuture<JsonObject> started, ScriptTarget target,String delta) throws Exception {
        var lib = library();
        Bound b = program.saved();
        String code = b == null ? program.code() : lib.expand(b);
        guard.check();
        long start = System.nanoTime();
        boolean ok = false;
        try (var protection = BaritoneBridge.protectTravel()) {
            var before=delta.equals("off")?null:OperationDelta.capture();
            JsonObject out;
            if (started == null && program.procedure() != null) {
                out = ScriptEngine.get().action("play."+program.name(),program.procedure()::get);
                guard.check();
            } else if (started == null) {
                String text = ScriptEngine.get().evalMcpSync(code,target);
                guard.check();
                out = checkedResult(text);
            } else {
                var run = program.procedure() == null
                        ? ScriptEngine.get().startCheckedMcpScript(code,LibraryRuntime::checkedResult)
                        : ScriptEngine.get().startAction("play."+program.name(),program.procedure()::get);
                var snapshot=new CompletableFuture<JsonObject>();
                if (!delta.equals("off")) latest=new Completed(run.startedAtMs(),snapshot);
                JsonObject ack = new JsonObject();
                ack.addProperty("started",true);
                ack.add("target",JSON.toJsonTree(program.procedure() == null ? target : ScriptTarget.JAVA));
                ack.addProperty("pinnedAbort",true);
                ack.addProperty("startedAtMs",run.startedAtMs());
                ack.addProperty("name",program.name());
                if (b != null) ack.addProperty("version",b.version());
                started.complete(ack);
                try {
                    out = checkedResult(run.result().get());
                } catch (ExecutionException failure) {
                    // The engine has already published the failure to status/watch.
                    return null;
                } finally {
                    // Capture on the supervisor after worker cleanup, including aborted runs.
                    if (!delta.equals("off")) snapshot.complete(OperationDelta.between(
                            before,OperationDelta.capture(),delta.equals("full")));
                }
            }
            if (started==null && !delta.equals("off"))
                out.add("delta",OperationDelta.between(before,OperationDelta.capture(),delta.equals("full")));
            ok = out.get("ok").getAsBoolean();
            return out;
        } finally {
            if (b != null && (started == null || started.isDone())) try {
                lib.record(b,ok,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start));
            } catch (IOException | RuntimeException e) {
                NeuroBridgeMod.LOGGER.warn("Could not save library statistics",e);
            }
        }
    }
}
