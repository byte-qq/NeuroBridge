package com.neurobridge.api;

import org.junit.jupiter.api.Test;
import java.util.Comparator;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;

class NearestResultsTest {
    private record Match(int x, int z) {}

    @Test
    void mergesDuplicatesAndKeepsNearestAcrossTypes() {
        var farther = new Match(4, 0);
        var near = new Match(1, 0);
        var middle = new Match(2, 0);
        var all = List.of(farther, near, middle, near, farther);
        var distance = Comparator.comparingInt((Match p) -> p.x() * p.x() + p.z() * p.z());
        assertEquals(List.of(near, middle, farther), NearestResults.ordered(all, distance, 10));
        assertEquals(List.of(near, middle), NearestResults.ordered(all, distance, 2));
        assertEquals(List.of(), NearestResults.ordered(all, distance, 0));
    }
}
