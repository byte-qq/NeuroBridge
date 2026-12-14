package com.neurobridge.api;

import com.google.gson.JsonObject;
import com.neurobridge.control.PlayerController;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.*;
import java.util.*;
import static com.neurobridge.api.BoatRoute.*;

/** Runs on the client thread, one observation per script tick. Never writes the world or vehicle. */
final class BoatPilot implements Grid {
    private final Minecraft mc = Minecraft.getInstance();
    private final LocalPlayer p = mc.player;
    private final int x, y, z, radius;
    private final boolean land, launch;
    private final Map<Point,Boolean> water = new HashMap<>();
    private Boat boat;
    private Path path;
    private int index, ticks, sea, plans, lastProgress, aim, shifting;
    private double best = Double.MAX_VALUE;
    private float lastYaw;
    private int lastTick;
    private boolean placed, boarding, sailing;
    private Vec3 drop;

    private BoatPilot(int x,int y,int z,int radius,boolean land,boolean launch) {
        this.x=x; this.y=y; this.z=z; this.radius=radius; this.land=land; this.launch=launch;
    }

    static JsonObject run(int x,int y,int z,int radius,boolean land,boolean launch,int seconds) {
        var pilot = ScriptEngine.submitToGameThread(() -> new BoatPilot(x,y,z,radius,land,launch));
        long deadline=System.nanoTime()+seconds*1_000_000_000L;
        try {
            while (true) {
                var report = ScriptEngine.submitToGameThread(() -> {
                    String state = System.nanoTime()>=deadline ? "timeout" : pilot.step();
                    return state==null ? null : pilot.report(state);
                });
                if (report != null) return report;
                ScriptEngine.waitTicks(1);
            }
        } finally {
            ScriptEngine.runOnGameThread(() -> pilot.keys(false,false,false,false));
        }
    }

    private JsonObject report(String state) {
        keys(false,false,false,false);
        var r = new JsonObject();
        r.addProperty("reason",state);
        r.addProperty("ok",state.equals("verified"));
        r.addProperty("plans",plans);
        r.addProperty("placed",placed);
        if (p!=null) {
            r.addProperty("mounted",p.isPassenger());
            r.addProperty("x",p.getBlockX()); r.addProperty("y",p.getBlockY()); r.addProperty("z",p.getBlockZ());
        }
        if (boat!=null) r.addProperty("boatId",boat.getId());
        return r;
    }

    private void keys(boolean left,boolean right,boolean forward,boolean sneak) {
        var ctrl=PlayerController.get();
        ctrl.setLeft(left); ctrl.setRight(right); ctrl.setForward(forward); ctrl.setSneak(sneak);
    }

    private String preflight(Point start) {
        if (Math.abs(sea-y)>1) return "height_mismatch";
        water.clear();
        if (start==null) return "no_clear_water";
        var preview=plan(start,x+.5,z+.5,radius,land,this);
        if (preview==null) return land ? "no_safe_dock" : "no_water_route";
        return null;
    }

