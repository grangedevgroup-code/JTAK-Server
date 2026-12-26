package org.jtak.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.mesh.Meshtastic;
import org.jtak.mqtt.Packets;
import org.jtak.net.ConnectionGuard;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the mesh bridge takes from radios, and what it sends to them. */
class MeshRulesTest {
    private static final long GATEWAY = 7;
    private static final long RADIO = 0x1234;
    private static final int LAT = 470400000;
    private static final int LON = -1229000000;
    private static final byte[] KEY = Meshtastic.parseKey("AQ==");
    private static final byte[] OTHER_KEY = Meshtastic.parseKey("AAECAwQFBgcICQoLDA0ODw==");
    @TempDir
    private Path dir;
    private final Config config = new Config();
    private final Broker tak = new Broker(() -> config);
    private final List<CotEvent> shown = new CopyOnWriteArrayList<>();
    private Directory directory;
    private MeshBridge mesh;
    private long nextId = 1;

    @BeforeEach
    void start() throws Exception {
        directory = new Directory(dir, () -> config);
        mesh = new MeshBridge(tak, directory, () -> config, ConnectionGuard.uncapped());
        tak.addListener(m -> shown.add(m.event));
    }

    @AfterEach
    void stop() throws Exception {
        mesh.close();
        tak.shutdown();
        directory.close();
    }

    private MeshBridge.Run run(Object... more) {
        Map<String, Object> cfg = new LinkedHashMap<>(Json.map("nodeNum", GATEWAY, "channels", List.of(Json.map("name", "LongFast", "key", "AQ=="))));
        cfg.putAll(Json.map(more));
        return mesh.new Run(cfg);
    }

    private static Meshtastic.Data data(int port, byte[] payload) {
        Meshtastic.Data d = new Meshtastic.Data();
        d.portnum = port;
        d.payload = payload;
        return d;
    }

    private static Meshtastic.Data text(String text) {
        return data(Meshtastic.PORT_TEXT, text.getBytes(StandardCharsets.UTF_8));
    }

    private Meshtastic.Packet packet(long from, Meshtastic.Data decoded) {
        Meshtastic.Packet p = new Meshtastic.Packet();
        p.from = from;
        p.to = Meshtastic.BROADCAST;
        p.id = nextId++;
        p.decoded = decoded;
        return p;
    }

    private void hear(MeshBridge.Run r, Meshtastic.Data d) {
        mesh.handle(r, packet(RADIO, d), "LongFast");
    }

    private static Meshtastic.Data plugin(Consumer<Meshtastic.TakPacket> settings) {
        Meshtastic.TakPacket t = new Meshtastic.TakPacket();
        settings.accept(t);
        return data(Meshtastic.PORT_ATAK, t.marshal());
    }

    private static Meshtastic.Data place(int lat, int lon, int altitude) {
        Meshtastic.Position p = new Meshtastic.Position();
        p.latI = lat;
        p.lonI = lon;
        p.altitude = altitude;
        return data(Meshtastic.PORT_POSITION, p.marshal());
    }

