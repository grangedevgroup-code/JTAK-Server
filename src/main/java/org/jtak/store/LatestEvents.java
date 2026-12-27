package org.jtak.store;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.jtak.util.Json;

/** The stored event of every uid, where groups that share nothing have one of their own. */
final class LatestEvents {
    // The events of other groups are saved inside the newest one, where older versions of the server skip them.
    private static final String OTHERS = "others";
    // More sets of groups than this for one uid lose the event that is the oldest.
    private static final int MOST_AUDIENCES = 16;
    private final Collection records;

    LatestEvents(Collection records) {
        this.records = records;
    }

    private static List<Map<String, Object>> split(Map<String, Object> stored) {
        List<Map<String, Object>> found = new ArrayList<>();
        if (stored == null || stored.isEmpty()) {
            return found;
        }
        found.add(stored);
        found.addAll(Json.objects(stored, OTHERS));
        stored.remove(OTHERS);
        return found;
    }

    private static Map<String, Object> joined(List<Map<String, Object>> events) {
        Map<String, Object> newest = events.getFirst();
        if (events.size() > 1) {
            newest.put(OTHERS, events.subList(1, Math.min(events.size(), MOST_AUDIENCES)));
        }
        return newest;
    }

    /** True when one of the events in a record matches. */
    static boolean anyMatches(Map<String, Object> stored, Predicate<Map<String, Object>> matches) {
        return matches.test(stored) || Json.objects(stored, OTHERS).stream().anyMatch(matches);
    }

    /** The stored events of a uid, newest first. */
    List<Map<String, Object>> of(String uid) {
        return split(records.get(uid));
    }

    /** Changes the stored events of a uid in a single step, where the change gives back at least one, newest first. */
    void update(String uid, UnaryOperator<List<Map<String, Object>>> change) {
        records.update(uid, stored -> joined(change.apply(split(stored))));
    }

    /** Removes the matching events of a uid and returns whether there were any. */
    boolean remove(String uid, Predicate<Map<String, Object>> isRemoved) {
        synchronized (records) {
            List<Map<String, Object>> events = of(uid);
            if (!events.removeIf(isRemoved)) {
                return false;
            }
            if (events.isEmpty()) {
                return records.delete(uid);
            }
            records.put(uid, joined(events));
            return true;
        }
    }

    /** The stored events of every uid, newest first for each. */
    Stream<List<Map<String, Object>>> stream() {
        return records.stream().map(LatestEvents::split);
    }

    /** How many uids have an event. */
    int size() {
        return records.size();
    }

    void close() throws IOException {
        records.close();
    }
}
