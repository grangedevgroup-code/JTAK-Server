package org.jtak;

import org.jtak.core.LetsEncrypt;
import org.jtak.net.ConnectionGuard;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LetsEncryptTest {
    private static final String NAME = "tak.example.org";
    private static final String PUBLIC_ALIAS = "public";

    @TempDir
    private Path dir;
    private Path certs;
    private FakeCertificateAuthority authority;
    private final Config config = new Config();
    private final Tls.Keys keys = new Tls.Keys(null, new X509Certificate[0]);

    @BeforeEach
    void start() throws Exception {
        certs = Files.createDirectories(dir.resolve("certs"));
        authority = new FakeCertificateAuthority(dir.resolve("authority"), FederationTest.freePort());
        config.bind = "127.0.0.1";
        config.acme = authority.settings(NAME);
    }

    @AfterEach
    void stop() {
        authority.close();
    }

    private LetsEncrypt open() {
        return new LetsEncrypt(certs, () -> config, keys, ConnectionGuard.uncapped());
    }

    private X509Certificate shown() {
        X509Certificate[] chain = keys.getCertificateChain(PUBLIC_ALIAS);
        return chain == null ? null : chain[0];
    }

    @Test
    void aCertificateIsRequestedKeptAndRenewedInTime() throws Exception {
        authority.noncesToRefuse = 1;
        LetsEncrypt client = open();
        assertFalse(client.covers(NAME));
        assertEquals("", client.renew(false));
        assertEquals(List.of("mailto:ops@example.org"), authority.contacts);
        assertEquals(List.of(NAME), client.status().get("names"));
        assertEquals("", client.status().get("error"));
        assertNull(client.challenge("token-tak-example-org"), "a finished challenge is still answered");
        X509Certificate first = shown();
        assertArrayEquals(first.getEncoded(), Pem.readCertificates(Files.readString(certs.resolve("acme.pem"))).getFirst().getEncoded());
        assertFalse(Files.exists(certs.resolve("acme-key-next.pem")));
        org.jtak.util.PrivateFilesTest.assertPrivate(certs.resolve("acme-key.pem"));
        org.jtak.util.PrivateFilesTest.assertPrivate(certs.resolve("acme-account.key"));

        assertTrue(client.covers(NAME));
        for (String host : List.of("other.example.org", "192.0.2.7", "2001:db8::1", "")) {
            assertFalse(client.covers(host), host + " counts as a name in the certificate");
        }

        assertEquals("", client.renew(false));
        assertEquals(1, authority.issued.get(), "a fresh certificate was renewed");
        config.acme = authority.settings(NAME, "www.example.org");
        authority.validity = Duration.ofDays(20);
        assertEquals("", client.renew(false));
        assertEquals(List.of(NAME, "www.example.org"), client.status().get("names"));
        assertEquals("", client.renew(false));
        assertEquals(3, authority.issued.get(), "a certificate about to expire was not renewed");

        keys.setPublic(null, null);
        LetsEncrypt again = open();
        assertEquals(3, authority.issued.get());
        assertEquals(List.of(NAME, "www.example.org"), again.status().get("names"));
        assertNotNull(shown(), "the stored certificate was not loaded");
    }

    @Test
    void anInterruptedRenewalIsFinishedOrRepeated() throws Exception {
        assertEquals("", open().renew(true));
        Files.move(certs.resolve("acme-key.pem"), certs.resolve("acme-key-next.pem"));
        Files.copy(certs.resolve("acme-account.key"), certs.resolve("acme-key.pem"));
        keys.setPublic(null, null);
        open();
        assertNotNull(shown(), "the waiting key was not put in place");
        assertFalse(Files.exists(certs.resolve("acme-key-next.pem")));

        Files.copy(certs.resolve("acme-account.key"), certs.resolve("acme-key.pem"), StandardCopyOption.REPLACE_EXISTING);
        keys.setPublic(null, null);
        LetsEncrypt mismatched = open();
        assertNull(shown(), "a certificate was used with another key");
        assertEquals("", mismatched.renew(false));
        assertEquals(2, authority.issued.get());

        CertAuthority other = CertAuthority.loadOrCreate(Files.createDirectories(dir.resolve("other")), "Other", "Kind", 2048);
        Files.writeString(certs.resolve("acme-key.pem"), org.jtak.pki.Pem.privateKey(other.issueServer(NAME, List.of(NAME), java.time.Duration.ofDays(1)).key()));
        keys.setPublic(null, null);
        open();
        assertNull(shown(), "a certificate was used with a key of another kind");

        Files.writeString(certs.resolve("acme.pem"), "damaged");
        keys.setPublic(null, null);
        LetsEncrypt damaged = open();
        assertNull(shown());
        assertEquals("", damaged.renew(false));
        assertNotNull(shown());
    }

    @Test
    void settingsAreCheckedBeforeAnythingIsRequested() throws Exception {
        LetsEncrypt client = open();
        config.acme = authority.settings("192.0.2.1", "localhost", "bad name.org", "tak.example.a-", " TAK.Example.org ", NAME);
        assertEquals(List.of(NAME), client.domains());
        config.acme = authority.settings("192.0.2.1");
        assertTrue(client.renew(true).contains("at least one DNS name"));
        config.acme = Map.of();
        assertTrue(client.renew(true).contains("turned off"));
        config.acme = authority.settings(NAME);
        try (ServerSocket taken = new ServerSocket(authority.challengePort, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            assertTrue(client.renew(true).contains("port " + taken.getLocalPort() + " is needed"));
        }
        config.httpPort = authority.challengePort;
        assertTrue(client.renew(true).contains("ConnectException") || !client.status().get("error").equals(""));
        config.httpPort = 0;
        config.acme.put("trustFile", "");
        assertFalse(client.renew(true).isEmpty(), "an authority nobody trusts was used");
        config.acme.put("trustFile", dir.resolve("missing.pem").toString());
        assertTrue(client.renew(true).contains("missing.pem"));
        assertEquals(0, authority.issued.get());
    }

    /** An answer the certificate authority gives instead of the right one, and the error it leads to. */
    private record Broken(String path, String body, int status, String error) {
    }

    @Test
    void brokenAuthorityAnswersNeverReplaceTheCertificate() throws IOException {
        LetsEncrypt client = open();
        assertEquals("", client.renew(true));
        X509Certificate kept = shown();
        String authorization = "/authorization/" + NAME;
        List<Broken> broken = List.of(
            new Broken("/directory", "", 500, "directory answered 500"),
            new Broken("/nonce", "", 200, "no nonce"),
            new Broken("/account", "{}", 201, "no location"),
            new Broken("/order", "{\"type\":\"urn:ietf:params:acme:error:rateLimited\",\"detail\":\"too many\"}", 429, "too many"),
            new Broken("/order", "plain text", 503, "HTTP 503"),
            new Broken(authorization, "{\"status\":\"pending\",\"challenges\":[{\"type\":\"dns-01\"}]}", 200, "no usable http-01"),
            new Broken(authorization, "{\"status\":\"pending\",\"challenges\":[{\"type\":\"http-01\",\"url\":\"https://x\",\"token\":\"../a\"}]}", 200, "no usable http-01"),
            new Broken(authorization, Json.write(Json.map("status", "invalid", "identifier", Json.map("value", NAME), "challenges",
                List.of(Json.map("type", "http-01", "url", authority.url("/challenge/" + NAME), "token", "t", "error", Json.map("detail", "wrong answer"))))),
                200, NAME + " failed validation: wrong answer"),
            new Broken(authorization, Json.write(Json.map("status", "invalid", "identifier", Json.map("value", NAME), "challenges",
                List.of(Json.map("type", "http-01", "url", authority.url("/challenge/" + NAME), "token", "t")))), 200, NAME + " failed validation"),
            new Broken("/order/1", "{\"status\":\"invalid\"}", 200, "order became invalid"),
            new Broken("/certificate", "not a certificate", 200, "not PEM"));
        for (Broken b : broken) {
            authority.brokenPath = b.path();
            authority.brokenBody = b.body();
            authority.brokenStatus = b.status();
            String said = client.renew(true);
            assertTrue(said.contains(b.error()), b.path() + " gave " + said);
            assertEquals(said, client.status().get("error"));
        }
        authority.brokenPath = "";
        authority.noncesToRefuse = 100;
        assertTrue(client.renew(true).contains("kept rejecting nonces"));
        authority.noncesToRefuse = 0;
        assertEquals(kept, shown());
        assertEquals("", client.renew(true), "a later request did not recover");
    }

    @Test
    void anAuthorityThatTakesItsTimeIsWaitedFor() throws Exception {
        authority.isSlow = true;
        assertEquals("", open().renew(false));
        assertNotNull(shown(), "no certificate arrived");
        assertEquals(1, authority.issued.get());
    }

    /** When the dashboard already has the port the authority looks at, it answers for the certificate request too. */
    @Test
    void theDashboardAnswersTheAuthorityOnItsOwnPort() throws Exception {
        try (LiveServer live = new LiveServer(c -> c.bind = "127.0.0.1");
                FakeCertificateAuthority near = new FakeCertificateAuthority(dir.resolve("near"), live.config.httpPort)) {
            live.server.changeConfig(c -> c.acme = near.settings(NAME));
            assertEquals("", live.server.letsEncrypt.renew(true));
            assertEquals(List.of(1, true), List.of(near.issued.get(), live.server.letsEncrypt.covers(NAME)));
        }
    }

    @Test
    void whileARequestRunsAnotherIsNotStarted() throws Exception {
        LetsEncrypt client = open();
        List<Object> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        authority.whenAsked = () -> {
            seen.add(client.renew(true));
            seen.add(client.status().get("running"));
            seen.add(answer("/"));
            seen.add(answer("/.well-known/acme-challenge/nobody-asked"));
        };
        assertEquals("", client.renew(false));
        assertEquals(List.of("", true, 404, 404), seen);
        assertEquals(1, authority.issued.get());
        assertEquals(false, client.status().get("running"));
    }

    private int answer(String path) {
        try (java.net.http.HttpClient web = java.net.http.HttpClient.newHttpClient()) {
            java.net.URI address = java.net.URI.create("http://127.0.0.1:" + authority.challengePort + path);
            return web.send(java.net.http.HttpRequest.newBuilder(address).build(), java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void halfOfAStoredPairIsNotUsed() throws Exception {
        assertEquals("", open().renew(true));
        Path strange = Files.copy(certs.resolve("acme-account.key"), certs.resolve("acme-key-next.pem"));
        keys.setPublic(null, null);
        open();
        assertNotNull(shown());
        assertTrue(Files.exists(strange), "a key of another certificate was put in place");

        Path key = certs.resolve("acme-key.pem");
        byte[] kept = Files.readAllBytes(key);
        Files.delete(key);
        keys.setPublic(null, null);
        open();
        assertNull(shown(), "a certificate was used without its key");
        Files.write(key, kept);
        Files.delete(certs.resolve("acme.pem"));
        LetsEncrypt again = open();
        assertNull(shown());
        String account = Files.readString(certs.resolve("acme-account.key"));
        Files.delete(certs.resolve("acme-account.pub"));
        assertEquals("", again.renew(false));
        assertFalse(account.equals(Files.readString(certs.resolve("acme-account.key"))), "an account key was used without its public half");
    }

    @Test
    void theAuthorityIsLetsEncryptUnlessAnotherIsNamed() {
        assertEquals("https://acme-v02.api.letsencrypt.org/directory", LetsEncrypt.directory(Map.of("directory", " ")));
        assertEquals("https://ca.example/dir", LetsEncrypt.directory(Map.of("directory", " https://ca.example/dir ")));
    }
}
