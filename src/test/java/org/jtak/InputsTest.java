package org.jtak;

import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLSocket;
import org.jtak.core.Inputs;
import org.jtak.net.ConnectionGuard;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Extra listeners an administrator adds, and the settings that are refused. */
class InputsTest {
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static Map<String, Object> input(String name, String protocol, int port, Object... more) {
        Map<String, Object> def = Json.map("name", name, "protocol", protocol, "port", port, "enabled", true);
        def.putAll(Json.map(more));
        return def;
    }

    private static String problem(Map<String, Object> def) {
        return String.valueOf(live.server.inputs.validate(def, null));
    }

    @Test
    void settingsThatCannotWorkAreExplained() throws Exception {
        int port = ServerTest.freePort();
        Inputs in = live.server.inputs;
        in.save(input("radio", "udp", port), null);
        assertTrue(problem(input("", "tcp", port)).startsWith("a name of up to 100"));
        assertTrue(problem(input("a/b", "tcp", port)).startsWith("a name of up to 100"));
        assertTrue(problem(input("x", "carrier pigeon", port)).startsWith("protocol must be one of"));
        assertEquals("port must be between 1 and 65535", problem(input("x", "tcp", 0)));
        assertTrue(problem(input("x", "tls", live.config.tlsPort)).contains("built-in listener"));
        assertEquals("another input or data feed already uses that name or id", problem(input("RADIO", "tcp", port)));
        assertEquals("port " + port + " is already used by radio", problem(input("x", "udp", port)));
        assertEquals("null", problem(input("x", "tcp", port)), "TCP and UDP may share a port number");
        for (String group : List.of("10.0.0.1", "no such group address", "")) {
            assertEquals("a multicast input needs a multicast group address", problem(input("x", "mcast", port + 1, "group", group)));
        }
        assertEquals("invalid group name a\nb", problem(input("x", "tcp", port, "filterGroups", List.of("a\nb"))));
        assertTrue(in.delete(in.find("radio", false)));
        assertNull(in.find("radio", false));
    }

    @Test
    void everyKindOfListenerOpensAndCloses() throws Exception {
        Inputs in = live.server.inputs;
        for (String protocol : List.of("tcp", "stcp", "tls", "ssl", "udp", "mcast")) {
            Map<String, Object> def = in.save(input("test " + protocol, protocol, ServerTest.freePort(), "group", "239.2.3.99"), null);
            assertTrue(in.running(def), protocol + " did not start");
            def.put("enabled", false);
            assertTrue(!in.running(in.save(def, Inputs.keyOf(def))), protocol + " did not stop");
        }
        assertTrue(in.inputs().size() >= 6);
    }

    @Test
    void aRenamedInputKeepsItsPort() throws Exception {
        Inputs in = live.server.inputs;
        Map<String, Object> before = in.save(input("before", "tcp", ServerTest.freePort()), null);
        Map<String, Object> after = new java.util.LinkedHashMap<>(before);
        after.put("name", "after");
        assertNull(in.validate(after, Inputs.keyOf(before)));
        in.save(after, Inputs.keyOf(before));
        assertNull(in.find("before", false));
        assertTrue(in.running(in.find("after", false)), "the renamed input could not open its own port");
    }

    @Test
    void aFeedIsKnownByItsId() {
        Inputs in = live.server.inputs;
        in.save(Json.map("kind", "feed", "uuid", "feed-1", "name", "Weather", "type", "API"), null);
        assertEquals("Weather", in.feedName("feed-1"));
        assertNull(in.feedName("Weather"), "a name is not an id");
        assertNull(in.feedName(null));
        assertNotNull(in.find("weather", true));
        assertNull(in.find("weather", false));
    }

