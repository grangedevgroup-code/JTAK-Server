package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import org.jtak.fed.FedConfig;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Tries to join the federation ports with the certificate of an ordinary user. */
@Timeout(60)
class FederationAccessTest {
    private static final int REPLY_WAIT_MS = 3000;

    private static Server server;
    private static int v1Port;
    private static int v2Port;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        v1Port = FederationTest.freePort();
        v2Port = FederationTest.freePort();
        server = FederationTest.server("Access", FederationTest.freePort());
        server.start();
        server.federation.config.update(c -> {
            c.put("enabled", true);
            c.put("v1Port", v1Port);
            c.put("v2Port", v2Port);
        });
        server.federation.apply();
    }

    @AfterAll
    static void stop() throws Exception {
        server.close();
    }

    @Test
    void aUserCertificateCannotJoinAsAServer() throws Exception {
        CertAuthority.Issued user = server.ca.issueClient("walter", Duration.ofDays(1));
        assertFalse(staysOpen(user, v1Port, null), "federation v1 let a user in");
        assertFalse(staysOpen(user, v2Port, "h2"), "federation v2 let a user in");
        assertEquals(0, server.federation.connectedCount());
        assertEquals(2, refusals("walter"), "both refusals belong in the audit log");
    }

    @Test
    void anAdministratorCanStillSetUpAFederateWithACertificateFromThisServer() throws Exception {
        CertAuthority.Issued site = server.ca.issueClient("second-site", Duration.ofDays(1));
        server.federation.config.update(c -> FedConfig.list(c, "federates")
                .add(Json.map("id", CertAuthority.fingerprint(site.cert()), "name", "second-site")));
        assertTrue(staysOpen(site, v1Port, null), "federation v1 refused a federate that was set up");
        assertTrue(staysOpen(site, v2Port, "h2"), "federation v2 refused a federate that was set up");

        server.directory.recordCert(site.cert(), "second-site", "", "test");
        server.directory.revoke(site.cert().getSerialNumber().toString(16));
        assertFalse(staysOpen(site, v1Port, null), "a revoked certificate still joined");
    }

    private static long refusals(String name) throws IOException {
        long found = 0;
        try (Stream<Path> months = Files.list(server.audit.dir())) {
            for (Path month : months.toList()) {
                found += Files.readAllLines(month).stream().filter(line -> line.contains("federation.refused") && line.contains(name) && line.contains("a user certificate of this server")).count();
            }
        }
        return found;
    }

    private static boolean staysOpen(CertAuthority.Issued id, int port, String protocol) throws Exception {
        X509Certificate[] chain = {id.cert(), server.ca.cert()};
        var context = Tls.context(id.key(), chain, List.of(server.ca.cert()));
        try (SSLSocket s = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port)) {
            if (protocol != null) {
                SSLParameters p = s.getSSLParameters();
                p.setApplicationProtocols(new String[] {protocol});
                s.setSSLParameters(p);
            }
            s.setSoTimeout(REPLY_WAIT_MS);
            s.startHandshake();
            return s.getInputStream().read() >= 0;
        } catch (SocketTimeoutException e) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
