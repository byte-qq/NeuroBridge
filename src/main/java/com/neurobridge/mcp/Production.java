package com.neurobridge.mcp;

import com.google.gson.*;
import com.neurobridge.api.*;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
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
                String block=block(o);
                if (!BuiltInRegistries.BLOCK.containsKey(new ResourceLocation(block)) || block.equals("minecraft:air"))
                    throw new IllegalArgumentException("Unknown mining target");
            }
            if ((op.equals("gather") || op.equals("travel")) && !BaritoneBridge.isAnyAvailable())
                throw new ApiFailure("baritone_unavailable","Navigation requires Baritone");
        }
    }

    static String block(JsonObject o) {
        String item=Flow.normalize(id(o,"item"));
        return o.has("block")?new ResourceLocation(id(o,"block")).toString():ORES.getOrDefault(item,item);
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

    private void close() throws Exception {
        flow.action("flow.close",GuiApi::closeScreen);
    }

    void run(String op) throws Exception {
        if (journal.completed()>0 && guard.read(() -> Minecraft.getInstance().screen instanceof
                net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>)) {
            var previous=journal.planSteps().get(journal.completed()-1).getAsJsonObject();
            if (Set.of("visit","craft","collect").contains(id(previous,"op"))) close();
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
                    if (guard.reason.get()==null && guard.read(() -> guard.player.containerMenu==stationMenu && stationMenu!=guard.player.inventoryMenu && stationMenu.getCarried().isEmpty())) close();
                }
            }
            default -> throw new IllegalArgumentException("Unknown production operation");
        }
    }

    private BlockPos pickup(String item,int needed) {
        return guard.read(() -> {
            var drops=guard.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
                    guard.player.getBoundingBox().inflate(9),e -> e.isAlive() && key(e.getItem()).equals(item));
            if (drops.stream().mapToInt(e -> e.getItem().getCount()).sum()<needed) return null;
            return drops.stream().min(Comparator.comparingDouble(e->guard.player.distanceToSqr(e)))
                    .map(e->e.blockPosition()).orElse(null);
        });
    }

    private BlockPos localOre(String ore,int minY) {
        return guard.read(() -> {
            var p=guard.player.blockPosition();
            var block=BuiltInRegistries.BLOCK.get(ResourceLocation.tryParse(ore));
            return BlockPos.betweenClosedStream(p.offset(-6,0,-6),p.offset(6,0,6))
                    .filter(c -> c.getY()>=minY && guard.level.hasChunkAt(c)
                            && guard.level.getBlockState(c).is(block)
                            && guard.level.getBlockState(c.above()).isAir()
                            && guard.level.getBlockState(c.below()).isFaceSturdy(guard.level,c.below(),net.minecraft.core.Direction.UP))
                    .map(BlockPos::immutable).min(Comparator.comparingDouble(p::distSqr)).orElse(null);
        });
    }

    private void gather() throws Exception {
        String item=Flow.normalize(id(step,"item"));
        int before=count(item);
        if (!state.has("target")) {
            state.addProperty("target",step.has("gain")?before+step.get("gain").getAsInt():step.get("until").getAsInt());
            state.addProperty("before",before);
            save();
        }
        int target=state.get("target").getAsInt();
        details.addProperty("item",item);
        details.addProperty("itemTarget",target);
        progress(before,target);
        require(before>=target || room(item)>0,"inventory_full");
        int seconds=step.has("seconds")?step.get("seconds").getAsInt():120;
        if (before<target) try (var protection=BaritoneBridge.protectTravel()) {
            flow.action("flow.gather",() -> {
                require(!GuiApi.isOpen() && BaritoneBridge.idleForFlow() &&
                        "[]".equals(BaritoneBridge.setting(new Object[]{"allowBreakAnyway"})),"unsafe_mine");
                int startY=guard.read(guard.player::getBlockY);
                boolean thin=guard.read(() -> {
                    var p=guard.player.blockPosition();
                    for (int i=2;i<=5;i++) if (!guard.level.getBlockState(p.below(i)).isAir()) return false;
                    return true;
                });
                int bottom=guard.read(guard.level::getMinBuildHeight);
                int minY=step.has("minY")?step.get("minY").getAsInt():thin?startY:bottom;
                require(minY<=startY && minY>=bottom,"below_mining_limit");
                // Baritone 1.10.5 MineProcess.prune adds the dimension's minY to this setting.
                if (step.has("minY") || thin) {
                    int configured=Integer.parseInt(BaritoneBridge.setting(new Object[]{"minYLevelWhileMining"}).toString());
                    require(Boolean.TRUE.equals(BaritoneBridge.setting(new Object[]{"minYLevelWhileMining",Math.max(configured,minY-bottom)})) &&
                            Boolean.TRUE.equals(BaritoneBridge.setting(new Object[]{"allowDownward",false})),"settings_changed");
                }
                // The raw scanner truncates before MineProcess filters by height.
                if (!thin && minY>bottom) {
                    int cap=Integer.parseInt(BaritoneBridge.setting(new Object[]{"mineMaxOreLocationsCount"}).toString());
                    if (cap<256) require(Boolean.TRUE.equals(BaritoneBridge.setting(
                            new Object[]{"mineMaxOreLocationsCount",256})),"settings_changed");
                }
                require(Boolean.TRUE.equals(BaritoneBridge.setting(new Object[]{"mineScanDroppedItems",true})),"settings_changed");
                for (String name:List.of("allowBreak","allowPlace","failureTimeoutMS"))
                    require(Boolean.TRUE.equals(BaritoneBridge.setting(new Object[]{name,name.equals("failureTimeoutMS")?"2000":"true"})),"settings_changed");
                int checkpoint=count(item), retries=0, idleTicks=0;
                long deadline=System.nanoTime()+seconds*1_000_000_000L;
                String ore=block(step);
                if (thin) {
                    var first=localOre(ore,minY);
                    require(first!=null && BaritoneBridge.mineCell(first,ore,seconds),"no_supported_ore");
                } else require(BaritoneBridge.mine(new Object[]{ore,target,seconds}),"mine_rejected");
                try {
                    while (System.nanoTime()<deadline) {
                        ScriptEngine.waitTicks(4);
                        require(guard.read(guard.player::getBlockY)>=minY,"below_mining_limit");
                        int left=target-count(item);
                        if (left<=0) break;
                        require(room(item)>0,"inventory_full");
                        if (pickup(item,left)!=null) break;
                        if (!BaritoneBridge.idleForFlow()) idleTicks=0;
                        else {
                            idleTicks+=4;
                            int now=count(item);
                            // The path can finish several ticks before the server allows pickup.
                            if (now<=checkpoint && idleTicks<24) continue;
                            if (retries>=32 || now<=checkpoint) break;
                            var nearby=localOre(ore,minY);
                            if (nearby==null) break;
                            checkpoint=now;
                            retries++;
                            idleTicks=0;
                            require(BaritoneBridge.mineCell(nearby,ore,seconds),"mine_rejected");
                            ScriptEngine.waitTicks(4);
                        }
                        require(!GuiApi.isOpen(),"screen_open");
                    }
                } finally {
                    if (!BaritoneBridge.idleForFlow()) BaritoneBridge.cancelOwned(new Object[0]);
                }
                details.addProperty("localTargets",retries+(thin?1:0));
                ScriptEngine.waitTicks(4);
                require(System.nanoTime()<deadline || count(item)>=target,"mine_timeout");
                for (String name:List.of("allowBreak","allowPlace"))
                    require(Boolean.TRUE.equals(BaritoneBridge.setting(new Object[]{name,false})),"settings_changed");
                for (int i=0;i<16 && count(item)<target;i++) {
                    require(System.nanoTime()<deadline,"mine_timeout");
                    var pos=pickup(item,target-count(item));
                    if (pos==null) break;
                    var point=new CollectCheckpoint.Point(pos.getX(),pos.getY(),pos.getZ());
                    var walk=RouteProcedure.dry(point,0,6).run();
                    ScriptEngine.waitTicks(4);
                    if (!walk.get("ok").getAsBoolean()) {
                        details.add("pickup",walk);
                        break;
                    }
                }
                var result=new JsonObject();
                result.addProperty("ok",true);
                return result;
            });
        } catch (Exception failure) {
            if (guard.reason.get()==null) progress(count(item),target);
            for (Throwable cause=failure;cause!=null;cause=cause.getCause()) {
                for (String code:List.of("tool_exhausted","mine_timeout","mine_guard_failed"))
                    if (code.equals(cause.getMessage()) || ("Script aborted: "+code).equals(cause.getMessage()))
                        throw new ApiFailure(code,"Mining stopped");
            }
            throw failure;
        }
        int after=count(item);
        progress(after,target);
        require(after>=target,"gather_incomplete");
        require(BaritoneBridge.idleForFlow(),"navigation_busy");
    }

    private void progress(int now,int target) {
        details.addProperty("gained",now-state.get("before").getAsInt());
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
