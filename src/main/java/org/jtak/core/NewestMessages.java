package org.jtak.core;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.logging.Logger;

/** The newest message of every uid, where whoever uses the most memory loses the oldest ones when it runs short. */
final class NewestMessages {
    private static final Logger LOG = Logger.getLogger(NewestMessages.class.getName());
    // A tenth of the memory is freed at once, so that not every message has to look for room.
    private static final int SHARE_FREED = 10;

    private final String what;
    private final long mostBytes;
    // The message that changed longest ago comes first.
    private final Map<String, Message> byUid = new LinkedHashMap<>();
    private long bytes;

    NewestMessages(String what, long mostBytes) {
        this.what = what;
        this.mostBytes = mostBytes;
    }

    /** Keeps a message and returns those that had to go for it. */
    List<Message> put(Message m) {
        return put(m, earlier -> true);
    }

    /** Keeps a message, unless there is an earlier one that it may not replace, and returns those that had to go for it. */
    synchronized List<Message> put(Message m, Predicate<Message> mayReplace) {
        Message earlier = byUid.get(m.event.uid);
        if (earlier != null && !mayReplace.test(earlier)) {
            return List.of();
        }
        if (earlier != null) {
            remove(earlier);
        }
        byUid.put(m.event.uid, m);
        bytes += m.memory();
        return bytes > mostBytes ? makeRoom() : List.of();
    }

    synchronized Message get(String uid) {
        return byUid.get(uid);
    }

    synchronized List<Message> all() {
        return new ArrayList<>(byUid.values());
    }

    synchronized int size() {
        return byUid.size();
    }

    /** Removes a message if it is still the newest one of its uid. */
    synchronized boolean remove(Message m) {
        boolean isRemoved = byUid.remove(m.event.uid, m);
        if (isRemoved) {
            bytes -= m.memory();
        }
        return isRemoved;
    }

    /** Removes and returns the message of a uid if this client sent it, or returns null. */
    synchronized Message takeFrom(Client sender, String uid) {
        Message m = byUid.get(uid);
        return m != null && m.from == sender && remove(m) ? m : null;
    }

    void removeIf(Predicate<Message> isOver) {
        all().stream().filter(isOver).forEach(this::remove);
    }

    private List<Message> makeRoom() {
        List<Message> dropped = new ArrayList<>();
        long wanted = mostBytes - mostBytes / SHARE_FREED;
        int before = byUid.size();
        while (bytes > wanted) {
            Map<Client, Long> bySender = new IdentityHashMap<>();
            byUid.values().forEach(m -> bySender.merge(m.from, m.memory(), Long::sum));
            Map.Entry<Client, Long> greatest = bySender.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
            dropOldest(dropped, greatest.getKey(), Math.max(greatest.getValue() / 2, greatest.getValue() - (bytes - wanted)));
        }
        LOG.warning("dropped the " + dropped.size() + " oldest of " + before + " " + what + " because they take too much memory");
        return dropped;
    }

    // Drops the oldest messages of one sender until the rest takes no more than this.
    private void dropOldest(List<Message> dropped, Client sender, long rest) {
        long left = byUid.values().stream().filter(m -> m.from == sender).mapToLong(Message::memory).sum();
        Iterator<Message> oldest = byUid.values().iterator();
        while (left > rest) {
            Message m = oldest.next();
            if (m.from == sender) {
                oldest.remove();
                dropped.add(m);
                left -= m.memory();
                bytes -= m.memory();
            }
        }
    }
}
