package org.jtak.pki;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Waiting for a certificate authority that takes its time. */
class AcmeWaitingTest {
    private final AtomicInteger asked = new AtomicInteger();
    private final AtomicInteger accounts = new AtomicInteger();
    private volatile boolean isAnswered;
    private HttpServer authority;
    private String base;

    @BeforeEach
    void start() throws Exception {
        authority = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + authority.getAddress().getPort();
        authority.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            x.getResponseHeaders().set("Replay-Nonce", "n");
            x.getResponseHeaders().set("Location", base + (path.equals("/new-order") ? "/order" : "/account/1"));
            String answer = switch (path) {
                case "/directory" -> Json.write(Json.map("newNonce", base + "/nonce", "newAccount", base + "/account", "newOrder", base + "/new-order"));
                case "/order" -> Json.write(Json.map("status", asked.incrementAndGet() > 1 ? "valid" : "processing", "certificate", base + "/certificate"));
                case "/new-order" -> Json.write(Json.map("authorizations", java.util.List.of(base + "/authorization"), "finalize", base + "/finalize"));
                case "/authorization" -> Json.write(Json.map("status", isAnswered ? "valid" : "pending", "challenges",
                        java.util.List.of(Json.map("type", "http-01", "url", base + "/challenge", "token", "abc"))));
                case "/challenge" -> {
                    isAnswered = true;
                    yield "";
                }
                case "/certificate" -> "-----BEGIN CERTIFICATE-----";
                case "/account" -> "{\"number\":" + accounts.incrementAndGet() + "}";
                default -> "";
            };
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        authority.start();
    }

    @AfterEach
    void stop() {
        authority.stop(0);
    }

    private Acme client(Duration patience) throws Exception {
        KeyPairGenerator keys = KeyPairGenerator.getInstance("EC");
        keys.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair account = keys.generateKeyPair();
        Acme client = new Acme(base + "/directory", account, null, null, patience);
        client.register();
        client.register();
        assertEquals(1, accounts.get(), "the account was made twice");
        return client;
    }

    private static boolean isDone(java.util.Map<String, Object> order) {
        return "valid".equals(order.get("status"));
    }

    @Test
    void anAuthorityMayAnswerAChallengeWithNothing() throws Exception {
        java.util.List<String> shown = new java.util.concurrent.CopyOnWriteArrayList<>();
        KeyPairGenerator keys = KeyPairGenerator.getInstance("EC");
        keys.initialize(new ECGenParameterSpec("secp256r1"));
        String chain = client(Duration.ofMinutes(1)).obtain(java.util.List.of("tak.example.org"), keys.generateKeyPair(), (token, answer) -> {
            shown.add(token);
            return () -> shown.add("removed");
        });
        assertEquals("-----BEGIN CERTIFICATE-----", chain);
        assertEquals(java.util.List.of("abc", "removed"), shown);
    }

    @Test
    void anAnswerThatIsNotReadyIsAskedForAgain() throws Exception {
        assertEquals("valid", client(Duration.ofMinutes(1)).poll(base + "/order", AcmeWaitingTest::isDone).get("status"));
        assertEquals(2, asked.get());
    }

    @Test
    void anAuthorityThatNeverFinishesIsGivenUp() throws Exception {
        Acme client = client(Duration.ofSeconds(-1));
        assertEquals("acme: timed out waiting for the certificate authority", assertThrows(IOException.class, () -> client.poll(base + "/order", AcmeWaitingTest::isDone)).getMessage());
    }

    @Test
    void anAccountKeyThatCannotSignIsReported() throws Exception {
        KeyPairGenerator curves = KeyPairGenerator.getInstance("EC");
        curves.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair mixed = new KeyPair(curves.generateKeyPair().getPublic(), KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate());
        Acme client = new Acme(base + "/directory", mixed, "", null);
        assertEquals("acme: could not sign the request", assertThrows(IOException.class, client::register).getMessage());
    }
}
