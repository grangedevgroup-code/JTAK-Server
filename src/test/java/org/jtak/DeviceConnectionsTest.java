package org.jtak;

import java.io.ByteArrayOutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import javax.net.ssl.SSLSocket;
import org.jtak.auth.Directory;
import org.jtak.core.Broker;
import org.jtak.cot.CotEvent;
import org.jtak.net.ConnectionGuard;
import org.jtak.net.StreamServer;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.proto.TakProto;
import org.jtak.util.HeldMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Devices that the server refuses, and messages it skips without ending the connection. */
class DeviceConnectionsTest {
    private static final int WAIT_MS = 10_000;
    private static final int LARGE_BYTES = 512 << 10;
    // The TAK protocol marks each message with this byte and its length.
    private static final int MAGIC = 0xbf;

    private static Socket plain(LiveServer live) throws Exception {
        Socket socket = new Socket("127.0.0.1", live.config.tcpPort);
        socket.setSoTimeout(WAIT_MS);
        return socket;
    }

    @Test
    void aServerWithoutAnonymousDevicesEndsPlainConnections() throws Exception {
        try (LiveServer live = new LiveServer(c -> c.allowAnonymous = false); Socket device = plain(live)) {
            assertEquals(-1, device.getInputStream().read());
        }
    }

    @Test
    void aFullServerRefusesTheNextDevice() throws Exception {
        try (LiveServer live = new LiveServer(c -> c.maxClients = 1); ServerTest.TakClient first = new ServerTest.TakClient(plain(live))) {
            first.send(ServerTest.sa("FIRST", "One"));
            assertEquals("yes", ServerTest.waitFor(() -> live.server.broker.byUid("FIRST") == null ? "no" : "yes", "yes", WAIT_MS));
            try (Socket second = plain(live)) {
                assertEquals(-1, second.getInputStream().read());
            }
        }
    }

