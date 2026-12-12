package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.fed.FedConfig;
import org.jtak.fed.FedProto;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Two servers federated over v1, each with its own certificate authority. */
class FederationTest {
    static Server a;
    static Server b;
    static int aTcp;
    static int bTcp;

    static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    static Server server(String name, int tcp) throws Exception {
        Path dir = Files.createTempDirectory("jtak-fed-" + name);
        Config c = new Config();
        c.name = name;
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = tcp;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.handshakeTimeoutSec = 1;
        c.save(dir.resolve("config.json"));
        return new Server(dir, "test");
    }

    static void await(BooleanSupplier ok, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                throw new AssertionError("timed out");
            }
            Thread.sleep(50);
        }
    }

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        aTcp = freePort();
        bTcp = freePort();
        a = server("Alpha", aTcp);
        b = server("Bravo", bTcp);
        a.start();
        b.start();
        int fedPort = freePort();
        String aCa = Pem.certificate(a.ca.cert());
        String bCa = Pem.certificate(b.ca.cert());
        a.federation.config.update(c -> {
            c.put("enabled", true);
            c.put("v1Port", fedPort);
            FedConfig.list(c, "trustedCAs").add(bCa);
        });
        a.federation.apply();
        b.federation.config.update(c -> {
            c.put("enabled", true);
            c.put("v1Port", 0);
            FedConfig.list(c, "trustedCAs").add(aCa);
            FedConfig.list(c, "outgoing").add(Json.map("name", "Alpha", "address", "127.0.0.1", "port", fedPort,
                    "protocolVersion", 1, "enabled", true, "reconnectInterval", 1));
        });
        b.federation.apply();
        await(() -> a.federation.connectedCount() == 1 && b.federation.connectedCount() == 1, 10_000);
    }

    @AfterAll
    static void stop() {
        b.close();
        a.close();
    }

    /** A plain TCP TAK client reading events on a background thread. */
    static final class Tak implements AutoCloseable {
        final Socket socket;
        final OutputStream out;
        final BlockingQueue<CotEvent> events = new ArrayBlockingQueue<>(1000);

        Tak(int port) throws IOException {
            socket = new Socket("127.0.0.1", port);
            out = socket.getOutputStream();
            StreamReader reader = new StreamReader(socket.getInputStream(), 1 << 20);
            Thread.ofVirtual().start(() -> {
                try {
                    StreamReader.Frame f;
                    while ((f = reader.next()) != null) {
                        if (!f.protobuf()) {
                            events.add(CotEvent.parse(f.data()));
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    events.add(CotEvent.create("closed", "closed", 1));
                }
            });
        }

        void sa(String uid, String callsign) throws IOException {
            CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 300);
            e.lat = 10;
            e.lon = 20;
            e.detail.add("contact").attr("callsign", callsign).attr("endpoint", "*:-1:stcp");
            e.detail.add("track").attr("speed", "3").attr("course", "90");
            out.write(e.toXmlString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        CotEvent next(String type, String uid, long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (true) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) {
                    return null;
                }
                CotEvent e = events.poll(left, TimeUnit.MILLISECONDS);
                if (e == null) {
                    return null;
                }
                boolean linkMatch = e.detail.child("link") != null && uid.equals(e.detail.child("link").attr("uid"));
                if (e.type.equals(type) && (uid.equals(e.uid) || linkMatch)) {
                    return e;
                }
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    @Test
    void positionsCrossBothWaysAndLeavingIsAnnounced() throws Exception {
        try (Tak ca = new Tak(aTcp); Tak cb = new Tak(bTcp)) {
            Thread.sleep(300);
            ca.sa("FED-ALPHA-1", "AlphaOne");
            CotEvent got = cb.next("a-f-G-U-C", "FED-ALPHA-1", 5000);
            assertNotNull(got, "Bravo never saw Alpha's position");
            assertEquals("AlphaOne", got.callsign());
            assertEquals(10.0, got.lat, 1e-9);
            assertEquals("3", got.detail.child("track").attr("speed"));

            cb.sa("FED-BRAVO-1", "BravoOne");
            assertNotNull(ca.next("a-f-G-U-C", "FED-BRAVO-1", 5000), "Alpha never saw Bravo's position");
            assertNull(cb.next("a-f-G-U-C", "FED-BRAVO-1", 700), "Bravo's own position came back through the federation");

            try {
                await(() -> b.federation.contacts("Alpha").stream().anyMatch(m -> "FED-ALPHA-1".equals(m.get("uid"))), 5000);
            } catch (AssertionError e) {
                throw new AssertionError("contacts " + b.federation.contacts("Alpha") + " connections " + b.federation.connections(), e);
            }
            ca.socket.close();
            assertNotNull(cb.next("t-x-d-d", "FED-ALPHA-1", 5000), "Bravo was not told that Alpha's client left");
        }
    }

    @Test
    void untrustedServerIsRefused() throws Exception {
        CertAuthority stranger = CertAuthority.loadOrCreate(Files.createTempDirectory("jtak-stranger"), "X", "Y", 2048);
        CertAuthority.Issued is = stranger.issueServer("intruder", List.of("127.0.0.1"), Duration.ofDays(1));
        var ctx = Tls.context(is.key(), new X509Certificate[] {is.cert(), stranger.cert()}, List.of(a.ca.cert()));
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", a.federation.port())) {
            s.setSoTimeout(5000);
            assertThrows(IOException.class, () -> {
                s.startHandshake();
                s.getOutputStream().write(FedProto.frame(new byte[0]));
                s.getOutputStream().flush();
                if (s.getInputStream().read() < 0) {
                    throw new IOException("closed");
                }
            });
        }
        assertEquals(1, a.federation.connectedCount());
    }

    @Test
    void groupMapSendsOnlyMappedTraffic() throws Exception {
        String bravoId = a.federation.connections().getFirst().get("federateId").toString();
        a.federation.config.update(c -> FedConfig.list(c, "federates").add(Json.map("id", bravoId, "name", "Bravo",
                "inboundGroups", List.of("Red"), "groupMap", Json.map("Nope", List.of("Red")))));
        a.federation.apply();
        try (Tak ca = new Tak(aTcp); Tak cb = new Tak(bTcp)) {
            Thread.sleep(300);
            cb.sa("FED-BRAVO-2", "BravoTwo");
            assertNull(ca.next("a-f-G-U-C", "FED-BRAVO-2", 1500), "an unmapped group reached Alpha");
        } finally {
            a.federation.config.update(c -> FedConfig.list(c, "federates").clear());
            a.federation.apply();
        }
    }

    @Test
    void codecRoundTrip() {
        FedProto.Event f = new FedProto.Event();
        f.event = CotEvent.create("RT-1", "a-h-G", 60);
        f.event.lat = -33.5;
        f.event.detail.add("contact").attr("callsign", "RT");
        f.event.detail.add("marti").add("dest").attr("uid", "TARGET");
        f.groups = List.of("Blue", "Red");
        f.provenance.add(new FedProto.Provenance("node-1", "Alpha"));
        f.maxHops = 4;
        f.currentHops = 2;
        FedProto.Event back = FedProto.decode(FedProto.encode(f));
        assertEquals("RT-1", back.event.uid);
        assertEquals(-33.5, back.event.lat, 1e-9);
        assertEquals("RT", back.event.callsign());
        assertEquals("TARGET", back.event.destinations().getFirst().uid);
        assertEquals(List.of("Blue", "Red"), back.groups);
        assertEquals("node-1", back.provenance.getFirst().serverId());
        assertEquals(2, back.currentHops);
    }
}
