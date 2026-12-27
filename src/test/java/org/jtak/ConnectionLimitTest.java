package org.jtak;

import org.jtak.pki.CertAuthority;
import org.jtak.net.Tls;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The server's own listeners close connections that stall before they are ready and refuse those past the caps.
class ConnectionLimitTest {
    private static final int PER_ADDRESS = 6;
    private static final int READ_WAIT_MILLIS = 400;
    private static final int SIGN_IN_WAIT_MILLIS = 15_000;
    private static final int SIGN_IN_TRIES = 5;
    private static final long CLOSE_WAIT_MILLIS = 8000;
    private static final long SETTLE_MILLIS = 8000;
    private static Server server;
    private static Path dir;
    private static int tls;
    private static int http;
    private static int https;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        dir = Files.createTempDirectory("jtak-limits");
        tls = ServerTest.freePort();
        http = ServerTest.freePort();
        https = ServerTest.freePort();
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = tls;
        c.httpPort = http;
        c.httpsPort = https;
        c.enrollPort = 0;
        c.handshakeTimeoutSec = 1;
        c.maxConnectionsPerAddress = PER_ADDRESS;
        c.save(dir.resolve("config.json"));
        server = new Server(dir, "test");
        server.directory.putUser("alice", "alicepass1", false, List.of("Blue"), List.of("Blue"));
        server.start();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    private static Socket raw(int port) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(READ_WAIT_MILLIS);
        return s;
    }

    // True when the server closed the connection, false when it is still open and silent.
    private static boolean closedByServer(Socket s) throws IOException {
        try {
            InputStream in = s.getInputStream();
            byte[] buf = new byte[4096];
            while (true) {
                if (in.read(buf) < 0) {
                    return true;
                }
            }
        } catch (SocketTimeoutException e) {
            return false;
        } catch (SocketException e) {
            return true;
        }
    }

    // Waits for the server to close the connection, returning how long that took in milliseconds.
    private static long millisUntilClosed(Socket s, byte[] trickle) throws IOException {
        long start = System.nanoTime();
        int sent = 0;
        while (System.nanoTime() - start < CLOSE_WAIT_MILLIS * 1_000_000) {
            if (sent < trickle.length) {
                try {
                    s.getOutputStream().write(trickle[sent++]);
                } catch (IOException e) {
                    break;
                }
            }
            if (closedByServer(s)) {
                break;
            }
        }
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static void waitForIdle() throws InterruptedException {
        long end = System.currentTimeMillis() + SETTLE_MILLIS;
        while (server.guard.open() != 0 && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        assertEquals(0, server.guard.open(), "connections from an earlier check are still open");
    }

    @Test
    void silentConnectionsAreClosedOnEveryTlsPort() throws Exception {
        for (int port : new int[] {tls, https}) {
            try (Socket s = raw(port)) {
                long millis = millisUntilClosed(s, new byte[0]);
                assertTrue(millis < CLOSE_WAIT_MILLIS, "a silent connection to port " + port + " was never closed");
            }
        }
    }

    @Test
    void anHttpRequestHeadSentOneByteAtATimeIsCut() throws Exception {
        byte[] head = ("GET /Marti/api/version HTTP/1.1\r\nHost: 127.0.0.1\r\nUser-Agent: slow-test-client\r\n"
                + "Accept: */*\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        try (Socket s = raw(http)) {
            long millis = millisUntilClosed(s, head);
            assertTrue(millis < CLOSE_WAIT_MILLIS, "a trickled request head kept the connection open");
            assertTrue(millis * 1.0 / READ_WAIT_MILLIS < head.length, "the whole head was sent before the cut");
        }
    }

    @Test
    void keepAliveRequestsWebSocketsAndTlsClientsOutliveTheAllowance() throws Exception {
        try (Socket s = raw(http)) {
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            for (int i = 0; i < 4; i++) {
                out.write("GET /Marti/api/version HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String head = readHead(in);
                assertTrue(head.startsWith("HTTP/1.1 200"), "request " + i + " on a kept-alive connection failed: " + head);
                in.readNBytes(contentLength(head));
                Thread.sleep(500);
            }
        }
        try (Socket s = raw(http)) {
            s.setSoTimeout(SIGN_IN_WAIT_MILLIS);
            String login = java.util.Base64.getEncoder().encodeToString("alice:alicepass1".getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().write(("GET /takproto/1 HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"
                    + "Authorization: Basic " + login + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            String head = readHead(s.getInputStream());
            assertTrue(head.startsWith("HTTP/1.1 101"), "the WebSocket upgrade failed: " + head);
            s.setSoTimeout(READ_WAIT_MILLIS);
            Thread.sleep(2500);
            assertTrue(!closedByServer(s), "a WebSocket stream was closed by the handshake allowance");
        }
        CertAuthority.Issued is = server.ca.issueClient("alice", Duration.ofDays(1));
        SSLContext ctx = Tls.context(is.key(), new X509Certificate[] {is.cert()}, List.of(server.ca.cert()));
        try (SSLSocket s = signedIn(ctx)) {
            Thread.sleep(2500);
            assertTrue(!closedByServer(s), "a signed-in TAK client was closed by the handshake allowance");
        }
    }

    /** Signs a TAK client in, again when a busy computer needed longer for it than the allowance of one second. */
    private static SSLSocket signedIn(SSLContext ctx) throws IOException {
        IOException last = null;
        for (int k = 0; k < SIGN_IN_TRIES; k++) {
            SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", tls);
            try {
                s.setSoTimeout(READ_WAIT_MILLIS);
                s.startHandshake();
                while (server.broker.clients().isEmpty()) {
                    if (closedByServer(s)) {
                        throw new EOFException("the server ended a sign-in that took too long");
                    }
                }
                return s;
            } catch (IOException e) {
                last = e;
                s.close();
            }
        }
        throw last;
    }

    private static String readHead(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (head.length() < 4 || !head.substring(head.length() - 4).equals("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) {
                break;
            }
            head.append((char) b);
        }
        return head.toString();
    }

    private static int contentLength(String head) {
        for (String line : head.split("\r\n")) {
            if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                String value = line.substring(line.indexOf(':') + 1).trim();
                try {
                    return Integer.parseInt(value);
                } catch (NumberFormatException e) {
                    throw new AssertionError("the server sent a bad Content-Length: " + value, e);
                }
            }
        }
        return 0;
    }

    @Test
    void oneAddressCannotHoldMoreThanItsShareOfConnections() throws Exception {
        waitForIdle();
        List<Socket> held = new ArrayList<>();
        try {
            for (int i = 0; i < PER_ADDRESS; i++) {
                held.add(raw(http));
            }
            long end = System.currentTimeMillis() + SETTLE_MILLIS;
            while (server.guard.open() < PER_ADDRESS && System.currentTimeMillis() < end) {
                Thread.sleep(10);
            }
            try (Socket extra = raw(https)) {
                assertTrue(closedByServer(extra), "a connection past the per-address cap was admitted");
            }
        } finally {
            for (Socket s : held) {
                s.close();
            }
        }
        waitForIdle();
        try (Socket s = raw(http)) {
            s.getOutputStream().write("GET /Marti/api/version HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            assertEquals("HTTP/1.1 200", new String(s.getInputStream().readNBytes(12), StandardCharsets.US_ASCII));
        }
    }
}
