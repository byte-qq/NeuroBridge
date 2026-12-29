package com.neurobridge.mcp;

import com.google.gson.Gson;
import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.CollectCheckpoint.Point;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One durable order per UUID. Only a live scan can authorize creation, never recovery. */
final class TakeJournal {
    private static final Gson JSON = new Gson();
    record Order(UUID runId, String scanId, String worldKey, String dimension, UUID player,
                 Map<String, Integer> requested) {
        Order { requested = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(requested)); }
    }
    record Counts(int player, int chest, boolean cursorEmpty) {}
    record Intent(String item, Point chest, int expected, Counts before) {}
    private record State(Order order, List<ChestEntry> sources, Map<String, Integer> taken, Intent pending) {}
    private record Envelope(String payload, String sha256) {}

    private final Path file;
    private State state;
    private String revision;
    private Counts observed;

    private TakeJournal(Path file) { this.file = file; }

    static ApiFailure recovery(String detail) {
        return new ApiFailure("take_recovery_required", detail);
    }

    static TakeJournal open(Path directory, Order order, boolean allowCreate) {
        synchronized (TakeJournal.class) {
            var journal = new TakeJournal(directory.resolve(order.runId() + ".json"));
            String saved = journal.read();
            if (saved == null) {
                if (!allowCreate) throw recovery("Missing take journal. Check the original order manually");
                var scan = ChestRegistry.reserve(order.runId(), order.scanId(), order.worldKey(),
                        order.dimension(), order.player());
                var sources = scan.chests.stream().filter(c -> "inspected".equals(c.status()))
                        .map(c -> c.withStatus(c.status(), c.items(), null)).toList();
                journal.commit(new State(order, sources, Map.of(), null));
                return journal;
            }
            try {
                var envelope = JSON.fromJson(saved, Envelope.class);
                if (!hash(envelope.payload()).equals(envelope.sha256())) throw recovery("Invalid checksum");
                journal.state = JSON.fromJson(envelope.payload(), State.class);
                journal.revision = saved;
                if (!order.equals(journal.state.order()))
                    throw new ApiFailure("request_conflict", "Check take UUID, world, player, dimension, scan and items");
                validate(journal.state);
                return journal;
            } catch (ApiFailure failure) {
                throw failure;
            } catch (RuntimeException invalid) {
                throw recovery("Unreadable take journal");
            }
        }
    }

    private static String hash(String payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private String read() {
        try {
            return WorldMemoryFiles.read(file);
        } catch (IOException e) {
            throw recovery("Could not read take journal: " + e.getMessage());
        }
    }

    private static void validate(State next) {
        var requested = next.order().requested();
        if (next.sources() == null || next.sources().size() > 64 || next.taken() == null
                || next.taken().entrySet().stream().anyMatch(e ->
                    e.getValue() <= 0 || e.getValue() > requested.getOrDefault(e.getKey(), 0)))
            throw recovery("Invalid take checkpoint");
        Intent p = next.pending();
        if (p != null && (p.expected() < 1 || p.expected() > requested.getOrDefault(p.item(), 0)
                - next.taken().getOrDefault(p.item(), 0) || !p.before().cursorEmpty()
                || p.before().player() < 0 || p.before().chest() < p.expected()
                || next.sources().stream().noneMatch(c -> c.pos().equals(p.chest()))))
            throw recovery("Invalid take intent");
    }

    // Publish only after atomic replacement. A discarded worker cannot overwrite newer evidence.
    private void commit(State next) {
        validate(next);
        String payload = JSON.toJson(next);
        String encoded = JSON.toJson(new Envelope(payload, hash(payload)));
        synchronized (TakeJournal.class) {
            if (!java.util.Objects.equals(revision, read())) throw recovery("Take journal changed");
            try {
                WorldMemoryFiles.write(file, encoded);
            } catch (IOException e) {
                throw recovery("Could not save take journal: " + e.getMessage());
            }
            revision = encoded;
            state = next;
        }
    }

    Order order() { return state.order(); }
    List<ChestEntry> sources() { return state.sources(); }
    Intent pending() { return state.pending(); }
    Map<String, Integer> taken() { return state.taken(); }
    Counts observed() { return observed; }

    Map<String, Integer> remaining() {
        var left = new LinkedHashMap<String, Integer>();
        order().requested().forEach((item, count) -> {
            int need = count - taken().getOrDefault(item, 0);
            if (need > 0) left.put(item, need);
        });
        return left;
    }

    void begin(String item, Point chest, int expected, Counts before) {
        if (pending() != null) throw recovery("Resolve pending transfer first");
        observed = null;
        commit(new State(order(), sources(), taken(), new Intent(item, chest, expected, before)));
    }

    boolean confirm(Counts after) {
        observed = after;
        Intent p = pending();
        if (p == null || after == null || !after.cursorEmpty() || after.chest() < 0
                || after.player() - p.before().player() != p.expected()
                || p.before().chest() - after.chest() != p.expected()) return false;
        var totals = new LinkedHashMap<>(taken());
        totals.merge(p.item(), p.expected(), Integer::sum);
        commit(new State(order(), sources(), Map.copyOf(totals), null));
        return true;
    }
}
