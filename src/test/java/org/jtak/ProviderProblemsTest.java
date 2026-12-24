package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.sun.net.httpserver.HttpServer;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Dashboard sign-in when the outside identity provider is down, confused or refuses. */
class ProviderProblemsTest {
    private static final String DISCOVERY = "/.well-known/openid-configuration";
    private final Map<String, String> answers = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private HttpServer provider;
    private String issuer;
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", x -> {
            String answer = answers.get(x.getRequestURI().getPath());
            byte[] body = answer == null ? new byte[0] : answer.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(answer == null ? 500 : 200, body.length == 0 ? -1 : body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        provider.start();
        issuer = "http://127.0.0.1:" + provider.getAddress().getPort();
        live = new LiveServer(c -> c.oauth = new LinkedHashMap<>(Json.map("enabled", true, "issuer", issuer, "clientId", "jtak", "clientSecret", "shared")));
    }

    @AfterEach
    void stop() {
        live.close();
        provider.stop(0);
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path)).header("Cookie", cookie).build(), HttpResponse.BodyHandlers.ofString());
    }

    // Goes to the provider and comes back with these query values, returning the status and page.
    private String signIn(String query) throws Exception {
        HttpResponse<String> away = get("/login/auth", "a=b");
        assertEquals(302, away.statusCode(), away.body());
        String cookie = away.headers().firstValue("set-cookie").orElse("").split(";")[0];
        HttpResponse<String> back = get("/login/redirect?" + query + "&state=" + cookie.substring(cookie.indexOf('=') + 1), cookie);
        assertTrue(back.headers().firstValue("set-cookie").orElse("").contains("Max-Age=0"), "the sign-in cookie was kept");
        return back.statusCode() + " " + back.body();
    }

    private static String part(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private void discovery(Object... pairs) {
        answers.put(DISCOVERY, Json.write(Json.map(pairs)));
    }

    @Test
    void aProviderThatIsDownOrConfusedIsReported() throws Exception {
        assertEquals(502, get("/login/auth", "a=b").statusCode());
        assertTrue(get(DISCOVERY, "a=b").body().contains("/oauth/token"), "the server did not describe its own sign-in");
        answers.put(DISCOVERY, "<html>maintenance</html>");
        assertEquals(502, get("/login/auth", "a=b").statusCode());
        discovery("issuer", issuer);
        assertEquals(502, get("/login/auth", "a=b").statusCode());
    }

    @Test
    void aRefusedSignInIsReported() throws Exception {
        discovery("issuer", issuer, "authorization_endpoint", issuer + "/auth?tenant=1", "token_endpoint", issuer + "/token", "jwks_uri", issuer + "/keys");
        assertTrue(get("/login/auth", "a=b").headers().firstValue("location").orElse("").startsWith(issuer + "/auth?tenant=1&response_type=code"));
        assertTrue(signIn("error=access_denied").startsWith("401 the identity provider refused"));
        assertTrue(signIn("code=x").startsWith("502 the identity provider did not issue a token"));
        answers.put("/token", "not json");
        assertTrue(signIn("code=x").startsWith("502 the identity provider did not issue a token"));
        answers.put("/token", "{\"access_token\":\"opaque\"}");
        assertTrue(signIn("code=x").startsWith("401 the identity provider's token was not accepted"));
        answers.put("/token", "{\"id_token\":\"" + part("{\"alg\":\"none\"}") + "." + part("{}") + ".x\"}");
        assertTrue(signIn("code=x").startsWith("401 the identity provider's token was not accepted: unsupported token algorithm"));
        assertEquals(400, get("/login/redirect?code=x&state=unknown", "jtak_oidc=unknown").statusCode());
    }

    @Test
    void garbageTokensAreRefusedNotCrashedOn() throws Exception {
        discovery("issuer", issuer, "jwks_uri", issuer + "/keys");
        answers.put("/keys", "{\"keys\":[]}");
        for (String token : List.of("aaaa.bbbb.cccc", part("[1]") + "." + part("{}") + ".x", part("{\"alg\":\"RS256\"}") + "." + part("nope") + ".AAAA", "a.b", "x")) {
            HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + "/api/me")).header("Authorization", "Bearer " + token).build();
            assertEquals(401, http.send(r, HttpResponse.BodyHandlers.ofString()).statusCode(), token);
        }
        answers.put("/keys", "broken");
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + "/api/me"))
                .header("Authorization", "Bearer " + part("{\"alg\":\"RS256\"}") + "." + part("{}") + ".AAAA").build();
        assertEquals(401, http.send(r, HttpResponse.BodyHandlers.ofString()).statusCode());
    }
}
