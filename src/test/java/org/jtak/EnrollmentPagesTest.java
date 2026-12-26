package org.jtak;

import org.jtak.pki.CertAuthority;
import org.jtak.pki.CertificateRequests;
import org.jtak.util.Json;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Collections;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;

/** The pages that hand certificates to signed-in devices. */
class EnrollmentPagesTest {
    private static final String SIGN = "/Marti/api/tls/signClient";
    private static final String KEY_STORE = "/Marti/api/tls/makeClientKeyStore";
    private static final String SHA256_WITH_RSA = "1.2.840.113549.1.1.11";
    private static LiveServer live;
    private static KeyPair key;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
        key = CertAuthority.rsa(2048);
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static HttpResponse<byte[]> sign(String path, String subject, String accept) throws Exception {
        byte[] body = CertificateRequests.request(subject, key, "SHA256withRSA", SHA256_WITH_RSA);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path))
                .header("Authorization", ServerTest.basic(BLUE, LiveServer.PASSWORD)).POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (!accept.isEmpty()) {
            b.header("Accept", accept);
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    private static String text(HttpResponse<byte[]> r) {
        return new String(r.body(), StandardCharsets.UTF_8);
    }

    private static KeyStore open(byte[] store, String password) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(new ByteArrayInputStream(store), password.toCharArray());
        return ks;
    }

    @Test
    void certificatesComeInTheFormThatWasAskedFor() throws Exception {
        HttpResponse<byte[]> json = sign(SIGN + "/v2?clientUid=PHONE-1", "CN=blair", "");
        assertEquals(200, json.statusCode(), text(json));
        String signed = Json.str(Json.parseObject(text(json)), "signedCert", "");
        assertTrue(text(json).contains("ca0") && !signed.isEmpty(), text(json));
        assertTrue(text(sign(SIGN + "/v2", "CN=BLAIR", "application/xml")).contains("<enrollment><signedCert>"));
        HttpResponse<byte[]> plain = sign(SIGN + "/v2", "CN=blair", "text/plain");
        assertTrue(plain.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"), plain.headers().toString());
        KeyStore store = open(sign(SIGN + "?clientUid=PHONE-2", "CN=blair", "").body(), live.config.certPassword);
        assertEquals(2, store.size());
        assertEquals("blair", CertAuthority.commonName((X509Certificate) store.getCertificate(Collections.list(store.aliases()).getFirst())));
        live.get(ADMIN, "/api/certificates", "PHONE-1", "PHONE-2");
    }

    @Test
    void requestsForSomeoneElseAreRefused() throws Exception {
        HttpResponse<byte[]> other = sign(SIGN + "/v2", "CN=chief", "");
        assertEquals(400, other.statusCode());
        assertTrue(text(other).contains("must be your user name"), text(other));
        live.expect(400, BLUE, "POST", SIGN + "/v2", "not a request", "invalid certificate request");
        live.expect(403, BLUE, "GET", KEY_STORE + "?cn=" + RED, null, "only create certificates for yourself");
        live.expect(404, ADMIN, "GET", KEY_STORE + "?cn=nobody", null, "no such user");
        int certificates = live.server.directory.certificates().size();
        live.expect(400, BLUE, "GET", KEY_STORE + "?password=short", null, "at least 6 characters");
        assertEquals(certificates, live.server.directory.certificates().size(), "a refused request made a certificate");
    }

    @Test
    void aKeyStoreHoldsTheUsersOwnKey() throws Exception {
        KeyStore own = open(live.send(BLUE, "GET", KEY_STORE + "?password=longer-one", null).body(), "longer-one");
        String alias = Collections.list(own.aliases()).getFirst();
        assertTrue(own.isKeyEntry(alias), alias + " has no key");
        assertEquals("blair", live.server.directory.identityFor((X509Certificate) own.getCertificate(alias)).name());
        KeyStore made = open(live.send(ADMIN, "GET", KEY_STORE + "?cn=" + RED, null).body(), live.config.certPassword);
        assertEquals("remy", live.server.directory.identityFor((X509Certificate) made.getCertificate(Collections.list(made.aliases()).getFirst())).name());
    }
}
