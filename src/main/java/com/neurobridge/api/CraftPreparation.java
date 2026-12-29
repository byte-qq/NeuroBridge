package com.neurobridge.api;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.neurobridge.api.CraftRun.*;

/** Worker drives the loop. Each client callback finishes before the next wait or submission. */
final class CraftPreparation {
    private CraftPreparation() {}

    interface Client {
        String live();
        String emptyGrid();
        String inventoryProblem();
        CraftCapture.State advance();
        String publicationProblem();
        CraftSnapshot snapshot(Boolean rule);
    }

    record Turn(CraftCapture.State state, Start result) {}

    private static Start stopped(int have, String problem) {
        return new Start(have, null, Failure.stopped(problem));
    }

    private static String check(Client client) {
        String problem = client.live();
        if (problem == null) problem = client.emptyGrid();
        if (problem == null) problem = client.inventoryProblem();
        return problem;
    }

    private static Start publish(Client client, int have, Boolean rule) {
        String problem = check(client);
        if (problem == null) problem = client.publicationProblem();
        if (problem == null) problem = client.live(); // shared tags or cancellation during the book scan
        return problem == null ? new Start(have, client.snapshot(rule), null) : stopped(have, problem);
    }

    private static Turn step(Client client, int have, Boolean rule, boolean recheckRule) {
        String problem = check(client);
        if (problem != null) return new Turn(CraftCapture.State.INVALID, stopped(have, problem));
        var state = client.advance();
        if (state == CraftCapture.State.INVALID) return new Turn(state, stopped(have, "not_verified"));
        if (state == CraftCapture.State.COMPLETE && !recheckRule) return new Turn(state, publish(client, have, rule));
        problem = client.live();
        return new Turn(state, problem == null ? null : stopped(have, problem));
    }

    // A non-null rule reader denotes an integrated server. Its timeout is unsafe.
    static Start capture(Client client, int have, int target, Supplier<Boolean> serverRule,
                         Function<Supplier<Turn>, Turn> submit, Runnable nextTick) {
        if (have >= target) return new Start(have, null, null);
        Boolean rule = serverRule == null ? null : serverRule.get();
        if (serverRule != null && rule == null) return stopped(have, "not_verified");
        boolean yielded = false;
        while (true) {
            RecipeChainPlanner.checkInterrupted();
            boolean recheckRule = yielded && serverRule != null;
            Turn turn = submit.apply(() -> step(client, have, rule, recheckRule));
            if (turn.result() != null) return turn.result();
            if (turn.state() == CraftCapture.State.COMPLETE) {
                // A server wait is another boundary. Publish only after a fresh client check.
                if (!Objects.equals(rule, serverRule.get())) return stopped(have, "not_verified");
                return submit.apply(() -> new Turn(turn.state(), publish(client, have, rule))).result();
            }
            // ScriptEngine drains up to 128 tasks at START. Only END advances clientTicks.
            nextTick.run();
            yielded = true;
        }
    }
}
