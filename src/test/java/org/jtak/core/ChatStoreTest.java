package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.jtak.Config;
import org.jtak.cot.CotEvent;
import org.jtak.store.Collection;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Chat for people who were away. */
class ChatStoreTest {
    private static final int LARGE_CHARS = 100_000;

    @TempDir
    Path dir;

    private static void hold(Collection waiting, String uid, String to, Instant until) {
        waiting.put(uid, Json.map("to", to, "xml", CotEvent.create(uid, "b-t-f", 60).toXmlString(), "groups", List.of("Blue"), "everyone", false, "expires", until.toString()));
    }

    @Test
    void chatWaitsForItsReaderAndNotForEver() throws Exception {
        Config config = new Config();
        config.storeForwardChat = true;
        Path file = dir.resolve("pending-chat.jsonl");
        Instant later = Instant.now().plus(Duration.ofDays(1));
        Collection before = new Collection(file);
        hold(before, "too-old", "uid:ANN", Instant.now().minusSeconds(1));
        hold(before, "for-ann", "uid:ANN", later);
        hold(before, "for-her-callsign", "cs:ann", later);
        hold(before, "for-bo", "uid:BO", later);
        before.close();
        Broker broker = new Broker(() -> config);
        DeliveryTest.Received ann = new DeliveryTest.Received();
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false);
        try {
            DeliveryTest.device(broker, "ANN", ann);
            DeliveryTest.await(() -> ann.ids.containsAll(List.of("for-ann", "for-her-callsign")), "the waiting chat did not arrive");
        } finally {
            store.close();
            broker.shutdown();
        }
        assertEquals(List.of(), ann.ids.stream().filter(id -> id.equals("too-old") || id.equals("for-bo")).toList());
        Collection after = new Collection(file);
        assertEquals(List.of("for-ann", "for-her-callsign", "for-bo"), after.keys(), "chat that nobody confirmed was forgotten");
        after.close();
    }

    private static CotEvent receipt(String type, String uid, String messageId) {
        CotEvent receipt = CotEvent.create(uid, type, 60);
        if (!messageId.isEmpty()) {
            receipt.detail.add("__chatreceipt").attr("messageId", messageId);
        }
        return receipt;
    }

    /** A phone that loses its network says no goodbye, so its old connection still looks open when it comes back on a new one. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void chatSentToAPhoneThatVanishedReachesItWhenItComesBack(boolean keepsForAbsent) throws Exception {
        Config config = new Config();
        config.storeForwardChat = keepsForAbsent;
        Broker broker = new Broker(() -> config);
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false);
        try {
            Client sender = DeliveryTest.device(broker, "SENDER", new DeliveryTest.Received());
            DeliveryTest.device(broker, "ANN", new DeliveryTest.Received());
            for (String uid : List.of("GeoChat.SENDER.ANN.one", "GeoChat.SENDER.ANN.two", "three")) {
                broker.receive(sender, chat(uid, "uid", "ANN"));
            }
            broker.receive(sender, chat("by-name", "callsign", "ANN"));
            DeliveryTest.Received back = new DeliveryTest.Received();
            Client phone = DeliveryTest.device(broker, "ANN", back);
            List<String> all = List.of("GeoChat.SENDER.ANN.one", "GeoChat.SENDER.ANN.two", "three", "by-name");
            DeliveryTest.await(() -> back.ids.containsAll(all), "chat to the vanished phone was lost");

            broker.receive(phone, receipt("b-t-f-d", "ANN-receipt", "one"));
            broker.receive(phone, receipt("b-t-f-r", "three", ""));
            broker.receive(phone, receipt("b-t-f-d", "unknown", "never sent"));
            DeliveryTest.Received again = new DeliveryTest.Received();
            DeliveryTest.device(broker, "ANN", again);
            DeliveryTest.await(() -> again.ids.containsAll(List.of("GeoChat.SENDER.ANN.two", "by-name")), "chat without a receipt was lost");
            assertEquals(2, again.ids.stream().filter(all::contains).count(), "chat the phone has was sent again: " + again.ids);
        } finally {
            store.close();
            broker.shutdown();
        }
    }

    private static void wrote(Client device, String id, Instant at) {
        assertTrue(device.unconfirmed.add(id, id));
        device.unconfirmed.written(id, at);
    }

    @Test
    void chatIsForgottenOnceItMustHaveArrived() throws Exception {
        Config config = new Config();
        config.storeForwardChat = true;
        Broker broker = new Broker(() -> config);
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false);
        try {
            Collection waiting = Collection.find(dir, "pending-chat.jsonl");
            Client ann = DeliveryTest.device(broker, "ANN", new DeliveryTest.Received());
            Instant now = Instant.now();
            for (String id : List.of("older", "newer", "old", "just-now", "still-queued")) {
                waiting.put(id, Json.map("to", "uid:ANN", "expires", "2099-01-01T00:00:00Z"));
            }
            wrote(ann, "old", now.minus(Broker.LONGEST_ON_ITS_WAY).minusSeconds(1));
            wrote(ann, "just-now", now.minusSeconds(1));
            assertTrue(ann.unconfirmed.add("still-queued", "still-queued"));
            broker.receive(ann, CotEvent.create("ping", "t-x-c-t", 60));
            assertEquals(List.of("older", "newer", "just-now", "still-queued"), waiting.keys());

            wrote(ann, "older", now.minus(Broker.BROKEN_CONNECTION_ENDS_AFTER).minusSeconds(1));
            wrote(ann, "newer", now.minus(Broker.BROKEN_CONNECTION_ENDS_AFTER).plusSeconds(30));
            broker.sweep();
            assertEquals(List.of("newer", "just-now", "still-queued"), waiting.keys());
        } finally {
            store.close();
            broker.shutdown();
        }
    }

    @Test
    void chatThatDoesNotFitIntoTheQueueWaitsForTheNextConnection() throws Exception {
        Config config = new Config();
        config.storeForwardChat = true;
        Broker broker = new Broker(() -> config);
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false);
        try {
            Client sender = DeliveryTest.device(broker, "SENDER", new DeliveryTest.Received());
            CountDownLatch release = new CountDownLatch(1);
            Client slow = DeliveryTest.device(broker, "ANN", new DeliveryTest.Received() {
                @Override
                public void write(byte[] data, boolean protobuf) {
                    Interruptible.finished(release::await);
                }
            });
            while (slow.send(Message.server(CotEvent.create("filler", "a-n-G", 60)))) {
                assertFalse(slow.isClosed());
            }
            broker.receive(sender, chat("no-room", "uid", "ANN"));
            DeliveryTest.Received back = new DeliveryTest.Received();
            DeliveryTest.device(broker, "ANN", back);
            DeliveryTest.await(() -> back.ids.contains("no-room"), "chat that did not fit was lost");
            release.countDown();
        } finally {
            store.close();
            broker.shutdown();
        }
    }

    @Test
    void chatForADeviceBehindAnotherIsSentToThatOneAndNotKept() throws Exception {
        Config config = new Config();
        config.storeForwardChat = true;
        Broker broker = new Broker(() -> config);
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false);
        try {
            Client sender = DeliveryTest.device(broker, "SENDER", new DeliveryTest.Received());
            DeliveryTest.Received got = new DeliveryTest.Received();
            Client gateway = DeliveryTest.device(broker, "GATEWAY", got);
            broker.receive(gateway, DeliveryTest.position("BEHIND"));
            broker.receive(sender, chat("passed-on", "uid", "BEHIND"));
            DeliveryTest.await(() -> got.ids.contains("passed-on"), "the gateway got nothing to pass on");
            assertEquals(List.of(), Collection.find(dir, "pending-chat.jsonl").keys());
        } finally {
            store.close();
            broker.shutdown();
        }
    }

    /** Anyone may claim any device id, so only the account that a chat was sent to may have it again. */
    @Test
    void someoneElseWithTheSameDeviceIdGetsNoneOfTheChat() throws Exception {
        Config config = new Config();
        Broker broker = new Broker(() -> config);
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false);
        try {
            Client sender = DeliveryTest.device(broker, "SENDER", new DeliveryTest.Received());
            DeliveryTest.device(broker, "ANN", new DeliveryTest.Received());
            broker.receive(sender, chat("private", "uid", "ANN"));
            DeliveryTest.Received stranger = new DeliveryTest.Received();
            DeliveryTest.device(broker, "MALLORY", "ANN", stranger);
            DeliveryTest.Received back = new DeliveryTest.Received();
            DeliveryTest.device(broker, "ann", "ANN", back);
            DeliveryTest.await(() -> back.ids.contains("private"), "chat to the vanished phone was lost");
            assertEquals(List.of(), stranger.ids.stream().filter("private"::equals).toList(), "someone else got the chat");
        } finally {
            store.close();
            broker.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void messagesOfASenderWithOneUidForAllAreAllDelivered(boolean keepsForAbsent) throws Exception {
        Config config = new Config();
        config.storeForwardChat = keepsForAbsent;
        Broker broker = new Broker(() -> config);
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false);
        try {
            Client sender = DeliveryTest.device(broker, "SENDER", new DeliveryTest.Received());
            DeliveryTest.Received first = new DeliveryTest.Received();
            DeliveryTest.device(broker, "ANN", first);
            for (String text : List.of("one", "two", "three")) {
                CotEvent message = chat("BOT", "uid", "ANN");
                message.detail.add("remarks").text = text;
                broker.receive(sender, message);
            }
            DeliveryTest.await(() -> first.ids.stream().filter("BOT"::equals).count() == 3, "a message was taken for an earlier one");
            DeliveryTest.Received back = new DeliveryTest.Received();
            DeliveryTest.device(broker, "ANN", back);
            DeliveryTest.await(() -> back.ids.stream().filter("BOT"::equals).count() == 3, "a message took the place of an earlier one");
        } finally {
            store.close();
            broker.shutdown();
        }
    }

    @Test
    void chatIsNotSentTwiceOnOneConnection() throws Exception {
        Config config = new Config();
        config.storeForwardChat = true;
        Broker broker = new Broker(() -> config);
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false);
        try {
            Client sender = DeliveryTest.device(broker, "SENDER", new DeliveryTest.Received());
            DeliveryTest.Received got = new DeliveryTest.Received();
            Client ann = DeliveryTest.device(broker, "ANN", got);
            broker.receive(sender, chat("once", "uid", "ANN"));
            store.deliver(ann);
            assertTrue(ann.send(Message.server(CotEvent.create("last", "a-n-G", 60))));
            DeliveryTest.await(() -> got.ids.contains("last"), "nothing more was sent");
            assertEquals(1, got.ids.stream().filter("once"::equals).count());
        } finally {
            store.close();
            broker.shutdown();
        }
    }

    private static CotEvent chat(String uid, String... dest) {
        CotEvent chat = CotEvent.create(uid, "b-t-f", 60);
        chat.detail.add("marti").add("dest").attr(dest[0], dest[1]);
        return chat;
    }

    /** Somebody sends large messages to a person who is away, or to a device that never confirms them. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void largeMessagesDoNotUseUpTheMemory(boolean keepsForAbsent) throws Exception {
        Config config = new Config();
        config.storeForwardChat = keepsForAbsent;
        Broker broker = new Broker(() -> config);
        DeliveryTest.Received reader = new DeliveryTest.Received();
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false, 10L * LARGE_CHARS);
        try (KeptLog log = new KeptLog(ChatStore.class)) {
            Client sender = DeliveryTest.device(broker, "SENDER", new DeliveryTest.Received());
            Client ann = DeliveryTest.device(broker, "ANN", reader);
            for (int i = 0; i < 20; i++) {
                CotEvent large = chat("large-" + i, "uid", "ANN");
                large.detail.add("remarks").text = "x".repeat(LARGE_CHARS);
                broker.receive(sender, large);
            }
            DeliveryTest.await(() -> reader.ids.contains("large-19"), "a message was not sent because it could not be kept");
            assertTrue(log.has("too many are waiting: large-10") && !log.has("large-8"), log.lines.toString());
            ann.close();
            reader.ids.clear();
            DeliveryTest.device(broker, "ANN", reader);
            DeliveryTest.await(() -> reader.ids.contains("large-0") && reader.ids.contains("large-8"), "what was kept did not arrive");
            assertFalse(reader.ids.contains("large-10"));
        } finally {
            store.close();
            broker.shutdown();
        }
    }

    @Test
    void onlyChatThatMayWaitIsKept() throws Exception {
        Config config = new Config();
        config.storeForwardChat = false;
        Broker broker = new Broker(() -> config);
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> to.uid.equals("ELSEWHERE"));
        try {
            Client sender = DeliveryTest.device(broker, "SENDER", new DeliveryTest.Received());
            broker.receive(sender, chat("switched-off", "uid", "AWAY"));
            config.storeForwardChat = true;
            CotEvent marker = chat("marker", "uid", "AWAY");
            marker.type = "b-m-p-s-m";
            broker.receive(sender, marker);
            broker.receive(sender, chat("elsewhere", "uid", "ELSEWHERE"));
            broker.receive(sender, chat("by-device", "uid", "AWAY"));
            broker.receive(sender, chat("by-name", "callsign", "Away"));
            Collection waiting = Collection.find(dir, "pending-chat.jsonl");
            assertEquals(List.of("by-device|uid:AWAY", "by-name|cs:Away"), waiting.keys());
            for (int i = waiting.size(); i < 10_000; i++) {
                waiting.put("filler" + i, Json.map("to", "uid:NOBODY", "expires", "2099-01-01T00:00:00Z"));
            }
            broker.receive(sender, chat("one-too-many", "uid", "AWAY"));
            assertEquals(10_000, waiting.size());
            DeliveryTest.Received online = new DeliveryTest.Received();
            DeliveryTest.device(broker, "ONLINE", online);
            broker.receive(sender, chat("not-kept", "uid", "ONLINE"));
            DeliveryTest.await(() -> online.ids.contains("not-kept"), "chat was not sent because it could not be kept");
            assertEquals(10_000, waiting.size());
        } finally {
            store.close();
            broker.shutdown();
        }
    }

    @Test
    void waitingChatOnlyReachesWhoMayReadIt() throws Exception {
        Config config = new Config();
        config.storeForwardChat = true;
        Path file = dir.resolve("pending-chat.jsonl");
        Collection before = new Collection(file);
        Instant later = Instant.now().plus(Duration.ofDays(1));
        hold(before, "damaged", "uid:ANN", later);
        before.put("damaged", Json.map("to", "uid:ANN", "xml", "<event/>", "expires", "some day"));
        hold(before, "for-red", "uid:ANN", later);
        java.util.Map<String, Object> red = before.get("for-red");
        red.put("groups", List.of("Red"));
        before.put("for-red", red);
        hold(before, "for-everyone", "uid:ANN", later);
        java.util.Map<String, Object> all = before.get("for-everyone");
        all.putAll(Json.map("groups", List.of(), "everyone", true));
        before.put("for-everyone", all);
        hold(before, "nameless", "cs:", later);
        before.close();
        Broker broker = new Broker(() -> config);
        DeliveryTest.Received ann = new DeliveryTest.Received();
        ChatStore store = new ChatStore(dir, broker, () -> config, (m, to) -> false);
        try {
            Client full = new Client("tcp", "test", new org.jtak.auth.Identity("ANN", false, java.util.Set.of("Blue"), java.util.Set.of("Blue"), "tcp"), Client.NOWHERE, 0 + 1);
            assertEquals(true, full.send(Message.server(CotEvent.create("fills the queue", "b-t-f", 60))));
            full.uid = "ANN";
            store.deliver(full);
            Collection waiting = Collection.find(dir, "pending-chat.jsonl");
            assertEquals(List.of("for-red", "for-everyone", "nameless"), waiting.keys(), "a message that could not be sent was dropped");
            DeliveryTest.device(broker, "ANN", ann);
            DeliveryTest.await(() -> ann.ids.contains("for-everyone"), "the waiting chat did not arrive");
            assertEquals(List.of("for-red", "for-everyone", "nameless"), waiting.keys(), "chat that nobody confirmed was forgotten");
            assertFalse(ann.ids.contains("for-red"), "chat reached someone outside its group");
        } finally {
            store.close();
            broker.shutdown();
        }
    }
}
