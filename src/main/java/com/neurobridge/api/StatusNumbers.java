package com.neurobridge.api;

import java.math.BigDecimal;

/** Numeric formatting for display-only status fields. */
public final class StatusNumbers {
    private StatusNumbers() {}

    public static Number oneDecimal(double value) {
        if (!Double.isFinite(value)) return null;
        long tenths = Math.round(value * 10);
        if (tenths % 10 == 0) return tenths / 10;
        return BigDecimal.valueOf(tenths, 1);
    }
}
