package org.jtak.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * The newest message of every uid, where whoever uses the most memory loses the oldest ones when it runs short.
 * Groups that share nothing have a message of their own for the same uid.
 */
final class NewestMessages {
    private static final Logger LOG = Logger.getLogger(NewestMessages.class.getName());
    // A tenth of the memory is freed at once, so that not every message has to look for room.
    private static final int SHARE_FREED = 10;

    private final String what;
    private final long mostBytes;
    // The message that changed longest ago comes first.
    private final Set<Message> changed = new LinkedHashSet<>();
    private final Map<String, List<Message>> byUid = new HashMap<>();
    private long bytes;

    NewestMessages(String what, long mostBytes) {
        this.what = what;
        this.mostBytes = mostBytes;
    }

    /** Keeps a message in place of those it replaces, and returns the others that had to go for it. */
    synchronized List<Message> put(Message m) {
        of(m.event.uid).stream().filter(m::replaces).forEach(this::remove);
        changed.add(m);
        byUid.computeIfAbsent(m.event.uid, uid -> new ArrayList<>(1)).add(m);
        bytes += m.memory();
        return bytes > mostBytes ? makeRoom() : List.of();
    }

    /** The messages of a uid, newest last. */
    synchronized List<Message> of(String uid) {
        return List.copyOf(byUid.getOrDefault(uid, List.of()));
    }

    /** The newest message of a uid among those that match, or null. */
    Message newest(String uid, Predicate<Message> matches) {
        return of(uid).stream().filter(matches).reduce((earlier, later) -> later).orElse(null);
    }

    synchronized List<Message> all() {
        return new ArrayList<>(changed);
    }

    synchronized int size() {
        return changed.size();
    }

    /** Removes a message if it is still one of the newest. */
    synchronized boolean remove(Message m) {
        if (!changed.remove(m)) {
            return false;
        }
        forget(m);
        return true;
    }

    // Takes a message that is no longer listed out of the messages of its uid.
    private void forget(Message m) {
        bytes -= m.memory();
        List<Message> left = byUid.get(m.event.uid);
        left.remove(m);
        if (left.isEmpty()) {
            byUid.remove(m.event.uid);
        }
    }

    /** Removes and returns the message of a uid that this client sent, or returns null. */
    synchronized Message takeFrom(Client sender, String uid) {
        Message m = newest(uid, sent -> sent.from == sender);
        return m != null && remove(m) ? m : null;
    }

    /** Removes the matching messages of a uid and returns whether there were any. */
    synchronized boolean removeIf(String uid, Predicate<Message> isOver) {
        List<Message> over = of(uid).stream().filter(isOver).toList();
        over.forEach(this::remove);
        return !over.isEmpty();
    }

    void removeIf(Predicate<Message> isOver) {
        all().stream().filter(isOver).forEach(this::remove);
    }

    private List<Message> makeRoom() {
        List<Message> dropped = new ArrayList<>();
        long wanted = mostBytes - mostBytes / SHARE_FREED;
        int before = changed.size();
        while (bytes > wanted) {
            Map<Client, Long> bySender = new IdentityHashMap<>();
            changed.forEach(m -> bySender.merge(m.from, m.memory(), Long::sum));
            Map.Entry<Client, Long> greatest = bySender.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
            dropOldest(dropped, greatest.getKey(), Math.max(greatest.getValue() / 2, greatest.getValue() - (bytes - wanted)));
        }
        LOG.warning("dropped the " + dropped.size() + " oldest of " + before + " " + what + " because they take too much memory");
        return dropped;
    }

    // Drops the oldest messages of one sender until the rest takes no more than this.
    private void dropOldest(List<Message> dropped, Client sender, long rest) {
        long left = changed.stream().filter(m -> m.from == sender).mapToLong(Message::memory).sum();
        Iterator<Message> oldest = changed.iterator();
        while (left > rest) {
            Message m = oldest.next();
            if (m.from == sender) {
                oldest.remove();
                dropped.add(m);
                left -= m.memory();
                forget(m);
            }
        }
    }
}
