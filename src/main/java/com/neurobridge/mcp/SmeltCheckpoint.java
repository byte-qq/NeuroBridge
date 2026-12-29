package com.neurobridge.mcp;

import java.util.UUID;

final class SmeltCheckpoint {
    private SmeltCheckpoint() {}

    record Point(int x, int y, int z) {
        String arguments() { return x + "," + y + "," + z; }
    }

    record Parameters(Point source, Point furnace, Point destination, int count) {}
    enum Stage { WITHDRAW, LOAD, COLLECT, DEPOSIT, DONE }
    record Evidence(int raw, int ingots, int source, int furnaceInput, int furnaceOutput, int output) {}
    record Run(int version, UUID id, UUID player, String dimension, Parameters parameters, Stage stage,
               int withdrawn, int loaded, int collected, int deposited, Evidence pending) {

        Run withIntent(Evidence evidence) {
            return new Run(version, id, player, dimension, parameters, stage, withdrawn, loaded,
                    collected, deposited, evidence);
        }

        Run confirm(int moved) {
            return switch (stage) {
                case WITHDRAW -> new Run(version, id, player, dimension, parameters,
                        withdrawn + moved == parameters.count() ? Stage.LOAD : stage,
                        withdrawn + moved, loaded, collected, deposited, null);
                case LOAD -> new Run(version, id, player, dimension, parameters,
                        loaded + moved == parameters.count() ? Stage.COLLECT : stage,
                        withdrawn, loaded + moved, collected, deposited, null);
                case COLLECT -> new Run(version, id, player, dimension, parameters,
                        collected + moved == parameters.count() ? Stage.DEPOSIT : stage,
                        withdrawn, loaded, collected + moved, deposited, null);
                case DEPOSIT -> new Run(version, id, player, dimension, parameters,
                        deposited + moved == parameters.count() ? Stage.DONE : stage,
                        withdrawn, loaded, collected, deposited + moved, null);
                case DONE -> this;
            };
        }

        int remaining() {
            return parameters.count() - switch (stage) {
                case WITHDRAW -> withdrawn;
                case LOAD -> loaded;
                case COLLECT -> collected;
                case DEPOSIT -> deposited;
                case DONE -> parameters.count();
            };
        }

        Run reconcile(Evidence current) {
            if (pending == null) return this;
            int moved = confirmedDelta(this, pending, current);
            if (moved > 0) return confirm(moved);
            return pending.equals(current) ? withIntent(null) : this;
        }
    }

    static int confirmedDelta(Run run, Evidence before, Evidence after) {
        int moved = switch (run.stage()) {
            case WITHDRAW -> after.raw() - before.raw();
            case LOAD -> before.raw() - after.raw();
            case COLLECT -> after.ingots() - before.ingots();
            case DEPOSIT -> before.ingots() - after.ingots();
            case DONE -> 0;
        };
        int stationDelta = switch (run.stage()) {
            case WITHDRAW -> before.source() - after.source();
            case LOAD -> (after.furnaceInput() + after.furnaceOutput())
                    - (before.furnaceInput() + before.furnaceOutput());
            case COLLECT -> before.furnaceOutput() - after.furnaceOutput();
            case DEPOSIT -> after.output() - before.output();
            case DONE -> 0;
        };
        return moved == stationDelta && moved > 0 && moved <= run.remaining() ? moved : 0;
    }
}
