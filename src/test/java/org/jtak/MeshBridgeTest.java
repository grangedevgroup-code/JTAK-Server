package org.jtak;

import org.jtak.auth.SignIn;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.mesh.Meshtastic;
import org.jtak.mqtt.Broker;
import org.jtak.mqtt.MqttClient;
import org.jtak.mqtt.Packets;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The mesh bridge with an upstream broker, fed with what radios and the ATAK plugin send. */
class MeshBridgeTest {
    private static final byte[] KEY = Meshtastic.parseKey("AQ==");
    private static final int CHANNEL = Meshtastic.channelHash("LongFast", KEY);
    private static final long GATEWAY = 0x55667788L;
    private static final long RIDGE = 0x0a0b0c0dL;
    private static final long VIPER = 0x0a0b0c0eL;
    private static final long WAIT_MILLIS = 10_000;
    private static final long NAME_WAIT_SECONDS = 40;
    private static final String ADMIN = LiveServer.ADMIN;
    private static final String TOPIC = "msh/US/2/e/LongFast/!1";
    private static final String STATUS = "/api/meshtastic";

    private final BlockingQueue<Packets.Message> published = new LinkedBlockingQueue<>();
    private long nextId = 100;

    private Broker upstream(int port) throws Exception {
        Broker b = new Broker();
        b.auth = (id, user, pass, remote) -> user.equals("gate") && pass.equals("open-sesame") ? SignIn.NOBODY : null;
        b.onPublish = published::add;
        b.listen("127.0.0.1", port);
        return b;
    }

    private static Map<String, Object> settings(Object... more) {
        Map<String, Object> all = new LinkedHashMap<>(Json.map("enabled", true, "brokerPort", 0, "root", "msh/US", "group", "Blue",
                "nodeNum", GATEWAY, "downlink", true, "intervalSec", 5, "channels", List.of(Json.map("name", "LongFast", "key", "AQ=="))));
        all.putAll(Json.map(more));
        return all;
    }