    private String board() {
        if (p.getVehicle() instanceof Boat b) {
            if (boat!=null && b!=boat) return "boat_changed";
            boat=b;
            if (b.getControllingPassenger()!=p) return "not_driver";
            if (!b.isInWater()) return ticks<25 ? null : "boat_not_afloat";
            sea=Mth.floor(b.getY()+.65);
            if (Math.abs(sea-y)>1) return "height_mismatch";
            sailing=true;
            lastYaw=b.getYRot(); lastTick=p.tickCount;
            lastProgress=ticks;
            return null;
        }
        if (p.isPassenger()) return "wrong_vehicle";
        if (boarding) return ticks>50 ? "mount_failed" : null;
        if (Landing.unsafe(p,false)!=null) return "dry_start_required";
        var nearby=p.level().getEntitiesOfClass(Boat.class,p.getBoundingBox().inflate(5),b ->
                b.isAlive() && !b.isVehicle() && b.isInWater() && p.hasLineOfSight(b)
                && b.getBoundingBox().distanceToSqr(p.getEyePosition())<=16);
        if (!nearby.isEmpty()) {
            boat=Collections.min(nearby,Comparator.comparingDouble(b->b.distanceToSqr(p)));
            sea=Mth.floor(boat.getY()+.65);
            water.clear();
            var failure=preflight(nearest());
            if (failure!=null) return failure;
            if (mc.gameMode.interact(p,boat,InteractionHand.MAIN_HAND).consumesAction()) {
                boarding=true;
                return null;
            }
            return "mount_failed";
        }
        if (placed) return ticks>32 ? "launch_unverified" : null;
        if (!launch) return "no_boat_in_reach";
        if (!(p.getMainHandItem().getItem() instanceof BoatItem)) return "boat_not_selected";
        if (drop==null) {
            sea=p.getBlockY();
            for (;sea>=p.getBlockY()-1;sea--) {
                water.clear();
                double score=Double.MAX_VALUE;
                for (int i=-4;i<=4;i++) for (int j=-4;j<=4;j++) {
                    var q=new Point(p.getBlockX()+i,p.getBlockZ()+j);
                    var v=new Vec3(q.x()+.04,sea-.14,q.z()+.04);
                    double d=p.getEyePosition().distanceTo(v);
                    if (d>4.35 || d>=score || !open(q)) continue;
                    var hit=p.level().clip(new ClipContext(p.getEyePosition(),v,ClipContext.Block.OUTLINE,ClipContext.Fluid.ANY,p));
                    if (hit.getType()!=HitResult.Type.BLOCK || !p.level().isWaterAt(hit.getBlockPos())
                            || hit.getLocation().distanceTo(v)>.25) continue;
                    drop=v; score=d;
                }
                if (drop!=null) break;
            }
            if (drop==null) return "no_launch_site";
            var failure=preflight(new Point(Mth.floor(drop.x),Mth.floor(drop.z)));
            if (failure!=null) return failure;
            p.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES,drop);
            return null;
        }
        if (ticks<4) return null;
        var hit=p.level().clip(new ClipContext(p.getEyePosition(),p.getEyePosition().add(p.getViewVector(1).scale(5)),
                ClipContext.Block.OUTLINE,ClipContext.Fluid.ANY,p));
        if (hit.getLocation().distanceTo(drop)>.28 || !p.level().isWaterAt(hit.getBlockPos())) return "aim_changed";
        placed=mc.gameMode.useItem(p,InteractionHand.MAIN_HAND).consumesAction();
        return placed ? null : "launch_failed";
    }

    private boolean clear(Point cell) {
        return water.computeIfAbsent(cell,k -> {
            var pos=new BlockPos(k.x(),sea-1,k.z());
            var level=p.level();
            if (!level.hasChunkAt(pos)) return false;
            var state=level.getBlockState(pos);
            var fluid=state.getFluidState();
            if (!fluid.is(FluidTags.WATER) || !fluid.isSource() || state.is(Blocks.BUBBLE_COLUMN)
                    || !state.getCollisionShape(level,pos).isEmpty()) return false;
            for (int n=1;n<=2;n++) {
                var above=pos.above(n);
                var s=level.getBlockState(above);
                if (!s.getFluidState().isEmpty() || !s.getCollisionShape(level,above).isEmpty()
                        || s.is(Blocks.FIRE) || s.is(Blocks.SOUL_FIRE) || s.is(Blocks.LILY_PAD)) return false;
            }
            return true;
        });
    }

    public boolean open(Point q) {
        return clear(q) && clear(q.plus(-1,0)) && clear(q.plus(0,-1)) && clear(q.plus(-1,-1));
    }

    private boolean dry(int a,int h,int c,double px,double pz) {
        var pos=new BlockPos(a,h,c);
        return Landing.check(p,pos,new AABB(px-.31,h,pz-.31,px+.31,h+1.81,pz+.31),false,false)==null;
    }

    public Dock dock(Point q) {
        for (int[] dir : DIR) for (int side=-1;side<=0;side++) {
            int a=q.x()+(dir[0]==0 ? side : dir[0]>0 ? 1 : -2);
            int c=q.z()+(dir[1]==0 ? side : dir[1]>0 ? 1 : -2);
            if (Math.hypot(a-x,c-z)>radius) continue;
            for (int h=sea;h<=sea+1;h++)
                if (Math.abs(h-y)<=1 && dry(a,h,c,a+.5,c+.5)) return new Dock(a,h,c);
        }
        return null;
    }

    private Point nearest() {
        Point result=null;
        double best=1.6;
        for(int i=-1;i<=2;i++) for(int j=-1;j<=2;j++) {
            var q=new Point(boat.getBlockX()+i,boat.getBlockZ()+j);
            double d=q.distance(boat.getX(),boat.getZ());
            if (d<best && open(q)) { best=d; result=q; }
        }
        return result;
    }

    private String step() {
        ticks++;
        if (p==null || mc.player!=p || mc.level!=p.level() || !p.isAlive() || mc.gameMode==null) return "world_changed";
        if (mc.screen!=null || mc.isPaused()) return "screen_open";
        if (!sailing) return board();
        if (shifting>0) {
            keys(false,false,false,p.isPassenger() && shifting<6);
            if (!p.isPassenger() && Landing.unsafe(p,false)==null)
                return Math.hypot(p.getBlockX()-x,p.getBlockZ()-z)<=radius && Math.abs(p.getBlockY()-y)<=1
                        ? "verified" : "goal_unmet";
            return ++shifting>24 ? "landing_unverified" : null;
        }
        if (p.getVehicle()!=boat || boat.getControllingPassenger()!=p) return "boat_changed";
        if (!boat.isInWater()) return "boat_not_afloat";
        if (ticks-lastProgress>120) return "stuck";
        if (path==null) {
            water.clear();
            Point start=nearest();
            if (start==null) return "no_clear_water";
            path=plan(start,x+.5,z+.5,radius,land,this);
            plans++;
            if (path==null) return land ? "no_safe_dock" : "no_water_route";
            index=0;
            best=Double.MAX_VALUE;
        }
        double bx=boat.getX(), bz=boat.getZ();
        double speed=boat.getDeltaMovement().horizontalDistance();
        float yaw=boat.getYRot();
        double turn=Mth.wrapDegrees(yaw-lastYaw)/Math.max(1,p.tickCount-lastTick);
        lastTick=p.tickCount; lastYaw=yaw;
        var nodes=path.nodes();
        water.clear();
        var current=nodes.get(index);
        // Look through staircase bends only if the entire shortcut is clear.
        for (int i=Math.min(nodes.size()-1,index+12);i>index;i--) {
            var next=nodes.get(i);
            if (next.distance(bx,bz)>8 || !corridor(this,bx,bz,next)) continue;
            index=i;
            current=next;
            best=Double.MAX_VALUE;
            break;
        }
        if (index+1<nodes.size() && current.distance(bx,bz)<.56) {
            int dx=nodes.get(index+1).x()-current.x(), dz=nodes.get(index+1).z()-current.z();
            do { index++; } while(index+1<nodes.size() && nodes.get(index).distance(bx,bz)<6
                    && nodes.get(index+1).equals(nodes.get(index).plus(dx,dz)));
            current=nodes.get(index);
            best=Double.MAX_VALUE;
        }
        if (!open(current) || boat.horizontalCollision && speed<.02 && ticks-lastProgress>35) {
            keys(false,false,false,false);
            path=null;
            return plans>=12 ? "blocked" : null;
        }
        boolean end=index==nodes.size()-1;
        double tx=current.x(),tz=current.z();
        var dock=path.dock();
        if (end && dock!=null) {
            tx+=Mth.clamp(dock.x()+.5-tx,-.21,.21);
            tz+=Mth.clamp(dock.z()+.5-tz,-.21,.21);
        }
        double distance=Math.hypot(tx-bx,tz-bz);
        if (distance<best-.08) { best=distance; lastProgress=ticks; }
        if (end && dock==null && !land && Math.hypot(bx-x-.5,bz-z-.5)<=radius) {
            keys(false,false,false,false);
            return speed<.035 ? "verified" : null;
        }
        if (end && distance<.46 && dock==null && (land || current.distance(x+.5,z+.5)>radius)) {
            keys(false,false,false,false);
            path=null;
            return plans>=12 ? "partial" : null;
        }
        double target=Math.toDegrees(Math.atan2(bx-tx,tz-bz));
        if (end && dock!=null && distance<.45) {
            double dx=dock.x()+.5-bx,dz=dock.z()+.5-bz;
            double extent=Math.max(Math.abs(dx),Math.abs(dz));
            double scale=(boat.getBbWidth()*Mth.SQRT_OF_TWO+p.getBbWidth()+.00001)/2/extent;
            double px=bx+scale*dx,pz=bz+scale*dz;
            target=Math.toDegrees(Math.atan2(-dx,dz));
            if (extent<1.21 && speed<.025 && Math.abs(turn)<.9 && Math.abs(Mth.wrapDegrees(target-yaw))<75
                    && Mth.floor(px)==dock.x() && Mth.floor(pz)==dock.z()
                    && dry(dock.x(),dock.y(),dock.z(),px,pz)) {
                keys(false,false,false,false);
                p.setYRot((float)target);
                if (++aim>=4) { keys(false,false,false,true); shifting=1; }
                return null;
            }
            distance=extent>1.10 ? extent-.88 : 0;
        }
        aim=0;
        var keys=steer(Mth.wrapDegrees(target-yaw),turn,speed,distance);
        keys(keys.left(),keys.right(),keys.forward(),false);
        return null;
    }
}
