package com.neurobridge.mcp;

import com.google.gson.*;
import com.neurobridge.api.*;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.ItemMine;
import com.neurobridge.config.NeuroConfig;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.inventory.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeType;
import java.nio.file.Path;
import java.util.*;
import static com.neurobridge.mcp.ProductionPlan.*;
import static com.neurobridge.mcp.FlowPlan.*;


/** One durable intent per irreversible operation. Recovery observes both sides before advancing. */
final class Production {
    private final Flow flow;
    private final FlowGuard guard;
    private final FlowJournal journal;
    private final Path file;
    private final JsonObject details;
    private final JsonObject step;
    private final JsonObject state;
    private final String key;

    Production(Flow flow,FlowGuard guard,FlowJournal journal,Path file,JsonObject details) {
        this.flow=flow;
        this.guard=guard;
        this.journal=journal;
        this.file=file;
        this.details=details;
        step=journal.planSteps().get(journal.completed()).getAsJsonObject();
        key=step.has("batch")?"batch:"+id(step,"batch"):"step:"+journal.completed();
        if (!journal.progress().has(key)) journal.progress().add(key,new JsonObject());
        state=journal.progress().getAsJsonObject(key);
    }

    static void preflight(JsonArray steps) {
        for (var entry:steps) {
            var o=entry.getAsJsonObject();
            String op=id(o,"op");
            if (op.equals("gather")) {
                for (String id : sources(o)) {
                    var key = new ResourceLocation(id);
                    if (!BuiltInRegistries.BLOCK.containsKey(key) || BuiltInRegistries.BLOCK.get(key).defaultBlockState().isAir())
                        throw new IllegalArgumentException("Unknown mining target: "+id);
                }
            }
            if (op.equals("travel") && !BaritoneBridge.isAnyAvailable())
                throw new ApiFailure("baritone_unavailable","Navigation requires Baritone");
        }
    }

    private void save() throws Exception { journal.save(file); }
    private static void require(boolean ok,String reason) {
        if (!ok) throw new ApiFailure(reason,"Check production step");
    }

    private int count(String item) {
        return guard.read(() -> guard.player.getInventory().countItem(BuiltInRegistries.ITEM.get(new ResourceLocation(item))));
    }
    private int room(String item) {
        return guard.read(() -> {
            var sample=new ItemStack(BuiltInRegistries.ITEM.get(new ResourceLocation(item)));
            int space=0;
            for (var slot:guard.player.getInventory().items) {
                if (slot.isEmpty()) space+=sample.getMaxStackSize();
                else if (ItemStack.isSameItemSameTags(slot,sample)) space+=slot.getMaxStackSize()-slot.getCount();
            }
            return space;
        });
    }

    private AbstractContainerMenu stationMenu;

    private void checkMenu() {
        require(guard.player.containerMenu==stationMenu && Minecraft.getInstance().screen instanceof
                net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?> screen &&
                screen.getMenu()==stationMenu,"station_closed");
        require(stationMenu.getCarried().isEmpty(),"cursor_occupied");
    }

    void run(String op) throws Exception {
        if (journal.completed()>0 && guard.read(() -> Minecraft.getInstance().screen instanceof
                net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>)) {
            var previous=journal.planSteps().get(journal.completed()-1).getAsJsonObject();
            if (Set.of("visit","collect").contains(id(previous,"op"))) flow.closeStation();
        }
        switch (op) {
            case "gather" -> gather();
            case "travel" -> {
                var trip=TravelProcedure.parse(args(step));
                try (var protection=BaritoneBridge.protectTravel()) {
                    flow.action("flow.travel",trip::run);
                    var landing=guard.read(guard.player::blockPosition);
                    details.add("pos",new Gson().toJsonTree(new int[]{landing.getX(),landing.getY(),landing.getZ()}));
                    details.addProperty("dry",guard.read(() -> Landing.unsafe(guard.player,false)==null));
                }
            }
            case "store","smelt" -> {
                var p=RouteProcedure.point(step.get("station"));
                details.addProperty("remaining",op.equals("store")?counts(step,"items",Flow::normalize).values().stream().mapToInt(Integer::intValue).sum():step.get("count").getAsInt());
                var goal=new Goal(Map.of(),p,2,false,false);
                flow.go(goal);
                String block=guard.read(() -> BuiltInRegistries.BLOCK.getKey(guard.level.getBlockState(
                        new BlockPos(p.x(),p.y(),p.z())).getBlock()).toString());
                require((op.equals("store")?Set.of("minecraft:chest","minecraft:barrel"):
                        Set.of("minecraft:furnace","minecraft:blast_furnace","minecraft:smoker")).contains(block),"station_changed");
                flow.visit(new Action("visit",goal,null,false,false,block,-1));
                stationMenu=guard.read(() -> guard.player.containerMenu);
                try {
                    if (op.equals("store")) store();
                    else smelt();
                } finally {
                    if (guard.reason.get() == null) flow.closeStation();
                }
            }
            default -> throw new IllegalArgumentException("Unknown production operation");
        }
    }

