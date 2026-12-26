package org.jtak.core;

import java.util.Map;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MissionsTest {
    @Test
    void storedTimesAreShownToTheMillisecondLikeTheOfficialServer() {
        assertEquals("2026-12-12T00:54:27.026Z", Missions.isoOf("2026-12-12T00:54:27.026875774Z"));
        assertEquals("2026-12-12T00:54:27.000Z", Missions.isoOf("2026-12-12T00:54:27Z"));
        assertEquals("", Missions.isoOf(""));
        assertEquals("not a time", Missions.isoOf("not a time"));
        assertEquals("", Missions.isoOf(null));
        assertEquals("", Missions.iso(null));
    }

    @Test
    void oddRolesAndNamesAreHarmless(@TempDir Path dir) throws Exception {
        assertEquals(Missions.SUBSCRIBER, Missions.roleJson("captain").get("type"));
        assertEquals(List.of(), Missions.permissions("captain"));
        assertFalse(Missions.allows(null, "MISSION_READ"));
        Missions missions = new Missions(dir, Files.createDirectories(dir.resolve("certs")));
        try {
            missions.put(Json.map("name", "Alpha", "guid", "G-1"));
            assertEquals("", missions.key(null));
            assertEquals("Alpha", missions.key("ALPHA"));
            assertEquals("beta", missions.key("beta"));
            assertNull(missions.get(null));
            assertNull(missions.get(""));
            assertNull(missions.byGuid(null));
            assertNull(missions.byGuid(""));
            assertNull(missions.byGuid("G-2"));
            assertEquals("Alpha", missions.byGuid("G-1").get("name"));
        } finally {
            missions.close();
        }
    }

    @Test
    void aKeyThatIsTooShortIsReplaced(@TempDir Path dir) throws Exception {
        Path file = Files.write(dir.resolve("key"), new byte[] {1, 2, 3});
        byte[] made = Missions.loadKey(file);
        assertEquals(32, made.length);
        org.junit.jupiter.api.Assertions.assertArrayEquals(made, Missions.loadKey(file));
    }

    @Test
    void entriesOfAMissionAreFoundAndMadeWhenMissing() {
        List<Map<String, Object>> entries = List.of(Json.map("name", "no id"), Json.map("uid", "a"));
        assertNull(Missions.find(entries, "uid", null));
        assertEquals("a", Missions.find(entries, "uid", "a").get("uid"));
        assertNull(Missions.find(entries, "uid", "b"));
        Map<String, Object> mission = Json.map();
        Missions.strings(mission, "keywords").add("first");
        Missions.strings(mission, "keywords").add("second");
        assertEquals(List.of("first", "second"), mission.get("keywords"));
        for (String none : new String[] {null, ""}) {
            assertFalse(Missions.change("CHANGE", null, none).containsKey("contentUid"));
        }
        assertEquals(List.of("", "x"), List.of(Missions.change("CHANGE", null, "x").get("creatorUid"), Missions.change("CHANGE", "c", "x").get("contentUid")));
    }

    @Test
    void theLastActivityIsTheNewestOfAll() {
        Map<String, Object> mission = Json.map("created", "2026-06-01T00:00:00Z", "changes", List.of(Json.map("timestamp", "2026-01-01T00:00:00Z")));
        assertEquals("2026-06-01T00:00:00Z", Missions.lastActivity(mission, true, false).toString());
        mission.put("changes", List.of(Json.map("timestamp", "2026-07-01T00:00:00Z")));
        assertEquals("2026-07-01T00:00:00Z", Missions.lastActivity(mission, true, false).toString());
    }

    @Test
    void oldMissionsParentsAndArchives(@TempDir Path dir) throws Exception {
        try (Missions missions = new Missions(dir, Files.createDirectories(dir.resolve("certs")))) {
            long now = java.time.Instant.now().getEpochSecond();
            for (Object[] each : new Object[][] {{"Past", now - 60}, {"Later", now + 600}, {"Never", -1L}}) {
                missions.put(Json.map("name", each[0], "guid", each[0] + "-guid", "expiration", each[1], "created", java.time.Instant.now().toString()));
                missions.setCot((String) each[0], "ITEM", "<event uid='" + each[0] + "'/>");
            }
            assertEquals(List.of("Past"), missions.expire(0));
            assertNull(missions.get("Past"));
            missions.put(Json.map("name", "Orphan", "parent", "Deleted long ago"));
            missions.setParent("Later", "Orphan");
            assertEquals("Orphan", missions.get("Later").get("parent"));
            Map<String, Object> claims = missions.parseToken(missions.signToken(null, null, missions.get("Later")));
            assertEquals(List.of("", ""), List.of(claims.get("sub"), claims.get("SUB_USER")));
            assertTrue(Missions.opens(claims, missions.get("Later")));
            assertFalse(Missions.opens(claims, missions.get("Orphan")), "a token opens another mission");
            assertFalse(Missions.opens(null, missions.get("Later")));
            long id = missions.archive("Never");
            assertNull(missions.get("Never"));
            assertEquals("<event uid='Later'/>", missions.cot("Later", "ITEM"));
            assertTrue(id > 0);
        }
    }

    @Test
    void theContainersOfTheServerAreNeverTooOld(@TempDir Path dir) throws Exception {
        try (Missions missions = new Missions(dir, Files.createDirectories(dir.resolve("certs")))) {
            for (String[] each : new String[][] {{"exchecktemplates", "ExCheck"}, {"Reports", "citrap"}, {"Forgotten", "public"}}) {
                missions.put(Json.map("name", each[0], "tool", each[1], "created", "2020-01-01T00:00:00Z"));
            }
            assertEquals(List.of("Forgotten"), missions.expire(30));
        }
    }

    @Test
    void aNewMissionNeverReplacesOne(@TempDir Path dir) throws Exception {
        Missions missions = new Missions(dir, Files.createDirectories(dir.resolve("certs")));
        try {
            assertTrue(missions.putIfNew(Json.map("name", "Alpha", "guid", "G-1")));
            assertFalse(missions.putIfNew(Json.map("name", "alpha", "guid", "G-2")));
            assertEquals("G-1", missions.get("Alpha").get("guid"));
        } finally {
            missions.close();
        }
    }
}
