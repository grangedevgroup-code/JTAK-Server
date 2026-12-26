package org.jtak;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.NOBODY;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.event;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jtak.auth.DirectoryServer;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** People without a local account, who come from LDAP or only have a certificate. */
class OutsideUsersTest {
    private static final String LDAP_USER = "alice";
    private static final String CERTIFICATE_ONLY = "field-7";
    private static final String SWITCHES = "/Marti/api/groups/active?clientUid=X";
    private static final String GROUPS = "/Marti/api/groups/all";
    private static final int ARRIVAL_MS = 5000;
    private static final int QUIET_MS = 800;
    private DirectoryServer ldap;
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        ldap = new DirectoryServer();
        ldap.add(LDAP_USER, "cn=TAK_Red,ou=g,dc=example,dc=org");
        int videoPort = TestPorts.free();
        live = new LiveServer(c -> {
            c.ldapUrls = List.of("ldap://127.0.0.1:" + ldap.port());
            c.ldapBindDn = DirectoryServer.SERVICE;
            c.ldapBindPassword = DirectoryServer.PASSWORD;
            c.ldapUserBase = "dc=example,dc=org";
            c.ldapGroupPrefix = "TAK_";
            c.defaultGroups = List.of("Red");
            c.video.putAll(Json.map("enabled", true, "rtspPort", videoPort, "rtpPort", 0, "rtmpPort", 0));
        });
    }

    @AfterEach
    void stop() throws Exception {
        live.close();
        ldap.close();
    }

    private static String red(boolean active) {
        return Json.write(List.of(Json.map("name", "Red", "direction", "IN", "active", active), Json.map("name", "Red", "direction", "OUT", "active", active)));
    }

    // Whether a position from the Red group reaches the device now.
    private void seesRed(ServerTest.TakClient device, ServerTest.TakClient sender, String type, boolean expected) throws Exception {
        sender.send(event("RED-" + type, type, 10, 20));
        if (expected) {
            assertNotNull(device.next(type, ARRIVAL_MS), "a switched on group did not reach the device");
        } else {
            assertNull(device.next(type, QUIET_MS), "a switched off group still reached the device");
        }
    }

    @Test
    void ldapUsersSwitchTheirGroups() throws Exception {
        String token = live.server.tokens.create(LDAP_USER, "kept", 0).toString();
        try (ServerTest.TakClient device = live.device(LDAP_USER, "ALICE-1", "ALICE"); ServerTest.TakClient remy = live.device(RED, "REMY-1", "REMY")) {
            seesRed(device, remy, "a-n-G-1", true);
            live.expect(200, LDAP_USER, "PUT", SWITCHES, red(false));
            live.get(LDAP_USER, GROUPS, "\"active\":false", "!\"active\":true");
            seesRed(device, remy, "a-n-G-2", false);
            live.expect(403, LDAP_USER, "PUT", SWITCHES, "[{\"name\":\"Blue\",\"direction\":\"IN\",\"active\":true}]", "alice is not in group Blue");
            live.expect(200, ADMIN, "PUT", "/Marti/api/groups/activeForce?username=" + LDAP_USER, red(true));
            seesRed(device, remy, "a-n-G-3", true);
            live.expect(404, ADMIN, "PUT", "/Marti/api/groups/activeForce?username=nobody", red(true), "no such user");
            live.expect(200, LDAP_USER, "PUT", "/Marti/api/groups/activebits", "[]");
            live.get(LDAP_USER, GROUPS, "\"active\":false", "!\"active\":true");
        }
        assertEquals(1, live.server.tokens.list(LDAP_USER).size(), "switching a group deleted the token " + token);
    }

    @Test
    void switchingAGroupEndsPagesButNotDevices() throws Exception {
        String credentials = ServerTest.basic(LDAP_USER, LiveServer.PASSWORD);
        UserSocketsTest.Socket page = new UserSocketsTest.Socket(live, "/api/stream", credentials);
        UserSocketsTest.Socket device = new UserSocketsTest.Socket(live, "/takproto/1", credentials);
        UserSocketsTest.Socket other = new UserSocketsTest.Socket(live, "/api/stream", ServerTest.basic(RED, LiveServer.PASSWORD));
        live.expect(200, LDAP_USER, "PUT", SWITCHES, red(false));
        page.mustEnd();
        device.mustStay();
        other.mustStay();
    }

    @Test
    void aCertificateRevokedDuringTheSignInConnectsNobody() throws Exception {
        CertAuthority.Issued kept = live.server.ca.issueClient(CERTIFICATE_ONLY, Duration.ofDays(1));
        CertAuthority.Issued revoked = live.server.ca.issueClient("field-8", Duration.ofDays(1));
        new UserSocketsTest.Socket(live, "/api/stream", kept).mustStay();
        AtomicInteger revocations = new AtomicInteger();
        ldap.duringSearch = () -> {
            if (live.server.directory.revoke(revoked.cert().getSerialNumber().toString(16))) {
                revocations.incrementAndGet();
            }
        };
        new UserSocketsTest.Socket(live, "/api/stream", revoked).mustEnd();
        assertEquals(1, revocations.get(), "the certificate was not revoked while the server looked up its owner");
    }

    @Test
    void certificatesWithoutAnAccountSwitchTheDefaultGroups() throws Exception {
        try (ServerTest.TakClient device = live.device(CERTIFICATE_ONLY, "FIELD-7", "FIELD"); ServerTest.TakClient remy = live.device(RED, "REMY-2", "REMY")) {
            seesRed(device, remy, "a-n-G-1", true);
            live.server.directory.setActive(CERTIFICATE_ONLY, java.util.Map.of("Red|IN", false, "Red|OUT", false));
            seesRed(device, remy, "a-n-G-2", false);
            assertNotNull(live.server.broker.byUid("FIELD-7"), "switching a group ended the connection");
        }
        live.gone("FIELD-7");
        try (ServerTest.TakClient device = live.device(CERTIFICATE_ONLY, "FIELD-7", "FIELD"); ServerTest.TakClient remy = live.device(RED, "REMY-3", "REMY")) {
            seesRed(device, remy, "a-n-G-3", false);
        }
        live.expect(200, NOBODY, "PUT", SWITCHES, red(false));
    }

    @Test
    void connectedLdapUsersFollowTheirGroupsAndLeaveWithTheAccount() throws Exception {
        live.addUser("local", false, "Blue");
        try (ServerTest.TakClient device = live.device(LDAP_USER, "ALICE-9", "ALICE"); ServerTest.TakClient other = live.device("local", "LOCAL-9", "LOCAL")) {
            device.send(event("ALICE-MARK", "a-n-G", 1, 1));
            other.send(event("LOCAL-MARK", "a-n-G", 1, 1));
            ldap.add(LDAP_USER, "cn=TAK_Green,ou=g,dc=example,dc=org");
            live.server.directory.ldap().forget();
            live.server.refreshUser(LDAP_USER);
            assertEquals("[Green]", ServerTest.waitFor(() -> live.server.broker.byUid("ALICE-9").identity().inGroups().toString(), "Green", ARRIVAL_MS));
            ldap.remove(LDAP_USER);
            live.server.directory.ldap().forget();
            live.server.refreshUser(LDAP_USER);
            live.gone("ALICE-9");
            live.server.directory.deleteUser("local");
            live.gone("LOCAL-9");
        }
    }

    @Test
    void theirVideoIsOnlyForTheirGroups() throws Exception {
        live.addUser("local", false, "Blue");
        try (TestCamera camera = new TestCamera(live, LDAP_USER, "alice/cam", "H264")) {
            camera.filmWall();
            live.until(RED, "/api/video/streams", "alice/cam");
            live.get("local", "/api/video/streams", "!alice/cam");
            assertEquals(List.of("Red"), org.jtak.core.LiveVideo.groups(live.server.liveVideo.registry.get("alice/cam")));
        }
    }

    private HttpResponse<String> page(String path, String cookie, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path)).header("Cookie", cookie);
        if (body != null) {
            b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        try (HttpClient browser = HttpClient.newHttpClient()) {
            return browser.send(b.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void aDashboardSessionFollowsTheLdapAccount() throws Exception {
        HttpResponse<String> signedIn = page("/api/login", "a=b", LiveServer.json("username", LDAP_USER, "password", DirectoryServer.PASSWORD));
        assertEquals(200, signedIn.statusCode(), signedIn.body());
        String session = signedIn.headers().firstValue("set-cookie").orElse("").split(";")[0];
        assertTrue(page("/api/me", session, null).body().contains("\"inGroups\":[\"Red\"]"));
        ldap.add(LDAP_USER, "cn=TAK_Green,ou=g,dc=example,dc=org");
        live.server.directory.ldap().forget();
        assertTrue(page("/api/me", session, null).body().contains("\"inGroups\":[\"Green\"]"));
        ldap.remove(LDAP_USER);
        live.server.directory.ldap().forget();
        assertEquals(401, page("/api/me", session, null).statusCode());
    }

    @Test
    void theirAppsGetAndRenewTokensWhileTheAccountExists() throws Exception {
        String grant = "/oauth/token?grant_type=password&username=" + LDAP_USER + "&password=" + LiveServer.PASSWORD;
        Object first = Json.parseObject(live.expect(200, NOBODY, "POST", grant, "")).get("refresh_token");
        java.util.Map<String, Object> renewed = Json.parseObject(live.expect(200, NOBODY, "POST", "/oauth/token?grant_type=refresh_token&refresh_token=" + first, ""));
        assertEquals("200 true", me(renewed));
        ldap.remove(LDAP_USER);
        live.server.directory.ldap().forget();
        assertEquals("401 false", me(renewed));
        live.expect(401, NOBODY, "POST", "/oauth/token?grant_type=refresh_token&refresh_token=" + renewed.get("refresh_token"), "", "not valid");
    }

    // The status of a question with this token, and whether the answer names the directory user.
    private String me(java.util.Map<String, Object> tokens) throws Exception {
        HttpRequest question = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + "/api/me")).header("Authorization", "Bearer " + tokens.get("access_token")).build();
        try (HttpClient app = HttpClient.newHttpClient()) {
            HttpResponse<String> answer = app.send(question, HttpResponse.BodyHandlers.ofString());
            return answer.statusCode() + " " + answer.body().contains(LDAP_USER);
        }
    }

    @Test
    void theDirectoryIsTriedFromTheSettingsPage() throws Exception {
        live.expect(200, ADMIN, "POST", "/api/ldap/test", "{\"username\":\"alice\"}", "\"ok\":true", "Found alice", "\"admin\":false", "[\"Red\"]");
        live.expect(200, ADMIN, "POST", "/api/ldap/test", "{\"username\":\"nobody\"}", "\"ok\":false", "No such user in the directory.");
        live.expect(200, ADMIN, "POST", "/api/ldap/test", "{\"username\":\"alice\",\"password\":\"" + DirectoryServer.PASSWORD + "\"}", "\"ok\":true");
        live.expect(200, ADMIN, "POST", "/api/ldap/test", "{\"username\":\"alice\",\"password\":\"wrong-pass\"}", "\"ok\":false",
                "The directory refused that user name and password.");
        live.expect(403, RED, "POST", "/api/ldap/test", "{\"username\":\"alice\"}");
        live.expect(400, LDAP_USER, "POST", "/api/tokens", "{\"name\":\"mine\"}", "tokens need an account stored on this server");
        ldap.close();
        live.expect(200, ADMIN, "POST", "/api/ldap/test", "{\"username\":\"alice\"}", "\"ok\":false", "!No such user");
    }

    @Test
    void theirPasswordAndSecondStepStayWithTheDirectory() throws Exception {
        String own = DirectoryServer.PASSWORD;
        live.expect(404, LDAP_USER, "GET", "/api/account", null, "not stored on this server");
        live.expect(404, LDAP_USER, "PUT", "/api/account/email", json("password", own, "email", "alice@example.org"), "not stored on this server");
        live.expect(404, LDAP_USER, "POST", "/api/account/2fa/totp", "{}", "not stored on this server");
        live.expect(404, LDAP_USER, "POST", "/api/account/2fa/enable", "{}", "not stored on this server");
        live.expect(400, LDAP_USER, "POST", "/api/me/password", json("current", own, "password", "Another-pass-2026"), "not stored on this server");
    }

    @Test
    void aLeftOverSecondStepDoesNotLockAnOutsideUserOut() throws Exception {
        live.server.accounts.update(LDAP_USER, a -> {
            a.put("twoFactor", "totp");
            return a;
        });
        String login = LiveServer.json("username", LDAP_USER, "password", LiveServer.PASSWORD);
        live.expect(200, NOBODY, "POST", "/login", login, "\"name\":\"alice\"", "!challenge");
    }

    @Test
    void theConnectionToTheDirectoryServerCanBeTested() throws Exception {
        String config = "/Marti/api/authentication/config";
        live.expect(200, ADMIN, "POST", config, null, "Connected to the LDAP server");
        live.get(ADMIN, config, "\"serviceAccountCredential\":\"********\"");
        live.server.config().ldapBindPassword = "";
        live.get(ADMIN, config, "\"serviceAccountCredential\":\"\"");
        live.server.config().ldapBindPassword = "wrong";
        live.expect(200, ADMIN, "POST", config, null, "Could not use the LDAP server: ", "!Connected");
    }
}
