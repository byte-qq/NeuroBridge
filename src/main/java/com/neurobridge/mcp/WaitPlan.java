package com.neurobridge.mcp;

import com.google.gson.*;
import java.util.*;
import java.util.function.*;
import static com.neurobridge.mcp.FlowPlan.number;

/** Parse once, cap total observation work, and evaluate all leaves against a single sample. */
record WaitPlan(List<Leaf> leaves, Predicate<BitSet> condition) {
    record Leaf(String event, FlowPlan.Goal goal, int[] box, int value, String type) {}

    static WaitPlan parse(JsonObject root, UnaryOperator<String> normalize) {
        var leaves = new ArrayList<Leaf>();
        var expression = parse(root, normalize, leaves, 0);
        return new WaitPlan(List.copyOf(leaves), expression);
    }

    private static Predicate<BitSet> parse(JsonObject obj, UnaryOperator<String> normalize,
                                           List<Leaf> leaves, int depth) {
        if (depth > 4 || leaves.size() >= 16) throw new IllegalArgumentException("Wait expression too large");
        for (String group : List.of("allOf","anyOf")) {
            if (!obj.has(group)) continue;
            if (obj.size() != 1 || !obj.get(group).isJsonArray() || obj.getAsJsonArray(group).isEmpty())
                throw new IllegalArgumentException("Expected a nonempty " + group + " array");
            List<Predicate<BitSet>> children = new ArrayList<>();
            for (var child : obj.getAsJsonArray(group)) {
                if (!child.isJsonObject()) throw new IllegalArgumentException("Expected condition object");
                children.add(parse(child.getAsJsonObject(), normalize, leaves, depth+1));
            }
            return group.equals("allOf") ? bits -> children.stream().allMatch(c -> c.test(bits))
                    : bits -> children.stream().anyMatch(c -> c.test(bits));
        }
        int index = leaves.size();
        if (!obj.has("event")) {
            if (obj.has("op") || obj.has("chat")) throw new IllegalArgumentException("Use chat_received in a group");
            var step = obj.deepCopy();
            step.addProperty("op","verify");
            var array = new JsonArray();
            array.add(step);
            leaves.add(new Leaf("goal",FlowPlan.parse(array,normalize).get(0).goal(),null,0,null));
            return bits -> bits.get(index);
        }
        String event = LocalWorldMemory.field(obj,"event",32,true);
        int[] box = null;
        int value = 0;
        String type = null;
        var keys = new HashSet<>(Set.of("event"));
        switch (event) {
            case "inventory_changed","container_changed","furnace_finished","chat_received" -> {}
            case "stuck","durability_below","entity_nearby" -> {
                String key = event.equals("stuck") ? "seconds" : event.equals("entity_nearby") ? "radius" : "remaining";
                keys.add(key);
                value = number(obj.get(key),1,key.equals("radius") ? 32 : key.equals("seconds") ? 300 : 1000000);
                if (event.equals("entity_nearby")) {
                    keys.add("type");
                    type = LocalWorldMemory.field(obj,"type",128,true);
                }
            }
            case "block_changed","region_changed" -> {
                int n = event.equals("block_changed") ? 3 : 6;
                String key = n == 3 ? "position" : "region";
                keys.add(key);
                if (!obj.has(key) || !obj.get(key).isJsonArray() || obj.getAsJsonArray(key).size()!=n)
                    throw new IllegalArgumentException("Invalid " + key);
                box = new int[6];
                for (int i=0;i<6;i++) {
                    int bound = i%3==1 ? 2048 : 30000000;
                    box[i] = number(obj.getAsJsonArray(key).get(i%n),-bound,bound);
                }
                long volume = 1;
                for (int i=0;i<3;i++) {
                    volume *= box[i+3]-box[i]+1;
                    if (volume < 1 || volume > 512) throw new IllegalArgumentException("Use 1-512 ordered cells");
                }
            }
            default -> throw new IllegalArgumentException("Unknown event " + event);
        }
        if (!keys.equals(obj.keySet())) throw new IllegalArgumentException("Unexpected fields for " + event);
        leaves.add(new Leaf(event,null,box,value,type));
        return bits -> bits.get(index);
    }

    static final class Motion {
        private long since;
        private double x,y,z;
        private boolean tracking;
        boolean stalled(boolean moving, double px, double py, double pz, long now, int seconds) {
            double dx=px-x, dy=py-y, dz=pz-z;
            if (!moving || !tracking || dx*dx+dy*dy+dz*dz >= .25) {
                tracking=moving;
                since=now;
                x=px; y=py; z=pz;
            }
            return tracking && now-since >= seconds*1_000_000_000L;
        }
    }
}
