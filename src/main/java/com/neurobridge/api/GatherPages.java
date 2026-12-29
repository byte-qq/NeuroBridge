package com.neurobridge.api;

import com.neurobridge.api.GatherPreScan.Pass;
import com.neurobridge.api.GatherPreScan.Pos;
import com.neurobridge.mcp.GatherBounds;
import java.util.*;
import java.util.function.Predicate;

/** Per-order client-thread cursor. A native window can be shorter than a page. */
public final class GatherPages<S> {
    private final GatherBounds bounds;
    private final Predicate<S> matches;
    private final Set<Pos> seen = new HashSet<>();
    private final Deque<Pos> queue = new ArrayDeque<>();
    private Pass pass;
    private boolean incomplete, done;
    private int pages, delivered;

    public GatherPages(GatherBounds bounds, Predicate<S> matches) {
        this.bounds = bounds;
        this.matches = matches;
    }

    public GatherBounds bounds() { return bounds; }
    public int pages() { return pages; }
    public int discovered() { return seen.size(); }
    public int delivered() { return delivered; }

    public Map.Entry<String,List<Pos>> poll(BoxScan.ChunkView<S> view, int capacity, List<Pos> changed) {
        for (Pos position : changed) {
            for (Pos neighbor : GatherPreScan.neighbors(bounds, position, view, matches, seen)) {
                if (seen.add(neighbor)) queue.addLast(neighbor);
            }
        }
        if (capacity > 0 && queue.isEmpty() && !done) {
            if (pass == null) pass = new Pass(bounds,
                    new Pos(bounds.originX(),bounds.originY(),bounds.originZ()),64,seen);
            var status = pass.step(view, matches, GatherPreScan.SLICE_UNITS, GatherPreScan.SLICE_NANOS, () -> false);
            if (status == GatherPreScan.Status.PENDING) return Map.entry("pending", List.of());
            pages++;
            var result = pass.result();
            incomplete |= !result.complete();
            done = !result.resultLimitHit() && result.skippedCandidateSections() == 0;
            int prior = seen.size();
            for (Pos p : result.blocks()) if (seen.add(p)) queue.addLast(p);
            if (result.scanLimitHit() && prior == seen.size()) done = true;
            pass = null;
        }
        List<Pos> positions = new ArrayList<>();
        while (!queue.isEmpty() && positions.size() < capacity) {
            Pos p = queue.removeFirst();
            var section = view.isChunkLoaded(p.x()>>4,p.z()>>4) ? view.section(p.x()>>4,p.z()>>4,p.y()>>4) : null;
            if (section == null) incomplete = true;
            else if (matches.test(section.getBlockState(p.x()&15,p.y()&15,p.z()&15))) positions.add(p);
        }
        delivered += positions.size();
        String state = !done || !queue.isEmpty() ? "more" : incomplete ? "incomplete" : "exhausted";
        return Map.entry(state, List.copyOf(positions));
    }
}