    private static ServerTest.TakClient sender(int port, String user, CertAuthority.Issued own) throws Exception {
        live.addUser(user, false, "Blue");
        live.server.directory.recordCert(own.cert(), user, "", "test");
        SSLSocket s = (SSLSocket) Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(live.server.ca.cert()))
                .getSocketFactory().createSocket("127.0.0.1", port);
        s.startHandshake();
        return new ServerTest.TakClient(s);
    }

    /** The senders of a feed are not in the list of connected devices, so ending those does not end them. */
    @Test
    void aSecureFeedStopsWhenItsSenderIsShutOut() throws Exception {
        int port = ServerTest.freePort();
        Map<String, Object> feed = live.server.inputs.save(input("Guarded", "tls", port, "kind", "feed", "uuid", "guarded", "type", "Streaming"), null);
        assertTrue(live.server.inputs.running(feed));
        try (ServerTest.TakClient watcher = live.device(LiveServer.BLUE, "FEED-WATCHER", "Watcher")) {
            for (String how : List.of("revoked", "disabled", "deleted")) {
                CertAuthority.Issued own = live.server.ca.issueClient(how, Duration.ofDays(1));
                try (ServerTest.TakClient sender = sender(port, how, own)) {
                    sender.send(LiveServer.event(how, "a-n-G", 1, 2));
                    assertEquals(how, watcher.next("a-n-G", 10_000).uid);
                    switch (how) {
                        case "revoked" -> assertTrue(live.server.directory.revoke(own.cert().getSerialNumber().toString(16)));
                        case "disabled" -> live.server.directory.setDisabled(how, true);
                        default -> assertTrue(live.server.directory.deleteUser(how));
                    }
                    sender.send(LiveServer.event(how + "-after", "a-n-G", 1, 2));
                    assertNull(watcher.next("a-n-G", 700), "a sender that was " + how + " still feeds the server");
                    assertTrue(sender.reading.join(Duration.ofSeconds(5)), "the connection of a sender that was " + how + " stayed open");
                }
            }
        }
    }

    @Test
    void aSecureInputWaitsForTheServerCertificate(@TempDir Path dir) throws Exception {
        Inputs early = new Inputs(dir, live.server.broker, live.server.directory, live.server::config, () -> null, "test", ConnectionGuard.uncapped());
        try {
            early.start();
            Map<String, Object> saved = early.save(input("Early", "tls", ServerTest.freePort()), null);
            assertFalse(early.running(saved));
            assertTrue(early.stats(saved).error().contains("the server certificate is not ready"));
        } finally {
            early.close();
        }
    }

    @Test
    void aSenderToAFeedMayUseTheTakProtocol() throws Exception {
        int port = ServerTest.freePort();
        live.server.inputs.save(input("Asked", "tcp", port, "kind", "feed", "uuid", "asked", "type", "Streaming", "filterGroups", List.of("Blue")), null);
        try (ServerTest.TakClient watcher = live.device(LiveServer.BLUE, "ASK-WATCHER", "Watcher"); ServerTest.TakClient sender = new ServerTest.TakClient(new java.net.Socket("127.0.0.1", port))) {
            org.jtak.cot.CotEvent question = org.jtak.cot.CotEvent.create("ask", "t-x-takp-q", 60);
            question.detail.add("TakControl").add("TakRequest").attr("version", "1");
            sender.send(question.toXmlString());
            org.junit.jupiter.api.Assertions.assertNotNull(sender.next("t-x-takp-r", 10_000), "the question for the TAK protocol was not answered");
            sender.out.write(org.jtak.proto.TakProto.streamFrame(org.jtak.proto.TakProto.encodeEvent(org.jtak.cot.CotEvent.parse(LiveServer.event("IN-PROTOBUF", "a-n-G", 1, 2)))));
            sender.out.flush();
            assertEquals("IN-PROTOBUF", watcher.next("a-n-G", 10_000).uid);
        }
    }

    @Test
    void savingTheMessagingSettingsKeepsHowLongTheHistoryStays() throws Exception {
        int before = live.server.config().historyDays;
        live.server.changeConfig(c -> c.historyDays = 3);
        live.expect(200, LiveServer.ADMIN, "PUT", "/Marti/api/inputs/config", LiveServer.json("latestSA", true, "archive", true), "\"archive\":true");
        assertEquals("true 3", live.server.config().saveHistory + " " + live.server.config().historyDays);
        live.server.changeConfig(c -> c.historyDays = before);
    }

    @Test
    void aFeedPassesOnNoPings() throws Exception {
        int port = ServerTest.freePort();
        live.server.inputs.save(input("Pinging", "tcp", port, "kind", "feed", "uuid", "pinging", "type", "Streaming", "filterGroups", List.of("Blue")), null);
        try (ServerTest.TakClient watcher = live.device(LiveServer.BLUE, "PING-WATCHER", "Watcher"); ServerTest.TakClient sender = new ServerTest.TakClient(new java.net.Socket("127.0.0.1", port))) {
            sender.send(LiveServer.event("PING", "t-x-c-t", 0, 0));
            sender.send(LiveServer.event("VERSION", "t-x-takp-v", 0, 0));
            sender.send(LiveServer.event("AFTER-PING", "a-n-G", 1, 2));
            assertEquals("AFTER-PING", watcher.next("a-n-G", 10_000).uid);
            assertNull(watcher.next("t-x-c-t", 300));
            assertEquals(List.of("a-n-G"), live.server.inputs.stats(live.server.inputs.find("Pinging", true)).json("pinging").get("dataFeedCotTypes"));
        }
    }

    @Test
    void portsAreSharedOnlyWhereThatWorks() throws Exception {
        Inputs in = live.server.inputs;
        int port = ServerTest.freePort();
        in.save(input("group one", "mcast", port, "group", "239.2.3.97"), null);
        in.save(input("plain one", "tcp", port), null);
        assertEquals("null", problem(input("x", "mcast", port, "group", "239.2.3.98")));
        assertEquals("port " + port + " is already used by group one", problem(input("x", "udp", port)));
        assertEquals("port " + port + " is already used by plain one", problem(input("x", "tls", port)));
        assertEquals("null", problem(input("x", "udp", port + 1)));
        in.delete(in.find("group one", false));
        in.save(input("radio two", "udp", port), null);
        assertEquals("port " + port + " is already used by radio two", problem(input("x", "mcast", port, "group", "239.2.3.98")));
        for (String name : List.of("radio two", "plain one")) {
            in.delete(in.find(name, false));
        }
        assertEquals("port must be between 1 and 65535", problem(input("x", "tcp", 65536)));
        assertTrue(problem(input("x".repeat(101), "tcp", port)).startsWith("a name of up to 100"));
        assertEquals("null", problem(input("x".repeat(100), "tcp", port)));
        boolean before = live.server.config().multicastEnabled;
        int multicastPort = live.server.config().multicastPort;
        try {
            for (boolean enabled : new boolean[] {true, false}) {
                live.server.config().multicastEnabled = enabled;
                live.server.config().multicastPort = port;
                assertEquals(enabled ? "port " + port + " is already used by a built-in listener" : "null", problem(input("x", "udp", port)));
            }
        } finally {
            live.server.config().multicastEnabled = before;
            live.server.config().multicastPort = multicastPort;
        }
    }

    @Test
    void theHardenedProfileOpensOnlyEncryptedInputs() throws Exception {
        Inputs in = live.server.inputs;
        live.server.config().hardened = true;
        try {
            for (String protocol : List.of("tcp", "udp", "tls", "ssl")) {
                Map<String, Object> def = in.save(input("strict " + protocol, protocol, ServerTest.freePort()), null);
                assertEquals(List.of("tls", "ssl").contains(protocol), in.running(def) && in.stats(def).error().isEmpty(), protocol);
                in.delete(def);
            }
        } finally {
            live.server.config().hardened = false;
        }
    }

    @Test
    void aFeedThatIsNotArchivedStaysOutOfTheHistory() throws Exception {
        int port = ServerTest.freePort();
        live.server.inputs.save(input("Passing", "tcp", port, "kind", "feed", "uuid", "passing", "type", "Streaming", "archive", false, "filterGroups", List.of("Blue")), null);
        try (ServerTest.TakClient watcher = live.device(LiveServer.BLUE, "PASS-WATCHER", "Watcher"); ServerTest.TakClient sender = new ServerTest.TakClient(new java.net.Socket("127.0.0.1", port))) {
            sender.send(LiveServer.event("PASSING-1", "a-n-G", 1, 2));
            assertEquals("PASSING-1", watcher.next("a-n-G", 10_000).uid);
            live.get(LiveServer.BLUE, "/api/cot/history?uid=PASSING-1", "[]");
        }
    }

    @Test
    void bothNamesForAnEncryptedInputAskForACertificate() throws Exception {
        for (String protocol : List.of("tls", "ssl", "tcp")) {
            Map<String, Object> def = live.server.inputs.save(input("shown " + protocol, protocol, ServerTest.freePort()), null);
            String all = live.get(LiveServer.ADMIN, "/Marti/api/inputs");
            String mine = all.substring(all.indexOf("\"shown " + protocol + "\""));
            assertTrue(mine.substring(mine.indexOf("\"auth\"")).startsWith(protocol.equals("tcp") ? "\"auth\":\"ANONYMOUS\"" : "\"auth\":\"X_509\""), mine);
            live.server.inputs.delete(def);
        }
    }
}
