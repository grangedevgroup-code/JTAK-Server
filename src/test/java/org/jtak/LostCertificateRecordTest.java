package org.jtak;

import java.io.IOException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import javax.net.ssl.SSLSocket;
import org.jtak.auth.Accounts;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;

/** Certificates this server signed but no longer has on record, as after restoring an older backup. */
class LostCertificateRecordTest {
    private static final int WAIT_MS = 10_000;
    private LiveServer live;
    private CertAuthority.Issued lost;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> { });
        lost = live.server.ca.issueClient(BLUE, Duration.ofDays(1));
    }

    @AfterEach
    void stop() {
        live.close();
    }

    private ServerTest.TakClient connect() throws Exception {
        SSLSocket s = (SSLSocket) Tls.context(lost.key(), new X509Certificate[] {lost.cert()}, List.of(live.server.ca.cert()))
                .getSocketFactory().createSocket("127.0.0.1", live.config.tlsPort);
        s.startHandshake();
        ServerTest.TakClient c = new ServerTest.TakClient(s);
        c.send(ServerTest.sa("LOST-1", "LOST"));
        return c;
    }

    @Test
    void theyAreListedOnceTheyAreUsed() throws Exception {
        try (ServerTest.TakClient device = connect()) {
            assertNotNull(device.next("t-x-takp-v", WAIT_MS), "the device was refused");
            live.get(ADMIN, "/Marti/api/certadmin/cert", lost.cert().getSerialNumber().toString(16));
        }
    }

    @Test
    void revokingAllCertificatesOfTheirUserKeepsThemOut() throws Exception {
        try (ServerTest.TakClient device = connect()) {
            assertNotNull(device.next("t-x-takp-v", WAIT_MS), "the device was refused");
            live.expect(200, ADMIN, "POST", "/api/users/blair/revoke", "");
        }
        try (ServerTest.TakClient again = connect()) {
            assertNull(again.next("t-x-takp-v", WAIT_MS), "the revoked certificate was let in again");
        } catch (IOException refused) {
            assertNull(live.server.broker.byUid("LOST-1"), "the refused device stayed connected");
        }
    }

    @Test
    void theyGiveNoAdministratorRightsWhenTheAccountHasASecondStep() throws Exception {
        CertAuthority.Issued chief = live.server.ca.issueClient(ADMIN, Duration.ofDays(1));
        live.server.accounts.update(ADMIN, a -> {
            a.put("email", "chief@example.org");
            a.put("twoFactor", "totp");
            a.put("totp", Accounts.newTotpSecret());
            return a;
        });
        assertFalse(live.server.directory.identityFor(chief.cert()).admin(), "nobody knows whether the second step was used for this certificate");
        assertTrue(live.server.directory.issued(chief.cert()));
    }
}
