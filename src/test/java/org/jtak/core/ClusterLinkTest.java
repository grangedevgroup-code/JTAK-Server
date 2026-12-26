package org.jtak.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jtak.Server;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.Outbox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The queue of messages that wait for another node of a cluster. */
class ClusterLinkTest {
    static final int QUEUE = 8192;
    private static final int LARGE_CHARS = 4 << 20;

    /** Queues messages without content until this many wait. */
    static void fill(Cluster.Link link, int count) {
        while (link.out.size() < count) {
            assertTrue(link.out.offer(new Outbox.Sized<>("{}", 1)));
        }
    }

    /** Takes everything that waits for the other node. */
    static List<String> messages(Cluster.Link link) {
        List<String> all = new ArrayList<>();
        for (Outbox.Sized<String> next = link.out.poll(); next != null; next = link.out.poll()) {
            all.add(next.value);
        }
        return all;
    }

    @Test
    void aNodeThatFallsBehindIsDropped() {
        Cluster.Link link = new Cluster.Link("n-1", "One", "");
        for (int i = 0; i < QUEUE; i++) {
            assertTrue(link.send("{}"), "message " + i + " was refused");
        }
        assertFalse(link.send("{}"), "a message was queued without room");
        assertTrue(link.done.get(), "the link of a slow node stayed open");
        messages(link);
        assertFalse(link.send("{}"), "a message was queued on a link that ended");
        assertFalse(link.sendWaiting("{}"), "a message waited for a link that ended");
    }

    /** The same text is sent again and again, so that the test itself needs little memory. */
    @Test
    void largeMessagesForANodeThatStoppedReadingDoNotUseUpTheMemory() throws Exception {
        String large = "x".repeat(LARGE_CHARS);
        long most = Runtime.getRuntime().maxMemory() / 2;
        Cluster.Link stuck = new Cluster.Link("n-1", "One", "");
        long queued = 0;
        while (stuck.send(large)) {
            queued += LARGE_CHARS;
        }
        stuck.out.close();
        assertTrue(queued > 0 && queued < most, queued + " characters wait for one node");
        Cluster.Incoming slow = new Cluster.Incoming();
        long read = 0;
        while (slow.add(Map.of("v", large), LARGE_CHARS, Duration.ZERO)) {
            read += LARGE_CHARS;
        }
        slow.close();
        assertTrue(read > 0 && read < most, read + " characters read from a node wait to be handled");
    }

    @Test
    void aWaitForRoomEndsWithItsThread() throws Exception {
        Cluster.Link link = new Cluster.Link("n-1", "One", "");
        fill(link, QUEUE);
        boolean[] sent = {true};
        Thread sender = Thread.ofVirtual().start(() -> sent[0] = link.sendWaiting("{}"));
        sender.interrupt();
        assertTrue(sender.join(Duration.ofSeconds(10)), "the wait went on");
        assertFalse(sent[0]);
    }

    /** A cluster link stands for the other node's devices, so nothing may be sent through its client. */
    @Test
    void theClientOfALinkSwallowsWhatItIsSent() throws Exception {
        Client client = new Cluster.Link("n-1", "One", "").client;
        client.start();
        client.send(Message.server(org.jtak.cot.CotEvent.create("A-1", "a-f-G", 60)));
        long until = System.currentTimeMillis() + 10_000;
        while (client.sent.get() == 0 && System.currentTimeMillis() < until) {
            Thread.sleep(10);
        }
        client.close();
        assertTrue(client.sent.get() == 1 && client.isClosed(), Map.of("sent", client.sent, "closed", client.isClosed()).toString());
    }

    /** A node that leaves while it is told about deletions must not hold up the thread that tells it. */
    @Test
    @Timeout(60)
    void aNodeThatLeavesWhileItIsToldAboutDeletionsIsLetGo(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("config.json"), Json.write(Json.map("cluster", Json.map("enabled", true, "secret", "cluster-secret-for-tests"))));
        try (Server server = new Server(dir, "test")) {
            server.cluster.start();
            server.directory.putUser("stays", "long-enough-1", false, List.of(), List.of());
            server.directory.putUser("goes", "long-enough-1", false, List.of(), List.of());
            server.directory.deleteUser("goes");
            Cluster.Link link = new Cluster.Link("n-1", "One", "");
            fill(link, QUEUE);
            int users = org.jtak.store.Collection.find(dir.resolve("db"), "users.jsonl").size();
            Thread sender = Thread.ofVirtual().start(() -> server.cluster.snapshot(link));
            for (int i = 0; i < users; i++) {
                link.out.poll();
                Interruptible.pauseUntil(Duration.ofSeconds(10), () -> link.out.size() == QUEUE);
            }
            assertTrue(sender.isAlive(), "nothing was left to say about deletions");
            sender.interrupt();
            assertTrue(sender.join(Duration.ofSeconds(10)), "the thread still waits for the node that left");
            assertFalse(messages(link).stream().anyMatch(m -> m.contains("\"d\":true")), "the deletion was sent to a full queue");
        }
    }

    /** What a link sent and whether its connection was closed, with something to do at each message. */
    private static final class MadeUpWire implements Cluster.Wire {
        interface OnSend {
            void sent(String text) throws IOException;
        }

        final List<String> sent = new ArrayList<>();
        final OnSend onSend;
        int closed;

        MadeUpWire(OnSend onSend) {
            this.onSend = onSend;
        }

        @Override
        public void sendText(String text) throws IOException {
            sent.add(text);
            onSend.sent(text);
        }

        @Override
        public void close() {
            closed++;
        }
    }

    @Test
    void theQueueIsSentUntilTheLinkEnds() {
        Cluster.Link link = new Cluster.Link("n-1", "One", "");
        link.send("first");
        link.send("second");
        link.send("too late");
        MadeUpWire wire = new MadeUpWire(text -> link.done.set(text.equals("second")));
        Cluster.sendQueued(link, wire, Duration.ofSeconds(10));
        assertEquals(List.of("first", "second"), wire.sent);
        assertEquals(1, wire.closed, "the connection of a link that ended");
    }

    @Test
    void aLinkThatCannotBeWrittenToEnds() {
        Cluster.Link link = new Cluster.Link("n-1", "One", "");
        MadeUpWire wire = new MadeUpWire(text -> {
            throw new IOException("the other side is gone");
        });
        Cluster.sendQueued(link, wire, Duration.ofMillis(1));
        assertEquals(List.of("{\"t\":\"ping\"}"), wire.sent, "a quiet link is tried with a ping");
        assertTrue(link.done.get(), "the link went on without its connection");
        assertEquals(1, wire.closed);
    }

    @Test
    void aQuietLinkEndsWithItsThread() throws Exception {
        Cluster.Link link = new Cluster.Link("n-1", "One", "");
        MadeUpWire wire = new MadeUpWire(text -> { });
        Thread writer = Thread.ofPlatform().start(() -> Cluster.sendQueued(link, wire, Duration.ofMinutes(5)));
        writer.interrupt();
        assertTrue(writer.join(Duration.ofSeconds(10)), "the writer went on");
        assertEquals(List.of(), wire.sent);
        assertTrue(link.done.get());
        assertEquals(1, wire.closed);
    }
}
