package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Preferences and files that devices receive with their profile. */
class ProfileItemsTest {
    private static final List<String> PROFILES = List.of("/Marti/api/tls/profile/enrollment?clientUid=B-1", "/Marti/api/device/profile/connection?clientUid=B-1");
    private static final String PREFERENCES = "prefs/server-settings.pref";
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterEach
    void stop() {
        live.close();
    }

    private String add(Object... pairs) throws Exception {
        Map<String, Object> item = Json.map(pairs);
        item.putIfAbsent("enrollment", true);
        return Json.str(Json.parseObject(live.expect(200, ADMIN, "POST", "/api/profiles", Json.write(item))), "id", "");
    }

    private String preferences(String who, String path) throws Exception {
        HttpResponse<byte[]> answer = live.send(who, "GET", path, null);
        return answer.statusCode() == 204 ? "" : ServerTest.unzip(answer.body()).getOrDefault(PREFERENCES, "");
    }

    @Test
    void aProfileIsNotGivenToSomeoneNamingAnotherDevice() throws Exception {
        add("key", "group_key", "group", "Blue");
        add("key", "device_key", "clientUid", "B-1");
        add("key", "tool_key", "clientUid", "B-1", "tool", "planner");
        String tool = "/Marti/api/device/profile/tool/planner?clientUid=B-1";
        ServerTest.TakClient bea = live.device(BLUE, "B-1", "BEA");
        for (boolean online : new boolean[] {true, false}) {
            if (!online) {
                bea.close();
                live.gone("B-1");
            }
            for (String page : PROFILES) {
                String mine = preferences(BLUE, page);
                String theirs = preferences(RED, page);
                assertEquals(List.of(true, true), List.of(mine.contains("group_key"), mine.contains("device_key")), page + " gave the owner " + mine);
                assertFalse(theirs.contains("group_key") || theirs.contains("device_key"), page + " gave someone else " + theirs);
                assertEquals(true, preferences(ADMIN, page).contains("device_key"), page + " kept the profile from an administrator");
            }
            assertEquals(List.of(true, false), List.of(preferences(BLUE, tool).contains("tool_key"), preferences(RED, tool).contains("tool_key")));
        }
    }

    @Test
    void itemsAreCheckedAndSentWhenTheyChange() throws Exception {
        for (String bad : List.of("{\"kind\":\"song\"}", "{\"key\":\" \"}", "{\"kind\":\"file\",\"hash\":\"abc\"}", "{\"kind\":\"file\",\"hash\":\"" + "0".repeat(64) + "\"}")) {
            live.expect(400, ADMIN, "POST", "/api/profiles", bad, "error");
        }
        live.expect(403, BLUE, "POST", "/api/profiles", "{\"key\":\"mine\"}");
        String hash = Json.str(Json.parseObject(live.expect(200, ADMIN, "POST", "/Marti/sync/upload?name=notes.txt", "notes for everyone")), "Hash", "");
        add("kind", "file", "hash", hash);
        add("kind", "file", "hash", hash, "name", "../plan.txt");
        add("id", "aged", "kind", "file", "hash", hash, "name", "aged.txt");
        Map<String, Object> aged = live.server.store("profile-items.jsonl").get("aged");
        aged.put("updated", "2026-01-01T00:00:00Z");
        live.server.store("profile-items.jsonl").put("aged", aged);
        add("key", "hidden", "enrollment", false, "connection", false);
        String kept = add("id", "kept", "key", "first", "class", "class java.lang.Boolean", "value", "true");
        assertEquals("kept", kept);
        live.get(ADMIN, "/api/profiles", "first", hash);
        Map<String, String> files = live.unzip(BLUE, "/Marti/api/device/profile/connection?syncSecago=600");
        assertEquals("notes for everyone", files.get("files/" + hash.substring(0, 12)));
        assertEquals(List.of(true, false), List.of(files.keySet().stream().anyMatch(n -> n.contains("plan.txt")), files.containsKey("files/aged.txt")), files.keySet().toString());
        assertFalse(files.get(PREFERENCES).contains("hidden"));
        assertEquals(true, files.get(PREFERENCES).contains("class java.lang.Boolean"));
        Map<String, Object> old = live.server.store("profile-items.jsonl").get("kept");
        old.put("updated", "2026-01-01T00:00:00Z");
        live.server.store("profile-items.jsonl").put("kept", old);
        assertFalse(live.unzip(BLUE, "/Marti/api/device/profile/connection?syncSecago=600").containsKey(PREFERENCES), "old preferences were sent again");
        java.nio.file.Files.delete(live.server.files.blob(hash));
        assertFalse(live.unzip(BLUE, "/Marti/api/device/profile/connection").containsKey("files/aged.txt"));
        live.expect(200, ADMIN, "DELETE", "/api/profiles/kept", null);
        live.get(ADMIN, "/api/profiles", "!first");
    }

