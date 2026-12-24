package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/** Sign-up, invitations and two-step sign-in when something is wrong with the request, the account or the mail server. */
class RegistrationTest {
    private static final String ADMIN = LiveServer.ADMIN;
    private static final String BLUE = LiveServer.BLUE;
    private static final String NOBODY = LiveServer.NOBODY;
    private static final String PASSWORD = "Sign-up-2026";
    private static final int MOST_ATTEMPTS = 20;

    /** Something the server is sent, with the status and text it answers. */
    private record Refusal(int status, String sent, String answer) {
    }

    private AccountsTest.FakeSmtp mail;
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        mail = new AccountsTest.FakeSmtp();
        live = new LiveServer(c -> {
            c.emailEnabled = true;
            c.emailHost = "127.0.0.1";
            c.emailPort = mail.port();
            c.emailSecurity = "none";
            c.emailUsername = "mailer";
            c.emailPassword = "mailpass";
            c.emailFrom = "jtak@example.org";
            c.emailPublicUrl = "https://tak.example.org/";
            c.allowRegistration = true;
            c.approveRegistrations = false;
            c.blockedDomains = List.of("evil.test");
        });
    }

    @AfterEach
    void stop() throws IOException {
        live.close();
        mail.close();
    }

    private static String form(String name, String email, String password) {
        return LiveServer.json("username", name, "email", email, "password", password);
    }

    /** Runs a call while the mail server cannot be reached. */
    private void withoutMail(int status, String who, String method, String path, String body, String part) throws Exception {
        Config c = live.server.config();
        c.emailPort = ServerTest.freePort();
        live.expect(status, who, method, path, body, part);
        c.emailPort = mail.port();
    }

    @Test
    void signUpRefusesBadRequestsAndCleansUp() throws Exception {
        live.server.accounts.update(BLUE, a -> {
            a.put("email", "blair@example.org");
            return a;
        });
        String path = "/api/register";
        List<Refusal> refused = List.of(
            new Refusal(400, form("ann", "nowhere", PASSWORD), "valid email"),
            new Refusal(403, form("ann", "ann@evil.test", PASSWORD), "that email address"),
            new Refusal(400, form("ann", "ann@example.org", "pass:word-2026"), "cannot contain"),
            new Refusal(409, form("ann", "Blair@example.org", PASSWORD), "already uses"),
            new Refusal(409, form(BLUE, "ann@example.org", PASSWORD), "taken"),
            new Refusal(400, form("ann", "ann@example.org", "short"), "password"),
            new Refusal(400, form("a/b", "ann@example.org", PASSWORD), "user names"));
        for (Refusal r : refused) {
            live.expect(r.status(), NOBODY, "POST", path, r.sent(), r.answer());
        }
        withoutMail(503, NOBODY, "POST", path, form("ann", "ann@example.org", PASSWORD), "try again later");
        assertNull(live.server.directory.user("ann"), "an account nobody can confirm was kept");
        live.expect(200, NOBODY, "POST", path, form("ann", "ann@example.org", PASSWORD), "Check your email");
        String letter = mail.next("ann@example.org").body();
        assertTrue(letter.contains("https://tak.example.org/#/verify/"), letter);
        String token = AccountsTest.link(letter, "/#/verify/");
        live.expect(200, NOBODY, "POST", "/api/register/verify", LiveServer.json("token", token), "ready");
        assertFalse(live.server.directory.user("ann").disabled());
        live.server.config().allowRegistration = false;
        live.expect(404, NOBODY, "POST", path, form("bob", "bob@example.org", PASSWORD), "not open");
        live.expect(403, NOBODY, "POST", "/register/user?emailAddress=bob@example.org", "", "not open");
    }

    @Test
    void theOfficialPagesCreateAccountsFromLinks() throws Exception {
        live.expect(400, NOBODY, "POST", "/register/user?emailAddress=nowhere", "", "valid email");
        withoutMail(503, NOBODY, "POST", "/register/user?emailAddress=bob@example.org", "", "could not be sent");
        live.expect(200, NOBODY, "POST", "/register/user?emailAddress=bob@example.org", "", "Check your email");
        String page = "/register/token/" + AccountsTest.link(mail.next("bob@example.org").body(), "/register/token/");
        live.expect(200, NOBODY, "GET", page, null, "Account created", "bob@example.org", "!administrator will approve");
        live.expect(400, NOBODY, "GET", page, null, "Link expired");

        live.expect(400, ADMIN, "POST", "/register/admin/invite?emailAddress=nowhere", "", "valid email");
        live.expect(400, ADMIN, "POST", "/register/admin/invite?emailAddress=cat@example.org&group=a%01b", "", "invalid group");
        withoutMail(503, ADMIN, "POST", "/register/admin/invite?emailAddress=cat@example.org", "", "could not be sent");
        live.addUser("cat@example.org", false, "Blue");
        live.expect(200, ADMIN, "POST", "/register/admin/invite?emailAddress=cat@example.org", "", "invitation sent");
        String cat = "/register/token/" + AccountsTest.link(mail.next("cat@example.org").body(), "/register/token/");
        live.expect(200, NOBODY, "GET", cat, null, "cat@example.org-2");
        assertEquals(List.of(live.server.config().anonymousGroup), live.server.directory.user("cat@example.org-2").inGroups());

        List<Refusal> links = List.of(
            new Refusal(409, LiveServer.json("email", "cat@example.org", "groups", List.of("Blue")), "Account exists"),
            new Refusal(400, LiveServer.json("email", "\u00fc", "groups", List.of("Blue")), "Account not created"),
            new Refusal(400, "not an invitation", "Invalid link"),
            new Refusal(200, LiveServer.json("email", "x".repeat(90) + "@example.org", "groups", List.of("Blue")), "x".repeat(60)));
        for (Refusal l : links) {
            String token = live.server.accounts.issue("invite", l.sent(), Duration.ofHours(1));
            live.expect(l.status(), NOBODY, "GET", "/register/token/" + token, null, l.answer());
        }
    }

    @Test
    void accountSettingsAreChecked() throws Exception {
        String email = "/api/account/email";
        String enable = "/api/account/2fa/enable";
        String own = LiveServer.PASSWORD;
        live.expect(403, BLUE, "PUT", email, LiveServer.json("email", "blair@example.org", "password", "wrong"), "not correct");
        live.expect(400, BLUE, "PUT", email, LiveServer.json("email", "nowhere", "password", own), "not a valid");
        live.expect(400, BLUE, "POST", enable, LiveServer.json("method", "email"), "add an email address");
        live.expect(400, BLUE, "POST", enable, LiveServer.json("method", "fax"), "totp or email");
        live.expect(400, BLUE, "POST", enable, LiveServer.json("method", "totp", "code", "000000"), "not correct");
        live.expect(200, BLUE, "PUT", email, LiveServer.json("email", "blair@example.org", "password", own));
        withoutMail(503, BLUE, "POST", enable, LiveServer.json("method", "email"), "error");
        live.expect(200, BLUE, "POST", enable, LiveServer.json("method", "email"), "codeSent");
        String code = AccountsTest.digits(mail.next("blair@example.org").body());
        live.expect(400, BLUE, "POST", enable, LiveServer.json("method", "email", "code", "x"), "not correct");
        live.expect(200, BLUE, "POST", enable, LiveServer.json("method", "email", "code", code), "recoveryCodes");
        live.expect(200, BLUE, "GET", "/api/account", null, "\"twoFactor\":\"email\"", "\"emailEnabled\":true");

        String login = LiveServer.json("username", BLUE, "password", own);
        withoutMail(503, NOBODY, "POST", "/login", login, "could not be emailed");
        String challenge = challenge(login);
        String signIn = AccountsTest.digits(mail.next("blair@example.org", "sign-in code").body());
        String wrong = signIn.equals("111111") ? "222222" : "111111";
        String verify = "/api/login/verify";
        live.expect(401, NOBODY, "POST", verify, LiveServer.json("challenge", "none", "code", signIn), "start again");
        live.expect(401, NOBODY, "POST", verify, LiveServer.json("challenge", challenge, "code", wrong), "not correct");
        String cookie = live.send(NOBODY, "POST", verify, LiveServer.json("challenge", challenge, "code", signIn).getBytes(StandardCharsets.UTF_8))
                .headers().firstValue("set-cookie").orElseThrow().split(";")[0];
        HttpResponse<String> cleared = withCookie(cookie, email, LiveServer.json("email", "", "password", own));
        assertEquals(200, cleared.statusCode(), cleared.body());
        assertEquals("", live.server.accounts.get(BLUE).twoFactor(), "two-step sign-in by email needs an address");

        live.server.accounts.update(LiveServer.RED, a -> {
            a.put("email", "remy@example.org");
            a.put("twoFactor", "email");
            return a;
        });
        String gone = challenge(LiveServer.json("username", LiveServer.RED, "password", own));
        live.server.directory.setDisabled(LiveServer.RED, true);
        live.expect(401, NOBODY, "POST", verify, LiveServer.json("challenge", gone, "code", signIn), "not available");

        live.expect(404, ADMIN, "DELETE", "/api/users/nobody/2fa", null, "no such user");
        live.expect(404, ADMIN, "POST", "/api/users/" + BLUE + "/approve", "", "waiting for approval");
        live.expect(400, ADMIN, "POST", "/api/settings/email/test", "{}", "enter an address");
        live.expect(200, ADMIN, "POST", "/api/settings/email/test", LiveServer.json("to", "chief@example.org"), "ok");
        assertNotNull(mail.next("chief@example.org"));
        withoutMail(502, ADMIN, "POST", "/api/settings/email/test", LiveServer.json("to", "chief@example.org"), "error");
    }

    private String challenge(String login) throws Exception {
        return Json.str(Json.parseObject(live.expect(200, NOBODY, "POST", "/login", login, "challenge")), "challenge", "");
    }

    private HttpResponse<String> withCookie(String cookie, String path, String body) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path)).header("Cookie", cookie)
                    .header("X-Requested-With", "test").PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void guessingEndsAfterAFewAttempts() throws Exception {
        String forgot = LiveServer.json("login", "someone");
        for (int i = 0; i < MOST_ATTEMPTS; i++) {
            live.expect(200, NOBODY, "POST", "/api/password/forgot", forgot, "If an account");
        }
        live.expect(429, NOBODY, "POST", "/api/password/forgot", forgot, "too many");
        live.expect(429, NOBODY, "POST", "/api/register", form("ann", "ann@example.org", PASSWORD), "too many");
        live.expect(429, NOBODY, "POST", "/register/user?emailAddress=ann@example.org", "", "too many");
        live.expect(429, NOBODY, "POST", "/api/login/verify", "{}", "too many");
        live.expect(400, NOBODY, "POST", "/api/password/reset", LiveServer.json("token", "x", "password", "short"), "password");
        live.expect(400, NOBODY, "POST", "/api/password/reset", LiveServer.json("token", "x", "password", PASSWORD), "expired");
    }
}
