package org.jtak;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.PASSWORD;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Open web connections end when the account behind them changes. */
class UserSocketsTest {
    private static final String CHANGING = "casey";
    private static final String OTHER = "olly";
    private static final List<String> PAGES = List.of("/api/stream", "/api/calls/ws", "/api/logs/stream", "/api/plugins/intercept?types=none");
    private static final int WAIT_SECONDS = 10;
    private static final int STILL_OPEN_MS = 400;
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> { });
        live.addUser(CHANGING, true, "Blue");
        live.addUser(OTHER, false, "Blue");
    }

    @AfterEach
    void stop() {
        live.close();
    }

    /** One open connection that notices when the server ends it. */
    static final class Socket implements WebSocket.Listener {
        private final CountDownLatch ended = new CountDownLatch(1);
        private final String page;

        Socket(LiveServer live, String page, String authorization) throws Exception {
            this.page = page;
            URI address = URI.create("ws://127.0.0.1:" + live.server.config().httpPort + page);
            HttpClient.newHttpClient().newWebSocketBuilder().header("Authorization", authorization).buildAsync(address, this).get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        Socket(LiveServer live, String page, CertAuthority.Issued own) throws Exception {
            this.page = page;
            URI address = URI.create("wss://127.0.0.1:" + live.server.config().httpsPort + page);
            SSLContext tls = Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(live.server.ca.cert()));
            HttpClient.newBuilder().sslContext(tls).build().newWebSocketBuilder().buildAsync(address, this).get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            ended.countDown();
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            ended.countDown();
        }

        void mustEnd() throws InterruptedException {
            assertTrue(ended.await(WAIT_SECONDS, TimeUnit.SECONDS), page + " stayed open");
        }

        void mustStay() throws InterruptedException {
            assertFalse(ended.await(STILL_OPEN_MS, TimeUnit.MILLISECONDS), page + " was ended");
        }
    }

    private List<Socket> openPages() throws Exception {
        List<Socket> open = new ArrayList<>();
        for (String page : PAGES) {
            open.add(new Socket(live, page, ServerTest.basic(CHANGING, PASSWORD)));
        }
        return open;
    }

    private void change(boolean ends, Runnable change) throws Exception {
        List<Socket> open = openPages();
        Socket other = new Socket(live, "/api/stream", ServerTest.basic(OTHER, PASSWORD));
        change.run();
        for (Socket socket : open) {
            if (ends) {
                socket.mustEnd();
            } else {
                socket.mustStay();
            }
        }
        other.mustStay();
    }

    @Test
    void aChangeOfRightsEndsThem() throws Exception {
        change(false, () -> live.server.directory.putUser(CHANGING, "", true, List.of("Blue"), List.of("Blue")));
        change(true, () -> live.server.directory.putUser(CHANGING, "", true, List.of("Red"), List.of("Red")));
        change(true, () -> live.server.directory.putUser(CHANGING, "", false, List.of("Red"), List.of("Red")));
    }

    @Test
    void aNewPasswordEndsThem() throws Exception {
        change(true, () -> live.server.directory.putUser(CHANGING, "Another-pass-2026", true, List.of("Blue"), List.of("Blue")));
    }

    @Test
    void blockingTheAccountEndsThem() throws Exception {
        change(true, () -> live.server.directory.setDisabled(CHANGING, true));
    }

    @Test
    void deletingTheAccountEndsThem() throws Exception {
        change(true, () -> live.server.directory.deleteUser(CHANGING));
    }

    @Test
    void aDeletedTokenEndsItsConnections() throws Exception {
        var made = Json.parseObject(live.expect(200, CHANGING, "POST", "/api/tokens", json("name", "script")));
        Socket withToken = new Socket(live, "/api/stream", "Bearer " + Json.str(made, "token", ""));
        Socket withPassword = new Socket(live, "/api/stream", ServerTest.basic(CHANGING, PASSWORD));
        withToken.mustStay();
        live.expect(204, CHANGING, "DELETE", "/api/tokens/" + Json.str(made, "id", ""), null);
        withToken.mustEnd();
        withPassword.mustStay();
    }

    private CertAuthority.Issued certificate() throws Exception {
        CertAuthority.Issued own = live.server.ca.issueClient(CHANGING, Duration.ofDays(1));
        live.server.directory.recordCert(own.cert(), CHANGING, "", "test");
        return own;
    }

    @Test
    void aRevokedCertificateEndsItsConnections() throws Exception {
        for (String page : List.of("POST /api/certificates/%s/revoke", "POST /api/certs/%s/revoke", "DELETE /Marti/api/certadmin/cert/revoke/%s",
                "DELETE /Marti/api/certadmin/cert/delete/%s", "POST /api/users/" + CHANGING + "/revoke")) {
            CertAuthority.Issued kept = certificate();
            CertAuthority.Issued revoked = certificate();
            List<Socket> open = new ArrayList<>();
            for (String socketPage : PAGES) {
                open.add(new Socket(live, socketPage, revoked));
            }
            Socket other = new Socket(live, "/api/stream", kept);
            Socket withPassword = new Socket(live, "/api/stream", ServerTest.basic(CHANGING, PASSWORD));
            String[] call = page.formatted(revoked.cert().getSerialNumber().toString(16)).split(" ");
            int status = live.send(LiveServer.ADMIN, call[0], call[1], null).statusCode();
            assertTrue(status == 200 || status == 204, page + " gave " + status);
            for (Socket socket : open) {
                socket.mustEnd();
            }
            withPassword.mustStay();
            if (page.contains("%s")) {
                other.mustStay();
            } else {
                other.mustEnd();
            }
        }
    }

    /** Changes the account in the middle of the next sign-in, after its password was checked. */
    private void whileSigningIn(Runnable change) {
        Predicate<String> usual = live.server.directory.usesSecondStep;
        live.server.directory.usesSecondStep = name -> {
            if (name.equals(CHANGING)) {
                live.server.directory.usesSecondStep = usual;
                change.run();
            }
            return usual.test(name);
        };
    }

    @Test
    void aChangeDuringTheSignInEndsTheNewConnection() throws Exception {
        whileSigningIn(() -> live.server.directory.putUser(CHANGING, "", true, List.of("Blue"), List.of("Blue")));
        new Socket(live, "/api/stream", ServerTest.basic(CHANGING, PASSWORD)).mustStay();
        whileSigningIn(() -> live.server.directory.putUser(CHANGING, "", true, List.of("Red"), List.of("Red")));
        new Socket(live, "/api/stream", ServerTest.basic(CHANGING, PASSWORD)).mustEnd();
        whileSigningIn(() -> live.server.directory.deleteUser(CHANGING));
        new Socket(live, "/api/stream", ServerTest.basic(CHANGING, PASSWORD)).mustEnd();
    }

    @Test
    void aPasswordChangedDuringTheSignInEndsTheNewConnection() throws Exception {
        for (String page : List.of("/api/stream", DEVICE)) {
            whileSigningIn(() -> live.server.directory.setPassword(CHANGING, "Another-pass-2026"));
            new Socket(live, page, ServerTest.basic(CHANGING, PASSWORD)).mustEnd();
            live.server.directory.setPassword(CHANGING, PASSWORD);
            new Socket(live, page, ServerTest.basic(CHANGING, PASSWORD)).mustStay();
        }
    }

    @Test
    void aNewConnectionDoesNotWaitForASecondPasswordCheck() throws Exception {
        Predicate<String> usual = live.server.directory.usesSecondStep;
        AtomicInteger checks = new AtomicInteger();
        live.server.directory.usesSecondStep = name -> {
            checks.incrementAndGet();
            return usual.test(name);
        };
        try {
            new Socket(live, "/api/stream", ServerTest.basic(CHANGING, PASSWORD)).mustStay();
        } finally {
            live.server.directory.usesSecondStep = usual;
        }
        assertEquals(1, checks.get(), "password checks for one connection");
    }

    private static final String DEVICE = "/takproto/1";

    @Test
    void aDeviceWithARevokedCertificateIsDisconnected() throws Exception {
        CertAuthority.Issued revoked = certificate();
        Socket kept = new Socket(live, DEVICE, certificate());
        Socket device = new Socket(live, DEVICE, revoked);
        live.expect(204, LiveServer.ADMIN, "POST", "/api/certificates/" + revoked.cert().getSerialNumber().toString(16) + "/revoke", "");
        device.mustEnd();
        kept.mustStay();
        live.server.directory.setDisabled(CHANGING, true);
        kept.mustEnd();
    }

    @Test
    void aDeviceFollowsTheSignInItUsed() throws Exception {
        var made = Json.parseObject(live.expect(200, CHANGING, "POST", "/api/tokens", json("name", "script")));
        String form = "grant_type=password&username=" + CHANGING + "&password=" + PASSWORD;
        var access = Json.parseObject(live.expect(200, LiveServer.NOBODY, "POST", "/oauth/token?" + form, ""));
        Socket withToken = new Socket(live, DEVICE, "Bearer " + Json.str(made, "token", ""));
        Socket withCertificate = new Socket(live, DEVICE, certificate());
        Socket withAccess = new Socket(live, DEVICE, "Bearer " + Json.str(access, "access_token", ""));
        Socket withPassword = new Socket(live, DEVICE, ServerTest.basic(CHANGING, PASSWORD));
        Socket other = new Socket(live, DEVICE, ServerTest.basic(OTHER, PASSWORD));
        live.server.directory.putUser(CHANGING, "", false, List.of("Red"), List.of("Red"));
        withPassword.mustStay();
        withAccess.mustStay();
        live.server.directory.setPassword(CHANGING, "Another-pass-2026");
        withPassword.mustEnd();
        withAccess.mustEnd();
        withToken.mustStay();
        live.expect(204, LiveServer.ADMIN, "DELETE", "/api/tokens/" + Json.str(made, "id", ""), null);
        withToken.mustEnd();
        withCertificate.mustStay();
        other.mustStay();
    }

    @Test
    void aChangeDuringTheSignInEndsTheNewDevice() throws Exception {
        whileSigningIn(() -> live.server.directory.putUser(CHANGING, "", true, List.of("Blue"), List.of("Red")));
        new Socket(live, DEVICE, ServerTest.basic(CHANGING, PASSWORD)).mustEnd();
        whileSigningIn(() -> live.server.directory.putUser(CHANGING, "", true, List.of("Red"), List.of("Red")));
        new Socket(live, DEVICE, ServerTest.basic(CHANGING, PASSWORD)).mustEnd();
        new Socket(live, DEVICE, ServerTest.basic(CHANGING, PASSWORD)).mustStay();
    }

    /** Such a certificate gives no administrator rights, which must not be taken for rights the user lost since signing in. */
    @Test
    void aCertificateFromAPasswordAloneStaysUsableAfterTheSecondStepIsSwitchedOff() throws Exception {
        live.server.directory.putUser(CHANGING, "", true, List.of("Blue"), List.of("Blue"));
        CertAuthority.Issued own = certificate();
        live.server.directory.markPasswordOnly(own.cert());
        for (String page : List.of("/api/stream", DEVICE)) {
            new Socket(live, page, own).mustStay();
        }
    }

    // A binary message of a web page, which a page has to send masked.
    private static byte[] frame(byte[] message) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0x82, (byte) (0x80 | 126), (byte) (message.length >> 8), (byte) message.length, 0, 0, 0, 0});
        out.writeBytes(message);
        return out.toByteArray();
    }

    /** A program that does not hang up when it is told to must not be listened to any longer. */
    @Test
    void whoeverLostAccessIsNotHeardAnyLonger() throws Exception {
        try (java.net.Socket stubborn = new java.net.Socket("127.0.0.1", live.config.httpPort)) {
            stubborn.setSoTimeout(WAIT_SECONDS * 1000);
            java.io.OutputStream out = stubborn.getOutputStream();
            out.write(("GET " + DEVICE + " HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: a2V5\r\nSec-WebSocket-Version: 13\r\nAuthorization: "
                    + ServerTest.basic(CHANGING, PASSWORD) + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            out.write(frame(ServerTest.sa("WHILE-ALLOWED", "One").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            assertEquals("seen", ServerTest.waitFor(() -> live.server.broker.latest("WHILE-ALLOWED") == null ? "" : "seen", "seen", WAIT_SECONDS * 1000));
            live.server.directory.setDisabled(CHANGING, true);
            out.write(frame(ServerTest.sa("AFTERWARDS", "Two").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            assertTrue(stubborn.getInputStream().readAllBytes().length > 0, "the server did not end the connection");
            assertEquals(null, live.server.broker.latest("AFTERWARDS"), "a person without access was still heard");
        }
    }
}
