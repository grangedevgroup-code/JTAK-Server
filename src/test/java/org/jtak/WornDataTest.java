package org.jtak;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.pki.CertAuthority;
import org.jtak.store.Collection;
import org.jtak.util.Digests;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;

/** Pages whose files are gone or whose saved records are old, damaged or from another version. */
class WornDataTest {
    private static final long WAIT_MS = 10_000;
    private static final String PROFILES = "/Marti/api/device/profile";
    private static final String CONNECTION = PROFILES + "/connection?clientUid=B-1";
    private static final String LONG_AGO = "2020-01-01T00:00:00Z";
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static void age(String store, String key, Object... changes) {
        assertTrue(live.server.store(store).updateIfPresent(key, rec -> {
            rec.putAll(Json.map(changes));
            return rec;
        }), store + " has no " + key);
    }

    private static Path contentOf(String text) {
        return live.server.files.blob(Digests.sha256Hex(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Test
    void aProfileIsSentWithoutTheFilesThatAreGone() throws Exception {
        String profile = PROFILES + "/Worn";
        live.expect(200, ADMIN, "POST", profile + "?type=connection&group=Blue", null);
        Map<String, Object> gone = Json.obj(Json.parseObject(live.expect(200, ADMIN, "PUT", profile + "/file?filename=gone.xml", "gone")), "data");
        Map<String, Object> kept = Json.obj(Json.parseObject(live.expect(200, ADMIN, "PUT", profile + "/file?filename=kept.xml", "kept")), "data");
        Collection files = Collection.find(live.server.dataDir.resolve("profile-files"), "files.jsonl");
        assertNotNull(files, "the profile files moved");
        String goneHash = Digests.sha256Hex("gone".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.delete(live.server.dataDir.resolve("profile-files").resolve("blobs").resolve(goneHash.substring(0, 2)).resolve(goneHash));
        live.expect(404, ADMIN, "GET", profile + "/file/" + Json.num(gone, "id", 0), null, "file data missing");

        String id = live.server.store("device-profiles.jsonl").keys().iterator().next();
        age("device-profiles.jsonl", id, "directories", List.of("..", "../../db", "never made"));
        assertEquals(List.of("kept"), live.unzip(ADMIN, profile + "/missionpackage").values().stream().filter(text -> !text.startsWith("<")).toList());
        assertTrue(live.unzip(BLUE, CONNECTION).containsKey("kept.xml"));
        live.expect(200, ADMIN, "PUT", profile, json("applyOnConnect", false));
        live.expect(204, BLUE, "GET", CONNECTION, null);
        live.expect(200, ADMIN, "PUT", profile, json("applyOnConnect", true));
        assertTrue(live.unzip(BLUE, CONNECTION + "&syncSecago=600").containsKey("kept.xml"), "a new file was not sent");
        for (String key : files.keys()) {
            files.updateIfPresent(key, rec -> {
                rec.put("updated", LONG_AGO);
                return rec;
            });
        }
        age("device-profiles.jsonl", id, "updated", LONG_AGO);
        live.expect(204, BLUE, "GET", CONNECTION + "&syncSecago=600", null);
        assertEquals("kept.xml", Json.str(kept, "name", ""));
    }

    @Test
    void certificatesFromOldRecordsAreListed() throws Exception {
        CertAuthority.Issued first = live.server.ca.issueClient(RED, java.time.Duration.ofDays(1));
        live.server.directory.recordCert(first.cert(), RED, "R-1", "test");
        CertAuthority.Issued second = live.server.ca.issueClient(RED, java.time.Duration.ofDays(1));
        live.server.directory.recordCert(second.cert(), RED, "R-1", "test");
        String old = first.cert().getSerialNumber().toString(16);
        Collection certificates = Collection.find(live.server.dataDir.resolve("db"), "certificates.jsonl");
        certificates.updateIfPresent(old, rec -> {
            rec.put("issued", LONG_AGO);
            return rec;
        });
        live.get(ADMIN, "/Marti/api/certadmin/cert/replaced", old, "!" + second.cert().getSerialNumber().toString(16));
        live.get(ADMIN, "/Marti/api/certadmin/cert/active", "!" + old, second.cert().getSerialNumber().toString(16));
        certificates.put("from another server", Json.map("serial", "from another server", "user", RED, "issued", LONG_AGO, "expires", LONG_AGO));
        live.get(ADMIN, "/Marti/api/certadmin/cert/expired", "\"id\":0,", "\"certificate\":\"\"", "from another server");
        certificates.delete("from another server");
    }

    @Test
    void anUnreadableInjectorIsSkipped() throws Exception {
        live.server.store("injectors.jsonl").put("cut", Json.map("uid", "INJ-9", "toInject", "<cut"));
        live.server.store("injectors.jsonl").put("whole", Json.map("uid", "INJ-9", "toInject", "<extra note='added'/>"));
        try (ServerTest.TakClient device = live.device(BLUE, "INJ-A", "INJA")) {
            device.send(LiveServer.event("INJ-9", "a-n-G", 1, 1));
        }
        live.until(BLUE, "/api/cot/history?uid=INJ-9&xml=true", "added");
    }

    @Test
    void filesSentByChatAreDeletedAfterAWhile() throws Exception {
        String transfer = "/Marti/api/xmpp/transfer/";
        live.expect(200, BLUE, "PUT", transfer + "X-1/old.jpg", "old");
        String key = live.server.store("xmpp-transfers.jsonl").keys().iterator().next();
        age("xmpp-transfers.jsonl", key, "sent", LONG_AGO);
        live.expect(200, BLUE, "PUT", transfer + "X-2/new.jpg", "new");
        live.expect(404, BLUE, "GET", transfer + "X-1/old.jpg", null);
        live.get(BLUE, transfer + "X-2/new.jpg", "new");
    }

    @Test
    void eventsThatCannotBeDrawnAreLeftOffTheMap() throws Exception {
        CotEvent chat = CotEvent.create("CHAT-1", "b-t-f", 600);
        chat.lat = 5;
        chat.lon = 5;
        chat.detail.add("remarks").text = "no chat element";
        CotEvent stale = CotEvent.create("STALE-1", "a-n-G", 600);
        stale.lat = 5;
        stale.lon = 5;
        stale.stale = Instant.parse(LONG_AGO);
        CotEvent far = CotEvent.create("FAR-1", "a-n-G", 600);
        far.lat = 95;
        far.lon = 5;
        for (CotEvent e : List.of(chat, stale, far)) {
            live.server.history.record(new Message(e, null, Set.of("Blue")));
        }
        live.expect(200, BLUE, "POST", "/Marti/api/cot", LiveServer.event("SHOWN-1", "a-n-G", 5, 5));
        live.until(BLUE, "/api/map", "SHOWN-1");
        live.get(BLUE, "/api/map", "!CHAT-1", "!STALE-1", "!FAR-1");
        live.get(BLUE, "/api/tracks?minutes=60", "SHOWN-1", "!FAR-1");
        live.get(BLUE, "/api/chat?hours=1", "!CHAT-1");
    }

    @Test
    void aFolderThatCannotBeReadIsLeftOutOfTheStorageReport() throws Exception {
        Path locked = Files.createDirectories(live.server.dataDir.resolve("files").resolve("locked"));
        try (LockedFolder closed = LockedFolder.closed(locked)) {
            live.get(ADMIN, "/api/storage", "\"diskFree\":");
            assertNotNull(closed);
        }
    }

    @Test
    void aFileWhoseContentIsGoneIsLeftOutOfTheMissionPackage() throws Exception {
        String mission = "/Marti/api/missions/Holes";
        live.expect(201, BLUE, "PUT", mission + "?group=Blue", null);
        List<String> hashes = new java.util.ArrayList<>();
        for (String text : List.of("lost content", "lost record", "still here")) {
            String sent = live.expect(200, BLUE, "POST", "/Marti/sync/upload?name=" + text.replace(' ', '-') + ".txt", text);
            hashes.add(Json.str(Json.parseObject(sent), "Hash", ""));
        }
        live.expect(200, BLUE, "PUT", mission + "/contents?creatorUid=B-1", json("hashes", hashes));
        Files.delete(contentOf("lost content"));
        live.server.missions.update("Holes", m -> {
            Json.objects(m, "contents").stream().filter(c -> c.toString().contains(hashes.get(1))).forEach(c -> c.put("uid", "no such file"));
        });
        Map<String, String> files = live.unzip(BLUE, mission + "/archive");
        assertTrue(files.containsValue("still here"), files.keySet().toString());
        assertFalse(files.keySet().stream().anyMatch(name -> name.contains("lost")), files.keySet().toString());
    }

    @Test
    void aSavedItemWithAnXmlHeaderFitsInTheMissionsEvents() throws Exception {
        String mission = "/Marti/api/missions/Headers";
        live.expect(201, BLUE, "PUT", mission + "?group=Blue", null);
        live.expect(200, BLUE, "PUT", mission + "/contents?creatorUid=B-1", json("uids", List.of("HEADED")));
        live.server.missions.setCot("Headers", "HEADED", "<?xml version='1.0'?>\n" + LiveServer.event("HEADED", "a-n-G", 1, 1));
        String events = live.get(BLUE, mission + "/cot", "HEADED-call");
        assertEquals(1, events.split("<[?]xml", -1).length - 1, events);
    }

    @Test
    void certificatesWithoutTheirContentCannotBeDownloaded() throws Exception {
        Collection certificates = Collection.find(live.server.dataDir.resolve("db"), "certificates.jsonl");
        CertAuthority.Issued whole = live.server.ca.issueClient(BLUE, java.time.Duration.ofDays(1));
        live.server.directory.recordCert(whole.cert(), BLUE, "W-1", "test");
        String serial = whole.cert().getSerialNumber().toString(16);
        certificates.put("aa01", Json.map("serial", "aa01", "hash", "HASH-1", "user", BLUE, "clientUid", "W-1", "issued", LONG_AGO));
        try {
            live.expect(404, ADMIN, "GET", "/Marti/api/certadmin/cert/aa01/download", null, "issued before certificates were kept");
            assertTrue(new String(live.send(ADMIN, "GET", "/Marti/api/certadmin/cert/download/aa01,%20," + serial, null).body(), java.nio.charset.StandardCharsets.US_ASCII).startsWith("-----BEGIN CERTIFICATE"));
            for (String key : List.of("aa01", "AA01", "hash-1", String.valueOf(0xaa01))) {
                live.get(ADMIN, "/Marti/api/certadmin/cert/" + key, "\"serialNumber\":\"aa01\"");
            }
            live.expect(404, ADMIN, "GET", "/Marti/api/certadmin/cert/" + 0xaa02, null);
            // The quotes keep a longer random serial number that happens to hold these characters from counting.
            live.get(ADMIN, "/Marti/api/certadmin/cert/expired", "!\"aa01\"");
            live.get(ADMIN, "/Marti/api/certadmin/cert/replaced", "\"aa01\"");
            certificates.put("aa03", Json.map("serial", "aa03", "user", BLUE, "clientUid", "W-3", "issued", LONG_AGO, "expires", LONG_AGO));
            certificates.put("aa04", Json.map("serial", "aa04", "user", BLUE, "clientUid", "W-3", "issued", LONG_AGO, "expires", "2099-01-01T00:00:00Z", "revoked", true));
            live.get(ADMIN, "/Marti/api/certadmin/cert/active", "!\"aa01\"", "!\"aa03\"", "!\"aa04\"", serial);
            live.get(ADMIN, "/Marti/api/certadmin/cert/revoked", "\"aa04\"", "!\"aa03\"");
        } finally {
            for (String key : List.of("aa01", "aa03", "aa04")) {
                certificates.delete(key);
            }
        }
    }

    @Test
    void oldTokensAreListedOnlyWhenAskedFor() throws Exception {
        String current = Json.str(live.server.tokens.create(BLUE, "current", 1).info(), "id", "");
        String endless = Json.str(live.server.tokens.create(BLUE, "endless", 0).info(), "id", "");
        String old = Json.str(live.server.tokens.createEnrollment(BLUE, java.time.Duration.ofSeconds(-5)).info(), "id", "");
        String oldAccess = live.server.oauth.issue(BLUE, "access", java.time.Duration.ofSeconds(-5)).jti();
        String access = live.server.oauth.issue(BLUE, "access", java.time.Duration.ofHours(1)).jti();
        live.get(ADMIN, "/Marti/api/token", current, endless, access, "!" + old, "!" + oldAccess);
        live.get(ADMIN, "/Marti/api/token?expired=true", current, endless, access, old, oldAccess);
        live.expect(200, ADMIN, "DELETE", "/Marti/api/token/revoke/" + current + "," + access, null);
        live.expect(404, ADMIN, "DELETE", "/Marti/api/token/" + current, null, "no such token");
        live.get(ADMIN, "/Marti/api/token", "!" + current, "!" + access, endless);
    }

    @Test
    void aDeviceIsOnlyHiddenByItsOwner() throws Exception {
        try (ServerTest.TakClient own = live.device(BLUE, "HIDE-1", "Hide"); ServerTest.TakClient other = live.device(RED, "HIDE-2", "Other")) {
            assertNotNull(own);
            assertNotNull(other);
            live.expect(403, RED, "POST", "/Marti/api/subscriptions/incognito/HIDE-1", null, "your own devices");
            live.expect(200, BLUE, "POST", "/Marti/api/subscriptions/incognito/HIDE-1", null);
            assertTrue(live.server.broker.byUid("HIDE-1").incognito);
            live.expect(200, ADMIN, "POST", "/Marti/api/subscriptions/incognito/HIDE-1", null);
            assertFalse(live.server.broker.byUid("HIDE-1").incognito);
            live.expect(200, ADMIN, "PUT", "/user-management/api/update-groups", json("username", BLUE, "groupList", List.of("Blue")));
            live.gone("HIDE-1");
            assertNotNull(live.server.broker.byUid("HIDE-2"), "someone else's device was disconnected");
        }
    }
}
