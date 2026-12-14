package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.neurobridge.api.ApiFailure;

import java.io.IOException;
import java.nio.file.Path;

final class TaskMemory {
    private static final Gson GSON = new Gson();
    private static final String FILE = "neurobridge-task.json";

    private TaskMemory() {}

    record Task(String goal, String done, String next, String checkpoint) {
        static Task fromArguments(JsonObject args) {
            return new Task(LocalWorldMemory.field(args, "goal", 160, true),
                    LocalWorldMemory.field(args, "done", 320, false),
                    LocalWorldMemory.field(args, "next", 320, true),
                    LocalWorldMemory.field(args, "checkpoint", 64, false));
        }

        void validate() {
            LocalWorldMemory.text(goal, "goal", 160, true);
            LocalWorldMemory.text(done, "done", 320, false);
            LocalWorldMemory.text(next, "next", 320, true);
            LocalWorldMemory.text(checkpoint, "checkpoint", 64, false);
        }
    }

    record Result(boolean ok, boolean active, Task task) {}

    record Bundle(Task task, java.util.List<CheckpointStore.Checkpoint> points) {}

    static Path bundleFile(Path file) {
        return file.resolveSibling("neurobridge-mission.json");
    }

    static Bundle bundle(Path file) throws IOException {
        String json = WorldMemoryFiles.read(bundleFile(file));
        if (json == null) return null;
        try {
            Bundle data = GSON.fromJson(json,Bundle.class);
            if (data == null || data.points()==null) throw new IllegalArgumentException("Invalid mission");
            if (data.task()!=null) data.task().validate();
            var names = new java.util.HashSet<String>();
            for (var point : data.points()) {
                if (point==null || !names.add(point.name())) throw new IllegalArgumentException("Invalid mission points");
                point.validate();
            }
            return data;
        } catch (JsonParseException | IllegalArgumentException e) {
            throw new IOException("Invalid mission",e);
        }
    }

    static synchronized void saveTogether(Path root, Task task, CheckpointStore.Checkpoint point) throws IOException {
        task.validate();
        point.validate();
        if (!point.name().equals(task.checkpoint())) throw new IllegalArgumentException("Mismatched checkpoint");
        Path file = root.resolve("neurobridge-checkpoints.json");
        var points = new java.util.ArrayList<>(new CheckpointStore().list(file));
        points.removeIf(p -> p.name().equals(point.name()));
        points.add(0,point);
        WorldMemoryFiles.write(bundleFile(file),GSON.toJson(new Bundle(task,points)));
    }

    static Result get() {
        return access(LocalWorldMemory.current().root().resolve(FILE), null, false);
    }

    static Result save(JsonObject args) {
        Task task = Task.fromArguments(args);
        LocalWorldMemory world = LocalWorldMemory.current();
        try {
            if (args.has("saveHere") && (!args.get("saveHere").isJsonPrimitive() ||
                    !args.getAsJsonPrimitive("saveHere").isBoolean())) throw new IllegalArgumentException("Expected saveHere boolean");
            if (args.has("saveHere") && args.get("saveHere").getAsBoolean()) {
                var p = world.position();
                saveTogether(world.root(),task,new CheckpointStore.Checkpoint(task.checkpoint(),
                        world.dimension().location().toString(),p.getX(),p.getY(),p.getZ(),null));
                return new Result(true,true,task);
            }
            if (task.checkpoint() != null && new CheckpointStore().list(world.root().resolve("neurobridge-checkpoints.json"))
                    .stream().noneMatch(point -> point.name().equals(task.checkpoint()))) {
                throw new ApiFailure("unknown_checkpoint", "No checkpoint named " + task.checkpoint());
            }
        } catch (IOException e) {
            throw LocalWorldMemory.failure("neurobridge-checkpoints.json", e);
        }
        return access(world.root().resolve(FILE), task, true);
    }

    static Result clear() {
        return access(LocalWorldMemory.current().root().resolve(FILE), null, true);
    }

    static synchronized Result access(Path file, Task task, boolean write) {
        try {
            var data = bundle(file);
            if (data != null) {
                if (write) WorldMemoryFiles.write(bundleFile(file),GSON.toJson(new Bundle(task,data.points())));
                Task result = write ? task : data.task();
                return new Result(true,result != null,result);
            }
            if (write) {
                WorldMemoryFiles.write(file, GSON.toJson(task));
                return new Result(true, task != null, task);
            }
            String json = WorldMemoryFiles.read(file);
            Task stored = json == null || json.strip().equals("null") ? null : GSON.fromJson(json, Task.class);
            if (stored == null && json != null && !json.strip().equals("null")) {
                throw new IllegalArgumentException("Expected a task");
            }
            if (stored != null) stored.validate();
            return new Result(true, stored != null, stored);
        } catch (IOException e) {
            throw LocalWorldMemory.failure(FILE, e);
        } catch (JsonParseException | IllegalArgumentException e) {
            throw LocalWorldMemory.failure(FILE, new IOException("Invalid task file", e));
        }
    }
}
