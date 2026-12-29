package com.neurobridge.api;

import static com.neurobridge.api.RecipeIngredients.*;

/** Synchronous on the script worker. Only the port marshals live operations to their owners. */
final class CraftRun {
    private CraftRun() {}

    record Failure(String reason, String detail, boolean interrupted) {
        static Failure stopped(String reason) {
            return new Failure(reason, null, true);
        }
    }

    record Start(int have, CraftSnapshot snapshot, Failure failure) {}
    record Result(int initial, int have, Failure failure, ChainPlan plan, ChainPlan missing) {}

    interface Port {
        boolean onClient();
        Start capture();
        String validate(boolean forExecution);
        Failure open();
        Failure execute(Step step);
        CraftEvidence<Void> progress(int confirmed);
        void close();
        CraftEvidence<CraftSnapshot> finish(int confirmed, boolean diagnose);
    }

    @FunctionalInterface
    interface Planner {
        ChainPlan plan(CraftSnapshot snapshot, String item, int deficit);
    }

    static Result run(Port port, String item, int target) {
        return run(port, item, target, CraftSnapshot::plan);
    }

    static Result run(Port port, String item, int target, Planner planner) {
        if (port.onClient()) return new Result(0, 0,
                new Failure("blocked", "Crafting requires a script worker", false), null, null);
        RecipeChainPlanner.checkInterrupted();
        Start start = port.capture();
        int initial = start.have();
        if (start.snapshot() == null) return new Result(initial, initial, start.failure(), null, null);

        ChainPlan plan = planner.plan(start.snapshot(), item, target - initial);
        RecipeChainPlanner.checkInterrupted();
        String stale = port.validate(plan.ok());
        if (stale != null) return new Result(initial, initial, Failure.stopped(stale), null, null);
        if (!plan.ok()) return new Result(initial, initial, new Failure(plan.reason(), null, false), plan, plan);

        int confirmed = initial;
        Failure failure = null;
        try {
            if (plan.needsTable() && !start.snapshot().tableOpen()) failure = port.open();
            if (failure == null) {
                for (Step step : plan.steps()) {
                    RecipeChainPlanner.checkInterrupted();
                    failure = port.execute(step);
                    if (failure != null) break;
                    var progress = port.progress(confirmed);
                    confirmed = progress.have();
                    if (progress.interruption() != null) {
                        failure = Failure.stopped(progress.interruption());
                        break;
                    }
                }
            }
        } finally {
            port.close();
        }

        // A refused action must not claim external changes as its own progress.
        if (failure != null && failure.interrupted()) return new Result(initial, confirmed, failure, plan, null);

        // Pin the count before optional diagnostics. Never retry a failed step.
        CraftEvidence<CraftSnapshot> evidence;
        try {
            evidence = port.finish(confirmed, failure != null);
        } catch (RuntimeException unavailable) {
            if (failure == null) throw unavailable;
            return new Result(initial, confirmed, new Failure(failure.reason(), failure.detail(), true), plan, null);
        }
        String problem = evidence.interruption();
        ChainPlan hint = null;
        if (problem == null && evidence.missing() != null) {
            try {
                hint = planner.plan(evidence.missing(), item, target - evidence.have());
                RecipeChainPlanner.checkInterrupted();
                problem = port.validate(false);
            } catch (RuntimeException unavailable) {
                // A failed hint (including cancellation) cannot mask a confirmed execution failure.
                problem = "diagnostic_interrupted";
            }
        }
        if (problem != null) {
            hint = null;
            failure = failure == null ? Failure.stopped(problem)
                    : new Failure(failure.reason(), failure.detail(), true);
        } else if (failure == null && evidence.have() < target) {
            failure = new Failure("not_verified", "Crafted count could not reach target", false);
        }
        return new Result(initial, evidence.have(), failure, plan, hint);
    }
}
