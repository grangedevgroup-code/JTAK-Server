package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** What the server concludes from the host name, the site and the sign-in a request names. */
class RequestOriginTest {
    private static final int TIMEOUT_MS = 10_000;
    private static final Pattern SESSION = Pattern.compile("(?i)set-cookie: ([^;]+)");
    private static final String SIGN_IN = "{\"username\":\"" + LiveServer.ADMIN + "\",\"password\":\"" + LiveServer.PASSWORD + "\"}";
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    // Sends a request with exactly these headers and returns the whole answer.
    private static String raw(String method, String path, String body, String... headers) throws IOException {
        StringBuilder request = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        for (String header : headers) {
            request.append(header).append("\r\n");
        }
        request.append("Connection: close\r\nContent-Length: ").append(body.length()).append("\r\n\r\n").append(body);
        try (Socket s = new Socket("127.0.0.1", live.config.httpPort)) {
            s.setSoTimeout(TIMEOUT_MS);
            s.getOutputStream().write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void expect(String part, String answer) {
        assertTrue(answer.contains(part), part + " is missing from " + answer);
    }

    private static String basic() {
        return "Authorization: " + ServerTest.basic(LiveServer.ADMIN, LiveServer.PASSWORD);
    }

    @Test
    void aSessionChangesDataOnlyFromThisSite() throws Exception {
        Matcher cookie = SESSION.matcher(raw("POST", "/login", SIGN_IN, "Host: tak.example", "Content-Type: application/json"));
        assertTrue(cookie.find(), "signing in gave no session");
        String session = "Cookie: " + cookie.group(1);
        String host = "Host: tak.example";
        String allowed = "HTTP/1.1 400";
        String refused = "cross-site request refused";
        expect(refused, raw("POST", "/api/tokens", "{}", host, session));
        expect(allowed, raw("POST", "/api/tokens", "{}", host, session, "X-Requested-With: page"));
        expect(allowed, raw("POST", "/api/tokens", "{}", host, session, "Origin: https://TAK.example"));
        expect(allowed, raw("POST", "/api/tokens", "{}", host, session, "Referer: http://tak.example/users?x=1"));
        expect(refused, raw("POST", "/api/tokens", "{}", host, session, "Referer: http://other.example/tak.example"));
        expect(refused, raw("POST", "/api/tokens", "{}", host, session, "Origin: null"));
        expect(refused, raw("POST", "/api/tokens", "{}", host, session, "Origin: http://tak.example.other.example"));
        expect(refused, raw("POST", "/api/tokens", "{}", host, session, "Origin: http://tak.example", "Sec-Fetch-Site: cross-site"));
        expect("HTTP/1.1 200", raw("GET", "/api/tokens", "", host, session));
        expect("HTTP/1.1 401", raw("GET", "/api/tokens", "", host, "Cookie: " + cookie.group(1) + "x"));
    }

    @Test
    void theHostNameComesFromTheRequestOnlyWhenItLooksLikeOne() throws Exception {
        for (String[] named : new String[][] {
                {"tak.example", "tak.example"}, {"tak.example:8080", "tak.example"}, {"[2001:db8::7]:8080", "2001:db8::7"},
                {"[2001:db8::7", "127.0.0.1"}, {"bad<host>", "127.0.0.1"}, {" ", "127.0.0.1"}}) {
            expect("\"hostname\":\"" + named[1] + "\"", raw("GET", "/Marti/api/version/config", "", "Host: " + named[0], basic()));
        }
    }

    @Test
    void addressesAndMethodsThatDoNotExistAreToldSo() throws Exception {
        expect("HTTP/1.1 404", raw("GET", "/api/nothing-here", "", "Host: a", basic()));
        String wrongMethod = raw("PATCH", "/api/tokens", "", "Host: a", basic());
        expect("HTTP/1.1 405", wrongMethod);
        expect("Allow: ", wrongMethod);
        expect("GET", wrongMethod.substring(wrongMethod.indexOf("Allow: ")));
    }

    @Test
    void aSignInThatCannotBeReadIsRefused() throws Exception {
        for (String sign : new String[] {"Basic %%%", "Basic " + "bm9jb2xvbg==", "Bearer not-a-token", "Digest x"}) {
            expect("HTTP/1.1 401", raw("GET", "/api/tokens", "", "Host: a", "Authorization: " + sign));
        }
    }

    @Test
    void aSessionWithoutAHostNameChangesNothing() throws Exception {
        Matcher cookie = SESSION.matcher(raw("POST", "/login", SIGN_IN, "Host: tak.example", "Content-Type: application/json"));
        assertTrue(cookie.find(), "signing in gave no session");
        expect("cross-site request refused", raw("POST", "/api/tokens", "{}", "Cookie: " + cookie.group(1), "Origin: http://tak.example"));
    }

    @Test
    void aRequestCutInItsHeadersGetsNoAnswer() throws Exception {
        try (Socket s = new Socket("127.0.0.1", live.config.httpPort)) {
            s.setSoTimeout(TIMEOUT_MS);
            s.getOutputStream().write("GET /login HTTP/1.1\r\nHost: tak.example\r\n".getBytes(StandardCharsets.ISO_8859_1));
            s.shutdownOutput();
            assertEquals("", new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void aSessionWithoutAHostNameCannotUseALinkFromAPage() throws Exception {
        Matcher cookie = SESSION.matcher(raw("POST", "/login", SIGN_IN, "Host: tak.example", "Content-Type: application/json"));
        assertTrue(cookie.find(), "signing in gave no session");
        expect("cross-site request refused", raw("POST", "/api/tokens", "{}", "Cookie: " + cookie.group(1), "Referer: http://tak.example/users"));
    }
}