    private static final String PROFILES_OF_DEVICES = "/Marti/api/device/profile/";

    private java.util.Set<String> given(String page) throws Exception {
        HttpResponse<byte[]> answer = live.send(BLUE, "GET", page, null);
        return answer.statusCode() == 204 ? java.util.Set.of() : ServerTest.unzip(answer.body()).keySet();
    }

    @Test
    void aProfileIsGivenWhenItsSettingsSaySo() throws Exception {
        java.nio.file.Path folders = live.server.dataDir.resolve("profiles");
        for (String name : List.of("enroll", "connect", "both", "tool")) {
            java.nio.file.Files.writeString(java.nio.file.Files.createDirectories(folders.resolve(name)).resolve(name + ".txt"), name);
            live.expect(200, ADMIN, "POST", PROFILES_OF_DEVICES + name + "?type=" + (name.equals("tool") ? "TOOL&tool=planner" : name.equals("enroll") ? "ENROLLMENT" : ""), null);
            live.expect(200, ADMIN, "PUT", PROFILES_OF_DEVICES + name + "/directories/" + name, null);
        }
        live.expect(200, ADMIN, "PUT", PROFILES_OF_DEVICES + "both", "{\"applyOnEnrollment\":true,\"applyOnConnect\":true,\"type\":\" \"}");
        live.expect(400, ADMIN, "PUT", PROFILES_OF_DEVICES + "both", "{\"type\":\"song\"}", "type must be");
        String enrollment = PROFILES_OF_DEVICES + "enrollment";
        String connection = PROFILES_OF_DEVICES + "connection";
        for (String[] each : new String[][] {{enrollment, "enroll", "both"}, {connection, "connect", "both"}}) {
            List<String> expected = List.of(each).subList(1, each.length);
            java.util.Set<String> files = given(each[0]);
            for (String name : List.of("enroll", "connect", "both", "tool")) {
                assertEquals(expected.contains(name), contains(files, name), name + " from " + each[0] + " in " + files);
            }
        }
        assertEquals(true, contains(given(PROFILES_OF_DEVICES + "tool/planner"), "tool"));
        assertEquals(false, contains(given(PROFILES_OF_DEVICES + "tool/other"), "tool"));
    }

    /** Changes a field of the only profile as an older server or someone with an editor could have left it. */
    private void change(String field, Object value) {
        org.jtak.store.Collection stored = live.server.store("device-profiles.jsonl");
        assertEquals(true, stored.updateIfPresent(stored.keys().getFirst(), p -> {
            p.put(field, value);
            return p;
        }));
    }

    private static boolean contains(java.util.Set<String> files, String name) {
        return files.stream().anyMatch(f -> f.endsWith(name + ".txt"));
    }

