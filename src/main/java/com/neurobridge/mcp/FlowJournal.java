package com.neurobridge.mcp;

import com.neurobridge.script.ScriptTarget;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.neurobridge.api.ApiFailure;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import static com.neurobridge.mcp.CollectCheckpoint.*;

/** Persist the exact source plan before starting a child. A replay never plans a second withdrawal. */
record FlowJournal(UUID runId, UUID player, String dimension, JsonArray steps, int completed,
                   UUID child, List<Step> picks, String event, String reason,
                   JsonArray resolved, List<Point> positions, ScriptTarget target, JsonObject progress) {
    FlowJournal(UUID runId, UUID player, String dimension, JsonArray steps, int completed,
                UUID child, List<Step> picks, String event, String reason,
                JsonArray resolved, List<Point> positions, ScriptTarget target) {
        this(runId,player,dimension,steps,completed,child,picks,event,reason,resolved,positions,target,new JsonObject());
    }
    FlowJournal {
        if (progress == null) progress = new JsonObject();
        // Old journals predate engine selection.
        if (target == null) target = ScriptTarget.RHINO;
    }

    FlowJournal(UUID runId, UUID player, String dimension, JsonArray steps, int completed,
                UUID child, List<Step> picks, String event, String reason) {
        this(runId,player,dimension,steps,completed,child,picks,event,reason,null,null,ScriptTarget.selected());
    }

    JsonArray planSteps() { return resolved == null ? steps : resolved; }

    FlowJournal bind(JsonArray plan) {
        return new FlowJournal(runId,player,dimension,steps,completed,child,picks,event,reason,plan,List.of(),target,progress);
    }

    boolean matchesRemaining(List<Integer> remaining, java.util.Map<String,Integer> needed) {
        if (remaining.size() != picks.size()) return false;
        var totals = new java.util.HashMap<String,Integer>();
        for (int i = 0; i < picks.size(); i++) {
            int n = remaining.get(i);
            if (n < 0 || n > picks.get(i).count()) return false;
            if (n > 0) totals.merge(picks.get(i).item(), n, Integer::sum);
        }
        return totals.equals(needed);
    }

    boolean atGather() {
        return completed < planSteps().size()
                && new com.google.gson.JsonPrimitive("gather").equals(planSteps().get(completed).getAsJsonObject().get("op"));
    }

    String gatherBarrier() {
        for (int i=completed; i<planSteps().size(); i++) {
            var step = planSteps().get(i).getAsJsonObject();
            if (!new com.google.gson.JsonPrimitive("gather").equals(step.get("op"))) continue;
            if (!new com.google.gson.JsonPrimitive(1).equals(progress.get(step.has("count") ? "blockMineVersion" : "itemMineVersion")) || step.has("executor"))
                return "incompatible_gather";
            if (progress.has("step:"+i) || (i==completed && !event.equals("ready")))
                return "gather_outcome_unknown";
        }
        return null;
    }

    boolean atTake() {
        return completed < planSteps().size()
                && new com.google.gson.JsonPrimitive("take").equals(planSteps().get(completed).getAsJsonObject().get("op"));
    }

    UUID takeId() {
        return UUID.nameUUIDFromBytes((runId + ":take:" + completed)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    boolean startedTake() {
        return atTake() && (progress.has("take:" + completed) || "pending".equals(event)
                || "needs_check".equals(event));
    }

    FlowJournal startTake() {
        var nextProgress = progress.deepCopy();
        nextProgress.addProperty("take:" + completed, takeId().toString());
        return new FlowJournal(runId, player, dimension, steps, completed, child, picks, "pending", null,
                resolved, positions, target, nextProgress);
    }

    FlowJournal reconciledTake(TakeJournal order) {
        if (!startedTake() || order == null || !takeId().equals(order.order().runId())
                || !player.equals(order.order().player()) || !dimension.equals(order.order().dimension())
                || order.pending() != null)
            throw TakeJournal.recovery("Check the original take journal and pending transfer");
        return startTake().state("ready", null);
    }

    boolean uncertainScript() {
        return ("pending".equals(event) || "needs_check".equals(event)) && completed < planSteps().size()
                && new com.google.gson.JsonPrimitive("script").equals(planSteps().get(completed).getAsJsonObject().get("op"));
    }

    FlowJournal releasePlan() {
        return new FlowJournal(runId,player,dimension,steps,completed,null,null,"pending",null,resolved,positions,target,progress);
    }

    private static final Gson JSON = new Gson();

    static FlowJournal read(Path file, UUID id, UUID player, String dimension) throws IOException {
        String data = WorldMemoryFiles.read(file);
        if (data == null) return null;
        FlowJournal saved = JSON.fromJson(data, FlowJournal.class);
        if (saved == null || !id.equals(saved.runId) || !player.equals(saved.player)
                || !dimension.equals(saved.dimension) || saved.steps == null
                || (saved.resolved != null && (saved.resolved.size()!=saved.steps.size() || saved.positions==null
                    || saved.positions.size()!=saved.completed))
                || saved.completed < 0 || saved.completed > saved.steps.size()
                || (saved.child == null) != (saved.picks == null))
            throw new ApiFailure("checkpoint_mismatch", "Check flow owner, dimension and saved state");
        return saved;
    }

    FlowJournal save(Path path) throws IOException {
        WorldMemoryFiles.write(path, JSON.toJson(this));
        return this;
    }

    FlowJournal state(String event, String reason) {
        return new FlowJournal(runId, player, dimension, steps, completed, child, picks, event, reason, resolved, positions,target,progress);
    }

    FlowJournal plan(List<Step> sources) {
        return new FlowJournal(runId, player, dimension, steps, completed, UUID.randomUUID(), sources, "pending", null, resolved, positions,target,progress);
    }

    FlowJournal next(Point position) {
        var history = new java.util.ArrayList<Point>();
        if (positions != null) {
            history.addAll(positions);
            history.add(position);
        }
        return new FlowJournal(runId, player, dimension, steps, completed + 1, null, null,
                completed + 1 == steps.size() ? "completed" : "ready", null, resolved, positions == null ? null : List.copyOf(history),target,progress);
    }

    void match(JsonArray requested) {
        if (!steps.equals(requested)) throw new ApiFailure("request_conflict", "This UUID already has a different plan");
    }
}
