package org.jtak;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLSocket;
import org.jtak.auth.Tokens;
import org.jtak.cot.CotEvent;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A running server with three users that tests call over HTTP. */
final class LiveServer implements AutoCloseable {
    static final String PASSWORD = "Live-pass-2026";
    static final String ADMIN = "chief";
    static final String BLUE = "blair";
    static final String RED = "remy";
    static final String NOBODY = "";
    // No hourly job is due in this minute, so none starts in the middle of a test.
    private static final int QUIET_MINUTE = 1;

    final Path dir;
    final Server server;
    final Config config = new Config();
    private final HttpClient http = HttpClient.newHttpClient();

    /** A change to the settings before the server starts. */
    @FunctionalInterface
    interface Settings {
        void change(Config config) throws IOException;
    }

    LiveServer(Settings change) throws Exception {
        this("test", change);
    }

    LiveServer(String version, Settings change) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        dir = Files.createTempDirectory("jtak-live");
        config.bind = "127.0.0.1";
        config.address = "127.0.0.1";
        config.tcpPort = ServerTest.freePort();
        config.udpPort = TestPorts.free();
        config.tlsPort = ServerTest.freePort();
        config.httpPort = ServerTest.freePort();
        config.httpsPort = ServerTest.freePort();
        config.enrollPort = ServerTest.freePort();
        config.historyDays = 1;
        change.change(config);
        config.save(dir.resolve("config.json"));
        server = new Server(dir, version);
        server.clock = Clock.fixed(ZonedDateTime.now().withMinute(QUIET_MINUTE).toInstant(), ZoneId.systemDefault());
        addUser(ADMIN, true, "Blue");
        addUser(BLUE, false, "Blue");
        addUser(RED, false, "Red");
        server.start();
    }

    void addUser(String name, boolean admin, String... groups) {
        server.directory.putUser(name, PASSWORD, admin, List.of(groups), List.of(groups));
    }

    @Override
    public void close() {
        http.close();
        server.close();
    }

    HttpResponse<byte[]> send(String who, String method, String path, byte[] body) throws Exception {
        HttpRequest.BodyPublisher content = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + config.httpPort + path)).method(method, content);
        if (!who.isEmpty()) {
            b.header("Authorization", signIn(who));
        }
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    // The sign-in header for a user name, one of the server's own tokens or a whole header value.
    private static String signIn(String who) {
        if (who.startsWith("Bearer ")) {
            return who;
        }
        return who.startsWith(Tokens.PREFIX) ? "Bearer " + who : ServerTest.basic(who, PASSWORD);
    }

    /** Signs a user in with a token, which spares a test with many requests a password check for each. */
    String token(String user) throws Exception {
        return server.tokens.create(user, "test", 1).token();
    }

    /** Sends a request, checks the status and every expected part of the answer, and returns the answer. */
    String expect(int status, String who, String method, String path, String body, String... parts) throws Exception {
        HttpResponse<byte[]> r = send(who, method, path, body == null ? null : body.getBytes(StandardCharsets.UTF_8));
        String text = new String(r.body(), StandardCharsets.UTF_8);
        String shown = method + " " + path + " " + body + " as " + who + " gave " + r.statusCode() + " " + text;
        assertEquals(status, r.statusCode(), shown);
        for (String part : parts) {
            boolean wanted = !part.startsWith("!");
            assertEquals(wanted, text.contains(wanted ? part : part.substring(1)), part + " in " + shown);
        }
        return text;
    }

    String get(String who, String path, String... parts) throws Exception {
        return expect(200, who, "GET", path, null, parts);
    }

    /** Reads a page until it shows the text. */
    String until(String who, String path, String text) throws Exception {
        String seen = ServerTest.waitFor(() -> new String(send(who, "GET", path, null).body(), StandardCharsets.UTF_8), text, 10_000);
        assertTrue(seen.contains(text), path + " never showed " + text + " but " + seen);
        return seen;
    }

    Map<String, String> unzip(String who, String path) throws Exception {
        HttpResponse<byte[]> r = send(who, "GET", path, null);
        assertEquals(200, r.statusCode(), path);
        return ServerTest.unzip(r.body());
    }

    /** Connects a device over TLS as a user without saying which device it is. */
    ServerTest.TakClient connect(String user) throws Exception {
        CertAuthority.Issued own = server.ca.issueClient(user, Duration.ofDays(1));
        server.directory.recordCert(own.cert(), user, "", "test");
        SSLSocket s = (SSLSocket) Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(server.ca.cert()))
                .getSocketFactory().createSocket("127.0.0.1", config.tlsPort);
        s.startHandshake();
        return new ServerTest.TakClient(s);
    }

    /** Connects a device over TLS as a user and reports its position. */
    ServerTest.TakClient device(String user, String uid, String callsign) throws Exception {
        ServerTest.TakClient c = connect(user);
        c.send(ServerTest.sa(uid, callsign));
        assertEquals("yes", ServerTest.waitFor(() -> server.broker.byUid(uid) == null ? "no" : "yes", "yes", 10_000), callsign + " did not connect");
        return c;
    }

    /** Waits until a device is no longer connected. */
    void gone(String uid) throws Exception {
        assertEquals("gone", ServerTest.waitFor(() -> server.broker.byUid(uid) == null ? "gone" : "here", "gone", 10_000), uid + " stayed connected");
    }

    static String event(String uid, String type, double lat, double lon) {
        CotEvent e = CotEvent.create(uid, type, 600);
        e.lat = lat;
        e.lon = lon;
        e.detail.add("contact").attr("callsign", uid + "-call");
        return e.toXmlString();
    }

    static String json(Object... pairs) {
        return Json.write(Json.map(pairs));
    }
}
