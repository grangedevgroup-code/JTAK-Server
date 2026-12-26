package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.jtak.net.Tls;
import org.jtak.pki.Pem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A client that asks for one TLS handshake after the other on the same connection, which costs the server more than the client. */
class RepeatedHandshakeTest {
    private static final int START_TIMEOUT_SECONDS = 60;
    private static final int READ_TIMEOUT_MILLIS = 20_000;
    private static final int CONNECT_PAUSE_MILLIS = 50;
    private static final byte[] REQUEST = "GET /Marti/api/version HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private static void waitForPort(Process server, int port) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(START_TIMEOUT_SECONDS).toNanos();
        while (System.nanoTime() < end && server.isAlive()) {
            try (java.net.Socket probe = new java.net.Socket(InetAddress.getLoopbackAddress(), port)) {
                assertTrue(probe.isConnected());
                return;
            } catch (java.net.ConnectException e) {
                Thread.sleep(CONNECT_PAUSE_MILLIS);
            }
        }
        throw new AssertionError("the server did not open port " + port);
    }

    // Sends a request and returns the first line of the answer.
    private static String ask(SSLSocket client) throws IOException {
        client.getOutputStream().write(REQUEST);
        client.getOutputStream().flush();
        InputStream in = client.getInputStream();
        StringBuilder line = new StringBuilder();
        for (int next = in.read(); next != '\n'; next = in.read()) {
            if (next < 0) {
                throw new java.io.EOFException("the server closed the connection");
            }
            line.append((char) next);
        }
        in.skipNBytes(in.available());
        return line.toString().strip();
    }

    @Test
    void aSecondHandshakeOnAConnectionIsRefused(@TempDir Path dir) throws Exception {
        Config config = new Config();
        config.bind = "127.0.0.1";
        config.address = "127.0.0.1";
        config.tcpPort = 0;
        config.udpPort = 0;
        config.tlsPort = 0;
        config.httpPort = 0;
        config.enrollPort = 0;
        config.httpsPort = ServerTest.freePort();
        config.save(dir.resolve("config.json"));
        List<String> command = new ArrayList<>(ChildJava.java());
        command.addAll(List.of("-Djtak.localAgent=false", "-cp", System.getProperty("java.class.path"), Main.class.getName(), "run", "--data", dir.toString()));
        Path log = dir.resolve("out.txt");
        Process server = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            waitForPort(server, config.httpsPort);
            SSLContext trust = Tls.withoutCertificate(Pem.readCertificates(Files.readString(dir.resolve("certs/ca.pem"))));
            try (SSLSocket client = (SSLSocket) trust.getSocketFactory().createSocket("127.0.0.1", config.httpsPort)) {
                client.setSoTimeout(READ_TIMEOUT_MILLIS);
                client.setEnabledProtocols(new String[] {"TLSv1.2"});
                client.startHandshake();
                assertEquals("HTTP/1.1 200 OK", ask(client));
                assertThrows(IOException.class, () -> {
                    client.startHandshake();
                    ask(client);
                }, "the server carried out a second handshake");
            }
            try (SSLSocket client = (SSLSocket) trust.getSocketFactory().createSocket("127.0.0.1", config.httpsPort)) {
                client.setSoTimeout(READ_TIMEOUT_MILLIS);
                assertEquals("HTTP/1.1 200 OK", ask(client), "the server no longer answers others");
            }
        } finally {
            server.destroy();
            assertTrue(server.waitFor(START_TIMEOUT_SECONDS, TimeUnit.SECONDS), () -> "the server did not stop");
        }
    }
}
