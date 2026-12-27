package org.jtak;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.jtak.api.ApiTestAccess;
import org.jtak.auth.Identity;
import org.jtak.http.TestRequests;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a user can make the server remember has a limit, which other users do not share. */
class GrowthLimitsTest {
    private static final String SEQUENCE = "/Marti/api/sync/sequence/";
    private static final int MOST_SEQUENCES = 1000;
    private static final int MOST_SESSIONS = 1000;
    private static final int MOST_LINKS = 100;
    private static final int LONGEST_NAME = 256;
    private static LiveServer live;
    private static String blair;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
        blair = live.token(BLUE);
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    @Test
    void aUserStartsALimitedNumberOfSequences() throws Exception {
        for (int i = 0; i < MOST_SEQUENCES; i++) {
            live.expect(200, blair, "GET", SEQUENCE + i, null, "1");
        }
        live.expect(409, blair, "GET", SEQUENCE + "more", null, "1000 sequences");
        live.expect(200, blair, "GET", SEQUENCE + "0", null, "2");
        live.expect(200, RED, "GET", SEQUENCE + "more", null, "1");
        live.expect(400, RED, "GET", SEQUENCE + "n".repeat(LONGEST_NAME + 1), null, "256 characters");
    }

    private static int download(String address) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create(address)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private static String link(String who) throws Exception {
        String made = live.expect(200, who, "POST", "/api/package/link", json("type", "tcp", "plain", true, "host", "127.0.0.1"));
        return Json.str(Json.parseObject(made), "url", "");
    }

    @Test
    void theOldestLinkOfAUserGoesFirst() throws Exception {
        String other = link(RED);
        String first = link(blair);
        String second = link(blair);
        for (int i = 2; i <= MOST_LINKS; i++) {
            link(blair);
        }
        assertEquals(404, download(first));
        assertEquals(200, download(second));
        assertEquals(200, download(other));
    }

    @Test
    void theOldestSessionOfAUserGoesFirst() {
        Identity red = live.server.directory.identity(live.server.directory.user(RED), "password");
        Identity blue = live.server.directory.identity(live.server.directory.user(BLUE), "password");
        String other = ApiTestAccess.cookie(live.server.api(), red, Instant.now().plus(Duration.ofMinutes(5)));
        String first = ApiTestAccess.cookie(live.server.api(), blue, Instant.now().plus(Duration.ofMinutes(5)));
        String last = "";
        for (int i = 0; i < MOST_SESSIONS; i++) {
            last = ApiTestAccess.cookie(live.server.api(), blue, Instant.now().plus(Duration.ofHours(1)));
        }
        assertEquals("", userOf(first));
        assertEquals(BLUE, userOf(last));
        assertEquals(RED, userOf(other));
    }

    private static String userOf(String cookie) {
        Identity who = ApiTestAccess.identify(live.server.api(), TestRequests.of("GET", "/api/me", Map.of("cookie", cookie), new byte[0]));
        return who == null || who.anonymous() ? "" : who.name();
    }
}
