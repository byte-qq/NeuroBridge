package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.api.InventoryApi;
import com.neurobridge.api.Landing;
import com.neurobridge.api.PlayerApi;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import java.util.HashSet;
import java.util.Set;

import static com.neurobridge.script.ScriptEngine.submitToGameThread;
import static com.neurobridge.mcp.FlowPlan.number;

/** Single library lease, guard and deadline across both kinds of movement. */
record TravelProcedure(Point home,int radius,int seconds,String item,boolean inventory) {
    static TravelProcedure parse(JsonObject a) {
        for (String key : a.keySet())
            if (!Set.of("home","radius","seconds","item","inventory").contains(key))
                throw new IllegalArgumentException("Unexpected travel option "+key);
        String item=null;
        if (a.has("item")) {
            if (!a.get("item").isJsonPrimitive() || !a.get("item").getAsString().matches("minecraft:[a-z_]+_(boat|raft)"))
                throw new IllegalArgumentException("Expected boat id");
            item=a.get("item").getAsString();
        }
        if (a.has("inventory") && (!a.get("inventory").isJsonPrimitive() || !a.getAsJsonPrimitive("inventory").isBoolean()))
            throw new IllegalArgumentException("Expected boolean inventory");
        var home=RouteProcedure.point(a.get("home"));
        if (home.y() < -64 || home.y()>319) throw new IllegalArgumentException("Expected Overworld Y");
        return new TravelProcedure(home,a.has("radius")?number(a.get("radius"),0,8):1,
                a.has("seconds")?number(a.get("seconds"),1,280):180,item,
                !a.has("inventory") || a.get("inventory").getAsBoolean());
    }

    private static Point here() {
        var p=Minecraft.getInstance().player.blockPosition();
        return new Point(p.getX(),p.getY(),p.getZ());
    }

    private static TravelPlanner.Cell surface(int x,int z) {
        var level=Minecraft.getInstance().level;
        if (!level.hasChunk(x>>4,z>>4)) return null;
        // NO_LEAVES is not sent in the initial client chunk packet. It can
        // appear to work on freshly edited terrain while old shores read empty.
        int y=level.getHeight(Heightmap.Types.MOTION_BLOCKING,x,z);
        for (int n=0;n<10 && y>level.getMinBuildHeight();n++) {
            var top=new BlockPos(x,y-1,z);
            var state=level.getBlockState(top);
            if (!state.is(net.minecraft.tags.BlockTags.LEAVES) && (!state.getFluidState().isEmpty()
                    || !state.getCollisionShape(level,top).isEmpty())) break;
            y--;
        }
        if (y<=level.getMinBuildHeight()) return null;
        return new TravelPlanner.Cell(new Point(x,y,z),level.getFluidState(new BlockPos(x,y-1,z)).is(FluidTags.WATER));
    }

    private boolean selectBoat() {
        var player=Minecraft.getInstance().player;
        var inv=player.getInventory();
        int free=-1;
        for (int i=0;i<36;i++) {
            var stack=inv.getItem(i);
            if (i<9 && stack.isEmpty()) free=i;
            if (!(stack.getItem() instanceof BoatItem)) continue;
            var id=BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            if (item!=null && !item.equals(id)) continue;
            if (i>=9 && (!inventory || free<0 || !"true".equals(String.valueOf(BaritoneBridge.setting(new Object[]{"allowInventory"})))
                    || !InventoryApi.refillHotbarFromMain(free,id))) return false;
            return InventoryApi.selectHotbarValue(id);
        }
        return false;
    }

