package com.neurobridge.api;

import java.util.function.Supplier;

/** Client confined. A refusal also blocks fallback, cursor recovery and grid cleanup clicks. */
final class CraftGate {
    private final Supplier<String> live;
    private final Supplier<String> snapshot;
    private final Supplier<String> empty;
    private final Runnable onAttempt;
    private boolean started;
    private volatile boolean mayHaveMutated;
    private String refusal;

    CraftGate(Supplier<String> live, Supplier<String> snapshot, Supplier<String> empty) {
        this(live, snapshot, empty, () -> {});
    }

    CraftGate(Supplier<String> live, Supplier<String> snapshot, Supplier<String> empty, Runnable onAttempt) {
        this.live = live;
        this.snapshot = snapshot;
        this.empty = empty;
        this.onAttempt = onAttempt;
    }

    boolean mayHaveMutated() {
        return mayHaveMutated;
    }

    String check() {
        if (refusal == null) refusal = live.get();
        return refusal;
    }

    String beforeOpen() {
        if (check() == null) refusal = empty.get();
        if (refusal == null) refusal = snapshot.get();
        return refusal;
    }

    // Invoke in the sending callback, only once the packet/click can actually be issued.
    boolean dispatch(Runnable send) {
        if (!started) {
            if (beforeOpen() != null) return false;
        } else if (check() == null) {
            refusal = empty.get();
        }
        if (refusal != null) return false;
        mayHaveMutated = true;
        onAttempt.run();
        send.run();
        started = true;
        return true;
    }

    // Source selection may fail before the first send. Check the original snapshot
    // before sampling progress or replacing it with a diagnostic snapshot.
    String beforeFailureSample() {
        return started ? check() : beforeOpen();
    }
}
