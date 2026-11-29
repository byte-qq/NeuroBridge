package com.neurobridge.api;

import java.math.BigDecimal;

/** Numeric formatting for display-only status fields. */
public final class StatusNumbers {
    private StatusNumbers() {}

    public static Number oneDecimal(double value) {
        if (!Double.isFinite(value)) return null;
        return BigDecimal.valueOf(Math.round(value * 10), 1).stripTrailingZeros();
    }
}
