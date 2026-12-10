package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.fed.FedConfig;
import org.jtak.fed.FedProto;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A v1 federate that sends every event straight back without provenance, as FreeTAKServer does, must not cause duplicates. */
class FedEchoTest {
    @Test
    void echoedEventsAreDroppedOnce() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        int tcp = FederationTest.freePort();
        int fedPort = FederationTest.freePort();
        Server s = FederationTest.server("Echo", tcp);
        Path caDir = Files.createTempDirectory("jtak-echo-ca");
        CertAuthority other = CertAuthority.loadOrCreate(caDir, "Other", "Other", 2048);
        CertAuthority.Issued id = other.issueClient("echofed", Duration.ofDays(1));
        s.start();
        try {
            s.federation.config.update(c -> {
                c.put("enabled", true);
                c.put("v1Port", fedPort);
                FedConfig.list(c, "trustedCAs").add(Pem.certificate(other.cert()));
            });
            s.federation.apply();
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            ks.setKeyEntry("k", id.key(), new char[0], new X509Certificate[] {id.cert(), other.cert()});
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, new char[0]);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), new TrustManager[] {new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] c, String a) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] c, String a) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }}, null);
            FederationTest.await(() -> listening(fedPort), 10_000);
            try (SSLSocket fed = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", fedPort)) {
                fed.startHandshake();
                DataInputStream in = new DataInputStream(fed.getInputStream());
                DataOutputStream out = new DataOutputStream(fed.getOutputStream());
                Thread.ofVirtual().start(() -> {
                    try {
                        while (true) {
                            byte[] b = new byte[in.readInt()];
                            in.readFully(b);
                            FedProto.Event f = FedProto.decode(b);
                            f.provenance.clear();
                            byte[] back = FedProto.encode(f);
                            synchronized (out) {
                                out.writeInt(back.length);
                                out.write(back);
                                out.flush();
                            }
                        }
                    } catch (Exception e) {
                        return;
                    }
                });
                FederationTest.await(() -> s.federation.connectedCount() == 1, 10_000);
                try (FederationTest.Tak a = new FederationTest.Tak(tcp);
                        FederationTest.Tak b = new FederationTest.Tak(tcp)) {
                    b.sa("ECHO-B", "Bee");
                    Thread.sleep(500);
                    b.events.clear();
                    a.sa("ECHO-A", "Ay");
                    int seen = 0;
                    long end = System.currentTimeMillis() + 3000;
                    while (System.currentTimeMillis() < end) {
                        CotEvent e = b.events.poll(100, TimeUnit.MILLISECONDS);
                        if (e != null && e.uid.equals("ECHO-A")) {
                            seen++;
                        }
                    }
                    assertEquals(1, seen, "a federate's echo was delivered again");
                }
                long dropped =
                        s.broker.clients().stream()
                                .filter(c -> c.kind.equals("federate"))
                                .mapToLong(c -> c.dropped.get())
                                .sum();
                assertTrue(dropped > 0, "the echo never came back, so the test proved nothing");
            }
        } finally {
            s.close();
        }
    }

    private static boolean listening(int port) {
        try (java.net.Socket x = new java.net.Socket("127.0.0.1", port)) {
            return x.isConnected();
        } catch (java.io.IOException e) {
            return false;
        }
    }
}
