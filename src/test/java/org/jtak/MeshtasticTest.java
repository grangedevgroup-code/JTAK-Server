package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.mesh.Meshtastic;
import org.jtak.mqtt.MqttClient;
import org.jtak.mqtt.Packets;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Meshtastic bridge, fed with packets built by the official Meshtastic protobufs. */
class MeshtasticTest {
    static final HexFormat HEX = HexFormat.of();
    static final String POS = "0a290dd4c3b2a115ffffffff18082a162c84a213acb818b1013e55f4691cc5e3bf90d0215f1a350403020112084c6f6e67466173741a09213131323233333434";
    static final String USER = "0a350dd4c3b2a115ffffffff18082a22411ccc66dec55f8f6e88959106f4d6808603ec5bfba3fe04eae032f276b8f8c15f59350503020112084c6f6e67466173741a09213131323233333434";
    static final String TEXT = "0a2b0dd4c3b2a115ffffffff180822180801121468656c6c6f2066726f6d20746865207269646765350603020112084c6f6e67466173741a09213131323233333434";
    static final String TAK = "0a480dfecaad0b15ffffffff18082a355b52c1d0953f6d108e5324967c4484d891adc96e44b79a780505b5a02298c753221871378ceb802cfb8985a3308a05fb1c0221329d350703020112084c6f6e67466173741a09213131323233333434";

    @Test
    void keysHashesAndMqttTopics() {
        byte[] key = Meshtastic.parseKey("AQ==");
        assertEquals(16, key.length);
        assertEquals(8, Meshtastic.channelHash("LongFast", key), "LongFast must hash to 8 as on real radios");
        assertEquals(0, Meshtastic.parseKey("none").length);
        assertEquals(32, Meshtastic.parseKey("MTIzNDU2Nzg5MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTI=").length);
        assertThrows(IllegalArgumentException.class, () -> Meshtastic.parseKey("!!"));
        byte[] plain = "hello mesh".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(plain, Meshtastic.crypt(key, 5, 6, Meshtastic.crypt(key, 5, 6, plain)));
        Meshtastic.Envelope env = Meshtastic.Envelope.parse(HEX.parseHex(POS));
        assertEquals("LongFast", env.channelId);
        assertEquals("!11223344", env.gatewayId);
        assertEquals(0xa1b2c3d4L, env.packet.from);
        Meshtastic.Data d =
                Meshtastic.Data.parse(
                        Meshtastic.crypt(
                                key, env.packet.id, env.packet.from, env.packet.encrypted));
        assertEquals(Meshtastic.PORT_POSITION, d.portnum);
        Meshtastic.Position p = Meshtastic.Position.parse(d.payload);
        assertEquals(45.5, p.lat(), 1e-9);
        assertEquals(-122.6, p.lon(), 1e-9);
        assertEquals(90.0, p.course(), 1e-9);
        assertArrayEquals(HEX.parseHex(TEXT), Meshtastic.Envelope.parse(HEX.parseHex(TEXT)).marshal(), "a re-encoded envelope differs");
        assertTrue(Packets.match("msh/US/2/e/#", "msh/US/2/e/LongFast/!1"));
        assertTrue(Packets.match("msh/+/2/e/LongFast/+", "msh/EU/2/e/LongFast/!1"));
        assertTrue(!Packets.match("msh/US/2/e/LongFast", "msh/US/2/e/LongFast/!1"));
        assertTrue(!Packets.match("#", "$SYS/x"));
    }