    /** Without its groups known, a person from the directory server must not see anything. */
    @Test
    void aCertificateIsRefusedWhileTheDirectoryServerIsAway() throws Exception {
        int closed = ServerTest.freePort();
        try (LiveServer live = new LiveServer(c -> {
            c.ldapUrls = List.of("ldap://127.0.0.1:" + closed);
            c.ldapUserBase = "dc=example,dc=org";
        })) {
            CertAuthority.Issued own = live.server.ca.issueClient("someone", Duration.ofDays(1));
            live.server.directory.recordCert(own.cert(), "someone", "S-1", "test");
            try (SSLSocket device = (SSLSocket) Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(live.server.ca.cert()))
                    .getSocketFactory().createSocket("127.0.0.1", live.config.tlsPort)) {
                device.setSoTimeout(WAIT_MS);
                device.startHandshake();
                assertEquals(-1, device.getInputStream().read());
            }
            StringBuilder audit = new StringBuilder();
            try (Stream<Path> months = Files.list(live.server.audit.dir())) {
                for (Path month : months.toList()) {
                    audit.append(Files.readString(month));
                }
            }
            assertTrue(audit.toString().lines().anyMatch(line -> line.contains("stream.refused") && line.contains(own.cert().getSerialNumber().toString(16))), "the refusal was not recorded");
        }
    }

    /** The account or its certificate is taken away in the instant after its groups were read, before anyone could end the connection. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDeviceShutOutWhileItConnectsIsNotLetIn(boolean isAccountDisabled, @TempDir Path dir) throws Exception {
        Config config = new Config();
        try (LiveServer live = new LiveServer(c -> { }); Directory directory = new Directory(dir, () -> config)) {
            CertAuthority.Issued own = live.server.ca.issueClient("late", Duration.ofDays(1));
            directory.putUser("late", LiveServer.PASSWORD, false, List.of("Blue"), List.of("Blue"));
            Broker broker = new Broker(() -> config);
            directory.recordCert(own.cert(), "late", "LATE-1", "test");
            broker.onConnect(client -> {
                if (isAccountDisabled) {
                    directory.setDisabled("late", true);
                } else {
                    directory.revoke(own.cert().getSerialNumber().toString(16));
                }
            });
            try (StreamServer server = StreamServer.tls("127.0.0.1", 0, live.server.sslContext(), broker, directory, () -> config, "test", ConnectionGuard.uncapped())) {
                server.start();
                try (SSLSocket device = (SSLSocket) Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(live.server.ca.cert()))
                        .getSocketFactory().createSocket("127.0.0.1", server.port())) {
                    device.setSoTimeout(WAIT_MS);
                    device.startHandshake();
                    assertEquals(-1, device.getInputStream().read());
                }
                // The connection closes a moment before the device leaves the list.
                assertEquals("[]", ServerTest.waitFor(() -> broker.clients().toString(), "[]", WAIT_MS));
            }
        }
    }

    private static void frame(ByteArrayOutputStream out, byte[] message) {
        out.write(MAGIC);
        for (int left = message.length; ; left >>= 7) {
            if (left < 0x80) {
                out.write(left);
                break;
            }
            out.write(left & 0x7f | 0x80);
        }
        out.writeBytes(message);
    }

    @Test
    void messagesThatCannotBeReadAreSkippedUntilOneIsTooLong() throws Exception {
        try (LiveServer live = new LiveServer(c -> c.maxMessageBytes = 20_000); ServerTest.TakClient device = new ServerTest.TakClient(plain(live));
                ServerTest.TakClient other = new ServerTest.TakClient(plain(live))) {
            other.send(ServerTest.sa("OTHER", "Other"));
            device.send("<event uid=\"BAD\" type=\"a-f-G\"><detail></event>");
            device.send(ServerTest.sa("GOOD", "Good"));
            assertNotNull(other.next("a-f-G-U-C", "GOOD", WAIT_MS), "a damaged message ended the connection");
            device.send("<event version='2.0' uid='ask' type='t-x-takp-q' how='m-g' time='2026-01-01T00:00:00Z' start='2026-01-01T00:00:00Z' stale='2030-01-01T00:00:00Z'>"
                    + "<point lat='0' lon='0' hae='0' ce='0' le='0'/><detail><TakControl><TakRequest version='1'/></TakControl></detail></event>");
            assertNotNull(device.next("t-x-takp-r", WAIT_MS));
            ByteArrayOutputStream messages = new ByteArrayOutputStream();
            frame(messages, TakProto.encodeControl(1, 1));
            frame(messages, new byte[] {0x12, 0x7f});
            frame(messages, TakProto.encodeEvent(CotEvent.parse(ServerTest.sa("BINARY", "Binary"))));
            device.out.write(messages.toByteArray());
            device.out.flush();
            assertNotNull(other.next("a-f-G-U-C", "BINARY", WAIT_MS), "a damaged TAK protocol message ended the connection");
            assertNull(live.server.broker.byUid("BAD"));
            device.out.write(new byte[] {(byte) MAGIC, (byte) 0xff, (byte) 0xff, 0x7f});
            device.out.flush();
            assertTrue(device.reading.join(Duration.ofMillis(WAIT_MS)), "a message over the limit was accepted");
        }
    }

    @Test
    void anUnfinishedMessageCountsForTheDeviceThatSignedIn() throws Exception {
        byte[] unfinished = ("<event uid='LARGE'><detail>" + "x".repeat(LARGE_BYTES)).getBytes(StandardCharsets.US_ASCII);
        try (LiveServer live = new LiveServer(c -> { })) {
            try (Socket stranger = plain(live)) {
                stranger.getOutputStream().write(unfinished);
                HeldMemory.assertHeldByStrangers(LARGE_BYTES);
            }
            try (ServerTest.TakClient device = live.connect(LiveServer.BLUE)) {
                device.out.write(unfinished);
                device.out.flush();
                HeldMemory.assertHeldBySignedIn(LARGE_BYTES);
            }
        }
    }

    @Test
    void aDeviceWithoutANameIsNoChatContact() throws Exception {
        try (LiveServer live = new LiveServer(c -> { }); ServerTest.TakClient named = live.device(LiveServer.BLUE, "NAMED-1", "Named");
                ServerTest.TakClient nameless = live.connect(LiveServer.BLUE)) {
            nameless.send(LiveServer.event("NAMELESS-1", "a-f-G", 1, 1).replaceAll("<contact[^>]*/>", "<contact endpoint='*:-1:stcp'/>"));
            assertEquals("yes", ServerTest.waitFor(() -> live.server.broker.byUid("NAMELESS-1") == null ? "no" : "yes", "yes", WAIT_MS));
            live.get(LiveServer.ADMIN, "/api/chat/contacts", "NAMED-1", "!NAMELESS-1");
            assertTrue(named.socket.isConnected());
        }
    }

    private static String question(String detail) {
        return "<event version='2.0' uid='ask' type='t-x-takp-q' how='m-g' time='2026-01-01T00:00:00Z' start='2026-01-01T00:00:00Z' stale='2030-01-01T00:00:00Z'>"
                + "<point lat='0' lon='0' hae='0' ce='0' le='0'/><detail>" + detail + "</detail></event>";
    }

    private static String answer(ServerTest.TakClient device, String detail) throws Exception {
        device.send(question(detail));
        CotEvent answer = device.next("t-x-takp-r", WAIT_MS);
        assertNotNull(answer, detail + " was not answered");
        return answer.detail.child("TakControl").child("TakResponse").attr("status");
    }

    @Test
    void theTakProtocolIsOnlySpokenWhenBothSidesKnowIt() throws Exception {
        try (LiveServer live = new LiveServer(c -> { }); ServerTest.TakClient device = new ServerTest.TakClient(plain(live)); ServerTest.TakClient old = new ServerTest.TakClient(plain(live))) {
            assertNotNull(device.next("t-x-takp-v", WAIT_MS));
            for (String detail : List.of("", "<TakControl/>", "<TakControl><TakRequest/></TakControl>", "<TakControl><TakRequest version='2'/></TakControl>")) {
                assertEquals("false", answer(device, detail), detail);
            }
            live.server.config().protobuf = false;
            assertEquals("false", answer(device, "<TakControl><TakRequest version='1'/></TakControl>"));
            try (ServerTest.TakClient late = new ServerTest.TakClient(plain(live))) {
                old.send(ServerTest.sa("OLD-1", "Old"));
                assertNotNull(late.next("a-f-G-U-C", "OLD-1", WAIT_MS));
                assertNull(late.next("t-x-takp-v", 100), "a protocol that is off was offered");
            }
            live.server.config().protobuf = true;
            assertEquals("true", answer(device, "<TakControl><TakRequest version='1'/></TakControl>"));
            ByteArrayOutputStream again = new ByteArrayOutputStream();
            frame(again, TakProto.encodeEvent(CotEvent.parse(question(""))));
            frame(again, TakProto.encodeEvent(CotEvent.parse(ServerTest.sa("NEW-1", "New"))));
            device.out.write(again.toByteArray());
            device.out.flush();
            assertNotNull(old.next("a-f-G-U-C", "NEW-1", WAIT_MS));
        }
    }
}
