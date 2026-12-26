package org.jtak;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jtak.api.ApiTestAccess;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.http.Request;
import org.jtak.http.TestRequests;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every way a request can say who it comes from, and what it may see after that. */
class SignInWaysTest {
    private static final String PAGE = "/api/me";
    private static final String ENROLL = "/Marti/api/tls/config";
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> c.extraHostNames.add("tak.example"));
        live.addUser("away", false, "Blue");
        live.server.directory.setDisabled("away", true);
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static Identity by(String page, String authorization) {
        return ApiTestAccess.identify(live.server.api(), TestRequests.of("GET", page, Map.of("authorization", authorization), new byte[0]));
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void tokensOnlyWorkForAccountsThatMaySignIn() {
        assertEquals(BLUE, by(PAGE, "Bearer " + live.server.tokens.create(BLUE, "test", 1).token()).name());
        for (String user : List.of("away", "someone who left")) {
            assertNull(by(PAGE, "Bearer " + live.server.tokens.create(user, "test", 1).token()), user);
        }
        assertNull(by(PAGE, "Bearer " + org.jtak.auth.Tokens.PREFIX + "never issued"));
    }

    @Test
    void anEnrollmentTokenBelongsToOnePersonAndOnePage() {
        String token = live.server.tokens.createEnrollment(BLUE, Duration.ofHours(1)).token();
        assertEquals(BLUE, by(ENROLL, basic(BLUE, token)).name());
        assertNull(by(PAGE, basic(BLUE, token)), "an enrollment token opened another page");
        assertNull(by(ENROLL, basic("away", token)), "an enrollment token worked under another name");
        assertNull(by(ENROLL, basic(BLUE, org.jtak.auth.Tokens.PREFIX + "never issued")));
        for (String user : List.of("away", "someone who left")) {
            assertNull(by(ENROLL, basic(user, live.server.tokens.createEnrollment(user, Duration.ofHours(1)).token())), user);
        }
    }

    @Test
    void aTokenOfAnAccountWithASecondStepGivesNoAdministratorRights() {
        live.addUser("careful", true, "Blue");
        String token = "Bearer " + live.server.oauth.issue("careful", "access", Duration.ofHours(1)).token();
        assertTrue(by(PAGE, token).admin());
        live.server.accounts.update("careful", a -> {
            a.put("twoFactor", "totp");
            return a;
        });
        assertFalse(by(PAGE, token).admin(), "a token skipped the second step");
        for (String way : List.of(token, basic("careful", PASSWORD))) {
            Request r = TestRequests.of("GET", PAGE, Map.of("authorization", way), new byte[0]);
            assertTrue(ApiTestAccess.skippedSecondStep(live.server.api(), r, ApiTestAccess.identify(live.server.api(), r)), way);
        }
        Identity careful = by(PAGE, token);
        Request session = TestRequests.of("GET", PAGE, Map.of("cookie", ApiTestAccess.cookie(live.server.api(), careful, Instant.now().plusSeconds(60))), new byte[0]);
        assertEquals("careful", ApiTestAccess.identify(live.server.api(), session).name());
        assertFalse(ApiTestAccess.skippedSecondStep(live.server.api(), session, careful));
        assertNull(by(PAGE, "Bearer " + live.server.oauth.issue("away", "access", Duration.ofHours(1)).token()));
    }

    @Test
    void aSessionEndsAtItsTime() {
        Identity blair = live.server.directory.signedIn(BLUE, "password");
        for (int seconds : new int[] {60, -1}) {
            Request r = TestRequests.of("GET", PAGE, Map.of("cookie", ApiTestAccess.cookie(live.server.api(), blair, Instant.now().plusSeconds(seconds))), new byte[0]);
            Identity id = ApiTestAccess.identify(live.server.api(), r);
            assertEquals(seconds > 0, id != null, seconds + " seconds");
        }
    }

    @Test
    void onlyThePlainWebPortIsOpenWithoutASignIn() {
        int web = live.config.httpPort;
        assertTrue(ApiTestAccess.identify(live.server.api(), TestRequests.plain(web, PAGE, Map.of())).anonymous());
        assertNull(ApiTestAccess.identify(live.server.api(), TestRequests.plain(web + 1, PAGE, Map.of())));
        assertNull(ApiTestAccess.identify(live.server.api(), TestRequests.of("GET", PAGE, Map.of(), new byte[0])));
        live.server.config().allowAnonymous = false;
        try {
            assertNull(ApiTestAccess.identify(live.server.api(), TestRequests.plain(web, PAGE, Map.of())));
        } finally {
            live.server.config().allowAnonymous = true;
        }
    }

    @Test
    void aDeviceIsOnlySentToAddressesOfThisServer() {
        String file = ":" + live.config.httpsPort + "/Marti/sync/content?hash=ab";
        String own = "https://" + org.jtak.util.Hosts.forUrl(live.server.publicHost()) + file;
        for (String[] each : new String[][] {{"tak.example:8443", "https://tak.example" + file}, {"evil.example:8443", own}, {"localhost:8443", own}, {"127.0.0.1", own}}) {
            assertEquals(each[1], ApiTestAccess.offeredFileUrl(live.server.api(), TestRequests.of("GET", PAGE, Map.of("host", each[0]), new byte[0]), "ab"), each[0]);
        }
        assertEquals("http://" + live.server.publicHost() + ":" + live.config.httpPort, ApiTestAccess.baseUrl(live.server.api(), TestRequests.plain(1, PAGE, Map.of())));
    }

    @Test
    void whatIsSharedFollowsTheGroupsOfAPerson() {
        Identity out = new Identity("pat", false, Set.of("In"), Set.of("Out"), "basic");
        Identity off = new Identity("pat", false, Set.of(), Set.of(), "basic", Set.of("Rest|IN"));
        assertTrue(ApiTestAccess.mayStoreIn(live.server.api(), out, "In") && ApiTestAccess.mayStoreIn(live.server.api(), out, "Out") && ApiTestAccess.mayStoreIn(live.server.api(), off, "Rest"));
        assertFalse(ApiTestAccess.mayStoreIn(live.server.api(), out, "Other"));
        assertTrue(ApiTestAccess.mayStoreIn(live.server.api(), new Identity("root", true, Set.of(), Set.of(), "basic"), "Other"));
        for (String group : List.of("In", "Out")) {
            assertTrue(ApiTestAccess.visible(out, List.of(group), "") && ApiTestAccess.mayReadRecord(out, Json.map("groups", List.of(group))), group);
        }
        assertFalse(ApiTestAccess.visible(out, List.of("Other"), "") || ApiTestAccess.mayReadRecord(out, Json.map("groups", List.of("Other"))));
        assertFalse(ApiTestAccess.mayReadRecord(out, Json.map("groups", List.of("In"), "readers", List.of())), "a message for others was shown");
        assertTrue(ApiTestAccess.mayReadRecord(new Identity("root", true, Set.of(), Set.of(), "basic"), Json.map("groups", List.of("In"), "readers", List.of())));
    }

    @Test
    void aDeviceWithoutAnAccountBelongsToNobody() {
        Client device = new Client("tcp", "test", Identity.anonymous("__ANON__"), Client.NOWHERE, 1);
        assertTrue(live.server.broker.register(device));
        device.uid = "NOBODYS-1";
        live.server.broker.addRemote(device, device.uid, "Nobody");
        assertEquals("", ApiTestAccess.deviceUser(live.server.api(), "NOBODYS-1"));
        device.close();
    }

    @Test
    void anAuthorityWithoutAnOrganizationIsNamedTak() throws Exception {
        try (LiveServer plain = new LiveServer(c -> {
            c.certOrg = "";
            c.certUnit = "";
        })) {
            plain.get(LiveServer.BLUE, ENROLL, "name=\"O\" value=\"TAK\"", "name=\"OU\" value=\"TAK\"");
        }
    }
}