    @Test
    void radiosAppearInTakAndTakReachesTheMesh() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Path dir = Files.createTempDirectory("jtak-mesh");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = FederationTest.freePort();
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.video.put("enabled", false);
        int mport = FederationTest.freePort();
        c.meshtastic = new java.util.LinkedHashMap<>(Json.map("enabled", true, "brokerPort", mport, "brokerAnonymous", false,
                "root", "msh/US", "channels", List.of(Json.map("name", "LongFast", "key", "AQ==")), "downlink", true, "intervalSec", 5,
                "nodeNum", 0x55667788L));
        c.handshakeTimeoutSec = 1;
        c.save(dir.resolve("config.json"));
        Server s = new Server(dir, "test");
        s.directory.putUser("gateway", "gatewaypass1", false, List.of("Blue"), List.of("Blue"));
        try {
            s.start();
            assertThrows(java.io.IOException.class, () -> MqttClient.connect("mqtt://127.0.0.1:" + mport, "anon", "", ""),
                    "the broker let an anonymous gateway in");
            try (MqttClient gw = MqttClient.connect("mqtt://127.0.0.1:" + mport, "gw1", "gateway", "gatewaypass1");
                 FederationTest.Tak tak = new FederationTest.Tak(c.tcpPort)) {
                gw.subscribe("msh/US/2/e/#");
                Thread.sleep(300);
                String topic = "msh/US/2/e/LongFast/!11223344";
                gw.publish(topic, HEX.parseHex(POS));
                CotEvent pos = tak.next("a-f-G-U-C", "MESHTASTIC-!a1b2c3d4", 5000);
                assertNotNull(pos, "a radio position did not reach TAK");
                assertEquals(45.5, pos.lat, 1e-6);
                assertEquals(-122.6, pos.lon, 1e-6);
                Thread.sleep(2100);
                gw.publish(topic, HEX.parseHex(USER));
                CotEvent named = tak.next("a-f-G-U-C", "MESHTASTIC-!a1b2c3d4", 5000);
                assertNotNull(named);
                assertEquals("Ridge Relay", named.callsign());
                gw.publish(topic, HEX.parseHex(TEXT));
                CotEvent chat = tak.next("b-t-f", "MESHTASTIC-!a1b2c3d4", 5000);
                assertNotNull(chat, "mesh chat did not reach TAK");
                assertEquals("hello from the ridge", chat.detail.child("remarks").text);
                gw.publish(topic, HEX.parseHex(TAK));
                CotEvent atak = tak.next("a-f-G-U-C", "ANDROID-77", 5000);
                assertNotNull(atak, "an ATAK plugin packet did not become a contact");
                assertEquals("Viper", atak.callsign());
                assertEquals("Red", atak.detail.child("__group").attr("name"));
                assertEquals("Team Lead", atak.detail.child("__group").attr("role"));
                gw.publish(topic, HEX.parseHex(POS));
                assertEquals(4L, Json.num(s.mesh.status(), "packetsIn", 0), "a repeated packet was not dropped");

                tak.sa("ANDROID-TAK-1", "Hawk");
                byte[] key = Meshtastic.parseKey("AQ==");
                boolean pli = false;
                boolean text = false;
                tak.out.write(GeoChat.message("Hawk", "ANDROID-TAK-1", GeoChat.ALL, GeoChat.ALL, "moving north").toXmlString()
                        .getBytes(StandardCharsets.UTF_8));
                tak.out.flush();
                long end = System.currentTimeMillis() + 8000;
                while ((!pli || !text) && System.currentTimeMillis() < end) {
                    Packets.Message m = gw.messages.poll(500, TimeUnit.MILLISECONDS);
                    if (m == null || !m.topic().startsWith("msh/US/2/e/LongFast/!55667788")) {
                        continue;
                    }
                    Meshtastic.Packet p = Meshtastic.Envelope.parse(m.payload()).packet;
                    assertEquals(0x55667788L, p.from);
                    assertEquals(8L, p.channel);
                    Meshtastic.Data d = Meshtastic.Data.parse(Meshtastic.crypt(key, p.id, p.from, p.encrypted));
                    if (d.portnum == Meshtastic.PORT_ATAK) {
                        Meshtastic.TakPacket t = Meshtastic.TakPacket.parse(d.payload);
                        if (t.deviceCallsign.equals("ANDROID-TAK-1")) {
                            assertEquals("Hawk", t.callsign);
                            assertEquals(10.0, t.latI / 1e7, 1e-6);
                            pli = true;
                        }
                    } else if (d.portnum == Meshtastic.PORT_TEXT) {
                        text |= new String(d.payload, StandardCharsets.UTF_8).equals("Hawk: moving north");
                    }
                }
                assertTrue(pli, "a TAK position did not reach the mesh");
                assertTrue(text, "TAK chat did not reach the mesh");
                assertTrue(Json.objects(s.mesh.status(), "nodes").size() >= 2);
            }
        } finally {
            s.close();
        }
    }
}
