package com.neurobridge.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class CollectCheckpoint {
    private CollectCheckpoint() {}
    record Point(int x, int y, int z) {}
    record Step(String item, int count, Point source) {}
    record Evidence(int player, int source, int limit) {}
    record Run(int version, UUID id, UUID player, String dimension, List<Step> steps,
               List<Integer> collected, Evidence pending) {}

    static Run reconcile(Run run, Evidence now, boolean clearUnchanged) {
        int index = next(run);
        Evidence before = run.pending();
        int moved = now.player() - before.player();
        int removed = before.source() - now.source();
        if (moved > 0 && moved == removed && moved <= before.limit()) {
            List<Integer> collected = new ArrayList<>(run.collected());
            collected.set(index, collected.get(index) + moved);
            return new Run(run.version(), run.id(), run.player(), run.dimension(), run.steps(), collected, null);
        }
        if (clearUnchanged && before.player() == now.player() && before.source() == now.source()) {
            return new Run(run.version(), run.id(), run.player(), run.dimension(), run.steps(), run.collected(), null);
        }
        return run;
    }

    static int next(Run run) {
        for (int i = 0; i < run.steps().size(); i++) {
            if (run.collected().get(i) < run.steps().get(i).count()) return i;
        }
        return -1;
    }

}