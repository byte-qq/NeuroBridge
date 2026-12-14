package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.neurobridge.api.Landing;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import java.util.*;

record OperationDelta(Object world, Object player, Map<String,Integer> items, float hp, int hunger, int air,
                      int x,int y,int z,boolean dry,boolean mounted,int durability) {
    static OperationDelta capture() {
        try {
            return ScriptEngine.submitToGameThread(() -> {
                var mc=Minecraft.getInstance();
                var p=mc.player;
                if (mc.level==null || p==null) return null;
                var counts=new TreeMap<String,Integer>();
                for (var s:p.getInventory().items) if (!s.isEmpty())
                    counts.merge(BuiltInRegistries.ITEM.getKey(s.getItem()).toString(),s.getCount(),Integer::sum);
                var held=p.getMainHandItem();
                return new OperationDelta(mc.level,p,counts,p.getHealth(),p.getFoodData().getFoodLevel(),p.getAirSupply(),
                        p.getBlockX(),p.getBlockY(),p.getBlockZ(),Landing.unsafe(p,false)==null,p.isPassenger(),
                        held.isDamageableItem()?held.getMaxDamage()-held.getDamageValue():-1);
            });
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    static JsonObject between(OperationDelta a,OperationDelta b,boolean full) {
        var out=new JsonObject();
        if (a==null || b==null || a.world!=b.world || a.player!=b.player) {
            out.addProperty("unknown",true);
            return out;
        }
        var keys=new TreeSet<>(a.items.keySet());
        keys.addAll(b.items.keySet());
        var delta=new JsonObject();
        int omitted=0;
        for (String id:keys) {
            int change=b.items.getOrDefault(id,0)-a.items.getOrDefault(id,0);
            if (change==0) continue;
            if (full || delta.size()<8) delta.addProperty(id,change);
            else omitted++;
        }
        if (delta.size()>0) out.add("items",delta);
        if (omitted>0) out.addProperty("omitted",omitted);
        var pos=new com.google.gson.JsonArray();
        pos.add(b.x);pos.add(b.y);pos.add(b.z);
        out.add("pos",pos);
        out.addProperty("dry",b.dry);
        out.addProperty("mounted",b.mounted);
        if (a.hp!=b.hp || b.hp<10) out.addProperty("hp",b.hp);
        if (b.air<150) out.addProperty("air",b.air);
        if (b.hunger<=6 || full) out.addProperty("hunger",b.hunger);
        if (b.durability>=0) out.addProperty("heldDurability",b.durability);
        return out;
    }
}
