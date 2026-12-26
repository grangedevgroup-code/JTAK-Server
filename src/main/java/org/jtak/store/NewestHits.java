package org.jtak.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jtak.cot.CotEvent;
import org.jtak.util.MemoryBudget;
import org.jtak.util.Turns;

/** What a search found so far, where the oldest events go when there are too many or they take too much memory. */
final class NewestHits {
    // About what an event takes besides its text, together with its row in an answer.
    static final int HIT_BYTES = 256;

    private final int mostHits;
    private final long mostBytes;
    private final MemoryBudget.Room room;
    private final List<Hit> newerDays = new ArrayList<>();
    private final Set<Object> objectsOfNewerDays = new HashSet<>();
    private final Map<Object, Hit> day = new LinkedHashMap<>();
    private int added;
    // Most events have the same groups and users, which are kept once.
    private final Map<Object, Object> shared = new HashMap<>();
    private long bytes;
    private long held = MemoryBudget.SMALL_BYTES;
    private boolean isCut;

    // An event as text, because it takes several times more memory when it is parsed.
    private record Hit(byte[] xml, Set<String> groups, Instant received, List<String> readers, String user) {
        int bytes() {
            return HIT_BYTES + xml.length;
        }

        History.Entry entry(MemoryBudget.Room one) {
            History.holdFor(xml, one);
            return new History.Entry(CotEvent.parse(xml), groups, received, readers, user);
        }
    }

    NewestHits(int mostHits, long mostBytes, MemoryBudget.Room room) {
        this.mostHits = mostHits;
        this.mostBytes = mostBytes;
        this.room = room;
    }

    /** Adds the next event of the current day. */
    void add(History.Entry entry, String xml) throws IOException {
        put(added++, entry, xml);
    }

    /** Adds the next event of the current day unless a newer day has one of the same object, whose earlier events go. */
    void addNewest(History.Entry entry, String xml) throws IOException {
        String object = entry.event().uid;
        if (!objectsOfNewerDays.contains(object)) {
            put(object, entry, xml);
        }
    }

    private void put(Object key, History.Entry entry, String xml) throws IOException {
        Hit hit = new Hit(xml.getBytes(StandardCharsets.UTF_8), once(entry.groups()), entry.received(), once(entry.readers()), once(entry.user()));
        Hit earlier = day.remove(key);
        bytes += hit.bytes() - (earlier == null ? 0 : earlier.bytes());
        day.put(key, hit);
        Iterator<Hit> oldest = day.values().iterator();
        while (size() > mostHits || bytes > mostBytes && size() > 1) {
            bytes -= oldest.next().bytes();
            oldest.remove();
            isCut = true;
        }
        if (bytes > held) {
            held = Math.max(bytes, Math.min(mostBytes, bytes * 2));
            room.resize(held);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T once(T value) {
        return value == null ? null : (T) shared.computeIfAbsent(value, same -> same);
    }

    /** Goes on with the day before. */
    void nextOlderDay() {
        newerDays.addAll(0, day.values());
        day.keySet().stream().filter(String.class::isInstance).forEach(objectsOfNewerDays::add);
        day.clear();
    }

    private int size() {
        return newerDays.size() + day.size();
    }

    /** True when nothing older can be added any more. */
    boolean isFull() {
        return isCut || size() >= mostHits;
    }

    /** True when events are missing because of their size. */
    boolean isShortened() {
        return isCut && size() < mostHits;
    }

    /** All events that were kept, oldest first and each parsed whenever it is asked for. */
    List<History.Entry> entries() {
        nextOlderDay();
        MemoryBudget.Room one = room.part();
        Turns turns = new Turns();
        return new AbstractList<>() {
            @Override
            public History.Entry get(int index) {
                turns.next();
                return newerDays.get(index).entry(one);
            }

            @Override
            public int size() {
                return newerDays.size();
            }
        };
    }
}
