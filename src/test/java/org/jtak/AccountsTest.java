package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.auth.Accounts;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Timeout(120)
class AccountsTest {
    static Path dir;
    static Server server;
    static int http;
    static FakeSmtp smtp;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        smtp = new FakeSmtp();
        dir = Files.createTempDirectory("jtak-accounts");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = ServerTest.freePort();
        c.udpPort = TestPorts.freeTcpAndUdpPort();
        c.tlsPort = ServerTest.freePort();
        http = ServerTest.freePort();
        c.httpPort = http;
        c.httpsPort = ServerTest.freePort();
        c.enrollPort = ServerTest.freePort();
        c.emailEnabled = true;
        c.emailHost = "127.0.0.1";
        c.emailPort = smtp.port();
        c.emailSecurity = "none";
        c.emailUsername = "mailer";
        c.emailPassword = "mailpass";
        c.emailFrom = "JTAK <jtak@example.com>";
        c.allowRegistration = true;
        c.approveRegistrations = true;
        c.allowedDomains = List.of("example.org");
        c.registrationGroups = List.of("Signups");
        c.save(dir.resolve("config.json"));
        server = new Server(dir, "test");
        server.directory.putUser("boss", "bosspass1", true, List.of("Blue"), List.of("Blue"));
        server.accounts.update("boss", a -> {
            a.put("email", "boss@example.org");
            return a;
        });
        server.start();
    }

    @AfterAll
    static void stop() throws IOException {
        server.close();
        smtp.close();
    }

    @Test
    void totpMatchesTheRfcVectors() {
        String secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
        assertEquals("287082", Accounts.totp(secret, 59 / 30));
        assertEquals("081804", Accounts.totp(secret, 1111111109L / 30));
        assertEquals("005924", Accounts.totp(secret, 1234567890L / 30));
    }

    @Test
    void signUpNeedsEmailConfirmationAndApproval() throws Exception {
        HttpResponse<String> blocked = call("POST", "/api/register", null,
                "{\"username\":\"eve\",\"email\":\"eve@evil.test\",\"password\":\"evepass12\"}");
        assertEquals(403, blocked.statusCode(), blocked.body());

        HttpResponse<String> r = call("POST", "/api/register", null,
                "{\"username\":\"dana\",\"email\":\"dana@example.org\",\"password\":\"danapass1\"}");
        assertEquals(200, r.statusCode(), r.body());
        Mail m = smtp.next("dana@example.org");
        assertTrue(m.auth.startsWith("AUTH PLAIN "), "signed in to the mail server");
        String token = link(m.body, "/#/verify/");
        assertEquals(401, login("dana", "danapass1").statusCode(), "unconfirmed accounts cannot sign in");

        HttpResponse<String> v = call("POST", "/api/register/verify", null, "{\"token\":\"" + token + "\"}");
        assertTrue(v.body().contains("approve"), v.body());
        assertEquals(400, call("POST", "/api/register/verify", null, "{\"token\":\"" + token + "\"}").statusCode());
        smtp.next("boss@example.org", "dana registered");
        assertEquals(401, login("dana", "danapass1").statusCode(), "unapproved accounts cannot sign in");

        assertEquals(204, call("POST", "/api/users/dana/approve", basic("boss", "bosspass1"), "").statusCode());
        smtp.next("dana@example.org");
        assertEquals(200, login("dana", "danapass1").statusCode());
        assertEquals(List.of("Signups"), server.directory.user("dana").inGroups());
    }

    @Test
    void officialInvitationCreatesTheAccountOnce() throws Exception {
        HttpResponse<String> r = call("POST", "/register/admin/invite?emailAddress=frank@example.org&group=Red",
                basic("boss", "bosspass1"), "");
        assertEquals(200, r.statusCode(), r.body());
        String path = "/register/token/" + link(smtp.next("frank@example.org").body, "/register/token/");
        HttpResponse<String> page = call("GET", path, null, null);
        assertEquals(200, page.statusCode(), page.body());
        String password = ServerTest.between(page.body(), "<dt>Password</dt><dd>", "</dd>");
        assertEquals("frank@example.org", server.accounts.get("frank@example.org").email());
        assertEquals(List.of("Red"), server.directory.user("frank@example.org").inGroups());
        assertEquals(400, call("GET", path, null, null).statusCode(), "links work once");
        smtp.next("frank@example.org");
        assertEquals(401, login("frank@example.org", password).statusCode(), "invited accounts wait for approval");
        assertEquals(204, call("POST", "/api/users/frank@example.org/approve", basic("boss", "bosspass1"), "").statusCode());
        assertEquals(200, login("frank@example.org", password).statusCode());
        String users = call("GET", "/register/admin/users", basic("boss", "bosspass1"), null).body();
        assertTrue(users.contains("frank@example.org") && users.contains("com.bbn.user.registration.model.User"), users);
        assertEquals(403, call("POST", "/register/admin/invite?emailAddress=x@example.org",
                basic("frank@example.org", password), "").statusCode(), "only admins invite");
    }

    @Test
    void twoStepSignInGuardsAdminRights() throws Exception {
        server.directory.putUser("gina", "ginapass1", true, List.of("Blue"), List.of("Blue"));
        String auth = basic("gina", "ginapass1");
        String secret = Json.str(Json.parseObject(call("POST", "/api/account/2fa/totp", auth, "").body()), "secret", "");
        String code = Accounts.totp(secret, Instant.now().getEpochSecond() / 30);
        HttpResponse<String> on = call("POST", "/api/account/2fa/enable", auth,
                "{\"method\":\"totp\",\"code\":\"" + code + "\"}");
        assertEquals(200, on.statusCode(), on.body());
        List<String> recovery = Json.strings(Json.parseObject(on.body()), "recoveryCodes");
        assertEquals(10, recovery.size());

        assertEquals(403, call("GET", "/api/users", auth, null).statusCode(), "a password alone is not an admin");
        assertEquals(200, call("GET", "/api/me", auth, null).statusCode(), "a password alone still signs in");

        HttpResponse<String> first = login("gina", "ginapass1");
        assertEquals(200, first.statusCode());
        assertTrue(first.headers().firstValue("set-cookie").isEmpty(), "no session before the second step");
        String challenge = Json.str(Json.parseObject(first.body()), "challenge", "");
        assertEquals(401, verify(challenge, code).statusCode(), "a used code does not work twice");
        HttpResponse<String> ok = verify(challenge, recovery.getFirst());
        assertEquals(200, ok.statusCode(), ok.body());
        String cookie = ok.headers().firstValue("set-cookie").orElseThrow().split(";")[0];
        assertEquals(200, withCookie("/api/users", cookie).statusCode(), "the second step restores admin rights");

        String again = Json.str(Json.parseObject(login("gina", "ginapass1").body()), "challenge", "");
        assertEquals(401, verify(again, recovery.getFirst()).statusCode(), "recovery codes work once");

        server.directory.setDisabled("gina", true);
        assertEquals(401, withCookie("/api/me", cookie).statusCode(), "disabling a user ends the session");
    }

    @Test
    void passwordResetByEmailLink() throws Exception {
        server.directory.putUser("hank", "hankpass1", false, List.of("Blue"), List.of("Blue"));
        server.accounts.update("hank", a -> {
            a.put("email", "hank@example.org");
            return a;
        });
        HttpResponse<String> unknown = call("POST", "/api/password/forgot", null, "{\"login\":\"nobody\"}");
        HttpResponse<String> known = call("POST", "/api/password/forgot", null, "{\"login\":\"HANK@example.org\"}");
        assertEquals(unknown.body(), known.body(), "the answer does not reveal which accounts exist");
        String token = link(smtp.next("hank@example.org").body, "/#/reset/");
        assertEquals(400, call("POST", "/api/password/reset", null,
                "{\"token\":\"" + token + "\",\"password\":\"short\"}").statusCode());
        assertEquals(200, call("POST", "/api/password/reset", null,
                "{\"token\":\"" + token + "\",\"password\":\"hanknew12\"}").statusCode());
        assertEquals(401, login("hank", "hankpass1").statusCode());
        assertEquals(200, login("hank", "hanknew12").statusCode());
        assertEquals(400, call("POST", "/api/password/reset", null,
                "{\"token\":\"" + token + "\",\"password\":\"hankagain1\"}").statusCode());
    }

    @Test
    void emailSecondStepSendsACode() throws Exception {
        server.directory.putUser("ivy", "ivypass12", false, List.of("Blue"), List.of("Blue"));
        String auth = basic("ivy", "ivypass12");
        assertEquals(200, call("PUT", "/api/account/email", auth,
                "{\"email\":\"ivy@example.org\",\"password\":\"ivypass12\"}").statusCode());
        assertEquals(409, call("PUT", "/api/account/email", auth,
                "{\"email\":\"boss@example.org\",\"password\":\"ivypass12\"}").statusCode());
        assertTrue(call("POST", "/api/account/2fa/enable", auth, "{\"method\":\"email\"}").body().contains("codeSent"));
        String code = digits(smtp.next("ivy@example.org").body);
        assertEquals(200, call("POST", "/api/account/2fa/enable", auth,
                "{\"method\":\"email\",\"code\":\"" + code + "\"}").statusCode());
        String challenge = Json.str(Json.parseObject(login("ivy", "ivypass12").body()), "challenge", "");
        String signIn = digits(smtp.next("ivy@example.org").body);
        assertEquals(200, verify(challenge, signIn).statusCode());
        assertEquals(204, call("DELETE", "/api/users/ivy/2fa", basic("boss", "bosspass1"), null).statusCode());
        assertTrue(login("ivy", "ivypass12").headers().firstValue("set-cookie").isPresent());

        assertTrue(call("POST", "/api/account/2fa/enable", auth, "{\"method\":\"email\"}").body().contains("codeSent"));
        String again = digits(smtp.next("ivy@example.org").body);
        assertEquals(200, call("POST", "/api/account/2fa/enable", auth,
                "{\"method\":\"email\",\"code\":\"" + again + "\"}").statusCode());
        String last = Json.str(Json.parseObject(login("ivy", "ivypass12").body()), "challenge", "");
        HttpResponse<String> in = verify(last, digits(smtp.next("ivy@example.org").body));
        String cookie = in.headers().firstValue("set-cookie").orElseThrow().split(";")[0];
        assertEquals(403, turnOffSecondStep(cookie, "wrong-pass").statusCode());
        assertEquals(200, turnOffSecondStep(cookie, "ivypass12").statusCode());
        assertEquals("", server.accounts.get("ivy").twoFactor(), "users turn two-step sign-in off themselves");
    }

    private static HttpResponse<String> turnOffSecondStep(String cookie, String password) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + "/api/account/2fa"))
                .header("Cookie", cookie).header("X-Requested-With", "test")
                .method("DELETE", HttpRequest.BodyPublishers.ofString("{\"password\":\"" + password + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    static String digits(String body) {
        Matcher m = Pattern.compile("\\b(\\d{6})\\b").matcher(body);
        assertTrue(m.find(), body);
        return m.group(1);
    }

    static String link(String body, String marker) {
        Matcher m = Pattern.compile(Pattern.quote(marker) + "([A-Za-z0-9_\\-]+)").matcher(body);
        assertTrue(m.find(), body);
        return m.group(1);
    }

    static String basic(String u, String p) {
        return ServerTest.basic(u, p);
    }

    static HttpResponse<String> login(String u, String p) throws Exception {
        return call("POST", "/login", null, "{\"username\":\"" + u + "\",\"password\":\"" + p + "\"}");
    }

    static HttpResponse<String> verify(String challenge, String code) throws Exception {
        return call("POST", "/api/login/verify", null, "{\"challenge\":\"" + challenge + "\",\"code\":\"" + code + "\"}");
    }

    static HttpResponse<String> withCookie(String path, String cookie) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + path))
                .header("Cookie", cookie).build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> call(String method, String path, String auth, String body) throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + path))
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body));
        if (auth != null) {
            b.header("Authorization", auth);
        }
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A received message with its decoded text body. */
    record Mail(String to, String auth, String body) {
    }

    /** An SMTP server on the loopback address that keeps every message it receives. */
    static final class FakeSmtp implements AutoCloseable {
        final ServerSocket socket = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        final BlockingQueue<Mail> inbox = new LinkedBlockingQueue<>();

        FakeSmtp() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try {
                        Socket s = socket.accept();
                        Thread.ofVirtual().start(() -> serve(s));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        int port() {
            return socket.getLocalPort();
        }

        /** Waits for the next message to an address, skipping messages to others. */
        Mail next(String to) throws InterruptedException {
            return next(to, "");
        }

        /** Waits for the next message to an address whose body contains the text. */
        Mail next(String to, String text) throws InterruptedException {
            long end = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < end) {
                Mail m = inbox.poll(end - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
                if (m != null && m.to.equalsIgnoreCase(to) && m.body.contains(text)) {
                    return m;
                }
                if (m != null) {
                    inbox.add(m);
                    Thread.sleep(20);
                }
            }
            throw new AssertionError("no email to " + to);
        }

        private void serve(Socket s) {
            try (s;
                    BufferedReader in =
                            new BufferedReader(
                                    new InputStreamReader(
                                            s.getInputStream(), StandardCharsets.UTF_8))) {
                OutputStream out = s.getOutputStream();
                say(out, "220 fake ESMTP");
                String to = "";
                String auth = "";
                String line;
                while ((line = in.readLine()) != null) {
                    String up = line.toUpperCase(java.util.Locale.ROOT);
                    if (up.startsWith("EHLO")) {
                        say(out, "250-fake\r\n250-AUTH PLAIN LOGIN\r\n250 8BITMIME");
                    } else if (up.startsWith("AUTH PLAIN ")) {
                        String dec = new String(Base64.getDecoder().decode(line.substring(11)), StandardCharsets.UTF_8);
                        auth = dec.equals("\0mailer\0mailpass") ? line : "";
                        say(out, auth.isEmpty() ? "535 bad" : "235 ok");
                    } else if (up.startsWith("MAIL FROM:")) {
                        say(out, "250 ok");
                    } else if (up.startsWith("RCPT TO:<")) {
                        to = line.substring(9, line.indexOf('>'));
                        say(out, "250 ok");
                    } else if (up.equals("DATA")) {
                        say(out, "354 go");
                        StringBuilder msg = new StringBuilder();
                        while (!(line = in.readLine()).equals(".")) {
                            msg.append(line).append('\n');
                        }
                        String[] parts = msg.toString().split("\n\n", 2);
                        String text = new String(Base64.getMimeDecoder().decode(parts[1]), StandardCharsets.UTF_8);
                        inbox.add(new Mail(to, auth, text));
                        say(out, "250 queued");
                    } else if (up.equals("QUIT")) {
                        say(out, "221 bye");
                        return;
                    } else {
                        say(out, "500 what");
                    }
                }
            } catch (IOException e) {
                // the client hung up
            }
        }

        private static void say(OutputStream out, String reply) throws IOException {
            out.write((reply + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

}
