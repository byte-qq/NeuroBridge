package com.neurobridge.mcp;

import com.neurobridge.api.BatchFuel;
import java.util.*;

import static com.neurobridge.mcp.FlowPlan.*;
import static com.neurobridge.mcp.CollectCheckpoint.*;

/** One simulation per preview. Shortfalls are reported once and assumed supplied for later steps. */
final class MaterialBudget {
    record Batch(String input, int count, String fuel, int cook, int burn, String output) {
        int needed(int slot) {
            int n = BatchFuel.required(count, cook, Math.multiplyExact(slot, burn), burn);
            if (n < 0) throw new IllegalArgumentException("Fuel exceeds one stack");
            return n;
        }

        Map<String,Integer> target(int slot, Map<String,Integer> reserve) {
            var items = new LinkedHashMap<String,Integer>();
            items.put(input, count + reserve.getOrDefault(input, 0));
            int total = needed(slot) + reserve.getOrDefault(fuel, 0);
            if (total > 0) items.put(fuel, total);
            return items;
        }
    }

    private final Map<String,Integer> hand;
    private final Map<Point,Map<String,Integer>> spent = new HashMap<>();
    final Map<String,Integer> missing = new LinkedHashMap<>();
    final Map<String,Integer> mining = new LinkedHashMap<>();
    final List<Step> picks = new ArrayList<>();

    MaterialBudget(Map<String,Integer> inventory) {
        hand = new LinkedHashMap<>(inventory);
    }

    int gather(String id, int count, boolean gain) {
        int n = gain ? count : Math.max(0, count - hand.getOrDefault(id,0));
        if (n > 0) {
            mining.merge(id,n,Integer::sum);
            hand.merge(id,n,Integer::sum);
        }
        return n;
    }

    void collect(Map<String,Integer> target, List<Supply> sources) {
        for (var entry : target.entrySet()) {
            String id = entry.getKey();
            int left = entry.getValue() - hand.getOrDefault(id,0);
            if (left <= 0) continue;
            for (var source : sources) {
                var used = spent.computeIfAbsent(source.source(), k -> new HashMap<>());
                int n = Math.min(left,source.counts().getOrDefault(id,0) - used.getOrDefault(id,0));
                if (n <= 0) continue;
                used.merge(id,n,Integer::sum);
                picks.add(new Step(id,n,source.source()));
                left -= n;
                if (left == 0) break;
            }
            if (left > 0) missing.merge(id,left,Integer::sum);
            hand.put(id,entry.getValue());
        }
    }

    // Store never collects. Assume reported shortfalls are supplied before continuing.
    void store(Map<String,Integer> items, Map<String,Integer> keep) {
        items.forEach((id,n) -> {
            int reserve = keep.getOrDefault(id,0);
            int after = hand.getOrDefault(id,0) - n;
            if (after < reserve) missing.merge(id,reserve-after,Integer::sum);
            hand.put(id,Math.max(after,reserve));
        });
    }

    int smelt(Batch b, int slot, Map<String,Integer> reserve, List<Supply> sources) {
        collect(b.target(slot,reserve), sources);
        hand.merge(b.input,-b.count,Integer::sum);
        hand.merge(b.fuel,-b.needed(slot),Integer::sum);
        hand.merge(b.output,b.count,Integer::sum);
        return Math.max(0,slot - b.needed(0));
    }
}
