package org.jtak;

import org.jtak.core.LetsEncrypt;
import org.jtak.net.ConnectionGuard;
import org.jtak.net.Tls;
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
        config.acme = authority.settings("192.0.2.1", "localhost", "bad name.org", " TAK.Example.org ", NAME);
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
}