    private static CotEvent position(String uid, double lat, double lon) {
        CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 300);
        e.lat = lat;
        e.lon = lon;
        e.detail.add("contact").attr("callsign", uid).attr("endpoint", "*:-1:stcp");
        return e;
    }

    private static CotEvent chat(String text) {
        return GeoChat.message("Ann", "U-ANN", GeoChat.ALL, GeoChat.ALL, text);
    }

    private static boolean isOffered(MeshBridge.Run r, CotEvent e, String feed, boolean everyone, String... groups) {
        Message m = new Message(e, null, Set.of(groups));
        m.feed = feed;
        m.everyone = everyone;
        r.offer(m);
        return r.outbox.poll() != null;
    }

    @Test
    void theDownlinkUsesTheChosenChannelOrTheFirst() {
        List<Map<String, Object>> two = List.of(Json.map("name", "First", "key", "AQ=="), Json.map("name", "Second", "key", "none"));
        assertEquals("First", run("channels", two).down.name());
        assertEquals("First", run("channels", two, "downlinkChannel", "Third").down.name());
        assertEquals("Second", run("channels", two, "downlinkChannel", "Second").down.name());
    }

    @Test
    void onlyPositionsAndChatForEveryoneAreOffered() {
        MeshBridge.Run open = run();
        MeshBridge.Run blue = run("group", "Blue");
        CotEvent here = position("U-ANN", 47, -122);
        assertTrue(isOffered(open, here, "", false));
        assertTrue(isOffered(open, chat("hello"), "", false));
        assertFalse(isOffered(open, here, "meshtastic", false), "a radio's position was sent back");
        assertFalse(isOffered(open, position("MESHTASTIC-!00001234", 47, -122), "", false));
        assertFalse(isOffered(open, CotEvent.create("MARK", "b-m-p-s-m", 60), "", false));
        assertFalse(isOffered(open, CotEvent.create("CHAT", "b-t-f", 60), "", false), "a chat message without a room was sent");
        CotEvent direct = position("U-ANN", 47, -122);
        direct.detail.add("marti").add("dest").attr("uid", "U-BEN");
        assertFalse(isOffered(open, direct, "", false));
        CotEvent answer = chat("from the mesh");
        assertFalse(MeshBridge.fromMesh(answer));
        answer.detail.child("__chat").child("chatgrp").attr("uid0", "MESHTASTIC-!00001234");
        assertFalse(isOffered(open, answer, "", false), "a radio's chat was sent back");
        CotEvent bare = CotEvent.create("BARE", "b-t-f", 60);
        assertFalse(MeshBridge.fromMesh(bare));
        bare.detail.add("__chat");
        assertFalse(MeshBridge.fromMesh(bare));

        assertTrue(isOffered(blue, here, "", false, "Blue"));
        assertTrue(isOffered(blue, here, "", true));
        assertFalse(isOffered(blue, here, "", false, "Red"), "another group's position was sent");
    }

    @Test
    void chatIsSentWithItsSendersName() {
        MeshBridge.Run r = run();
        assertEquals("Ann: on my way", new String(MeshBridge.outgoing(r, chat("on my way")).payload, StandardCharsets.UTF_8));
        CotEvent unnamed = chat("who is this");
        unnamed.detail.child("__chat").attr("senderCallsign", "");
        assertEquals("TAK: who is this", new String(MeshBridge.outgoing(r, unnamed).payload, StandardCharsets.UTF_8));
        unnamed.detail.add("contact").attr("callsign", "Ben");
        assertEquals("Ben: who is this", new String(MeshBridge.outgoing(r, unnamed).payload, StandardCharsets.UTF_8));
        assertNull(MeshBridge.outgoing(r, chat("  ")));
        CotEvent silent = chat("x");
        silent.detail.children.removeIf(c -> c.name.equals("remarks"));
        assertNull(MeshBridge.outgoing(r, silent));
    }

    private static Meshtastic.TakPacket sent(MeshBridge.Run r, CotEvent e) {
        Meshtastic.Data d = MeshBridge.outgoing(r, e);
        assertNotNull(d, e.uid + " was not sent");
        return Meshtastic.TakPacket.parse(d.payload);
    }

    @Test
    void aPositionIsSentWithWhatIsKnownAboutIt() {
        MeshBridge.Run r = run();
        CotEvent full = position("U-FULL", 47.04, -122.9);
        full.hae = 60;
        full.detail.add("__group").attr("name", "Red").attr("role", "Medic");
        full.detail.add("status").attr("battery", "150");
        full.detail.add("track").attr("speed", "3.9").attr("course", "270.5");
        Meshtastic.TakPacket t = sent(r, full);
        assertEquals(List.of("U-FULL", "Red", "Medic"), List.of(t.deviceCallsign, Meshtastic.teamName(t.team), Meshtastic.roleName(t.role)));
        assertEquals(List.of(100L, 60L, 3L, 270L), List.of((long) t.battery, (long) t.altitude, t.speed, t.course));
        assertEquals(List.of(LAT, LON), List.of(t.latI, t.lonI));

        CotEvent odd = position("U-ODD", 0, 5);
        odd.hae = -1_000_000;
        odd.detail.add("status").attr("battery", "full");
        odd.detail.add("track").attr("speed", "-4").attr("course", "360");
        t = sent(r, odd);
        assertEquals(List.of(0L, 0L, 0L, 0L), List.of((long) t.battery, (long) t.altitude, t.speed, t.course));
        CotEvent plain = position("U-PLAIN", 5, 0);
        plain.hae = CotEvent.UNKNOWN;
        assertEquals(0, sent(r, plain).altitude);
        CotEvent north = position("U-NORTH", 5, 0);
        north.detail.add("track").attr("speed", "NaN").attr("course", "-1");
        assertEquals(0, sent(r, north).course);
    }

    @Test
    void positionsAreSentAtMostOnceInAWhile() {
        MeshBridge.Run r = run("intervalSec", 1);
        assertNotNull(MeshBridge.outgoing(r, position("U-ANN", 47, -122)));
        assertNull(MeshBridge.outgoing(r, position("U-ANN", 47, -122)), "a position was sent again at once");
        assertNotNull(MeshBridge.outgoing(r, position("U-BEN", 47, -122)));
        r.lastSent.put("U-ANN", Instant.now().minusSeconds(6));
        assertNotNull(MeshBridge.outgoing(r, position("U-ANN", 47, -122)));
        assertNull(MeshBridge.outgoing(r, position("U-NOWHERE", 0, 0)));
        assertNull(MeshBridge.outgoing(r, position("U-OUTSIDE", 91, 0)));
    }

    @Test
    void aPacketIsReadOnceAndNeverFromTheServerItself() {
        MeshBridge.Run r = run();
        Meshtastic.Packet p = packet(RADIO, text("once"));
        mesh.handle(r, p, "LongFast");
        mesh.handle(r, p, "LongFast");
        mesh.handle(r, packet(0, text("nobody")), "LongFast");
        mesh.handle(r, packet(GATEWAY, text("echo")), "LongFast");
        assertEquals(1, shown.size());
        p.id = 0;
        mesh.handle(r, p, "LongFast");
        mesh.handle(r, p, "LongFast");
        assertEquals(3, shown.size(), "packets without an id are all read");
        p.decoded = null;
        mesh.handle(r, p, "LongFast");
        p.encrypted = new byte[0];
        mesh.handle(r, p, "LongFast");
        assertEquals(List.of(3L, 0L), List.of(r.in.get(), r.bad.get()));
    }

    private Meshtastic.Packet locked(byte[] key, String channel, Meshtastic.Data d) {
        Meshtastic.Packet p = packet(RADIO, null);
        p.channel = Meshtastic.channelHash(channel, key);
        p.encrypted = Meshtastic.crypt(key, p.id, RADIO, d.marshal());
        return p;
    }

    @Test
    void aPacketIsOpenedWithTheKeyThatFits() {
        MeshBridge.Run r = run("channels", List.of(Json.map("name", "LongFast", "key", "AQ=="), Json.map("name", "Team", "key", "AAECAwQFBgcICQoLDA0ODw==")));
        mesh.handle(r, locked(KEY, "LongFast", text("named")), "LongFast");
        mesh.handle(r, locked(OTHER_KEY, "Team", text("by its number")), "Unnamed");
        mesh.handle(r, locked(OTHER_KEY, "Team", text("named wrong")), "LongFast");
        assertEquals(3, shown.size());
        Meshtastic.Packet wrong = locked(KEY, "LongFast", text("wrong key"));
        wrong.encrypted = locked(OTHER_KEY, "Team", data(9999, new byte[40])).encrypted;
        mesh.handle(r, wrong, "LongFast");
        mesh.handle(r, wrong, "Unnamed");
        Meshtastic.Packet unknown = locked(OTHER_KEY, "Nobody", text("unknown channel"));
        mesh.handle(r, unknown, "Nobody");
        assertEquals(3, shown.size());
        assertEquals(2, r.bad.get());
    }

    @Test
    void channelsThatShareANumberAreToldApartByTheirKeys() {
        byte[] reversed = new byte[OTHER_KEY.length];
        for (int i = 0; i < reversed.length; i++) {
            reversed[i] = OTHER_KEY[reversed.length - 1 - i];
        }
        MeshBridge.Run r = run("channels", List.of(Json.map("name", "AB", "key", "AAECAwQFBgcICQoLDA0ODw=="), Json.map("name", "BA", "key", java.util.Base64.getEncoder().encodeToString(reversed))));
        assertEquals(Meshtastic.channelHash("AB", OTHER_KEY), Meshtastic.channelHash("BA", reversed));
        mesh.handle(r, locked(reversed, "BA", text("second key")), "Unnamed");
        assertEquals(List.of(1, 0L), List.of(shown.size(), r.bad.get()));
    }

    @Test
    void topicsThatAreNoMessagesAreIgnored() {
        MeshBridge.Run r = run();
        Meshtastic.Envelope e = new Meshtastic.Envelope();
        e.packet = packet(RADIO, text("hello"));
        for (String topic : List.of("msh/US/2/e/LongFast/!1", "msh/US/2/stat/!1", "msh/US/2/c/LongFast/!1")) {
            e.packet.id = nextId++;
            mesh.inbound(r, new Packets.Message(topic, e.marshal(), "radio"));
        }
        assertEquals(2, shown.size());
    }

    @Test
    void chatFromRadiosIsPassedOnWhenItCanBeRead() {
        MeshBridge.Run r = run();
        for (String bad : List.of("", "  ", "broken \ufffd")) {
            hear(r, text(bad));
        }
        Meshtastic.Packet direct = packet(RADIO, text("only for one"));
        direct.to = 99;
        mesh.handle(r, direct, "LongFast");
        hear(r, plugin(t -> {
            t.hasChat = true;
            t.compressed = true;
            t.message = "compressed";
        }));
        for (String[] chat : new String[][] {{"line\nbreak", ""}, {"\uffff", ""}, {"hi", "a b"}, {"hi", "a\tb"}, {"hi", "<b"}, {"hi", "b>"}, {"hi", "b\""}, {"hi", "b&"}, {"hi", "u".repeat(300)}}) {
            hear(r, plugin(t -> {
                t.hasChat = true;
                t.message = chat[0];
                t.to = chat[1];
            }));
        }
        Meshtastic.Packet quiet = packet(RADIO, plugin(t -> {
            t.hasChat = true;
            t.message = "for one radio";
        }));
        quiet.to = 99;
        mesh.handle(r, quiet, "LongFast");
        assertEquals(List.of(), shown);

        hear(r, text("x".repeat(5000)));
        assertTrue(shown.getFirst().detail.child("remarks").text.length() < 5000, "a long message was not cut");
        for (String callsign : List.of("Ben", "")) {
            hear(r, plugin(t -> {
                t.hasChat = true;
                t.message = "hi";
                t.to = "U-BEN";
                t.toCallsign = callsign;
            }));
        }
        assertEquals(List.of("Ben", "U-BEN"), shown.stream().skip(1).map(e -> e.detail.child("__chat").attr("chatroom")).toList());
        assertEquals("U-BEN", shown.getLast().destinations().getFirst().uid);
    }

    @Test
    void aRadioIsShownWithWhatItSaidAboutItself() {
        MeshBridge.Run r = run();
        Meshtastic.User names = new Meshtastic.User();
        hear(r, data(Meshtastic.PORT_NODEINFO, names.marshal()));
        assertEquals(List.of(), shown, "a radio without a position was shown");
        names.longName = "Base Camp";
        names.shortName = "BC";
        hear(r, data(Meshtastic.PORT_NODEINFO, names.marshal()));
        hear(r, data(Meshtastic.PORT_TELEMETRY, new byte[0]));
        hear(r, place(910_000_000, 0, 0));
        hear(r, data(Meshtastic.PORT_POSITION, new byte[0]));
        assertEquals(List.of(), shown);
        hear(r, place(LAT, LON, 60));
        hear(r, place(LAT, LON, 61));
        assertEquals(1, shown.size(), "a radio was shown twice at once");
        assertEquals(List.of("Base Camp", "MESHTASTIC-!00001234"), List.of(shown.getFirst().callsign(), shown.getFirst().uid));

        MeshBridge.Node n = r.nodes.get(RADIO);
        n.lastPub = Instant.EPOCH;
        n.hasAlt = false;
        hear(r, data(Meshtastic.PORT_NODEINFO, names.marshal()));
        assertEquals(CotEvent.UNKNOWN, shown.getLast().hae);
    }

    @Test
    void aPhoneOnTheMeshIsShownUnderItsOwnName() {
        MeshBridge.Run r = run();
        List<Consumer<Meshtastic.TakPacket>> nowhere = List.of(t -> { }, t -> t.hasPli = true, t -> {
            t.hasPli = true;
            t.latI = 910_000_000;
        });
        for (Consumer<Meshtastic.TakPacket> each : nowhere) {
            hear(r, plugin(each));
        }
        assertEquals(List.of(), shown);
        hear(r, plugin(t -> {
            t.deviceCallsign = "no spaces please";
            t.callsign = "Ann";
            t.hasPli = true;
            t.lonI = LON;
        }));
        assertEquals(List.of("MESHTASTIC-!00001234", "Ann"), List.of(shown.getFirst().uid, shown.getFirst().callsign()));
        r.nodes.get(RADIO).lastPub = Instant.EPOCH;
        hear(r, plugin(t -> {
            t.deviceCallsign = "ANDROID-1";
            t.hasPli = true;
            t.latI = LAT;
        }));
        assertEquals(List.of("ANDROID-1", "Ann"), List.of(shown.getLast().uid, shown.getLast().callsign()));
        assertArrayEquals(new double[] {47.04, 0}, new double[] {shown.getLast().lat, shown.getLast().lon}, 1e-6);
    }

    @Test
    void theBridgeRunsWithoutABrokerAndWithoutAGroup() throws Exception {
        Map<String, Object> cfg = Json.map("enabled", true, "brokerPort", 0, "group", "bad\u0001name", "nodeNum", GATEWAY);
        config.meshtastic = cfg;
        mesh.dropOutdated("ann");
        mesh.refreshUser("ann");
        mesh.apply();
        assertFalse(directory.groupNames().contains("bad\u0001name"));
        mesh.dropOutdated("ann");
        mesh.refreshUser("ann");
        assertEquals(0, ((Number) mesh.status().get("brokerPort")).intValue());
        tak.publish(new Message(position("U-ANN", 47, -122), null, Set.of()));
        assertEquals(0L, ((Number) mesh.status().get("packetsOut")).longValue());
        directory.putUser("ann", "long-enough-pass", false, List.of("Blue"), List.of("Blue"));
        config.meshtastic = Json.map("enabled", true, "brokerPort", org.jtak.TestPorts.free(), "nodeNum", GATEWAY);
        mesh.apply();
        mesh.refreshUser("ann");
        assertEquals("", mesh.status().get("brokerError"));
    }
}
