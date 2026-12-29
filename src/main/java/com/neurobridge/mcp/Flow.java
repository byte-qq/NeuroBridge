package com.neurobridge.mcp;

import com.google.gson.*;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.api.PlayerApi;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.InventoryApi;
import com.neurobridge.api.WorldApi;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;

import java.nio.file.Path;
import java.util.*;

import static com.neurobridge.mcp.CollectCheckpoint.Point;
import static com.neurobridge.mcp.FlowPlan.*;

final class Flow {
    // A persisted visit never grants permission to close a subsequently opened screen.
    private Runnable releaseStation;

    void closeStation() {
        if (releaseStation != null) {
            releaseStation.run();
            releaseStation = null;
        }
        // Barrier after the queued release, before the next step can use the screen.
        if (guard.read(() -> Minecraft.getInstance().screen != null))
            throw new ApiFailure("cleanup_required", "Check the current screen, cursor and crafting grid");
    }

    private static final Gson JSON = new Gson();
    private final FlowGuard guard;
    private final Path file;
    private FlowJournal journal;
    private final JsonObject details = new JsonObject();

    private Flow(FlowGuard guard, Path file, FlowJournal journal) {
        this.guard = guard;
        this.file = file;
        this.journal = journal;
    }

    static String normalize(String item) {
        var id = ResourceLocation.tryParse(item);
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id) || BuiltInRegistries.ITEM.get(id) == Items.AIR)
            throw new IllegalArgumentException("Unknown item: " + item);
        return id.toString();
    }

    static JsonObject call(JsonObject args) throws Exception {
        String mode = LocalWorldMemory.field(args, "action", 16, true);
        String delta=args.has("delta")?LocalWorldMemory.field(args,"delta",10,true):"off";
        if (!Set.of("off","brief","full").contains(delta)) throw new IllegalArgumentException("Expected off, brief or full");
        int seconds = args.has("timeout") ? number(args.get("timeout"), 1, 300) : 60;
        if (mode.equals("plan")) {
            if (!args.has("steps") || !args.get("steps").isJsonArray())
                throw new IllegalArgumentException("Expected steps array");
            var world = LocalWorldMemory.current();
            var places = new ScriptPlaces(world);
            var steps = args.getAsJsonArray("steps").deepCopy();
            for (var entry:steps) {
                var step = entry.getAsJsonObject();
                if (step.has("station")) step.add("station",places.resolve(step.get("station")));
            }
            var guard = new FlowGuard(null,seconds);
            return SupplyPlan.preview(steps,guard,new Flow(guard,null,null),world);
        }
        if (mode.equals("wait") || mode.equals("verify")) {
            if (!args.has("goal") || !args.get("goal").isJsonObject()) throw new IllegalArgumentException("Expected goal");
            var goal = args.getAsJsonObject("goal").deepCopy();
            goal.addProperty("op", mode);
            var steps = new JsonArray();
            steps.add(goal);
            var step = parse(steps, Flow::normalize).get(0);
            var guard = new FlowGuard(null, seconds);
            var flow = new Flow(guard, null, null);
            try {
                flow.verify(step);
                return flow.reply("completed", null);
            } catch (ApiFailure e) {
                return flow.reply("blocked", e.reason());
            }
        }
        if (!Set.of("run", "status", "resume", "cancel", "reconcile", "retryScript").contains(mode))
            throw new IllegalArgumentException("Unknown flow action");
        UUID id = UUID.fromString(LocalWorldMemory.field(args, "runId", 36, true));
        if (mode.equals("cancel")) {
            JsonObject result = new JsonObject();
            result.addProperty("cancelRequested", FlowGuard.cancel(id));
            return result;
        }
        LocalWorldMemory world = LocalWorldMemory.current();
        var guard = new FlowGuard(id, seconds);
        String dimension = world.dimension().location().toString();
        UUID player = guard.player.getUUID();
        Path file = world.root().resolve("neurobridge-flows").resolve(id + ".json");
        if (mode.equals("status")) {
            var j = FlowJournal.read(file, id, player, dimension);
            if (j == null) throw new ApiFailure("run_not_found", "No flow in this world");
            if (j.atGather() && j.event().equals("pending") && !SmeltProcedure.INPUT.isLocked())
                return new Flow(guard,file,j).reply("needs_check","gather_outcome_unknown");
            if (j.startedTake() && "pending".equals(j.event()) && !SmeltProcedure.INPUT.isLocked())
                return new Flow(guard,file,j).reply("needs_check", "take_recovery_required");
            if (j.uncertainScript() && j.event().equals("pending") && !SmeltProcedure.INPUT.isLocked())
                return new Flow(guard,file,j).reply("needs_check","script_outcome_unknown");
            return new Flow(guard, file, j).summary(delta).reply(j.event(), j.reason());
        }
        if (!SmeltProcedure.INPUT.tryLock()) throw new ApiFailure("procedure_busy", "Input already in use");
        try (guard) {
            guard.register();
            guard.check();
            if (world.server() != LocalWorldMemory.current().server() || guard.level.dimension() != world.dimension())
                throw new ApiFailure("world_changed", "World changed");
            var saved = FlowJournal.read(file, id, player, dimension);
            if (mode.equals("run")) {
                if (!args.has("steps") || !args.get("steps").isJsonArray())
                    throw new IllegalArgumentException("Expected steps array");
                var steps = args.getAsJsonArray("steps");
                if (saved != null) {
                    saved.match(steps);
                    return new Flow(guard, file, saved).summary(delta).reply(saved.event(), saved.reason());
                }
                var places = new ScriptPlaces(world);
                boolean named = false;
                for (var e : steps) if (e.isJsonObject() && e.getAsJsonObject().has("waypoint")) {
                    places.validate(LocalWorldMemory.field(e.getAsJsonObject(),"waypoint",64,true));
                    named = true;
                }
                var resolved = FlowPlan.bind(steps,dimension,named ?
                        new CheckpointStore().list(world.root().resolve("neurobridge-checkpoints.json")) : List.of());
                if (resolved.size()>32) throw new IllegalArgumentException("Expected 1-32 steps");
                for (var entry:resolved) {
                    var step=entry.getAsJsonObject();
                    for (String key:List.of("home","station","position"))
                        if (step.has(key)) step.add(key,places.resolve(step.get(key)));
                }
                LibraryRuntime.bindSteps(resolved,LibraryRuntime.library(),places);
                parse(resolved,Flow::normalize);
                Production.preflight(resolved);
                saved = new FlowJournal(id, player, dimension, steps, 0, null, null, "ready", null).bind(resolved);
                for (var entry : resolved) {
                    if (new JsonPrimitive("gather").equals(entry.getAsJsonObject().get("op")))
                        saved.progress().addProperty(entry.getAsJsonObject().has("count") ? "blockMineVersion" : "itemMineVersion",1);
                }
                saved.target().requireBackend();
                saved.save(file);
            } else if (saved == null) throw new ApiFailure("run_not_found", "No flow in this world");
            if (saved.completed() < saved.planSteps().size()) saved.target().requireBackend();
            var flow = new Flow(guard, file, saved).summary(delta);
            flow.capture=flow.summary;
            if (flow.capture) flow.before=OperationDelta.capture();
            String barrier = saved.gatherBarrier();
            if (barrier != null) return flow.reply("needs_check",barrier);
            if (saved.uncertainScript()) {
                // User code can have arbitrary effects. Neither status nor reconciliation can infer them.
                if (!mode.equals("retryScript")) {
                    String cause = saved.reason()==null ? "script_outcome_unknown" : saved.reason();
                    flow.journal = saved.state("needs_check",cause).save(file);
                    return flow.reply("needs_check",cause);
                }
                return flow.execute(parse(saved.planSteps(), Flow::normalize));
            }
            if (mode.equals("retryScript")) throw new IllegalArgumentException("No uncertain script");
            if (mode.equals("reconcile")) return flow.reconcile();
            if (saved.startedTake() && "pending".equals(saved.event()))
                return flow.reply("needs_check", "take_recovery_required");
            if (saved.event().equals("needs_check")) return flow.reply("needs_check", saved.reason());
            return flow.execute(parse(saved.planSteps(), Flow::normalize));
        } finally {
            SmeltProcedure.INPUT.unlock();
        }
    }

    private OperationDelta before;
    private boolean full,summary,capture;

    private Flow summary(String mode) {
        full=mode.equals("full");
        summary=!mode.equals("off");
        return this;
    }

    private void recordResult(String op) {
        var result=new JsonObject();
        result.addProperty("op",op);
        for (String key:List.of("item","gain","until","itemTarget","block","count","broken","uncertain","sources","mineReason","released","idle","pages",
                "discovered","acceptedPaths","leftoverDrops","pickupStage","pickupReason",
                "delivered","minY","maxRadius","origin","maxDist","gained","pos","dry","output","collected",
                "stored","items","crafted","have","ready","remaining","taken","scanId","takeRunId"))
            if (details.has(key)) result.add(key,details.get(key).deepCopy());
        journal.progress().add("result:"+journal.completed(),result);
    }

    private JsonObject reply(String event, String reason) {
        JsonObject out = details.deepCopy();
        if (out.size()==0 && journal != null && journal.atGather()) {
            var state=journal.progress().getAsJsonObject("step:"+journal.completed());
            if (state!=null && state.has("gather")) out=state.getAsJsonObject("gather").deepCopy();
        }
        out.addProperty("ok", event.equals("completed"));
        out.addProperty("event", event);
        if (reason != null) out.addProperty("reason", reason);
        if (journal != null) {
            out.addProperty("runId", journal.runId().toString());
            out.addProperty("completed", journal.completed());
            out.add("target", JSON.toJsonTree(journal.target()));
            if (journal.atTake()) out.addProperty("takeRunId", journal.takeId().toString());
            if (journal.child() != null) out.addProperty("collectionId", journal.child().toString());
        }
        if (summary) {
            if (capture) {
                var after=OperationDelta.capture();
                var changes=OperationDelta.between(before,after,full);
                out.add("delta",changes);
                // Gather already measured the requested item on the owning client. An unrelated
                // unavailable delta (e.g. landing evidence) must not erase that measurement.
            }
            if (journal.planSteps().size()>1 || !capture) {
                var results=new JsonArray();
                for (int i=0;i<journal.completed();i++) results.add(journal.progress().get("result:"+i));
                out.add("results",results);
            }
            out.addProperty("stepsLeft",journal.planSteps().size()-journal.completed());
            if (journal.completed()<journal.planSteps().size())
                out.add("next",journal.planSteps().get(journal.completed()).getAsJsonObject().get("op"));
        }
        if (journal != null && !event.equals("completed")) {
            if (!out.has("results") && journal.completed() > 0) {
                var results = new JsonArray();
                for (int i = 0; i < journal.completed(); i++) results.add(journal.progress().get("result:" + i));
                out.add("results", results);
            }
            if (event.equals("needs_check") && journal.completed() < journal.planSteps().size()) {
                var uncertain = new JsonObject();
                uncertain.addProperty("step", journal.completed());
                var stepObj = journal.planSteps().get(journal.completed()).getAsJsonObject();
                if (stepObj.has("op")) uncertain.add("op", stepObj.get("op"));
                if (reason != null) uncertain.addProperty("reason", reason);
                if (journal.atGather() && out.has("uncertain")) uncertain.add("break",out.get("uncertain"));
                else if (details.has("uncertain")) uncertain.add("transfer", details.get("uncertain"));
                out.add("uncertain", uncertain);
            }
        }
        return out;
    }

    private JsonObject execute(List<Action> steps) throws Exception {
        try {
            while (journal.completed() < steps.size()) {
                details.entrySet().clear();
                guard.check();
                Action step = steps.get(journal.completed()).at(journal.positions());
                if (!Set.of("wait", "verify").contains(step.op())) {
                    if (ScriptEngine.get().isRunning()) throw new ApiFailure("engine_busy", "Script active");
                    if (BaritoneBridge.isAnyAvailable() && !BaritoneBridge.idleForFlow())
                        throw new ApiFailure("navigation_busy", "Existing navigation");
                }
                // Persist the child first. A crash before parent publication can only leave an unstarted order.
                if (journal.atTake()) {
                    takeOrder(!journal.startedTake());
                    journal = journal.startTake().save(file);
                } else journal = journal.state("pending", null).save(file);
                switch (step.op()) {
                    case "smelt","store","travel","gather" -> {
                        var raw = journal.planSteps().get(journal.completed()).getAsJsonObject();
                        if (raw.has("supply")) supply(raw);
                        new Production(this,guard,journal,file,details).run(step.op());
                    }
                    case "script" -> {
                        var bound = LibraryRuntime.bound(journal.planSteps().get(journal.completed()).getAsJsonObject());
                        var result = LibraryRuntime.execute(bound,guard,journal.target());
                        details.add("result",result);
                        if (!result.get("ok").getAsBoolean()) throw new ApiFailure("script_failed","Check script result");
                    }
                    case "collect" -> collect(step.goal(),step.walk());
                    case "craft" -> craft(step.goal(),step.autoIntermediate());
                    case "take" -> take(false);
                    case "visit" -> visit(step);
                    case "goto", "mine_exit" -> go(step.goal(),step.op().equals("mine_exit"));
                }
                verify(step);
                int next = journal.completed()+1;
                if (releaseStation != null && "craft".equals(step.op())
                        && (next == steps.size() || !"craft".equals(steps.get(next).op()))) closeStation();
                var p = guard.read(guard.player::blockPosition);
                recordResult(step.op());
                journal = journal.next(new Point(p.getX(),p.getY(),p.getZ())).save(file);
            }
            return reply("completed", null);
        } catch (Exception e) {
            var failure = ApiFailure.find(e);
            if (releaseStation != null) releaseStation.run();
            String why = guard.reason.get();
            if (why==null && e instanceof java.util.concurrent.TimeoutException) why="action_timeout";
            if (why == null) why = failure == null ? "execution_error" : failure.reason();
            boolean check = (journal.atGather() && (!details.has("released") || details.has("uncertain")))
                    || journal.uncertainScript() || journal.child() != null
                    || journal.startedTake() && (guard.reason.get() != null || e instanceof java.util.concurrent.TimeoutException)
                    || Set.of("execution_error", "batch_changed", "transfer_conflict", "craft_uncertain",
                              "take_recovery_required", "unknown_scan").contains(why);
            String event = check ? "needs_check" : "blocked";
            journal = journal.state(event, why).save(file);
            if (e.getMessage() != null) details.addProperty("detail", e.getMessage());
            return reply(event, why);
        }
    }

    private record Sample(Map<String,Integer> counts, Point position) {}

    private Sample sample(Goal goal) {
        return guard.read(() -> {
            var inv = guard.player.getInventory();
            Map<String,Integer> counts = new LinkedHashMap<>();
            goal.items().keySet().forEach(id -> counts.put(id, inv.countItem(BuiltInRegistries.ITEM.get(new ResourceLocation(id)))));
            BlockPos p = guard.player.blockPosition();
            return new Sample(counts, new Point(p.getX(), p.getY(), p.getZ()));
        });
    }

    private void verify(Action step) throws InterruptedException {
        if (step.waitPlan() != null) {
            var monitor = new FlowEvents(guard,step.waitPlan());
            while (true) {
                if (guard.read(() -> monitor.sample(details))) return;
                Thread.sleep(200);
            }
        }
        Goal goal = step.goal();
        while (true) {
            var now = sample(goal);
            if (goal.chat() && !guard.cursor.equals(ChatInbox.get().cursorId()))
                throw new ApiFailure("chat", "New chat message");
            var missing = goal.missing(now.counts);
            boolean near = Set.of("goto","mine_exit").contains(step.op()) ? goal.arrived(now.position)
                    && guard.read(() -> com.neurobridge.api.Landing.unsafe(guard.player,goal.allowWater()) == null)
                    : goal.near(now.position);
            boolean idle = !goal.idle() || BaritoneBridge.idleForFlow();
            if (missing.isEmpty() && near && idle) {
                if (!now.counts.isEmpty()) details.add("items", JSON.toJsonTree(now.counts));
                details.remove("missing");
                details.remove("position");
                // Production sampled gather idleness independently of this goal.
                if (!step.op().equals("gather")) details.remove("idle");
                return;
            }
            details.remove("missing");
            details.remove("position");
            details.remove("idle");
            if (!missing.isEmpty()) details.add("missing", JSON.toJsonTree(missing));
            if (!near) details.add("position", JSON.toJsonTree(now.position));
            if (!idle) details.addProperty("idle", false);
            if (!step.op().equals("wait")) throw new ApiFailure("goal_unmet", "Goal not reached");
            Thread.sleep(200);
        }
    }

    void action(String name, java.util.function.Supplier<JsonObject> work) throws Exception {
        guard.check();
        int seconds=(int)Math.max(1,(guard.deadline-System.nanoTime())/1_000_000_000L+2);
        checkAction(ScriptEngine.get().action(name,work,seconds));
    }

    private void checkAction(JsonObject value) {
        if (!value.get("ok").getAsBoolean()) {
            details.add("action", value);
            throw new ApiFailure(value.has("reason") ? value.get("reason").getAsString() : "action_failed", "Step failed");
        }
    }

    static boolean isCraftRecoveryConfirmed(boolean clear, Map<String, Integer> missing, int savedDeficit) {
        return clear && (missing.isEmpty() || missing.values().iterator().next() < savedDeficit);
    }

    static boolean shouldReleaseCraftIntent(JsonObject result, boolean provenNoMutation) {
        if (!provenNoMutation || result == null) return false;
        var ok = result.get("ok");
        var reason = result.get("reason");
        var crafted = result.get("crafted");
        return ok != null && ok.isJsonPrimitive() && ok.getAsJsonPrimitive().isBoolean() && !ok.getAsBoolean()
                && reason != null && reason.isJsonPrimitive() && reason.getAsJsonPrimitive().isString()
                && crafted != null && crafted.isJsonPrimitive() && crafted.getAsJsonPrimitive().isNumber()
                && crafted.getAsLong() == 0
                && !"not_verified".equals(reason.getAsString());
    }

    private void craft(Goal goal, boolean autoIntermediate) throws Exception {
        var missing = goal.missing(sample(goal).counts);
        String key="craft:"+journal.completed();
        if (journal.progress().has(key)) {
            boolean clear=guard.read(() -> {
                var menu=guard.player.containerMenu;
                int cells=menu==guard.player.inventoryMenu?4:
                        menu instanceof net.minecraft.world.inventory.CraftingMenu?9:0;
                if (cells==0 || !menu.getCarried().isEmpty()) return false;
                for (int i=0;i<=cells;i++) if (menu.getSlot(i).hasItem()) return false;
                return true;
            });
            // A smaller deficit and an empty grid confirm a completed batch.
            if (!isCraftRecoveryConfirmed(clear, missing, journal.progress().get(key).getAsInt()))
                throw new ApiFailure("craft_uncertain","Verify the grid, cursor and completed batches");
        }
        for (var item : missing.entrySet()) {
            journal.progress().addProperty(key,item.getValue());
            journal.save(file);
            guard.check();
            int targetCount = goal.items().get(item.getKey());
            var attempted = new java.util.concurrent.atomic.AtomicBoolean();
            var result=ScriptEngine.get().action("flow.craft", () -> autoIntermediate
                    ? InventoryApi.ensureCraftForFlow(item.getKey(), targetCount, attempted)
                    : InventoryApi.craftRecipe(new Object[]{item.getKey(), item.getValue(), false}));
            // Only a proven pre-mutation rejection can release the intent before stock verification.
            if (shouldReleaseCraftIntent(result, autoIntermediate && !attempted.get())) {
                journal.progress().remove(key);
                journal.save(file);
            }
            if (result.has("crafted")) details.add("crafted",result.get("crafted"));
            if (result.has("have")) details.add("have",result.get("have"));
            if (result.has("missing")) details.add("missing",result.get("missing"));
            details.add("remaining",JSON.toJsonTree(goal.missing(sample(goal).counts)));
            checkAction(result);
            details.remove("remaining");
        }
    }

    private record TakeContext(ChestOps.ClientSession session, TakeJournal run) {}

    private TakeContext takeOrder(boolean create) {
        var raw = journal.planSteps().get(journal.completed()).getAsJsonObject();
        var session = ChestOps.ClientSession.capture();
        guard.check();
        if (session.player() != guard.player || session.level() != guard.level)
            throw new ApiFailure("world_changed", "Take session changed");
        String scan = LocalWorldMemory.field(raw, "scanId", 32, true);
        return new TakeContext(session, ChestTake.order(session, scan, ChestTake.parseRequestedItems(raw),
                journal.takeId(), create));
    }

    private TakeJournal take(boolean reconcile) throws Exception {
        var context = takeOrder(false);
        var raw = journal.planSteps().get(journal.completed()).getAsJsonObject();
        String scanId = context.run().order().scanId();
        int timeout = raw.has("timeout") ? number(raw.get("timeout"), 1, 280) : 90;
        if (!reconcile && context.run().pending() != null)
            throw TakeJournal.recovery("Reconcile pending take before resuming");
        JsonObject result = ChestTake.executeForFlow(context.session(), context.run(), timeout, reconcile);
        details.addProperty("takeRunId", journal.takeId().toString());
        details.addProperty("scanId", scanId);
        if (result.has("taken")) details.add("taken", result.get("taken"));
        if (result.has("missing")) details.add("missing", result.get("missing"));
        if (result.has("uncertain")) details.add("uncertain", result.get("uncertain"));
        if (reconcile && context.run().pending() == null) return context.run();
        if (!result.get("ok").getAsBoolean()) {
            String reason = result.has("reason") ? result.get("reason").getAsString() : "take_failed";
            if ("needs_check".equals(reason)) {
                throw new ApiFailure("transfer_conflict", "Check chest transfer before resuming");
            }
            throw new ApiFailure(reason, "Take from scanned chests incomplete");
        }
        return context.run();
    }

    void go(Goal goal) throws Exception { go(goal,false); }

    private void go(Goal goal, boolean excavate) throws Exception {
        if (goal.arrived(sample(goal).position)
                && guard.read(() -> com.neurobridge.api.Landing.unsafe(guard.player,goal.allowWater()) == null)) return;
        var route = RouteProcedure.forGoal(goal);
        try (var protection = BaritoneBridge.protectTravel()) {
            if (excavate) action("flow.mine_exit", route::exit);
            else action("flow.goto", route::run);
        }
    }

    private void closeStorage() throws Exception {
        if (guard.read(() -> Minecraft.getInstance().screen instanceof
                net.minecraft.client.gui.screens.inventory.ContainerScreen))
            closeStation();
    }

    private boolean reachable(Point p) {
        return guard.read(() -> PlayerApi.canReachBlock(new BlockPos(p.x(),p.y(),p.z())));
    }

    void visit(Action step) throws Exception {
        Point p = step.goal().position();
        closeStorage();
        go(step.goal());
        if (guard.read(() -> guard.player.isShiftKeyDown() ||
                com.neurobridge.api.HandSafety.isHazardBucket(guard.player.getMainHandItem())))
            throw new ApiFailure("unsafe_interaction","Release sneak and switch away from buckets");
        String expected = switch (step.block()) {
            case "minecraft:crafting_table" -> "minecraft:crafting";
            case "minecraft:barrel","minecraft:chest" -> "minecraft:generic_9x3";
            default -> step.block();
        };
        action("flow.visit", () -> {
            Object[] coords = {p.x(),p.y(),p.z()};
            if (GuiApi.isOpen() || !step.block().equals(WorldApi.getBlock(coords)))
                throw new ApiFailure("station_changed", "Check the station and open screen");
            var opened = PlayerApi.interactBlock(coords, guard.level, guard.player, guard.input,
                    "minecraft:crafting".equals(expected));
            if (!opened.get("ok").getAsBoolean()) return opened;
            ScriptEngine.waitTicks(2);
            String actual = InventoryApi.containerType();
            if (GuiApi.isOpen() && (expected.equals(actual) ||
                    ("minecraft:chest".equals(step.block()) && "minecraft:generic_9x6".equals(actual)))) {
                releaseStation = ScriptEngine.submitToGameThread(() ->
                        ScriptEngine.retainMenu(guard.player.containerMenu));
                return opened;
            }
            var failure = new JsonObject();
            failure.addProperty("ok",false);
            failure.addProperty("reason","unexpected_menu");
            failure.addProperty("actual",actual);
            return failure;
        });
    }

    private List<Supply> sources(Set<String> ids, boolean walk, Set<Point> excluded) {
        return available(index(ids),walk,excluded);
    }

    static StorageMemory.CompactSearch index(Set<String> ids) {
        JsonObject query = new JsonObject();
        query.add("items", JSON.toJsonTree(ids));
        query.addProperty("compact", true);
        query.addProperty("limit", 5);
        return (StorageMemory.CompactSearch) StorageMemory.find(query);
    }

    List<Supply> available(StorageMemory.CompactSearch index, boolean walk, Set<Point> excluded) {
        return guard.read(() -> {
            List<Supply> found = new ArrayList<>();
            for (var c : index.containers()) {
                if (!c.dimension().equals(guard.level.dimension().location().toString())) continue;
                var p = c.pos();
                BlockPos pos = new BlockPos(p.get(0), p.get(1), p.get(2));
                if (!guard.level.hasChunkAt(pos)) continue;
                var state = guard.level.getBlockState(pos);
                if (state.getBlock() instanceof ChestBlock chest) {
                    if (ChestBlock.getContainer(chest,state,guard.level,pos,false)==null) continue;
                } else if (!(guard.level.getBlockEntity(pos) instanceof BarrelBlockEntity)) continue;
                Point point = new Point(pos.getX(),pos.getY(),pos.getZ());
                if (!excluded.contains(point) && (PlayerApi.canReachBlock(pos) ||
                        (walk && pos.closerThan(guard.player.blockPosition(),65))))
                    found.add(new Supply(point,c.items()));
            }
            return found;
        });
    }

    private JsonObject childArgs() {
        var args = new JsonObject();
        args.addProperty("runId", journal.child().toString());
        args.add("steps", JSON.toJsonTree(journal.picks()));
        args.addProperty("maxTransfers", 1);
        return args;
    }

    private JsonObject reconcile() throws Exception {
        if (journal.startedTake()) {
            try {
                TakeJournal order = take(true);
                guard.check();
                journal = journal.reconciledTake(order).save(file);
                return reply(journal.event(), journal.reason());
            } catch (Exception e) {
                var failure = ApiFailure.find(e);
                String reason = failure == null ? "take_recovery_required" : failure.reason();
                journal = journal.state("needs_check", reason).save(file);
                return reply("needs_check", reason);
            }
        }
        if (journal.child() != null) {
            var args = childArgs();
            CollectProcedure.call("start", args);
            var result = CollectProcedure.call("reconcile", args);
            details.add("collection", JSON.toJsonTree(result));
            String conflict = null;
            if (result.pending() != null) conflict = "transfer_conflict";
            else {
                var goal = parse(journal.planSteps(), Flow::normalize).get(journal.completed()).goal();
                if (journal.progress().has(supplyKey())) goal = savedSupply();
                if (!journal.matchesRemaining(result.remaining(), goal.missing(sample(goal).counts)))
                    conflict = "inventory_changed";
            }
            if (conflict != null) {
                journal = journal.state("needs_check", conflict).save(file);
                return reply(journal.event(), journal.reason());
            }
        }
        if (!journal.event().equals("completed")) journal = journal.state("ready", null).save(file);
        return reply(journal.event(), journal.reason());
    }

    private String supplyKey() { return "supply:"+journal.completed(); }

    private Goal savedSupply() {
        return new Goal(ProductionPlan.counts(journal.progress(),supplyKey(),Flow::normalize),null,0,false,false);
    }

    private void supply(JsonObject raw) throws Exception {
        if (raw.has("phase") && raw.get("phase").getAsString().equals("take")) return;
        String key = raw.has("batch") ? "batch:"+raw.get("batch").getAsString() : "step:"+journal.completed();
        var state = journal.progress().getAsJsonObject(key);
        // After load intent is durable, only Production may reconcile the furnace.
        if (state!=null && state.has("before")) return;
        boolean walk = flag(raw.getAsJsonObject("supply"),"walk");
        if (journal.child()==null) {
            var oven = SupplyPlan.inspect(LocalWorldMemory.current(),raw);
            var target = oven.batch().target(oven.slot(),SupplyPlan.reserve(raw));
            journal.progress().add(supplyKey(),JSON.toJsonTree(target));
            journal.save(file);
        }
        var goal = savedSupply();
        collect(goal,walk);
        if (!goal.missing(sample(goal).counts).isEmpty())
            throw new ApiFailure("inventory_changed","Check inventory after supply");
        journal = journal.releasePlan().save(file);
    }

    private void collect(Goal goal, boolean walk) throws Exception {
        Set<Point> excluded = new LinkedHashSet<>();
        for (;;) {
            Point failed = collectFromPlan(goal,walk,excluded);
            if (failed == null) {
                closeStorage();
                return;
            }
            guard.check();
            if (!excluded.add(failed) || excluded.size() > 4)
                throw new ApiFailure("source_unavailable","Check the stockroom route");
            // Only confirmed, non-pending outcomes may change the persisted source plan.
            journal = journal.releasePlan().save(file);
            details.remove("action");
            details.addProperty("skippedSources",excluded.size());
            closeStorage();
        }
    }

    private Point collectFromPlan(Goal goal, boolean walk, Set<Point> excluded) throws Exception {
        var missing = goal.missing(sample(goal).counts);
        if (journal.child() == null) {
            if (missing.isEmpty()) return null;
            Pick plan = pick(missing, sources(missing.keySet(), walk, excluded));
            if (!plan.missing().isEmpty()) {
                details.add("missing", JSON.toJsonTree(plan.missing()));
                throw new ApiFailure("insufficient_reachable_stock", "Inspect nearby chests first or check reach and remembered counts");
            }
            if (plan.steps().size() > 32) throw new ApiFailure("plan_too_large", "Split the request");
            journal = journal.plan(plan.steps()).save(file);
        }
        var args = childArgs();
        guard.check();
        var result = CollectProcedure.call("start", args);
        for (int i = 0; i < 32 && result.event().equals("ready"); i++) {
            var need = goal.missing(sample(goal).counts);
            if (!journal.matchesRemaining(result.remaining(), need)) throw new ApiFailure("inventory_changed", "Check outstanding transfers");
            int next = 0;
            while (next < result.remaining().size() && result.remaining().get(next)==0) next++;
            if (next == result.remaining().size()) throw new ApiFailure("checkpoint_mismatch","No outstanding transfer");
            Point p = journal.picks().get(next).source();
            if (!reachable(p)) {
                if (!walk) return p;
                closeStorage();
                try {
                    go(new Goal(Map.of(),p,2,false,false));
                } catch (ApiFailure e) {
                    guard.check();
                    if (Set.of("goal_not_reached","baritone_not_started").contains(e.reason())
                            && BaritoneBridge.idleForFlow()) return p;
                    throw e;
                }
                if (!reachable(p)) return p;
            }
            if (guard.read(() -> guard.player.isShiftKeyDown() ||
                    com.neurobridge.api.HandSafety.isHazardBucket(guard.player.getMainHandItem())))
                throw new ApiFailure("unsafe_interaction","Release sneak and switch away from buckets");
            try {
                result = CollectProcedure.call("advance", args);
            } catch (ApiFailure e) {
                if (e.reason().equals("station_unavailable")
                        && CollectProcedure.call("status",args).pending()==null) return p;
                throw e;
            }
            if (result.event().equals("blocked") && result.pending()==null
                    && Set.of("Source has no requested item","out_of_reach","blocked","screen_not_opened")
                        .contains(result.detail())) return p;
        }
        if (!result.event().equals("completed")) {
            details.add("collection", JSON.toJsonTree(result));
            throw new ApiFailure("collection_" + result.event(), "Check saved collection before resuming");
        }
        return null;
    }
}
