package com.neurobridge.api;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StatusNumbersTest {
    @Test void roundsStatusNumbersWithoutTrailingZeros() {
        assertEquals("8.1", StatusNumbers.oneDecimal(8.097469).toString());
        assertEquals("-6.1", StatusNumbers.oneDecimal(-6.064).toString());
        assertEquals("62", StatusNumbers.oneDecimal(62).toString());
        assertEquals("0", StatusNumbers.oneDecimal(-0.01).toString());
        assertNull(StatusNumbers.oneDecimal(Double.NaN));
    }
}
