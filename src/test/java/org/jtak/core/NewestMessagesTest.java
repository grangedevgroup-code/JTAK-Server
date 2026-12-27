package org.jtak.core;

import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The positions and alerts that are kept for whoever connects later. */
class NewestMessagesTest {
    private static final long MEMORY = 1_000_000;
    private static final int MANY = 2000;
    private final NewestMessages kept = new NewestMessages("test", MEMORY);

    private static Client sender(String name) {
        return new Client("tls", name, Identity.anonymous("Blue"), Client.NOWHERE, 1);
    }

    private Message newest(String uid) {
        return kept.newest(uid, any -> true);
    }

    private static Message message(Client from, String uid, int chars) {
        CotEvent event = CotEvent.create(uid, "a-f-G", 60);
        event.detail.add("remarks").text = "x".repeat(chars);
        return new Message(event, from, Set.of("Blue"));
    }

    private List<String> uids() {
        return kept.all().stream().map(m -> m.event.uid).toList();
    }

    @Test
    void onlyTheNewestMessageOfAUidIsKept() {
        Message first = message(null, "A", 1);
        Message second = message(null, "A", 2);
        kept.put(first);
        kept.put(message(null, "B", 1));
        kept.put(second);
        assertEquals(List.of("B", "A"), uids());
        assertSame(second, newest("A"));
        assertFalse(kept.remove(first), "a newer message was removed for an older one");
        assertTrue(kept.remove(second));
        assertNull(newest("A"));
        kept.removeIf(m -> m.event.uid.equals("B"));
        assertEquals(0, kept.size());
    }

    @Test
    void groupsThatShareNothingHaveTheirOwnMessageOfAUid() {
        Message blue = message(null, "A", 1);
        Message red = new Message(blue.event, null, Set.of("Red"));
        kept.put(blue);
        kept.put(red);
        assertEquals(List.of(blue, red), kept.all());
        assertSame(blue, kept.newest("A", m -> m.groups.contains("Blue")));
        assertTrue(kept.removeIf("A", m -> m.groups.contains("Red")));
        assertFalse(kept.removeIf("A", m -> m.groups.contains("Red")));
        assertEquals(List.of(blue), kept.all());
        kept.put(red);
        Message both = new Message(blue.event, null, Set.of("Blue", "Red"));
        kept.put(both);
        assertEquals(List.of(both), kept.all(), "a message for both groups did not take the place of theirs");
    }

    @Test
    void whoeverSendsTheMostLosesTheirOldest() {
        Client quiet = sender("quiet");
        Client busy = sender("busy");
        kept.put(message(null, "SERVER", 10));
        kept.put(message(quiet, "QUIET", 1000));
        try (KeptLog log = new KeptLog(NewestMessages.class)) {
            IntStream.range(0, MANY).forEach(number -> kept.put(message(busy, "BUSY-" + number, 1000)));
            assertTrue(log.has("because they take too much memory"));
        }
        assertTrue(kept.size() > 200 && kept.size() < 400, kept.size() + " messages fit into a megabyte");
        assertEquals(List.of("SERVER", "QUIET"), uids().subList(0, 2));
        assertTrue(newest("BUSY-" + (MANY - 1)) != null && newest("BUSY-0") == null);
    }

    @Test
    void severalWhoSendTooMuchShareTheLoss() {
        Client one = sender("one");
        Client two = sender("two");
        IntStream.range(0, MANY).forEach(number -> {
            kept.put(message(one, "ONE-" + number, 1000));
            kept.put(message(two, "TWO-" + number, 1000));
        });
        long ofOne = kept.all().stream().filter(m -> m.from == one).count();
        assertTrue(ofOne > kept.size() / 3 && ofOne < kept.size() * 2 / 3, ofOne + " of " + kept.size() + " are from one of the two");
        assertTrue(newest("ONE-" + (MANY - 1)) != null && newest("TWO-" + (MANY - 1)) != null);
    }

    @Test
    void aMessageLargerThanAllMemoryIsNotKept() {
        kept.put(message(sender("quiet"), "QUIET", 10));
        kept.put(message(sender("huge"), "HUGE", (int) MEMORY));
        assertEquals(List.of("QUIET"), uids());
        IntStream.range(0, MANY).forEach(number -> kept.put(message(null, "A", 1000)));
        assertEquals(List.of("QUIET", "A"), uids(), "replaced messages still count");
    }
}
