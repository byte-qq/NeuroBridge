package com.neurobridge.api;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ApiFailureTest {
    @Test
    void findsExpectedFailuresThroughThreadWrappers() {
        ApiFailure failure = new ApiFailure("blocked", "Open a furnace first");
        assertSame(failure, ApiFailure.find(new RuntimeException(new RuntimeException(failure))));
        assertEquals("blocked", failure.reason());
        assertEquals("Open a furnace first", failure.getMessage());
    }

    @Test
    void doesNotConvertProgrammingErrors() {
        assertNull(ApiFailure.find(new IllegalArgumentException("bad program")));
        assertNull(ApiFailure.find(null));
    }
}
