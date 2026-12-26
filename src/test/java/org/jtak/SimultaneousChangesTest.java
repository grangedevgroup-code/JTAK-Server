package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.auth.Accounts;
import org.jtak.auth.Bcrypt;
import org.jtak.auth.Directory;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Two people who change the same thing at the same moment. */
class SimultaneousChangesTest {
    private static final String NOBODY = LiveServer.NOBODY;
    private static final String MANAGE = "/user-management/api";
    private static final String NEW_PASSWORD = "Changed-2026";
    private static final int TOTP_STEP_SECONDS = 30;
    private static final int ROUNDS = 5;
    private static final int QUICK_ROUNDS = 60;

    private AccountsTest.FakeSmtp mail;
    private LiveServer live;
    private String admin;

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
            c.allowRegistration = true;
            c.approveRegistrations = false;
        });
        admin = live.token(LiveServer.ADMIN);
    }

    @AfterEach
    void stop() throws IOException {
        live.close();
        mail.close();
    }

    /** Starts every call at the same moment and returns the answers in the same order. */
    private static <T> List<T> together(List<Callable<T>> calls) throws Exception {
        CyclicBarrier start = new CyclicBarrier(calls.size());
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> running = new ArrayList<>();
            for (Callable<T> call : calls) {
                running.add(threads.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            List<T> answers = new ArrayList<>();
            for (Future<T> f : running) {
                answers.add(f.get());
            }
            return answers;
        }
    }

    private static long hashingMillis() {
        long start = System.nanoTime();
        assertNotNull(Bcrypt.hash(NEW_PASSWORD));
        return (System.nanoTime() - start) / 1_000_000;
    }

    /** Calls a change while the password of an account is being hashed, a little later in each round. */
    private void duringAPasswordChange(int round, String user, Callable<String> change) throws Exception {
        long delay = hashingMillis() * round / ROUNDS;
        together(List.of(
            () -> new String(live.send(admin, "PUT", MANAGE + "/change-user-password", LiveServer.json("username", user, "password", NEW_PASSWORD)
                    .getBytes(StandardCharsets.UTF_8)).body(), StandardCharsets.UTF_8),
            () -> {
                Thread.sleep(delay);
                return change.call();
            }));
    }

    /** An account that is shut out must not come back because its password was being changed. */
    @Test
    void aPasswordChangeKeepsWhatIsDecidedMeanwhile() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String disabled = "disabled" + round;
            String demoted = "demoted" + round;
            String deleted = "deleted" + round;
            for (String user : List.of(disabled, demoted, deleted)) {
                live.addUser(user, true, "Blue");
            }
            duringAPasswordChange(round, disabled, () -> live.expect(204, admin, "POST", "/api/users/" + disabled + "/disabled", "{\"disabled\":true}"));
            assertTrue(live.server.directory.user(disabled).disabled(), "a disabled account was enabled again");
            duringAPasswordChange(round, demoted, () -> live.expect(200, admin, "POST", "/api/users", LiveServer.json("name", demoted, "admin", false, "groups", List.of("Red"))));
            Directory.User now = live.server.directory.user(demoted);
            assertFalse(now.admin(), "a former administrator got the rights back");
            assertEquals(List.of("Red"), now.inGroups());
            assertNotNull(live.server.directory.authenticate(demoted, NEW_PASSWORD), "the new password was lost");
            duringAPasswordChange(round, deleted, () -> live.expect(204, admin, "DELETE", "/api/users/" + deleted, null));
            assertNull(live.server.directory.user(deleted), "a deleted account came back");
        }
    }

    private HttpResponse<String> post(HttpClient http, String path, String type, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path)).header("Content-Type", type)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> login(HttpClient http, String user) throws Exception {
        return post(http, "/api/login", "application/json", LiveServer.json("username", user, "password", LiveServer.PASSWORD));
    }

    private Map<String, Object> token(HttpClient http, String fields) throws Exception {
        return Json.parseObject(post(http, "/oauth/token", "application/x-www-form-urlencoded", fields).body());
    }

    private String me(HttpClient http, String header, String value) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + "/api/me")).header(header, value).build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    /** Whoever still knows the old password must not keep a session that was started during the change. */
    @Test
    void aSignInWithTheOldPasswordEndsWithIt() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            for (int round = 0; round < ROUNDS; round++) {
                String user = "changed" + round;
                live.addUser(user, false, "Blue");
                List<String> cookies = new CopyOnWriteArrayList<>();
                List<String> tokens = new CopyOnWriteArrayList<>();
                duringAPasswordChange(round, user, () -> {
                    together(List.of(
                        () -> login(http, user).headers().firstValue("set-cookie").map(c -> cookies.add(c.split(";")[0])),
                        () -> tokens.add(Json.str(token(http, "grant_type=password&username=" + user + "&password=" + LiveServer.PASSWORD), "access_token", ""))));
                    return "";
                });
                assertEquals(401, login(http, user).statusCode());
                for (String cookie : cookies) {
                    assertFalse(me(http, "Cookie", cookie).contains(user), "a session with the old password still works in round " + round);
                }
                for (String token : tokens) {
                    assertFalse(me(http, "Authorization", "Bearer " + token).contains(user), "a token for the old password still works in round " + round);
                }
            }
        }
    }

    @Test
    void aRefreshTokenWorksOnce() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            String refresh = Json.str(token(http, "grant_type=password&username=" + LiveServer.BLUE + "&password=" + LiveServer.PASSWORD), "refresh_token", "");
            for (int round = 0; round < QUICK_ROUNDS; round++) {
                String fields = "grant_type=refresh_token&refresh_token=" + refresh;
                List<Map<String, Object>> answers = together(Collections.nCopies(2, () -> token(http, fields)));
                List<Map<String, Object>> made = answers.stream().filter(answer -> answer.containsKey("refresh_token")).toList();
                assertEquals(1, made.size(), "a refresh token was used twice in round " + round);
                refresh = Json.str(made.getFirst(), "refresh_token", "");
            }
        }
    }

    private int signUp(String name, String email) throws Exception {
        return live.send(NOBODY, "POST", "/api/register", LiveServer.json("username", name, "email", email, "password", "Mine-" + email.replace("@", "-"))
                .getBytes(StandardCharsets.UTF_8)).statusCode();
    }

    @Test
    void oneOfTwoPeopleWhoSignUpWithTheSameNameGetsIt() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String name = "twin" + round;
            List<String> addresses = List.of("a" + round + "@example.org", "b" + round + "@example.org");
            List<Integer> answers = together(List.of(() -> signUp(name, addresses.get(0)), () -> signUp(name, addresses.get(1))));
            assertEquals(List.of(200, 409), answers.stream().sorted().toList());
            String winner = addresses.get(answers.indexOf(200));
            assertEquals(winner, live.server.accounts.get(name).email());
            assertTrue(live.server.directory.user(name).disabled(), "the account could be used before its address was confirmed");
            String token = AccountsTest.link(mail.next(winner).body(), "/verify/");
            live.expect(200, NOBODY, "POST", "/api/register/verify", LiveServer.json("token", token));
            assertNotNull(live.server.directory.authenticate(name, "Mine-" + winner.replace("@", "-")), "the account has the other person's password");
        }
    }

    @Test
    void anEmailAddressBelongsToOneAccount() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String address = "shared" + round + "@example.org";
            String first = "first" + round;
            String second = "second" + round;
            List<Integer> answers = together(List.of(() -> signUp(first, address), () -> signUp(second, address)));
            assertEquals(List.of(200, 409), answers.stream().sorted().toList());
            boolean isFirst = answers.getFirst() == 200;
            assertNotNull(live.server.directory.user(isFirst ? first : second));
            assertNull(live.server.directory.user(isFirst ? second : first), "an account without an address was left behind");
        }
    }

    /** A reset link or a half finished sign-in must not outlive the account or the password it was made for. */
    @Test
    void whatWasStartedForAnAccountEndsWithIt() throws Exception {
        live.addUser("casey", false, "Blue");
        live.expect(200, "casey", "PUT", "/api/account/email", LiveServer.json("email", "casey@example.org", "password", LiveServer.PASSWORD));
        live.expect(200, NOBODY, "POST", "/api/password/forgot", LiveServer.json("login", "casey"));
        String old = AccountsTest.link(mail.next("casey@example.org", "/reset/").body(), "/reset/");
        live.expect(204, admin, "DELETE", "/api/users/casey", null);
        live.addUser("casey", true, "Blue");
        live.expect(400, NOBODY, "POST", "/api/password/reset", LiveServer.json("token", old, "password", NEW_PASSWORD), "expired");
        String secret = Accounts.newTotpSecret();
        live.server.accounts.update("casey", a -> {
            a.put("twoFactor", "totp");
            a.put("totp", secret);
            return a;
        });
        String waiting = live.expect(200, NOBODY, "POST", "/api/login", LiveServer.json("username", "casey", "password", LiveServer.PASSWORD), "challenge");
        String challenge = Json.str(Json.parseObject(waiting), "challenge", "");
        String code = Accounts.totp(secret, Instant.now().getEpochSecond() / TOTP_STEP_SECONDS);
        live.expect(200, admin, "PUT", MANAGE + "/change-user-password", LiveServer.json("username", "casey", "password", NEW_PASSWORD));
        live.expect(401, NOBODY, "POST", "/api/login/verify", LiveServer.json("challenge", challenge, "code", code), "expired");
    }

    @Test
    void missionsNeverBecomeEachOthersParents() throws Exception {
        for (String name : List.of("East", "West")) {
            live.expect(201, admin, "PUT", "/Marti/api/missions/" + name + "?creatorUid=C", null);
        }
        for (int round = 0; round < QUICK_ROUNDS; round++) {
            List<Integer> answers = together(List.of(
                () -> live.send(admin, "PUT", "/Marti/api/missions/East/parent/West", null).statusCode(),
                () -> live.send(admin, "PUT", "/Marti/api/missions/West/parent/East", null).statusCode()));
            assertEquals(List.of(200, 400), answers.stream().sorted().toList(), "round " + round);
            for (String name : List.of("East", "West")) {
                live.expect(200, admin, "DELETE", "/Marti/api/missions/" + name + "/parent", null);
            }
        }
    }

    @Test
    void settingsChangedAtOnceAreAllSaved() throws Exception {
        for (int round = 1; round <= QUICK_ROUNDS; round++) {
            String days = Integer.toString(round);
            together(List.of(
                () -> live.expect(200, admin, "PATCH", "/api/config", "{\"retention\":{\"fileDays\":" + days + "}}"),
                () -> live.expect(200, admin, "PATCH", "/api/config", "{\"retention\":{\"missionDays\":" + days + "},\"name\":\"Round " + days + "\"}")));
            Config now = live.server.config();
            assertEquals("Round " + days + " " + days + " " + days, now.name + " " + now.fileDays + " " + now.missionDays);
        }
    }

    @Test
    void aMapLayerChangedTwiceAtOnceHasBothChanges() throws Exception {
        String layers = "/Marti/api/maplayers";
        live.expect(200, admin, "POST", layers, "{\"uid\":\"hills\",\"name\":\"Hills\"}");
        for (int round = 1; round <= QUICK_ROUNDS; round++) {
            String zoom = Integer.toString(round);
            together(List.of(
                () -> live.expect(200, admin, "PUT", layers, "{\"uid\":\"hills\",\"minZoom\":" + zoom + "}"),
                () -> live.expect(200, admin, "PUT", layers, "{\"uid\":\"hills\",\"maxZoom\":" + zoom + "}")));
            Map<String, Object> layer = Json.objects(Json.parseObject(live.get(admin, layers + "/all")), "data").getFirst();
            assertEquals("Hills " + zoom + " " + zoom, layer.get("name") + " " + layer.get("minZoom") + " " + layer.get("maxZoom"));
        }
    }

    @Test
    void aPersonPutInTwoGroupsAtOnceIsInBoth() throws Exception {
        for (int round = 0; round < QUICK_ROUNDS; round++) {
            List<Callable<String>> changes = new ArrayList<>();
            for (String group : List.of("North" + round, "South" + round)) {
                changes.add(() -> live.expect(200, admin, "PUT", MANAGE + "/update-group-users", Json.write(Map.of("groupname", group, "usersInGroup", List.of(LiveServer.BLUE)))));
            }
            together(changes);
            assertTrue(live.server.directory.user(LiveServer.BLUE).inGroups().containsAll(List.of("North" + round, "South" + round)),
                    "one of two changes was lost in " + live.server.directory.user(LiveServer.BLUE).inGroups());
        }
    }
}
