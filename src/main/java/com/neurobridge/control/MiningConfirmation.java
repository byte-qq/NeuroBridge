package com.neurobridge.control;

/** Tracks the client prediction separately from its server-confirmed result. */
public final class MiningConfirmation {
    public enum Status { PENDING, CONFIRMED, REJECTED, INTERRUPTED }

    private Status status = Status.PENDING;
    private boolean predictedAir;

    public Status status() {
        return status;
    }

    boolean canContinue() {
        return status == Status.PENDING && !predictedAir;
    }

    void observe(boolean air, boolean pendingPrediction, boolean originalBlock) {
        if (status != Status.PENDING) return;
        if (pendingPrediction) {
            predictedAir |= air;
            return;
        }
        if (air) {
            status = Status.CONFIRMED;
        } else if (predictedAir || !originalBlock) {
            status = Status.REJECTED;
        }
    }

    void interrupt() {
        if (status == Status.PENDING) status = Status.INTERRUPTED;
    }
}