    // Only consult maps for an unloaded goal. Never use a cached cell as verified footing.
    private String hint() {
        var pos=new BlockPos(home.x(),home.y()-1,home.z());
        if (submitToGameThread(() -> Minecraft.getInstance().level.hasChunkAt(pos))) return "live";
        try {
            var column=XaeroMapTools.column(home.x(),home.z(),null);
            if (!column.layers().isEmpty()) {
                var layer=column.layers().get(0);
                if (layer.topY()==null && layer.block()!=null) return "xaero:"+layer.block();
            }
        } catch (ApiFailure ignored) { /* optional map */ }
        return submitToGameThread(() -> {
            var state=BaritoneBridge.cachedBlock(pos);
            return state==null ? "unknown" : state.getFluidState().is(FluidTags.WATER) ? "baritone:water" : "baritone:other";
        });
    }

    private static int remaining(long deadline) {
        long nanos=deadline-System.nanoTime();
        return nanos<=0 ? 0 : (int)((nanos+999_999_999L)/1_000_000_000L);
    }

    private JsonObject walk(Point target,int r,int seconds) {
        return RouteProcedure.dry(target,r,seconds).run();
    }

    private JsonObject finish(JsonObject out,String reason) {
        var checked=submitToGameThread(() -> Landing.inspect(Minecraft.getInstance().player,
                new BlockPos(home.x(),home.y(),home.z()),radius,Math.min(1,radius),false,false));
        boolean idle=BaritoneBridge.idleForFlow();
        boolean ok=reason==null && checked.get("ok").getAsBoolean() && idle;
        out.add("pos",checked.get("pos"));
        out.addProperty("mounted",PlayerApi.vehicle().get("mounted").getAsBoolean());
        out.addProperty("idle",idle);
        out.addProperty("ok",ok);
        out.addProperty("reason",reason!=null ? reason : !idle ? "navigation_busy" : checked.get("reason").getAsString());
        return out;
    }

    JsonObject run() {
        var out=new JsonObject();
        long deadline=System.nanoTime()+seconds*1_000_000_000L;
        if (!submitToGameThread(() -> Minecraft.getInstance().level.dimension()==Level.OVERWORLD))
            return finish(out,"unsupported_dimension");
        out.addProperty("map",hint());
        var seen=new HashSet<Point>();
        int crossings=0;
        for (int i=0;i<6;i++) {
            if (remaining(deadline)<1) return finish(out,"timeout");
            var start=submitToGameThread(TravelProcedure::here);
            boolean mounted=PlayerApi.vehicle().get("mounted").getAsBoolean();
            if (!seen.add(start)) return finish(out,"partial");
            var leg=submitToGameThread(() -> TravelPlanner.plan(start,home,TravelProcedure::surface,mounted));
            if (!mounted && (!start.equals(leg.walk()) || !leg.frontier())) {
                int left=remaining(deadline);
                if (left<1) return finish(out,"timeout");
                var walk=walk(leg.walk(),leg.walk().equals(home)?radius:0,left);
                if (!walk.get("ok").getAsBoolean()) {
                    out.add("walk",walk);
                    return finish(out,walk.get("reason").getAsString());
                }
            }
            if (leg.dock()==null) {
                if (!leg.frontier()) return finish(out,null);
                if (mounted || leg.walk().equals(start)) return finish(out,"partial");
                continue;
            }
            if (!BaritoneBridge.idleForFlow()) return finish(out,"navigation_busy");
            var settings=BaritoneBridge.settings(new Object[]{"allowBreak","allowPlace","allowBreakAnyway"});
            if (!RouteProcedure.protectedSettings(settings)) return finish(out,"unsafe_navigation_settings");
            if (com.neurobridge.api.GuiApi.isOpen()) return finish(out,"screen_open");
            boolean launch=!mounted && submitToGameThread(this::selectBoat);
            if (launch) ScriptEngine.waitTicks(3);
            int left=remaining(deadline);
            if (left<1) return finish(out,"timeout");
            var dock=leg.dock();
            var boat=PlayerApi.pilotBoat(new Object[]{dock.x(),dock.y(),dock.z(),3,true,launch,left});
            out.add("boat",boat);
            if (!boat.get("ok").getAsBoolean()) return finish(out,boat.get("reason").getAsString());
            out.addProperty("crossings",++crossings);
        }
        return finish(out,"partial");
    }
}
