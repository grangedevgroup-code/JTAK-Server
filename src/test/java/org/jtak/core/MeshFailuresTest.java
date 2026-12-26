package org.jtak.core;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.jtak.Config;
import org.jtak.TestPorts;
import org.jtak.auth.SignIn;
import org.jtak.mesh.Meshtastic;
import org.jtak.mqtt.MqttClient;
import org.jtak.mqtt.Packets;
import org.jtak.net.ConnectionGuard;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Meshtastic messages that cannot be handled or sent on. */
@Timeout(30)
class MeshFailuresTest {
    private static final Map<String, Object> OPEN_CHANNEL = Json.map("nodeNum", 7, "channels", List.of(Json.map("name", "Open", "key", "none")));
    private final Config config = new Config();
    private final MeshBridge mesh = new MeshBridge(null, null, () -> config, ConnectionGuard.uncapped());

    private static Meshtastic.Data text(String text) {
        Meshtastic.Data d = new Meshtastic.Data();
        d.portnum = Meshtastic.PORT_TEXT;
        d.payload = text.getBytes(StandardCharsets.UTF_8);
        return d;
    }

    @Test
    void aMessageThatCannotBeHandledIsCountedAndLogged() {
        MeshBridge.Run run = mesh.new Run(OPEN_CHANNEL);
        try (KeptLog log = new KeptLog(MeshBridge.class)) {
            mesh.inbound(run, new Packets.Message(null, new byte[0], "radio"));
            assertTrue(log.has("could not handle a Meshtastic message"), log.lines.toString());
        }
        assertEquals(1, run.bad.get());
    }

    @Test
    void aChannelWithoutAKeySendsReadableTextAndALostBrokerIsReported() throws Exception {
        int port = TestPorts.free();
        BlockingQueue<Packets.Message> sent = new LinkedBlockingQueue<>();
        try (org.jtak.mqtt.Broker upstream = new org.jtak.mqtt.Broker()) {
            upstream.auth = (id, user, pass, remote) -> SignIn.NOBODY;
            upstream.onPublish = sent::add;
            upstream.listen("127.0.0.1", port);
            MeshBridge.Run run = mesh.new Run(OPEN_CHANNEL);
            run.up = MqttClient.connect("mqtt://127.0.0.1:" + port, "bridge", "", "");
            mesh.send(run, text("in the clear"));
            Packets.Message m = sent.poll(10, TimeUnit.SECONDS);
            assertArrayEquals("in the clear".getBytes(StandardCharsets.UTF_8), Meshtastic.Envelope.parse(m.payload()).packet.decoded.payload);
            assertEquals("", run.upError);
            run.up.close();
            mesh.send(run, text("nobody gets this"));
            assertFalse(run.upError.isBlank(), "the lost connection was not reported");
        }
    }
}
