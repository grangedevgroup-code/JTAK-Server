package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.auth.Accounts;
import org.jtak.http.TestRequests;
import org.jtak.http.Response;
import org.jtak.auth.Bcrypt;
import org.jtak.core.Client;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Tries to get past two-step sign-in, password changes and account removal. */
@Timeout(120)
class AccountSecurityTest {
    private static final int TOTP_STEP_SECONDS = 30;
    private static final String ADMIN = "warden";
    private static final String PASSWORD = "wardenpass1";
    private static final List<String> GROUPS = List.of("Blue");

    private static Server server;
    private static int http;
    private static AccountsTest.FakeSmtp smtp;
    private static String certificateRequest;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        smtp = new AccountsTest.FakeSmtp();
        Path dir = Files.createTempDirectory("jtak-account-security");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = ServerTest.freePort();
        c.udpPort = TestPorts.free();
        c.tlsPort = ServerTest.freePort();
        http = ServerTest.freePort();
        c.httpPort = http;
        c.httpsPort = ServerTest.freePort();
        c.enrollPort = ServerTest.freePort();
        c.emailEnabled = true;
        c.emailHost = "127.0.0.1";
        c.emailPort = smtp.port();
        c.emailSecurity = "none";
        c.emailFrom = "JTAK <jtak@example.com>";
        c.save(dir.resolve("config.json"));
        server = new Server(dir, "test");
        server.directory.putUser(ADMIN, PASSWORD, true, GROUPS, GROUPS);
        server.start();
        certificateRequest = makeCertificateRequest(dir);
    }

    @AfterAll
    static void stop() throws Exception {
        server.close();
        smtp.close();
    }

    private static void turnOnTheSecondStep() {
        server.accounts.update(ADMIN, a -> {
            a.put("email", "warden@example.org");
            a.put("twoFactor", "totp");
            a.put("totp", Accounts.newTotpSecret());
            return a;
        });
    }

    @BeforeEach
    void startWithTheSecondStepOn() {
        turnOnTheSecondStep();
    }

    @TestFactory
    Stream<DynamicTest> aPasswordAloneCannotGetPastTheSecondStep() {
        return Stream.of(
                refused("DELETE", "/api/account/2fa", "{\"password\":\"" + PASSWORD + "\"}"),
                refused("POST", "/api/account/2fa/totp", ""),
                refused("POST", "/api/account/2fa/enable", "{\"method\":\"email\"}"),
                refused("PUT", "/api/account/email", "{\"email\":\"thief@example.org\",\"password\":\"" + PASSWORD + "\"}"),
                refused("POST", "/api/me/password", "{\"current\":\"" + PASSWORD + "\",\"password\":\"" + PASSWORD + "\"}"),
                refused("POST", "/api/tokens", "{\"name\":\"thief\"}"),
                refused("POST", "/api/connect/qr", "{\"kind\":\"atak\"}"),
                refused("POST", "/api/connect/enroll", "{}"),
                refused("POST", "/api/package/link", "{\"type\":\"cert\",\"host\":\"tak.example.org\"}"),
                refused("GET", "/api/package?type=cert&host=tak.example.org", null),
                refused("GET", "/api/packages/cert", null),
                refused("GET", "/Marti/api/tls/makeClientKeyStore", null));
    }

    private static DynamicTest refused(String method, String path, String body) {
        return DynamicTest.dynamicTest(method + " " + path, () -> {
            turnOnTheSecondStep();
            HttpResponse<String> r = call(method, path, ServerTest.basic(ADMIN, PASSWORD), body);
            assertEquals(403, r.statusCode(), r.body());
            assertTrue(r.body().contains("second step"), r.body());
            assertEquals("totp", server.accounts.get(ADMIN).twoFactor());
        });
    }

    @Test
    void aCertificateFromAPasswordAloneIsNotAnAdministrator() throws Exception {
        assertFalse(server.directory.identityFor(enroll(ServerTest.basic(ADMIN, PASSWORD))).admin());

        String token = server.tokens.createEnrollment(ADMIN, Duration.ofHours(1)).token();
        assertTrue(server.directory.identityFor(enroll(ServerTest.basic(ADMIN, token))).admin(),
                "an enrollment code comes from a full sign-in");
    }

    @Test
    void anAccountChangeDoesNotGiveAPasswordOnlyConnectionAdministratorRights() {
        Client c = new Client("tcp", "test", server.directory.authenticate(ADMIN, PASSWORD), BrokerTest.SILENT, 100);
        server.broker.register(c);
        try {
            assertFalse(c.identity().admin());
            server.refreshUser(ADMIN);
            assertFalse(c.identity().admin());
        } finally {
            c.close();
        }
    }

    @Test
    void theSecondStepStillOpensAccountSettings() throws Exception {
        server.directory.putUser("mona", "monapass12", true, GROUPS, GROUPS);
        String secret = Accounts.newTotpSecret();
        server.accounts.update("mona", a -> {
            a.put("twoFactor", "totp");
            a.put("totp", secret);
            return a;
        });
        String challenge = Json.str(Json.parseObject(login("mona", "monapass12").body()), "challenge", "");
        String code = Accounts.totp(secret, Instant.now().getEpochSecond() / TOTP_STEP_SECONDS);
        HttpResponse<String> in = call("POST", "/api/login/verify", null,
                "{\"challenge\":\"" + challenge + "\",\"code\":\"" + code + "\"}");
        assertEquals(200, in.statusCode(), in.body());
        String cookie = cookie(in);
        HttpResponse<String> off = withCookie("DELETE", "/api/account/2fa", cookie, "{\"password\":\"monapass12\"}");
        assertEquals(200, off.statusCode(), off.body());
        assertEquals("", server.accounts.get("mona").twoFactor());
    }

    @Test
    void removingAnAccountEndsItsCertificatesAndTokens() throws Exception {
        server.directory.putUser("otto", "ottopass12", true, GROUPS, GROUPS);
        X509Certificate cert = enroll(ServerTest.basic("otto", "ottopass12"));
        String apiToken = "Bearer " + server.tokens.create("otto", "script", 1).token();
        String oauth = "Bearer " + server.oauth.issue("otto", "access", Duration.ofHours(1)).token();
        assertNotNull(server.directory.identityFor(cert));

        assertEquals(200, call("GET", "/api/me", apiToken, null).statusCode());
        server.directory.deleteUser("otto");
        assertNull(server.directory.identityFor(cert), "the certificate of a removed account is refused");

        server.directory.putUser("otto", "another-otto1", false, GROUPS, GROUPS);
        assertEquals(401, call("GET", "/api/me", apiToken, null).statusCode(), "an old API token stays dead");
        assertEquals(401, call("GET", "/api/me", oauth, null).statusCode(), "an old OAuth token stays dead");
        assertNull(server.directory.identityFor(cert), "the old certificate does not become the new account");
    }

    @Test
    void aNewPasswordEndsOtherSignIns() throws Exception {
        server.directory.putUser("pia", "piapass123", false, GROUPS, GROUPS);
        String stolen = cookie(login("pia", "piapass123"));
        String own = cookie(login("pia", "piapass123"));
        String oauth = "Bearer " + server.oauth.issue("pia", "access", Duration.ofHours(1)).token();
        HttpResponse<String> changed = withCookie("POST", "/api/me/password", own,
                "{\"current\":\"piapass123\",\"password\":\"piapass456\"}");
        assertEquals(204, changed.statusCode(), changed.body());
        assertEquals(401, withCookie("GET", "/api/me", stolen, null).statusCode(), "other sessions end");
        assertEquals(401, call("GET", "/api/me", oauth, null).statusCode(), "OAuth tokens end");
        assertEquals(200, withCookie("GET", "/api/me", cookie(changed), null).statusCode(),
                "the browser that changed the password stays signed in");
    }

    @Test
    void aPasswordHashIsNotAcceptedAsAPassword() throws Exception {
        server.directory.putUser("rhea", "rheapass12", false, GROUPS, GROUPS);
        String costly = Bcrypt.hash("rheapass34").replaceFirst("\\$\\d\\d\\$", "\\$31\\$");
        HttpResponse<String> r = call("POST", "/api/me/password", ServerTest.basic("rhea", "rheapass12"),
                "{\"current\":\"rheapass12\",\"password\":\"" + costly + "\"}");
        assertEquals(400, r.statusCode(), r.body());
        assertFalse(costly.equals(server.directory.user("rhea").hash()));
    }

    @Test
    void aForgedHostHeaderDoesNotReachTheResetLink() throws Exception {
        String body = "{\"login\":\"" + ADMIN + "\"}";
        try (Socket s = new Socket("127.0.0.1", http)) {
            s.getOutputStream().write(("POST /api/password/forgot HTTP/1.1\r\nHost: evil.example.net\r\n"
                    + "Content-Type: application/json\r\nConnection: close\r\nContent-Length: " + body.length()
                    + "\r\n\r\n" + body).getBytes(StandardCharsets.US_ASCII));
            s.getInputStream().readAllBytes();
        }
        String mail = smtp.next("warden@example.org", "/#/reset/").body();
        assertFalse(mail.contains("evil.example.net"), mail);
        assertTrue(mail.contains("http://127.0.0.1:" + http + "/#/reset/"), mail);
    }

    @Test
    void aHugePageNumberIsAnEmptyPage() throws Exception {
        HttpResponse<String> r = call("GET", "/Marti/api/files/metadata?limit=1000&page=2147483",
                "Bearer " + server.tokens.create(ADMIN, "pages", 1).token(), null);
        assertEquals(200, r.statusCode(), r.body());
        HttpResponse<String> wrapped = call("GET", "/Marti/api/files/metadata?limit=1000&page=2147484",
                "Bearer " + server.tokens.create(ADMIN, "pages", 1).token(), null);
        assertEquals(200, wrapped.statusCode(), wrapped.body());
        HttpResponse<String> cops = call("GET", "/Marti/api/cops?offset=4294967295",
                "Bearer " + server.tokens.create(ADMIN, "pages", 1).token(), null);
        assertEquals(200, cops.statusCode(), cops.body());
    }

    private static X509Certificate enroll(String auth) throws Exception {
        HttpResponse<String> r = call("POST", "/Marti/api/tls/signClient/v2?clientUid=TEST", auth, certificateRequest);
        assertEquals(200, r.statusCode(), r.body());
        return CertAuthority.parse(Base64.getDecoder().decode(Json.str(Json.parseObject(r.body()), "signedCert", "")));
    }

    /** A certificate request without a common name, which any account may send. */
    private static String makeCertificateRequest(Path dir) throws Exception {
        Path store = dir.resolve("request.p12");
        Path request = dir.resolve("request.csr");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        PkiTest.run(keytool, "-genkeypair", "-alias", "c", "-keyalg", "EC", "-groupname", "secp256r1", "-dname",
                "O=JTAK", "-keystore", store.toString(), "-storepass", "changeit", "-storetype", "PKCS12");
        PkiTest.run(keytool, "-certreq", "-alias", "c", "-keystore", store.toString(), "-storepass", "changeit",
                "-file", request.toString());
        return Files.readString(request).replaceAll("-----[^-]+-----", "").replaceAll("\\s", "");
    }

    private static HttpResponse<String> login(String user, String password) throws Exception {
        return call("POST", "/login", null, "{\"username\":\"" + user + "\",\"password\":\"" + password + "\"}");
    }

    private static String cookie(HttpResponse<String> signedIn) {
        return signedIn.headers().firstValue("set-cookie").orElseThrow().split(";")[0];
    }

    private static HttpResponse<String> withCookie(String method, String path, String cookie, String body) throws Exception {
        return send(request(method, path, body).header("Cookie", cookie).header("X-Requested-With", "test"));
    }

    private static HttpResponse<String> call(String method, String path, String auth, String body) throws Exception {
        HttpRequest.Builder b = request(method, path, body);
        return send(auth == null ? b : b.header("Authorization", auth));
    }

    private static HttpRequest.Builder request(String method, String path, String body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    }

    private static HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aLinkWorksForOnlyOneOfManyCallers() throws Exception {
        String token = server.accounts.issue("reset", "anna", Duration.ofMinutes(5));
        assertEquals(1, winners(() -> server.accounts.redeem("reset", token) != null));
    }

    @Test
    void aRecoveryCodeWorksForOnlyOneOfManyCallers() throws Exception {
        String[] code = Accounts.recoveryCodes().getFirst();
        server.accounts.update("anna", a -> {
            a.put("recovery", List.of(code[1]));
            return a;
        });
        assertEquals(1, winners(() -> server.accounts.useRecoveryCode("anna", code[0])));
    }

    private static final int CALLERS = 32;

    private static long winners(java.util.concurrent.Callable<Boolean> attempt) throws Exception {
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(CALLERS)) {
            List<java.util.concurrent.Future<Boolean>> all = new java.util.ArrayList<>();
            for (int i = 0; i < CALLERS; i++) {
                all.add(pool.submit(() -> {
                    go.await();
                    return attempt.call();
                }));
            }
            go.countDown();
            long won = 0;
            for (java.util.concurrent.Future<Boolean> f : all) {
                won += f.get() ? 1 : 0;
            }
            return won;
        }
    }

    @Test
    void settingsRoutesNeverShowSecrets() throws Exception {
        server.directory.putUser("root", "rootspass1", true, GROUPS, GROUPS);
        server.config().telegram.put("token", "telegram-secret-value");
        try {
            for (String path : List.of("/Marti/api/config", "/Marti/api/cachedConfig")) {
                HttpResponse<String> r = call("GET", path, ServerTest.basic("root", "rootspass1"), null);
                assertEquals(200, r.statusCode(), path);
                assertFalse(r.body().contains("telegram-secret-value"), path);
            }
        } finally {
            server.config().telegram.remove("token");
        }
    }

    @Test
    void clearingBothGroupListsLeavesAnExistingUserWithNone() {
        server.directory.putUser("gwen", "gwenspass1", false, GROUPS, GROUPS);
        assertTrue(server.directory.putUser("gwen", "", false, List.of(), List.of()).inGroups().isEmpty());
    }

    @Test
    void theSettingsFileIsReadableOnlyByItsOwner() throws Exception {
        Path file = server.dataDir.resolve("config.json");
        server.config().save(file);
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        }
    }

    private static int signIn(String from, String path, Map<String, Object> body) throws Exception {
        return answer(from, path, body).status;
    }

    private static Response answer(String from, String path, Map<String, Object> body) throws Exception {
        return server.api().handle(TestRequests.from(from, "POST", path, Map.of("content-type", "application/json"), Json.write(body).getBytes(StandardCharsets.UTF_8)));
    }

    private static String challenge(String from) throws Exception {
        Response r = answer(from, "/api/login", Json.map("username", ADMIN, "password", PASSWORD));
        return Json.str(Json.parseObject(new String(r.body, StandardCharsets.UTF_8)), "challenge", "");
    }

    /** Someone who knows a password must not be able to try every code from ever new addresses. */
    @Test
    void wrongCodesAreCountedForTheAccountFromEveryAddress() throws Exception {
        String secret = server.accounts.get(ADMIN).totp();
        String last = "";
        for (int tries = 0; tries < 20; tries++) {
            String from = "2001:db8:" + tries + ":0:0:0:0:1";
            last = tries % 5 == 0 ? challenge(from) : last;
            assertEquals(401, signIn(from, "/api/login/verify", Json.map("challenge", last, "code", "000000")), "try " + tries);
        }
        String fresh = challenge("2001:db8:99:0:0:0:0:1");
        String right = Accounts.totp(secret, Instant.now().getEpochSecond() / 30);
        assertEquals(429, signIn("2001:db8:99:0:0:0:0:1", "/api/login/verify", Json.map("challenge", fresh, "code", right)), "the account took a code after 20 wrong ones");
    }

    /** Changes the password in the middle of the next sign-in, after the old one was checked. */
    private static void changePasswordDuringSignIn(String user) {
        java.util.function.Predicate<String> usual = server.directory.usesSecondStep;
        server.directory.usesSecondStep = name -> {
            if (name.equals(user)) {
                server.directory.usesSecondStep = usual;
                server.directory.setPassword(user, "changedpass" + user);
            }
            return usual.test(name);
        };
    }

    @Test
    void aTokenAskedForWhileThePasswordChangesIsNotGiven() throws Exception {
        server.directory.putUser("racer", "racerpass1", false, GROUPS, GROUPS);
        changePasswordDuringSignIn("racer");
        HttpResponse<String> grant = call("POST", "/oauth/token?grant_type=password&username=racer&password=racerpass1", "", "");
        assertEquals(401, grant.statusCode(), grant.body());
        server.directory.setPassword("racer", "racerpass1");
        changePasswordDuringSignIn("racer");
        HttpResponse<String> access = call("GET", "/token/access", ServerTest.basic("racer", "racerpass1"), null);
        assertEquals(401, access.statusCode(), access.body());
        List<Map<String, Object>> kept = org.jtak.store.Collection.find(server.dataDir.resolve("db"), "oauth-tokens.jsonl").values().stream()
                .filter(token -> "racer".equals(token.get("user"))).toList();
        assertEquals(List.of(), kept, "a token of the old password was kept");
    }
}
