package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** People who write from the web page stay known to the devices they wrote to. */
class WebContactsTest {
    private static final Set<String> BLUE = Set.of("Blue");
    private final Config config = new Config();
    @TempDir
    Path dir;

    private static Identity person(String name) {
        return new Identity(name, false, BLUE, BLUE, "basic");
    }

    private static void writes(Broker broker, String name, String room) {
        writes(broker, null, name, room);
    }

    private static void writes(Broker broker, Client otherServer, String name, String room) {
        Message announcement = new Message(GeoChat.contact(name, person(name).webUid(), room), otherServer, BLUE);
        announcement.noCache = true;
        broker.publish(announcement);
    }

    private static List<String> peopleTold(Broker broker, String device) throws Exception {
        DeliveryTest.Received received = new DeliveryTest.Received();
        String last = "sent after all contacts to " + device;
        broker.onIdentified(c -> c.send(new Message(CotEvent.create(last, "t-x-c-t", 60), null, BLUE)));
        DeliveryTest.device(broker, device, received);
        DeliveryTest.await(() -> received.ids.contains(last), "the device was told nothing");
        return received.ids.stream().filter(id -> id.startsWith(Identity.WEB_UID_PREFIX)).sorted().toList();
    }

    @Test
    void returningDevicesHearAgainWhoWroteToThem() throws Exception {
        String toAnn = person("writes to ann").webUid();
        String toAll = person("writes to all").webUid();
        Broker first = new Broker(() -> config);
        WebContacts contacts = new WebContacts(dir, first);
        writes(first, "writes to ann", "ANN");
        writes(first, "writes to all", GeoChat.ALL);
        contacts.close();
        first.shutdown();

        Broker afterRestart = new Broker(() -> config);
        WebContacts loaded = new WebContacts(dir, afterRestart);
        try {
            assertEquals(List.of(toAnn, toAll).stream().sorted().toList(), peopleTold(afterRestart, "ANN"));
            assertEquals(List.of(toAll), peopleTold(afterRestart, "BO"));
        } finally {
            loaded.close();
            afterRestart.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cluster", "federate"})
    void peopleOnOtherServersAreAnnouncedToo(String kind) throws Exception {
        Broker broker = new Broker(() -> config);
        WebContacts contacts = new WebContacts(dir, broker);
        try {
            Client otherServer = new Client(kind, "test", person("other server"), new DeliveryTest.Received(), 100);
            writes(broker, otherServer, "far away", "ANN");
            assertEquals(List.of(person("far away").webUid()), peopleTold(broker, "ANN"));
        } finally {
            contacts.close();
            broker.shutdown();
        }
    }

    @Test
    void theOldestContactMakesRoomWhenTooManyAreKept() throws Exception {
        Path file = dir.resolve("web-contacts.jsonl");
        String later = Instant.now().plus(Duration.ofDays(1)).toString();
        Files.write(file, IntStream.range(0, WebContacts.MAX_CONTACTS)
                .mapToObj(i -> Json.write(Json.map("k", "contact-" + i, "v", Json.map("device", "OTHER", "expires", later)))).toList());
        Broker broker = new Broker(() -> config);
        WebContacts contacts = new WebContacts(dir, broker);
        writes(broker, "newest", "ANN");
        assertEquals(WebContacts.MAX_CONTACTS, Collection.find(dir, "web-contacts.jsonl").size(), "the first contact too many was simply added");
        writes(broker, "newest", "ANN");
        contacts.close();
        broker.shutdown();
        Collection after = new Collection(file);
        assertEquals(WebContacts.MAX_CONTACTS, after.size());
        assertFalse(after.has("contact-0"), "the oldest contact stayed");
        assertTrue(after.has("contact-1"), "more than one contact was dropped");
        assertTrue(after.has(person("newest").webUid() + "|ANN"), "the newest contact was not kept");
        after.close();
    }

    @Test
    void oldContactsAndPretendersAreNotAnnounced() throws Exception {
        String old = person("long ago").webUid();
        Collection before = new Collection(dir.resolve("web-contacts.jsonl"));
        before.put("old", Json.map("device", "", "xml", GeoChat.contact("long ago", old, GeoChat.ALL).toXmlString(),
                "groups", List.of("Blue"), "everyone", false, "expires", Instant.now().minus(Duration.ofSeconds(1)).toString()));
        before.close();
        Broker broker = new Broker(() -> config);
        WebContacts contacts = new WebContacts(dir, broker);
        try {
            Client pretender = DeliveryTest.device(broker, "PRETENDER", new DeliveryTest.Received());
            broker.receive(pretender, GeoChat.contact("false name", person("somebody").webUid(), "ANN"));
            assertEquals(List.of(), peopleTold(broker, "ANN"));
        } finally {
            contacts.close();
            broker.shutdown();
        }
        Collection after = new Collection(dir.resolve("web-contacts.jsonl"));
        assertFalse(after.has("old"), "an expired contact was kept");
        assertEquals(0, after.size());
        after.close();
    }
}
