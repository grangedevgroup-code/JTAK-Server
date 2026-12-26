package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Changing the server settings through its pages. */
class SettingsTest {
    private static final int CHANGES = 40;
    private static final Map<String, String> SECRETS = Map.of("oauth", "clientSecret", "cloudwatch", "secretAccessKey", "cluster", "secret",
            "telegram", "token", "email", "password", "metrics", "token", "certificates", "password");
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> {
            for (Map<String, Object> section : List.of(c.oauth, c.cloudwatch, c.cluster, c.telegram)) {
                section.put("note", "kept");
            }
            c.oauth.put("clientSecret", "saved-secret");
            c.cloudwatch.put("secretAccessKey", "saved-secret");
            c.cluster.put("secret", "saved-secret");
            c.telegram.put("token", "saved-secret");
            c.emailPassword = "saved-secret";
            c.metricsToken = "saved-secret";
            c.certPassword = "saved-secret";
            c.ldapBindPassword = "saved-secret";
        });
    }

    @AfterEach
    void stop() {
        live.close();
    }

    private Map<String, Object> saved() throws IOException {
        return Json.parseObject(Files.readString(live.dir.resolve("config.json")));
    }

    @Test
    void secretsAreHiddenAndSurviveASave() throws Exception {
        String shown = live.get(ADMIN, "/api/config", "!saved-secret");
        live.expect(200, ADMIN, "PUT", "/api/config", shown, "\"saved\":true");
        Map<String, Object> now = saved();
        SECRETS.forEach((section, secret) -> assertEquals("saved-secret", Json.obj(now, section).get(secret), section));
        assertEquals("saved-secret", Json.obj(Json.obj(now, "auth"), "ldap").get("bindPassword"));
        assertEquals("kept", Json.obj(now, "telegram").get("note"));
        live.expect(200, ADMIN, "PUT", "/api/settings", "{\"telegram\":{\"token\":\"new\"},\"name\":\"Renamed\"}");
        assertEquals(Json.map("token", "new"), Json.obj(saved(), "telegram"));
        live.get(ADMIN, "/api/settings", "Renamed");
        live.expect(403, BLUE, "PUT", "/api/config", shown);
        live.expect(400, ADMIN, "PUT", "/api/config", "not json");
    }

    @Test
    void onlyTheSentSettingsAreChanged() throws Exception {
        Map<String, Object> before = saved();
        live.expect(200, ADMIN, "PATCH", "/api/config", "{}", "\"saved\":true", "\"config\":{", "!saved-secret");
        assertEquals(before, saved());
        live.expect(200, ADMIN, "PATCH", "/api/config", "{\"telegram\":{\"chatId\":\"7\",\"note\":null},\"retention\":{\"fileDays\":9}}", "!saved-secret");
        Json.obj(before, "telegram").remove("note");
        Json.obj(before, "telegram").put("chatId", "7");
        Json.obj(before, "retention").put("fileDays", 9L);
        assertEquals(before, saved());
        live.expect(403, BLUE, "PATCH", "/api/config", "{\"name\":\"Taken over\"}");
        live.expect(401, LiveServer.NOBODY, "PATCH", "/api/config", "{\"name\":\"Taken over\"}");
        live.expect(400, ADMIN, "PATCH", "/api/config", "[]");
        live.expect(400, ADMIN, "PATCH", "/api/config", "not json");
        live.expect(400, ADMIN, "PATCH", "/api/config", "{\"hardened\":true}", "auth.allowAnonymous must be false");
        assertEquals(before, saved());
    }

    @Test
    void secretsInsideListsAndAddressesAreHiddenToo() throws Exception {
        List<Map<String, Object>> rules = List.of(Json.map("domain", "a.example", "token", "saved-secret-1"), Json.map("domain", "a.example", "token", "saved-secret-2"),
                Json.map("domain", "b.example"));
        live.server.changeConfig(c -> {
            c.registrationWhitelist = new ArrayList<>(rules);
            c.meshtastic = Json.map("enabled", false, "upstream", "mqtt://gate:saved-secret@radio.example:1883",
                    "channels", List.of(Json.map("name", "Team", "key", "c2F2ZWQtc2VjcmV0"), Json.map("name", "LongFast", "key", "AQ==")));
        });
        String shown = live.get(ADMIN, "/api/config", "!saved-secret", "!c2F2ZWQtc2VjcmV0", "mqtt://gate:********@radio.example:1883", "AQ==");
        live.get(ADMIN, "/Marti/api/config", "!saved-secret", "!c2F2ZWQtc2VjcmV0");
        live.expect(200, ADMIN, "PUT", "/api/config", shown, "saved");
        assertEquals(rules, live.server.config().registrationWhitelist);
        assertEquals("mqtt://gate:saved-secret@radio.example:1883", live.server.config().meshtastic.get("upstream"));
        assertEquals(List.of("c2F2ZWQtc2VjcmV0", "AQ=="), Json.objects(live.server.config().meshtastic, "channels").stream().map(c -> c.get("key")).toList());
        live.expect(400, ADMIN, "PUT", "/api/config", shown.replace("radio.example", "other.example"), "enter its password again");
        live.expect(400, ADMIN, "PUT", "/api/config", shown.replace("\"Team\"", "\"Crew\""), "enter the key of the changed entry again");
        live.expect(200, ADMIN, "PUT", "/api/config", "{\"meshtastic\":{\"upstream\":\"mqtt://gate:entered@other.example\"}}", "saved");
        assertEquals("mqtt://gate:entered@other.example", live.server.config().meshtastic.get("upstream"));
    }

    @Test
    void aSavedSecretIsNeverSentToANewServer() throws Exception {
        Map<String, String> moved = Map.of("{\"email\":{\"host\":\"mail.other.example\"}}", "the email address changed, so enter its password again",
                "{\"oauth\":{\"issuer\":\"https://other.example\"}}", "the oauth address changed, so enter its client secret again",
                "{\"telegram\":{\"apiUrl\":\"https://other.example\"}}", "enter its token again",
                "{\"cloudwatch\":{\"endpoint\":\"https://other.example\"}}", "enter its secret access key again");
        for (Map.Entry<String, String> change : moved.entrySet()) {
            live.expect(400, ADMIN, "PUT", "/api/config", change.getKey(), change.getValue());
            live.expect(400, ADMIN, "PATCH", "/api/config", change.getKey(), change.getValue());
        }
        assertEquals("", live.server.config().emailHost);
        live.expect(200, ADMIN, "PUT", "/api/config", "{\"email\":{\"host\":\"mail.other.example\",\"password\":\"entered\"}}", "saved");
        assertEquals("entered", live.server.config().emailPassword);
        live.expect(200, ADMIN, "PUT", "/api/config", "{\"email\":{\"host\":\"mail.other.example\",\"port\":2525}}", "saved");
    }

    @Test
    void aNewLdapAddressNeedsItsPassword() throws Exception {
        String moved = "{\"auth\":{\"ldap\":{\"urls\":[\"ldaps://other.example\"]}}}";
        live.expect(400, ADMIN, "PUT", "/api/config", moved, "enter the bind password again");
        live.expect(400, ADMIN, "PATCH", "/api/config", moved, "enter the bind password again");
        live.expect(400, ADMIN, "PUT", "/Marti/api/authentication/config", "{\"url\":\"ldaps://other.example\",\"serviceAccountCredential\":\"********\"}",
                "enter the bind password again");
        assertEquals(List.of(), live.server.config().ldapUrls);
        live.expect(200, ADMIN, "PUT", "/api/config", moved.replace("]}", "],\"bindPassword\":\"entered\"}"));
        assertEquals("entered", live.server.config().ldapBindPassword);
        live.expect(200, ADMIN, "PUT", "/api/config", moved, "saved");
    }

    @Test
    void changesMadeAtTheSameTimeAreAllKept() throws Exception {
        List<CompletableFuture<Void>> all = new ArrayList<>();
        for (int i = 0; i < CHANGES; i++) {
            String name = "host" + i + ".example";
            CompletableFuture<Void> done = new CompletableFuture<>();
            all.add(done);
            Thread.ofVirtual().start(() -> {
                try {
                    live.server.changeConfig(c -> c.extraHostNames.add(name));
                    done.complete(null);
                } catch (IOException | RuntimeException e) {
                    done.completeExceptionally(e);
                }
            });
        }
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).join();
        assertEquals(CHANGES, live.server.config().extraHostNames.size());
        assertEquals(CHANGES, Json.strings(saved(), "extraHostNames").size());
    }

    @Test
    void theHardenedProfileRefusesAChangeThatBreaksIt() throws Exception {
        String before = Files.readString(live.dir.resolve("config.json"));
        live.expect(400, ADMIN, "PUT", "/api/config", "{\"hardened\":true}", "auth.allowAnonymous must be false");
        assertEquals(before, Files.readString(live.dir.resolve("config.json")));
        assertFalse(live.server.config().hardened);
        assertTrue(live.server.config().allowAnonymous);
    }
}
