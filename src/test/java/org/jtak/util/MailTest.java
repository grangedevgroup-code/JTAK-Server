package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import org.jtak.Config;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Sending mail to servers that offer different sign-ins and encryption, or answer badly. */
class MailTest {
    @TempDir
    Path dir;
    private final Map<String, String> replies = new ConcurrentHashMap<>(Map.of("GREETING", "220 ready", "EHLO", "250-mail\r\n250-STARTTLS\r\n250 AUTH LOGIN", "DATA", "354 go", "QUIT", "221 bye",
            "STARTTLS", "220 go", "AUTH", "334 VXNlcm5hbWU6"));
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final Config config = new Config();
    private ServerSocket server;
    private SSLContext tls;

    @BeforeEach
    void start() throws Exception {
        CertAuthority ca = CertAuthority.loadOrCreate(dir, "Mail", "Test", 2048);
        CertAuthority.Issued own = ca.issueServer("localhost", List.of("localhost", "127.0.0.1"), Duration.ofDays(1));
        tls = Tls.context(own.key(), new X509Certificate[] {own.cert(), ca.cert()}, List.of(ca.cert()));
        Mail.useTlsFactory(tls.getSocketFactory());
        server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(this::accept);
        config.emailEnabled = true;
        config.emailHost = "127.0.0.1";
        config.emailPort = server.getLocalPort();
        config.emailFrom = "JTAK <server@example.org>";
        config.emailUsername = "mailer";
        config.emailPassword = "mailpass";
    }

    @AfterEach
    void stop() throws Exception {
        server.close();
        Mail.useTlsFactory((SSLSocketFactory) SSLSocketFactory.getDefault());
    }

    private void accept() {
        while (!server.isClosed()) {
            try (Socket s = server.accept()) {
                serve(config.emailSecurity.equals("tls") ? encrypted(s) : s);
            } catch (IOException e) {
                lines.add("connection ended");
            }
        }
    }

    private SSLSocket encrypted(Socket s) throws IOException {
        SSLSocket t = (SSLSocket) tls.getSocketFactory().createSocket(s, "127.0.0.1", s.getPort(), true);
        t.setUseClientMode(false);
        t.startHandshake();
        return t;
    }

    private void serve(Socket s) throws IOException {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
            if (lines.isEmpty() || !lines.getLast().equals("STARTTLS")) {
                say(s.getOutputStream(), replies.get("GREETING"));
            }
            boolean data = false;
            int signIn = 0;
            String line;
            while ((line = in.readLine()) != null) {
                lines.add(line);
                String verb = line.split("[ :]")[0];
                if (data) {
                    data = !line.equals(".");
                    if (!data) {
                        say(s.getOutputStream(), "250 queued");
                    }
                } else if (signIn > 0) {
                    say(s.getOutputStream(), signIn == 2 ? "334 UGFzc3dvcmQ6" : "235 welcome");
                    signIn--;
                } else {
                    say(s.getOutputStream(), replies.getOrDefault(verb, "250 ok"));
                    data = verb.equals("DATA");
                    signIn = line.equals("AUTH LOGIN") ? 2 : 0;
                    if (verb.equals("STARTTLS")) {
                        serve(encrypted(s));
                        return;
                    }
                }
            }
        }
    }

    private static void say(OutputStream out, String reply) throws IOException {
        out.write((reply + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private void send() throws IOException {
        Mail.send(config, "pat@example.org", "Übung", ".starts with a dot\nsecond line");
    }

    private String problem() {
        return assertThrows(IOException.class, this::send).getMessage();
    }

    @Test
    void mailIsEncryptedBeforeThePasswordIsSent() throws Exception {
        send();
        assertTrue(lines.indexOf("STARTTLS") < lines.indexOf("AUTH LOGIN"), lines.toString());
        assertTrue(lines.containsAll(List.of("bWFpbGVy", "bWFpbHBhc3M=", "MAIL FROM:<server@example.org>", "RCPT TO:<pat@example.org>", "Subject: =?utf-8?B?w5xidW5n?=")), lines.toString());
        config.emailSecurity = "tls";
        lines.clear();
        send();
        assertTrue(!lines.contains("STARTTLS") && lines.contains("DATA"), lines.toString());
    }

    @Test
    void badSettingsAreExplained() {
        config.emailFrom = "nobody";
        assertEquals("bad sender address: nobody", problem());
        config.emailFrom = "a@example.org";
        assertTrue(assertThrows(IOException.class, () -> Mail.send(config, "a..b@example.org", "x", "y")).getMessage().startsWith("bad email address"));
        config.emailEnabled = false;
        assertEquals("email is not set up on this server", problem());
    }

    @Test
    void badMailServersAreExplained() {
        replies.put("EHLO", "250-mail\r\n250 AUTH CRAM-MD5");
        assertTrue(problem().contains("does not offer STARTTLS"));
        config.emailSecurity = "none";
        assertTrue(problem().contains("offers no password sign-in"));
        replies.put("EHLO", "250 mail");
        assertTrue(problem().contains("offers no password sign-in"));
        config.emailUsername = "";
        replies.put("RCPT", "550 no such person");
        assertEquals("the mail server answered 550 no such person", problem());
        replies.put("MAIL", "what");
        assertEquals("the mail server sent an unreadable reply", problem());
    }

    @Test
    void aServerThatHangsUpIsExplained() throws Exception {
        server.close();
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            config.emailPort = silent.getLocalPort();
            Thread.ofVirtual().start(() -> {
                try {
                    silent.accept().close();
                } catch (IOException e) {
                    lines.add("no connection");
                }
            });
            assertTrue(assertThrows(IOException.class, this::send).getMessage().matches("the mail server closed the connection|Connection reset"));
        }
    }
}