    /** Settings that change while the bridge still waits for its broker must not leave the old connection open. */
    @Test
    void aConnectionThatIsStillBeingMadeEndsWithItsSettings() throws Exception {
        try (java.net.ServerSocket broker = new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress());
                LiveServer live = new LiveServer(c -> c.meshtastic = settings("upstream", "mqtt://127.0.0.1:" + broker.getLocalPort()))) {
            broker.setSoTimeout((int) WAIT_MILLIS);
            try (java.net.Socket bridge = broker.accept()) {
                bridge.setSoTimeout((int) WAIT_MILLIS);
                java.io.DataInputStream in = new java.io.DataInputStream(bridge.getInputStream());
                readPacket(in);
                bridge.getOutputStream().write(new byte[] {0x20, 2, 0, 0});
                byte[] subscription = readPacket(in);
                live.server.changeConfig(c -> c.meshtastic = settings("enabled", false));
                bridge.getOutputStream().write(new byte[] {(byte) 0x90, 3, subscription[0], subscription[1], 0});
                int next = in.read();
                assertTrue(next == -1 || next == 0xe0, "the bridge went on with packet " + next);
                if (next != -1) {
                    readRest(in);
                    assertEquals(-1, in.read());
                }
            }
        }
    }

    private static byte[] readPacket(java.io.DataInputStream in) throws java.io.IOException {
        in.readUnsignedByte();
        return readRest(in);
    }

    private static byte[] readRest(java.io.DataInputStream in) throws java.io.IOException {
        byte[] rest = new byte[in.readUnsignedByte()];
        in.readFully(rest);
        return rest;
    }

    private static int degrees(double value) {
        return (int) Math.round(value * Meshtastic.DEGREE_SCALE);
    }

    private static Meshtastic.Data data(int port, byte[] payload) {
        Meshtastic.Data d = new Meshtastic.Data();
        d.portnum = port;
        d.payload = payload;
        return d;
    }

    private static Meshtastic.TakPacket chat(String text, String to) {
        Meshtastic.TakPacket t = new Meshtastic.TakPacket();
        t.hasChat = true;
        t.message = text;
        t.to = to;
        return t;
    }

    private static Meshtastic.Data tak(Meshtastic.TakPacket t) {
        return data(Meshtastic.PORT_ATAK, t.marshal());
    }

    private byte[] envelope(long from, long to, Meshtastic.Data d, String channelName, long channel) {
        Meshtastic.Packet p = new Meshtastic.Packet();
        p.from = from;
        p.to = to;
        p.id = nextId++;
        p.channel = channel;
        p.encrypted = Meshtastic.crypt(KEY, p.id, from, d.marshal());
        Meshtastic.Envelope e = new Meshtastic.Envelope();
        e.packet = p;
        e.channelId = channelName;
        e.gatewayId = "!1";
        return e.marshal();
    }

    private byte[] envelope(long from, long to, Meshtastic.Data d) {
        return envelope(from, to, d, "LongFast", CHANNEL);
    }

    private static CotEvent position(String uid, double lat, double lon) {
        CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 300);
        e.lat = lat;
        e.lon = lon;
        e.detail.add("contact").attr("callsign", uid).attr("endpoint", "*:-1:stcp");
        return e;
    }

    private static CotEvent contact(ServerTest.TakClient device, String uid) throws Exception {
        for (CotEvent e = device.next("a-f-G-U-C", WAIT_MILLIS); e != null; e = device.next("a-f-G-U-C", WAIT_MILLIS)) {
            if (e.uid.equals(uid)) {
                return e;
            }
        }
        throw new AssertionError(uid + " never appeared");
    }

    private static String nextChat(ServerTest.TakClient device) throws Exception {
        CotEvent e = device.next("b-t-f", WAIT_MILLIS);
        return e == null ? "nothing" : e.detail.child("remarks").text;
    }

    @Test
    void radiosReachOnlyTheRightPeople() throws Exception {
        int port = ServerTest.freePort();
        try (LiveServer live = new LiveServer(c -> c.meshtastic = settings("upstream", "mqtt://gate:open-sesame@127.0.0.1:" + port))) {
            live.until(ADMIN, STATUS, "\"upstreamState\":\"waiting\"");
            live.get(ADMIN, STATUS, "\"upstream\":\"mqtt://127.0.0.1:" + port + "\"");
            try (Broker up = upstream(port);
                 ServerTest.TakClient blair = live.device(LiveServer.BLUE, "M-BLAIR", "BLAIR");
                 ServerTest.TakClient casey = live.device(ADMIN, "M-CASEY", "CASEY");
                 ServerTest.TakClient remy = live.device(LiveServer.RED, "M-REMY", "REMY")) {
                assertTrue(!live.until(ADMIN, STATUS, "\"upstreamState\":\"connected\"").contains("open-sesame"));
                for (String bad : new String[] {"[", "{\"from\":0}", "{\"from\":7,\"type\":\"other\"}"}) {
                    up.publish("msh/US/2/json/LongFast/!1", bad.getBytes(StandardCharsets.UTF_8));
                }
                for (String good : new String[] {
                    "{\"from\":7,\"id\":1,\"type\":\"nodeinfo\",\"payload\":{\"id\":\"!7\",\"longname\":\"Ridge\",\"shortname\":\"RG\"}}",
                    "{\"from\":7,\"id\":2,\"type\":\"position\",\"payload\":{\"latitude_i\":475000000,\"longitude_i\":-1225000000,\"altitude\":50}}",
                    "{\"from\":7,\"to\":4294967295,\"id\":3,\"type\":\"text\",\"payload\":{\"text\":\"all clear\"}}"}) {
                    up.publish("msh/US/2/json/LongFast/!1", good.getBytes(StandardCharsets.UTF_8));
                }
                CotEvent ridge = contact(blair, "MESHTASTIC-!00000007");
                assertEquals("Ridge", ridge.callsign());
                assertEquals(47.5, ridge.lat, 1e-6);
                assertEquals("all clear", nextChat(blair));
                assertEquals("all clear", nextChat(casey));

                Meshtastic.TakPacket direct = chat("only for blair", "M-BLAIR");
                direct.toCallsign = "BLAIR";
                Meshtastic.TakPacket viper = new Meshtastic.TakPacket();
                viper.callsign = "Viper";
                viper.deviceCallsign = "ANDROID-77";
                viper.team = Meshtastic.teamNumber("Red");
                viper.role = Meshtastic.roleNumber("Medic");
                viper.battery = 150;
                viper.hasPli = true;
                viper.latI = degrees(45.5);
                viper.lonI = degrees(-122.5);
                viper.course = 90;
                Meshtastic.TakPacket squeezed = chat("squeezed", "");
                squeezed.compressed = true;
                up.publish(TOPIC, envelope(VIPER, Meshtastic.BROADCAST, tak(viper)));
                up.publish(TOPIC, envelope(VIPER, Meshtastic.BROADCAST, tak(direct)));
                up.publish(TOPIC, envelope(VIPER, Meshtastic.BROADCAST, tak(chat("also blair", "M-BLAIR"))));
                up.publish(TOPIC, envelope(VIPER, RIDGE, tak(chat("radio to radio", ""))));
                up.publish(TOPIC, envelope(VIPER, Meshtastic.BROADCAST, tak(chat("bad address", "a b"))));
                up.publish(TOPIC, envelope(VIPER, Meshtastic.BROADCAST, tak(squeezed)));
                up.publish(TOPIC, envelope(VIPER, RIDGE, data(Meshtastic.PORT_TEXT, "private text".getBytes(StandardCharsets.UTF_8))));
                up.publish(TOPIC, envelope(VIPER, Meshtastic.BROADCAST, tak(chat("for all", GeoChat.ALL))));
                CotEvent medic = contact(casey, "ANDROID-77");
                assertEquals(List.of("only for blair", "also blair", "for all"), List.of(nextChat(blair), nextChat(blair), nextChat(blair)));
                assertEquals("for all", nextChat(casey), "a private radio chat reached someone else");
                assertEquals("Viper", medic.callsign());
                assertEquals("Medic", medic.detail.child("__group").attr("role"));
                assertEquals("100", medic.detail.child("status").attr("battery"));

                Meshtastic.Position away = new Meshtastic.Position();
                away.latI = degrees(100);
                away.lonI = degrees(10);
                Meshtastic.TakPacket awayTak = new Meshtastic.TakPacket();
                awayTak.hasPli = true;
                awayTak.latI = degrees(100);
                awayTak.lonI = degrees(10);
                long unreadableBefore = Json.num(live.server.mesh.status(), "undecryptable", 0);
                Meshtastic.Data text = data(Meshtastic.PORT_TEXT, "renamed channel".getBytes(StandardCharsets.UTF_8));
                up.publish(TOPIC, envelope(RIDGE, Meshtastic.BROADCAST, data(Meshtastic.PORT_POSITION, away.marshal())));
                up.publish(TOPIC, envelope(RIDGE, Meshtastic.BROADCAST, tak(awayTak)));
                up.publish(TOPIC, envelope(GATEWAY, Meshtastic.BROADCAST, text));
                up.publish(TOPIC, envelope(RIDGE, Meshtastic.BROADCAST, text, "Renamed", CHANNEL + 1));
                up.publish(TOPIC, envelope(RIDGE, Meshtastic.BROADCAST, data(999, new byte[1])));
                up.publish(TOPIC, new byte[] {(byte) 0xff});
                up.publish(TOPIC, envelope(RIDGE, Meshtastic.BROADCAST, data(Meshtastic.PORT_ATAK, new byte[] {(byte) 0xff})));
                byte[] numberInPlaceOfContact = {0x10, 0x01};
                up.publish(TOPIC, envelope(RIDGE, Meshtastic.BROADCAST, data(Meshtastic.PORT_ATAK, numberInPlaceOfContact)));
                up.publish(TOPIC, envelope(RIDGE, Meshtastic.BROADCAST, data(Meshtastic.PORT_TELEMETRY, new byte[] {0x12, 0x02, 0x08, 0x5a})));
                up.publish(TOPIC, envelope(RIDGE, Meshtastic.BROADCAST, text, "Renamed", CHANNEL));
                assertEquals("renamed channel", nextChat(blair));
                Map<String, Object> status = live.server.mesh.status();
                assertEquals(unreadableBefore + 5, Json.num(status, "undecryptable", 0));
                Map<String, Object> node = Json.objects(status, "nodes").stream().filter(n -> n.get("id").equals("!0a0b0c0d")).findFirst().orElseThrow();
                assertEquals(90L, Json.num(node, "battery", 0));
                assertEquals(0.0, node.get("lat"), "a position off the globe was kept");

                published.clear();
                CotEvent secret = position("M-SECRET", 5, 5);
                secret.detail.add("marti").add("dest").attr("callsign", "CASEY");
                CotEvent patrol = position("M-PATROL", 6, 7);
                patrol.hae = 120;
                patrol.detail.add("status").attr("battery", "55");
                patrol.detail.add("track").attr("speed", "3").attr("course", "90");
                CotEvent worn = position("M-WORN", 8, 9);
                worn.detail.add("status").attr("battery", "none");
                worn.detail.add("track").attr("speed", "NaN").attr("course", "x");
                CotEvent quiet = GeoChat.message("BLAIR", "M-BLAIR", GeoChat.ALL, GeoChat.ALL, " ");
                CotEvent loud = GeoChat.message("", "M-BLAIR", GeoChat.ALL, GeoChat.ALL, "moving north");
                remy.send(position("M-RED", 3, 3).toXmlString());
                blair.send(secret.toXmlString() + position("M-NOWHERE", 0, 0).toXmlString() + position("M-OFF", 95, 10).toXmlString() + patrol.toXmlString() + patrol.toXmlString()
                        + worn.toXmlString() + quiet.toXmlString() + loud.toXmlString());
                List<String> onAir = new ArrayList<>();
                while (!onAir.contains("moving north")) {
                    Packets.Message m = published.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS);
                    assertNotNull(m, "the chat never went out after " + onAir);
                    Meshtastic.Packet p = Meshtastic.Envelope.parse(m.payload()).packet;
                    Meshtastic.Data d = Meshtastic.Data.parse(Meshtastic.crypt(KEY, p.id, p.from, p.encrypted));
                    if (d.portnum == Meshtastic.PORT_TEXT) {
                        onAir.add(new String(d.payload, StandardCharsets.UTF_8).replaceFirst("^[^:]*: ", ""));
                    } else if (d.portnum == Meshtastic.PORT_ATAK) {
                        Meshtastic.TakPacket t = Meshtastic.TakPacket.parse(d.payload);
                        onAir.add(t.deviceCallsign + " " + t.battery + " " + t.altitude + " " + t.speed + " " + t.course);
                    }
                }
                assertEquals(List.of("M-PATROL 55 120 3 90", "M-WORN 0 0 0 0", "moving north"), onAir);
            }
            live.until(ADMIN, STATUS, "\"upstreamState\":\"waiting\"");
            try (Broker again = upstream(port)) {
                live.until(ADMIN, STATUS, "\"upstreamState\":\"connected\"");
                assertEquals(1, again.clients());
            }
        }
    }

    @Test
    void theServerTellsRadiosItsName() throws Exception {
        int port = ServerTest.freePort();
        try (Broker up = upstream(port);
             LiveServer live = new LiveServer(c -> {
                 c.name = "x".repeat(35) + "\u00e9 and more";
                 c.meshtastic = settings("upstream", "mqtt://gate:open-sesame@127.0.0.1:" + port);
             });
             ServerTest.TakClient blair = live.device(LiveServer.BLUE, "M-BLAIR", "BLAIR")) {
            live.until(ADMIN, STATUS, "\"upstreamState\":\"connected\"");
            assertEquals(1, up.clients());
            blair.send(LiveServer.event("OFF-GLOBE", "a-f-G", 120, 20));
            for (Packets.Message m = published.poll(NAME_WAIT_SECONDS, TimeUnit.SECONDS); m != null; m = published.poll(NAME_WAIT_SECONDS, TimeUnit.SECONDS)) {
                Meshtastic.Packet p = Meshtastic.Envelope.parse(m.payload()).packet;
                Meshtastic.Data d = Meshtastic.Data.parse(Meshtastic.crypt(KEY, p.id, p.from, p.encrypted));
                if (d.portnum == Meshtastic.PORT_ATAK) {
                    assertFalse(Meshtastic.TakPacket.parse(d.payload).deviceCallsign.equals("OFF-GLOBE"), "a position off the globe went to the radios");
                    continue;
                }
                assertEquals(Meshtastic.PORT_NODEINFO, d.portnum);
                Meshtastic.User u = Meshtastic.User.parse(d.payload);
                assertEquals(List.of("!55667788", "x".repeat(35), "TAK"), List.of(u.id, u.longName, u.shortName));
                return;
            }
            throw new AssertionError("the radios never heard the server's name");
        }
    }

    @Test
    void settingsAreCheckedAndAccountsKeepTheirAccess() throws Exception {
        int port = ServerTest.freePort();
        try (LiveServer live = new LiveServer(c -> c.meshtastic = settings("brokerPort", port, "group", "", "nodeNum", 0, "channels", List.of()));
             ServerSocket busy = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            live.addUser("sam", false, "Blue");
            try (MqttClient radio = MqttClient.connect("mqtt://127.0.0.1:" + port, "radio-2", "sam", LiveServer.PASSWORD)) {
                live.server.directory.setPassword("sam", "Another-2026");
                assertEquals("closed", ServerTest.waitFor(() -> radio.isClosed() ? "closed" : "open", "closed", WAIT_MILLIS), "a radio with the old password stayed connected");
            }
            assertEquals("0", ServerTest.waitFor(() -> live.get(ADMIN, STATUS).contains("\"brokerClients\":0") ? "0" : "more", "0", WAIT_MILLIS));
            try (MqttClient radio = MqttClient.connect("mqtt://127.0.0.1:" + port, "radio", LiveServer.BLUE, LiveServer.PASSWORD)) {
                live.get(ADMIN, STATUS, "\"brokerClients\":1", "\"nodes\":[]");
                live.server.directory.deleteUser(LiveServer.BLUE);
                assertEquals("closed", ServerTest.waitFor(() -> radio.isClosed() ? "closed" : "open", "closed", WAIT_MILLIS));
            }
            Config next = Config.load(live.dir.resolve("config.json"));
            next.meshtastic = settings("brokerPort", busy.getLocalPort());
            live.server.updateConfig(next);
            live.get(ADMIN, STATUS, "is not available");
            next = Config.load(live.dir.resolve("config.json"));
            next.meshtastic = settings("channels", List.of(Json.map("name", " ", "key", "AQ==")));
            live.server.updateConfig(next);
            live.get(ADMIN, STATUS, "\"enabled\":true", "!upstreamState");
            next = Config.load(live.dir.resolve("config.json"));
            next.meshtastic = settings("enabled", false);
            live.server.updateConfig(next);
            live.get(ADMIN, STATUS, "\"enabled\":false");
        }
    }

    @Test
    void anOpenBrokerSurvivesWhateverRadiosSend() throws Exception {
        int port = ServerTest.freePort();
        Map<String, Object> open = settings("brokerPort", port, "brokerAnonymous", true);
        try (LiveServer live = new LiveServer(c -> c.meshtastic = open);
             MqttClient radio = MqttClient.connect("mqtt://127.0.0.1:" + port, "radio", "", "");
             ServerTest.TakClient blair = live.device(LiveServer.BLUE, "M-BLAIR", "BLAIR")) {
            Config same = Config.load(live.dir.resolve("config.json"));
            live.server.updateConfig(same);
            assertFalse(radio.isClosed(), "saving the same settings ended the connection of a radio");
            java.util.Random random = new java.util.Random(7);
            String topic = "msh/US/2/e/LongFast/!1";
            for (int i = 0; i < 2000; i++) {
                byte[] noise = new byte[1 + random.nextInt(60)];
                random.nextBytes(noise);
                radio.publish(topic, noise);
                Meshtastic.Packet p = new Meshtastic.Packet();
                p.from = 77;
                p.to = Meshtastic.BROADCAST;
                p.id = nextId++;
                p.channel = CHANNEL;
                p.encrypted = i % 100 == 0 ? new byte[0] : noise;
                Meshtastic.Envelope e = new Meshtastic.Envelope();
                e.packet = p;
                e.channelId = "LongFast";
                e.gatewayId = "!1";
                radio.publish(topic, e.marshal());
            }
            radio.publish(topic, envelope(78, Meshtastic.BROADCAST, data(Meshtastic.PORT_ROUTING, new byte[] {1})));
            radio.publish(topic, envelope(78, Meshtastic.BROADCAST, data(Meshtastic.PORT_TEXT, "still here".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
            for (String text = nextChat(blair); !text.equals("still here"); text = nextChat(blair)) {
                assertFalse(text.equals("nothing"), "the bridge stopped after unreadable messages");
            }
        }
    }
}
