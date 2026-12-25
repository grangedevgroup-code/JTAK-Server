package org.jtak.agent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.jtak.pki.CertAuthority;

/** Stands in for the download sites of other companies, reached by a child program as its web proxy. */
final class DownloadSite implements AutoCloseable {
    private static final char[] PASSWORD = "download-site".toCharArray();
    private static final int BACKLOG = 20;
    private static final List<String> HOSTS = List.of("tailscale.com", "pkgs.tailscale.com", "install.zerotier.com", "download.zerotier.com");

    private final Map<String, String> pages = new ConcurrentHashMap<>();
    private final ServerSocket listener = new ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress());
    private final SSLContext tls = SSLContext.getInstance("TLS");
    private final Path trust;

    DownloadSite(Path dir) throws Exception {
        CertAuthority authority = CertAuthority.loadOrCreate(Files.createDirectories(dir), "Downloads", "Test", 2048);
        CertAuthority.Issued issued = authority.issueServer(HOSTS.getFirst(), HOSTS, Duration.ofDays(1));
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("site", issued.key(), PASSWORD, new java.security.cert.Certificate[] {issued.cert()});
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, PASSWORD);
        tls.init(managers.getKeyManagers(), null, null);
        trust = Files.write(dir.resolve("trust.p12"), CertAuthority.trustStore(PASSWORD, authority.cert()));
        Thread.ofVirtual().start(this::accept);
    }

    /** Java settings that send a child program here and make it trust the certificate. */
    String options() {
        return "-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=" + listener.getLocalPort() + " -Djavax.net.ssl.trustStore=" + trust
                + " -Djavax.net.ssl.trustStorePassword=" + new String(PASSWORD);
    }

    void page(String url, String body) {
        URI u = URI.create(url);
        pages.put(u.getHost() + u.getRawPath(), body);
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                Socket s = listener.accept();
                Thread.ofVirtual().start(() -> serve(s));
            } catch (IOException e) {
                return;
            }
        }
    }

    // The first line of a request, after reading past its headers.
    private static String request(Socket s) throws IOException {
        StringBuilder head = new StringBuilder();
        while (head.indexOf("\r\n\r\n") < 0) {
            int c = s.getInputStream().read();
            if (c < 0) {
                throw new IOException("the request ended early");
            }
            head.append((char) c);
        }
        return new BufferedReader(new InputStreamReader(new java.io.ByteArrayInputStream(head.toString().getBytes(StandardCharsets.ISO_8859_1)),
                StandardCharsets.ISO_8859_1)).readLine();
    }

    private void serve(Socket plain) {
        try (plain) {
            String host = request(plain).split(" ")[1].replace(":443", "");
            plain.getOutputStream().write("HTTP/1.1 200 Connected\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            try (SSLSocket s = (SSLSocket) tls.getSocketFactory().createSocket(plain, null, true)) {
                s.setUseClientMode(false);
                String path = request(s).split(" ")[1];
                String body = pages.get(host + path);
                String head = "HTTP/1.1 " + (body == null ? "404 Not Found" : "200 OK") + "\r\nContent-Length: " + (body == null ? 0 : body.length()) + "\r\nConnection: close\r\n\r\n";
                s.getOutputStream().write((head + (body == null ? "" : body)).getBytes(StandardCharsets.US_ASCII));
            }
        } catch (IOException e) {
            System.err.println("download site: " + e.getMessage());
        }
    }

    @Override
    public void close() throws IOException {
        listener.close();
    }
}
