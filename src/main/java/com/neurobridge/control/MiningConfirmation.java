package com.neurobridge.control;

/** Tracks the client prediction separately from its server-confirmed result. */
public final class MiningConfirmation {
    public enum Status { PENDING, CONFIRMED, REJECTED, INTERRUPTED }

    private Status status = Status.PENDING;
    private boolean predictedRemoval;

    public Status status() {
        return status;
    }

    boolean canContinue() {
        return status == Status.PENDING && !predictedRemoval;
    }

    void observe(boolean removed, boolean pendingPrediction, boolean originalBlock) {
        if (status != Status.PENDING) return;
        if (pendingPrediction) {
            predictedRemoval |= removed;
            return;
        }
        if (removed) {
            status = Status.CONFIRMED;
        } else if (predictedRemoval || !originalBlock) {
            status = Status.REJECTED;
        }
    }

    void interrupt() {
        if (status == Status.PENDING) status = Status.INTERRUPTED;
    }
}
