package org.jtak;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.NOBODY;
import static org.jtak.LiveServer.PASSWORD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jtak.api.ApiTestAccess;
import org.jtak.auth.Identity;
import org.jtak.http.Response;
import org.jtak.http.TestRequests;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Requests that fail inside the server, come without what they need, or belong to someone who is gone. */
class RequestHandlingTest {
    private static final byte[] NOTHING = new byte[0];
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> c.video.putAll(Json.map("enabled", true, "rtspPort", port(), "rtpPort", 0, "rtmpPort", port())));
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static int port() {
        try {
            return ServerTest.freePort();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Response handle(String method, String target, Map<String, String> headers) {
        return live.server.api().handle(TestRequests.of(method, target, headers, NOTHING));
    }

    @Test
    void aFailureInsideTheServerKeepsItsReasonToItself() throws Exception {
        ApiTestAccess.addFailingPage(live.server.api(), "/test/broken", "the inner reason");
        live.expect(500, NOBODY, "GET", "/test/broken", null, "internal server error", "!inner reason");
        live.expect(405, NOBODY, "DELETE", "/test/broken", null, "method not allowed");
    }

    @Test
    void whoeverIsGoneIsSignedOut() throws Exception {
        CertAuthority.Issued cert = live.server.ca.issueClient(BLUE, Duration.ofDays(1));
        assertEquals(200, live.server.api().handle(TestRequests.signed(cert.cert(), "GET", "/api/me")).status);
        live.server.directory.recordCert(cert.cert(), BLUE, "", "test");
        live.server.directory.revoke(cert.cert().getSerialNumber().toString(16));
        assertEquals(401, live.server.api().handle(TestRequests.signed(cert.cert(), "GET", "/api/me")).status);
        String token = live.server.oauth.issue("ghost", "access", Duration.ofHours(1)).token();
        assertEquals(401, handle("GET", "/api/me", Map.of("authorization", "Bearer " + token)).status);
        assertEquals(401, handle("GET", "/api/me", Map.of("authorization", "Basic %%%")).status);
        Identity ghost = new Identity("ghost", true, Set.of("Blue"), Set.of("Blue"), "password");
        assertNull(ApiTestAccess.current(live.server.api(), ghost));
        assertFalse(ApiTestAccess.visible(null, List.of(), null));
        assertTrue(ApiTestAccess.visible(ghost, List.of("Red"), null));
    }

    @Test
    void aSessionNeedsToKnowWhichSiteARequestCameFrom() throws Exception {
        Response in = live.server.api().handle(TestRequests.of("POST", "/api/login", Map.of("content-type", "application/json"),
                Json.write(Json.map("username", BLUE, "password", PASSWORD)).getBytes(StandardCharsets.UTF_8)));
        String cookie = in.cookies.getFirst().split(";")[0];
        assertEquals(200, handle("GET", "/api/me", Map.of("cookie", cookie)).status);
        assertEquals(403, handle("POST", "/api/tokens", Map.of("cookie", cookie, "origin", "https://127.0.0.1")).status);
        assertEquals(403, handle("POST", "/api/tokens", Map.of("cookie", cookie)).status);
        assertEquals(403, handle("POST", "/api/tokens", Map.of("cookie", cookie, "host", "tak.example.org", "referer", "https://evil.example/tak.example.org")).status);
    }

    @Test
    void linksWorkWithoutAUsableHostHeader() throws Exception {
        var api = live.server.api();
        assertEquals("https://127.0.0.1:8080", ApiTestAccess.baseUrl(api, TestRequests.of("GET", "/", Map.of(), NOTHING)));
        assertEquals("https://127.0.0.1:8080", ApiTestAccess.baseUrl(api, TestRequests.of("GET", "/", Map.of("host", "a\"b"), NOTHING)));
        assertEquals("https://tak.example.org", ApiTestAccess.baseUrl(api, TestRequests.of("GET", "/", Map.of("host", "tak.example.org"), NOTHING)));
        int https = live.server.config().httpsPort;
        assertTrue(ApiTestAccess.offeredFileUrl(api, TestRequests.of("GET", "/", Map.of(), NOTHING), "abc").endsWith(":" + https + "/Marti/sync/content?hash=abc"));
        try (LiveServer plain = new LiveServer(c -> c.httpsPort = 0)) {
            String url = ApiTestAccess.offeredFileUrl(plain.server.api(), TestRequests.of("GET", "/", Map.of("host", "evil.example"), NOTHING), "abc");
            assertEquals("https://127.0.0.1:8080/Marti/sync/content?hash=abc", url);
        }
    }

    @Test
    void theVideoPageNamesItsAddresses() throws Exception {
        live.get(ADMIN, "/api/video/streams", "rtmp://127.0.0.1:" + live.server.liveVideo.rtmpPort() + "/live");
    }

    @Test
    void aRecordingThatCannotBeDeletedIsReported() throws Exception {
        Path folder = Files.createDirectories(live.dir.resolve("recordings/yard"));
        Files.writeString(folder.resolve("20260101-000000.mp4"), "video");
        Files.writeString(folder.resolve("20260101-000000.mp4.json"), Json.write(Json.map("path", "yard", "file", "20260101-000000.mp4", "start", "2026-01-01T00:00:00Z", "end", "2026-01-01T00:01:00Z", "groups", List.of("Blue"))));
        try (LockedFolder locked = LockedFolder.readOnly(folder)) {
            assertNotNull(locked);
            live.expect(500, ADMIN, "DELETE", "/api/video/recordings/yard/20260101-000000.mp4", null, "check its permissions");
        }
        live.expect(204, ADMIN, "DELETE", "/api/video/recordings/yard/20260101-000000.mp4", null);
    }

    @Test
    void joiningAClusterRestartsTheServerWhereThatIsPossible() throws Exception {
        try (LiveServer other = new LiveServer(c -> { }); LiveServer joining = new LiveServer(c -> { })) {
            String code = LiveServer.json("code", other.server.cluster.invite());
            Path status = Files.createDirectories(joining.server.agentFiles.results()).resolve("agent.json");
            Files.writeString(status, Json.write(Json.map("alive", Instant.now().toString())));
            Files.createDirectories(joining.server.agentFiles.requests());
            joining.expect(200, ADMIN, "POST", "/api/cluster/join", code, "\"restarting\":true", "The server is restarting");
            try (var asked = Files.list(joining.server.agentFiles.requests())) {
                assertTrue(asked.anyMatch(f -> f.toString().endsWith(".json")), "no restart was asked for");
            }
        }
    }

    @Test
    void aCertificateRequestRunsInTheBackground() throws Exception {
        try (LiveServer named = new LiveServer(c -> c.acme = Json.map("enabled", true, "domains", List.of("192.0.2.1"), "email", "a@example.org", "agree", true))) {
            named.expect(202, ADMIN, "POST", "/api/letsencrypt", "", "\"ok\":true");
            named.until(ADMIN, "/api/letsencrypt", "DNS name");
        }
        live.expect(400, ADMIN, "POST", "/api/letsencrypt", "", "turn on Let's Encrypt first");
    }
}
