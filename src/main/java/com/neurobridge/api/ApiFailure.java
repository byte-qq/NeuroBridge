package com.neurobridge.api;

/** An expected condition the caller can resolve without changing the implementation. */
public final class ApiFailure extends RuntimeException {
    private final String reason;

    public ApiFailure(String reason, String detail) {
        super(detail);
        this.reason = reason;
    }

    public String reason() { return reason; }

    public static ApiFailure find(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof ApiFailure failure) return failure;
            if (current.getCause() == current) break;
        }
        return null;
    }
}