    @Test
    void onlyWhatChangedIsGivenAgain() throws Exception {
        java.nio.file.Path folder = java.nio.file.Files.createDirectories(live.server.dataDir.resolve("profiles").resolve("maps"));
        for (String name : List.of("old", "new")) {
            java.nio.file.Files.writeString(folder.resolve(name + ".txt"), name);
        }
        java.nio.file.Files.setLastModifiedTime(folder.resolve("old.txt"), java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2026-01-01T00:00:00Z")));
        live.expect(200, ADMIN, "POST", PROFILES_OF_DEVICES + "maps", null);
        live.expect(200, ADMIN, "PUT", PROFILES_OF_DEVICES + "maps/directories/maps", null);
        String since = PROFILES_OF_DEVICES + "connection?syncSecago=600";
        assertEquals(List.of(true, true), List.of(contains(given(since), "old"), contains(given(since), "new")), "a changed profile left files out");
        change("updated", "2026-01-01T00:00:00Z");
        assertEquals(List.of(false, true), List.of(contains(given(since), "old"), contains(given(since), "new")));
    }

    @Test
    void aProfileNamedLikeTheNumberOfAnotherIsTheOneDeleted() throws Exception {
        org.jtak.store.Collection stored = live.server.store("device-profiles.jsonl");
        live.expect(200, ADMIN, "POST", PROFILES_OF_DEVICES + "First", null);
        String number = stored.keys().getFirst();
        live.expect(200, ADMIN, "POST", PROFILES_OF_DEVICES + number, null);
        live.expect(200, ADMIN, "DELETE", PROFILES_OF_DEVICES + number, null);
        assertEquals(List.of("First"), stored.values().stream().map(profile -> profile.get("name")).toList());
        live.expect(200, ADMIN, "DELETE", PROFILES_OF_DEVICES + number, null);
        assertEquals(List.of(), stored.keys());
    }

    @Test
    void foldersOutsideTheProfilesAreNeverSent() throws Exception {
        java.nio.file.Path folders = java.nio.file.Files.createDirectories(live.server.dataDir.resolve("profiles").resolve("inside"));
        java.nio.file.Files.writeString(folders.resolve("fine.txt"), "fine");
        java.nio.file.Path secret = java.nio.file.Files.writeString(live.server.dataDir.resolve("secret.txt"), "secret");
        try {
            java.nio.file.Files.createSymbolicLink(folders.resolve("link.txt"), secret);
            java.nio.file.Files.createSymbolicLink(folders.resolve("gone.txt"), secret.resolveSibling("never made"));
        } catch (java.io.IOException | UnsupportedOperationException e) {
            org.junit.jupiter.api.Assumptions.abort("this computer does not allow links: " + e.getMessage());
        }
        live.expect(200, ADMIN, "POST", PROFILES_OF_DEVICES + "links", null);
        live.expect(200, ADMIN, "PUT", PROFILES_OF_DEVICES + "links/directories/inside", null);
        change("directories", List.of("inside", "..", "..hidden", "/", "not there"));
        java.util.Set<String> files = given(PROFILES_OF_DEVICES + "connection");
        assertEquals(List.of(true, false, false, false), List.of(contains(files, "fine"), contains(files, "link"), contains(files, "gone"), contains(files, "secret")), files.toString());
    }

    @Test
    void aProfileIsSentToDevicesByTheirIds() throws Exception {
        live.expect(200, ADMIN, "POST", PROFILES_OF_DEVICES + "dots", null);
        live.expect(200, ADMIN, "PUT", PROFILES_OF_DEVICES + "dots/file?filename=a.txt", "content");
        live.expect(200, ADMIN, "PUT", PROFILES_OF_DEVICES + "dots", "{\"name\":\"..\"}");
        String id = live.server.store("device-profiles.jsonl").keys().getFirst();
        assertEquals("..", live.server.store("device-profiles.jsonl").get(id).get("name"));
        String dots = PROFILES_OF_DEVICES + "%2E%2E/";
        assertEquals(true, live.send(ADMIN, "GET", dots + "missionpackage", null).headers().firstValue("Content-Disposition").orElse("").contains("profile.zip"));
        live.expect(400, ADMIN, "POST", dots + "send", "[5, \" \"]", "expected a JSON list");
        live.expect(400, ADMIN, "POST", dots + "send", "{}", "expected a JSON list");
        try (ServerTest.TakClient bea = live.device(BLUE, "SEND-1", "BEA")) {
            live.expect(200, ADMIN, "POST", dots + "send", "[\"SEND-1\"]");
            assertEquals("profile.zip", bea.next("b-f-t-r", 10_000).detail.child("fileshare").attr("filename"));
        }
    }
}
