package org.jtak.util;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/** Keeps the things that one user may collect to a limited number. */
public final class Oldest {
    private Oldest() {
    }

    /** Leaves at most this many of the entries that belong together, and removes the ones that end first. */
    public static <K, V> void removeAbove(int most, Map<K, V> all, Predicate<V> belongs, Function<V, Instant> end) {
        List<Map.Entry<K, V>> found = all.entrySet().stream().filter(e -> belongs.test(e.getValue()))
                .sorted(Comparator.comparing(e -> end.apply(e.getValue()))).toList();
        found.stream().limit(Math.max(0, found.size() - most)).forEach(e -> all.remove(e.getKey(), e.getValue()));
    }
}