    /** Optional monotonic deadline for peers that can finish surplus collection early. */
    private record OrderStop(java.util.function.Supplier<String> reason, long deadline)
            implements java.util.function.Supplier<String>, java.util.function.LongSupplier {
        @Override public String get() { return reason.get(); }
        @Override public long getAsLong() { return deadline; }
    }

    private void gather() throws Exception {
        boolean countMode = step.has("count");
        String item = countMode ? null : gatherId(step,"item");
        var ids = sources(step);
        var blocks = ids.stream().map(id -> BuiltInRegistries.BLOCK.get(new ResourceLocation(id))).toList();
        var output = countMode ? null : BuiltInRegistries.ITEM.get(new ResourceLocation(item));
        int before = countMode ? 0 : count(item);
        int target = countMode ? step.get("count").getAsInt() : itemTarget(step,before);
        int seconds = step.has("seconds") ? step.get("seconds").getAsInt() : 120;
        long deadline = Math.min(guard.deadline, System.nanoTime()+seconds*1_000_000_000L);
        var request = new GatherPreScan.Request(ids,null,item,
                step.has("maxRadius") ? step.get("maxRadius").getAsInt() : GatherBounds.DEFAULT_MAX_RADIUS,
                step.has("minY") ? step.get("minY").getAsInt() : null,null,64,false);
        var bounds = guard.read(() -> {
            var p = guard.player.blockPosition();
            return GatherPreScan.resolveBounds(request,p.getX(),p.getY(),p.getZ(),
                    guard.level.getMinBuildHeight(),guard.level.getMaxBuildHeight());
        });
        state.addProperty("before",before);
        state.addProperty("target",target);
        if (step.has("block")) details.addProperty("block",ids.get(0));
        if (countMode) details.addProperty("count",target);
        else {
            details.addProperty("item",item);
            details.addProperty("itemTarget",target);
            String quantity = step.has("gain") ? "gain" : "until";
            details.add(quantity,step.get(quantity));
        }
        details.add("sources",new Gson().toJsonTree(ids));
        details.add("origin",new Gson().toJsonTree(new int[]{bounds.originX(),bounds.originY(),bounds.originZ()}));
        details.addProperty("maxRadius",bounds.maxRadius());
        details.addProperty("minY",bounds.minY());
        if (!countMode) progress(before,before,target);
        var intent = details.deepCopy();
        intent.remove("gained");
        intent.remove("remaining");
        state.add("gather",intent);
        save();
        if (before >= target) {
            details.addProperty("mineReason","already_satisfied");
            return;
        }
        if (!countMode) require(room(item)>0,"inventory_full");
        require(NeuroConfig.get().allowBreak,"mining_disabled");
        var source = new GatherPages<BlockState>(bounds,s -> blocks.contains(s.getBlock()));
        var owned = new java.util.concurrent.atomic.AtomicReference<ItemMine>();
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            var order = guard.read(() -> {
                var handle = ItemMine.start(blocks,output,target,source,new OrderStop(() -> {
                    String why = guard.reason.get();
                    if (why != null) return why;
                    if (closed.get()) return "cancelled";
                    if (!NeuroConfig.get().allowBreak) return "mining_disabled";
                    if (!NeuroConfig.get().allowPlace && !"false".equals(BaritoneBridge.setting(new Object[]{"allowPlace"})))
                        return "placement_disabled";
                    String changed = FlowGuard.sessionProblem(guard.level,guard.player,guard.input);
                    if (changed != null) return changed;
                    return System.nanoTime() >= deadline ? "mine_timeout" : null;
                },deadline),countMode);
                owned.set(handle);
                if (closed.get()) handle.cancel().run();
                return handle;
            });
            while ("running".equals(guard.read(order::reason))) {
                if (System.nanoTime() >= deadline) throw new ApiFailure("mine_timeout","Gather deadline");
                Thread.sleep(50);
            }
        } finally {
            closed.set(true);
            ScriptEngine.submitToGameThread(() -> {
                var handle = owned.get();
                if (handle != null) {
                    handle.cancel().run();
                    details.addProperty("mineReason",handle.reason());
                    var observations = handle.observations();
                    for (String key : List.of("acceptedPaths","leftoverDrops","pickupStage","pickupReason")) {
                        Object value = observations.get(key);
                        if (value instanceof Number number) details.addProperty(key,number);
                        if (value instanceof String text) details.addProperty(key,text);
                    }
                    details.addProperty("released",!"running".equals(handle.reason()));
                }
                if (handle != null) details.addProperty("idle",BaritoneBridge.idleForFlow());
                details.addProperty("pages",source.pages());
                details.addProperty("discovered",source.discovered());
                details.addProperty("delivered",source.delivered());
                var mc = Minecraft.getInstance();
                if (countMode) {
                    if (handle != null) {
                        int broken = handle.broken();
                        details.addProperty("broken",broken);
                        details.addProperty("remaining",target-broken);
                        if (handle.reason().equals("break_unconfirmed")) details.addProperty("uncertain",true);
                    }
                } else if (guard.player == mc.player && guard.level == mc.level)
                    progress(guard.player.getInventory().countItem(output),before,target);
                else {
                    details.remove("gained");
                    details.remove("remaining");
                }
            });
            state.add("gather",details.deepCopy());
        }
        String reason = details.get("mineReason").getAsString();
        require(reason.equals("satisfied"),reason);
        require(details.has("remaining") && details.get("remaining").getAsInt()==0,countMode ? "break_unconfirmed" : "inventory_changed");
        while (!BaritoneBridge.idleForFlow()) {
            guard.check();
            require(System.nanoTime()<deadline,"navigation_busy");
            Thread.sleep(50);
        }
        details.addProperty("idle",true);
    }

    private void progress(int now,int before,int target) {
        details.addProperty("gained",now-before);
        details.addProperty("remaining",Math.max(0,target-now));
    }

    private int stored(String item) {
        return guard.read(() -> {
            checkMenu();
            require(guard.player.containerMenu instanceof ChestMenu,"station_changed");
            return ((ChestMenu)guard.player.containerMenu).getContainer().countItem(BuiltInRegistries.ITEM.get(new ResourceLocation(item)));
        });
    }

    static int transferred(int from,int to,int nowFrom,int nowTo,int limit) {
        int n=from-nowFrom;
        return n>=0 && n<=limit && n==nowTo-to?n:-1;
    }

    private void store() throws Exception {
        var keep=step.has("keep")?counts(step,"keep",Flow::normalize):Map.<String,Integer>of();
        var requested=counts(step,"items",Flow::normalize);
        var outstanding=new JsonObject();
        requested.forEach(outstanding::addProperty);
        details.add("outstanding",outstanding);
        var moved=new JsonObject();
        details.add("stored",moved);
        var stock=new JsonObject();
        details.add("stock",stock);
        for (var e:requested.entrySet()) {
            String item=e.getKey();
            details.addProperty("item",item);
            details.addProperty("remaining",e.getValue());
            if (!state.has(item)) {
                require(count(item)-keep.getOrDefault(item,0)>=e.getValue(),"insufficient_stock");
                var intent=new JsonObject();
                intent.addProperty("from",count(item));
                intent.addProperty("to",stored(item));
                state.add(item,intent);
                save();
            }
            var intent=state.getAsJsonObject(item);
            int from=intent.get("from").getAsInt(),to=intent.get("to").getAsInt();
            int done=transferred(from,to,count(item),stored(item),e.getValue());
            stock.addProperty(item,count(item));
            if (done<0) { details.remove("remaining"); outstanding.add(item,JsonNull.INSTANCE); }
            require(done>=0,"transfer_conflict");
            moved.addProperty(item,done);
            int left=e.getValue()-done;
            details.addProperty("remaining",left);
            if (left==0) {
                outstanding.remove(item);
                continue;
            }
            outstanding.addProperty(item,left);
            require(count(item)-keep.getOrDefault(item,0)>=left,"insufficient_stock");
            guard.check();
            var result=ScriptEngine.get().action("flow.store",() -> InventoryApi.depositItem(new Object[]{item,left}));
            int total=transferred(from,to,count(item),stored(item),e.getValue());
            stock.addProperty(item,count(item));
            if (total<done) { details.remove("remaining"); outstanding.add(item,JsonNull.INSTANCE); }
            require(total>=done,"transfer_conflict");
            moved.addProperty(item,total);
            details.addProperty("remaining",e.getValue()-total);
            outstanding.remove(item);
            if (total!=e.getValue()) {
                outstanding.addProperty(item,e.getValue()-total);
                details.add("action",result);
                throw new ApiFailure("store_incomplete","Check free slots");
            }
        }
        details.remove("outstanding");
    }

    private record Furnace(String input,int left,String output,int ready,boolean lit) {}
    private static String key(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }
    private Furnace furnace() {
        return guard.read(() -> {
            checkMenu();
            require(guard.player.containerMenu instanceof AbstractFurnaceMenu,"station_changed");
            var menu=(AbstractFurnaceMenu)guard.player.containerMenu;
            var input=menu.getSlot(0).getItem();
            var output=menu.getSlot(2).getItem();
            return new Furnace(key(input),input.getCount(),key(output),output.getCount(),menu.isLit());
        });
    }

    private String recipe(String input,int n) {
        return guard.read(() -> {
            checkMenu();
            var menu=(AbstractFurnaceMenu)guard.player.containerMenu;
            var type=switch (menu.getRecipeBookType()) {
                case BLAST_FURNACE -> RecipeType.BLASTING;
                case SMOKER -> RecipeType.SMOKING;
                default -> RecipeType.SMELTING;
            };
            var stack=new ItemStack(BuiltInRegistries.ITEM.get(new ResourceLocation(input)));
            var recipe=guard.level.getRecipeManager().getRecipeFor(type,new SimpleContainer(stack),guard.level)
                    .orElseThrow(() -> new ApiFailure("no_recipe","Check furnace type"));
            var output=recipe.getResultItem(guard.level.registryAccess());
            require(output.getCount()==1 && output.getMaxStackSize()>=n,"unsupported_batch");
            return key(output);
        });
    }

    private void smelt() throws Exception {
        String input=Flow.normalize(id(step,"input")),fuel=Flow.normalize(id(step,"fuel"));
        int n=step.get("count").getAsInt();
        details.addProperty("remaining",n);
        String phase=step.has("phase")?id(step,"phase"):"all";
        String output=recipe(input,n);
        var f=furnace();
        if (!state.has("before")) {
            require(!phase.equals("take"),"unknown_batch");
            require(f.left==0 && f.ready==0,"furnace_occupied");
            require(count(input)>=n,"missing_input");
            require(room(output)>=n,"inventory_full");
            state.addProperty("before",count(input));
            state.addProperty("output",output);
            save();
            guard.check();
            var keep = step.has("supply") ? SupplyPlan.reserve(step) : null;
            var loaded=ScriptEngine.get().action("flow.load",() -> InventoryApi.furnaceLoad(new Object[]{input,n,fuel},keep));
            f=furnace();
            if (!loaded.get("ok").getAsBoolean() && f.left+f.ready==0 && count(input)==state.get("before").getAsInt()) {
                state.remove("before");
                save();
                details.add("action",loaded);
                throw new ApiFailure("load_failed","Check fuel and inventory");
            }
        }
        require(output.equals(state.get("output").getAsString()),"recipe_changed");
        if (!state.has("loaded")) {
            require(state.get("before").getAsInt()-count(input)==n && f.left+f.ready==n,"transfer_conflict");
            state.addProperty("loaded",true);
            save();
        }
        if (!state.has("take")) {
            int cold=0;
            while (true) {
                require((f.left==0 || input.equals(f.input)) && (f.ready==0 || output.equals(f.output))
                        && f.left+f.ready==n,"batch_changed");
                details.addProperty("remaining",f.left);
                details.addProperty("ready",f.ready);
                if (phase.equals("load")) return;
                if (f.ready==n) break;
                cold=f.lit?0:cold+1;
                require(cold<12,"fuel_exhausted");
                Thread.sleep(250);
                f=furnace();
            }
            require(room(output)>=n,"inventory_full");
            state.addProperty("take",count(output));
            save();
        }
        int before=state.get("take").getAsInt();
        require(f.left==0 && (f.ready==0 || output.equals(f.output)),"batch_changed");
        if (f.ready==n && count(output)==before) {
            require(room(output)>=n,"inventory_full");
            flow.action("flow.take",() -> InventoryApi.furnaceTake(new Object[0]));
            f=furnace();
        }
        require(f.ready==0 && f.left==0 && count(output)-before==n,"transfer_conflict");
        details.addProperty("remaining",0);
        details.addProperty("collected",n);
        details.addProperty("output",output);
        details.remove("ready");
    }
}
