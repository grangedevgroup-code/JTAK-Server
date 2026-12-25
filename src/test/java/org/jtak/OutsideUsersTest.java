package org.jtak;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.jtak.auth.DirectoryServer;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.NOBODY;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.event;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        live = new LiveServer(c -> {
            c.ldapUrls = List.of("ldap://127.0.0.1:" + ldap.port());
            c.ldapBindDn = DirectoryServer.SERVICE;
            c.ldapBindPassword = DirectoryServer.PASSWORD;
            c.ldapUserBase = "dc=example,dc=org";
            c.ldapGroupPrefix = "TAK_";
            c.defaultGroups = List.of("Red");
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
}
