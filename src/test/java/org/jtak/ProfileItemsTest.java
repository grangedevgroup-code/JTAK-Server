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
        String kept = add("id", "kept", "key", "first", "class", "class java.lang.Boolean", "value", "true");
        assertEquals("kept", kept);
        live.get(ADMIN, "/api/profiles", "first", hash);
        Map<String, String> files = live.unzip(BLUE, "/Marti/api/device/profile/connection?syncSecago=600");
        assertEquals("notes for everyone", files.get("files/" + hash.substring(0, 12)));
        assertEquals(true, files.get(PREFERENCES).contains("class java.lang.Boolean"));
        Map<String, Object> old = live.server.store("profile-items.jsonl").get("kept");
        old.put("updated", "2026-01-01T00:00:00Z");
        live.server.store("profile-items.jsonl").put("kept", old);
        assertFalse(live.unzip(BLUE, "/Marti/api/device/profile/connection?syncSecago=600").containsKey(PREFERENCES), "old preferences were sent again");
        live.expect(200, ADMIN, "DELETE", "/api/profiles/kept", null);
        live.get(ADMIN, "/api/profiles", "!first");
    }
}
