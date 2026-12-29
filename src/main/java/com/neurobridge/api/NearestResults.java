package com.neurobridge.api;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;

final class NearestResults {
    private NearestResults() {}

    static <T> List<T> ordered(Collection<T> values, Comparator<? super T> nearestFirst, int limit) {
        return values.stream().distinct().sorted(nearestFirst).limit(Math.max(0, limit)).toList();
    }
}
