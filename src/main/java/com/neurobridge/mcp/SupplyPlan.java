package com.neurobridge.mcp;

import com.google.gson.*;
import com.neurobridge.api.ApiFailure;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraftforge.common.ForgeHooks;
import java.util.*;

import static com.neurobridge.mcp.ProductionPlan.*;
import static com.neurobridge.mcp.FlowPlan.*;
import static com.neurobridge.mcp.CollectCheckpoint.Point;

final class SupplyPlan {
    private static final Gson JSON = new Gson();
    record Oven(MaterialBudget.Batch batch, int slot) {}

    static Map<String,Integer> reserve(JsonObject step) {
        var spec = step.getAsJsonObject("supply");
        return spec.has("reserve") ? counts(spec,"reserve",Flow::normalize) : Map.of();
    }

    static Oven inspect(LocalWorldMemory world, JsonObject step) {
        var p = RouteProcedure.point(step.get("station"));
        var pos = new BlockPos(p.x(),p.y(),p.z());
        String input = Flow.normalize(id(step,"input")), fuel = Flow.normalize(id(step,"fuel"));
        int n = step.get("count").getAsInt();
        return world.onServer(() -> {
            var level = world.server().getLevel(world.dimension());
            if (level == null || !level.hasChunkAt(pos))
                throw new ApiFailure("unloaded","Approach the furnace and recheck");
            if (!(level.getBlockEntity(pos) instanceof FurnaceBlockEntity oven))
                throw new ApiFailure("station_changed","Supply requires an ordinary furnace");
            if (!oven.getItem(0).isEmpty() || !oven.getItem(2).isEmpty())
                throw new ApiFailure("furnace_occupied","Check input and output before supplying");
            var item = new ItemStack(BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(input)));
            var recipe = level.getRecipeManager().getRecipeFor(RecipeType.SMELTING,new SimpleContainer(item),level)
                    .orElseThrow(() -> new ApiFailure("no_recipe","Unknown smelting result"));
            var result = recipe.getResultItem(level.registryAccess());
            if (result.isEmpty() || result.getCount()!=1 || result.getMaxStackSize()<n || item.getMaxStackSize()<n)
                throw new ApiFailure("unsupported_batch","Expected one output per input in a single stack");
            var slot = oven.getItem(1);
            var stack = new ItemStack(BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(fuel)));
            int burn = ForgeHooks.getBurnTime(stack,RecipeType.SMELTING);
            if (burn<=0 || recipe.getCookingTime()<=0) throw new ApiFailure("invalid_fuel","Check recipe and fuel");
            if (!slot.isEmpty() && !ItemStack.isSameItemSameTags(slot,stack))
                throw new ApiFailure("fuel_changed","Check fuel slot and allowed fuel");
            var batch = new MaterialBudget.Batch(input,n,fuel,recipe.getCookingTime(),burn,
                    BuiltInRegistries.ITEM.getKey(result.getItem()).toString());
            if (batch.needed(0)>stack.getMaxStackSize())
                throw new ApiFailure("unsupported_batch","Split batch to fit fuel slot");
            return new Oven(batch,slot.getCount());
        });
    }

    static JsonObject preview(JsonArray steps, FlowGuard guard, Flow flow, LocalWorldMemory world) {
        var actions = parse(steps,Flow::normalize);
        Production.preflight(steps);
        var ids = new LinkedHashSet<String>();
        var ovens = new HashMap<Integer,Oven>();
        var out = new JsonObject();
        out.addProperty("ok",false);
        for (int i=0;i<steps.size();i++) {
            var step = steps.get(i).getAsJsonObject();
            switch (actions.get(i).op()) {
                case "gather" -> { if (!step.has("count")) ids.add(Flow.normalize(ProductionPlan.gatherId(step,"item"))); }
                case "store" -> ids.addAll(counts(step,"items",Flow::normalize).keySet());
                case "collect" -> ids.addAll(actions.get(i).goal().items().keySet());
                case "smelt" -> {
                    if (!step.has("supply") || step.has("phase"))
                        throw new IllegalArgumentException("Preview requires unsplit smelt with supply");
                    Oven oven;
                    try { oven = inspect(world,step); }
                    catch (ApiFailure e) {
                        out.addProperty("reason",e.reason());
                        out.addProperty("step",i);
                        out.add("recheck",step.get("station"));
                        return out;
                    }
                    ovens.put(i,oven);
                    var b = oven.batch();
                    ids.addAll(List.of(b.input(),b.fuel(),b.output()));
                }
                default -> throw new IllegalArgumentException("Preview supports gather, collect, supplied smelt and store");
            }
        }
        if (ids.size()>32) throw new IllegalArgumentException("Preview supports up to 32 item IDs");
        // A count-only plan has no inventory queries. StorageQuery requires a nonempty item list.
        var index = ids.isEmpty()
                ? new StorageMemory.CompactSearch(true,0,0,0,List.of(),List.of(),List.of(),Map.of())
                : Flow.index(ids);
        var near = flow.available(index,false,Set.of());
        var walking = flow.available(index,true,Set.of());
        var hand = guard.read(() -> {
            var items = new LinkedHashMap<String,Integer>();
            for (String id:ids) items.put(id,guard.player.getInventory().countItem(BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(id))));
            return items;
        });
        var budget = new MaterialBudget(hand);
        var slots = new HashMap<Point,Integer>();
        var fuels = new HashMap<Point,String>();
        var report = new JsonArray();
        for (int i=0;i<steps.size();i++) {
            var step = steps.get(i).getAsJsonObject();
            var a = actions.get(i);
            var line = new JsonObject();
            line.addProperty("op",a.op());
            switch (a.op()) {
                case "store" -> {
                    var items = counts(step,"items",Flow::normalize);
                    var keep = step.has("keep") ? counts(step,"keep",Flow::normalize) : Map.<String,Integer>of();
                    budget.store(items,keep);
                    line.add("station",step.get("station"));
                    line.add("store",JSON.toJsonTree(items));
                    if (!keep.isEmpty()) line.add("keep",JSON.toJsonTree(keep));
                }
                case "collect" -> budget.collect(a.goal().items(), a.walk()?walking:near);
                case "gather" -> {
                    previewGather(step,line,budget);
                }
                case "smelt" -> {
                    var p = RouteProcedure.point(step.get("station"));
                    var oven = ovens.get(i);
                    var b = oven.batch();
                    int slot = slots.getOrDefault(p,oven.slot());
                    if (slot>0 && !b.fuel().equals(fuels.getOrDefault(p,b.fuel())))
                        throw new IllegalArgumentException("Incompatible fuels in shared furnace");
                    fuels.put(p,b.fuel());
                    boolean walk = flag(step.getAsJsonObject("supply"),"walk");
                    slots.put(p,budget.smelt(b,slot,reserve(step),walk?walking:near));
                    line.addProperty("slot",slot);
                    line.addProperty("fuel",b.fuel());
                    line.addProperty("add",b.needed(slot));
                    line.addProperty("output",b.output());
                    line.addProperty("count",b.count());
                }
            }
            report.add(line);
        }
        guard.check();
        out.addProperty("ok",true);
        out.addProperty("covered",budget.missing.isEmpty());
        out.add("inventory",JSON.toJsonTree(hand));
        out.add("steps",report);
        out.add("available",JSON.toJsonTree(walking));
        out.add("near",JSON.toJsonTree(near.stream().map(Supply::source).toList()));
        var accessible = new HashSet<Point>();
        walking.forEach(source -> accessible.add(source.source()));
        out.add("unconfirmed",JSON.toJsonTree(index.containers().stream().filter(c ->
                !c.fresh() || !world.dimension().location().toString().equals(c.dimension())
                || !accessible.contains(new Point(c.pos().get(0),c.pos().get(1),c.pos().get(2)))).toList()));
        out.add("more",JSON.toJsonTree(index.more()));
        out.add("collect",JSON.toJsonTree(budget.picks));
        out.add("mine",JSON.toJsonTree(budget.mining));
        out.add("missing",JSON.toJsonTree(budget.missing));
        return out;
    }

    static void previewGather(JsonObject step, JsonObject line, MaterialBudget budget) {
        line.add("sources",JSON.toJsonTree(ProductionPlan.sources(step)));
        if (step.has("count")) {
            line.addProperty("block",gatherId(step,"block"));
            line.add("count",step.get("count"));
            return;
        }
        boolean gain = step.has("gain");
        String item = Flow.normalize(gatherId(step,"item"));
        line.addProperty("item",item);
        line.addProperty("mine",budget.gather(item,step.get(gain?"gain":"until").getAsInt(),gain));
    }
}
