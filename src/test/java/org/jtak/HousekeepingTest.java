package org.jtak;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The jobs a server runs by itself, when they start and what they remove. */
class HousekeepingTest {
    private static final int WAIT_MS = 10_000;
    private static final ZonedDateTime NIGHT = ZonedDateTime.of(2026, 12, 24, 3, 30, 0, 0, ZoneOffset.UTC);
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterEach
    void stop() {
        live.close();
    }

    private long runs(String job) {
        return live.server.backgroundJobs.views().stream().filter(j -> j.get("id").equals(job)).mapToLong(j -> Json.num(j, "runs", 0)).sum();
    }

    // Lets the server think it is this time and waits for the jobs that must start then.
    private void at(ZonedDateTime time, Map<String, Integer> expectedRuns) throws Exception {
        live.server.scheduledJobs(time);
        for (Map.Entry<String, Integer> e : expectedRuns.entrySet()) {
            String want = String.valueOf(e.getValue());
            assertEquals(want, ServerTest.waitFor(() -> String.valueOf(runs(e.getKey())), want, WAIT_MS), e.getKey() + " at " + time);
        }
    }

    @Test
    void jobsStartInTheirMinute() throws Exception {
        at(NIGHT.withMinute(0), Map.of("retention", 1, "missionarchive", 0, "updates", 0));
        at(NIGHT.withMinute(17), Map.of("retention", 1, "updates", 1));
        live.server.changeConfig(c -> {
            c.retentionSchedule = "30 3 * * *";
            c.archiveSchedule = "0 30 3 * * *";
        });
        at(NIGHT.withMinute(0), Map.of("retention", 1, "missionarchive", 0));
        at(NIGHT, Map.of("retention", 2, "missionarchive", 1));
        at(NIGHT.plusMinutes(1), Map.of("retention", 2, "missionarchive", 1));
    }

    @Test
    void expiredThingsAreRemovedAndTheRestIsKept() throws Exception {
        for (String name : List.of("listed", "expired", "plain")) {
            String hash = live.server.files.put(name.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hash();
            live.server.files.record(Json.map("uid", name, "hash", hash, "name", name + ".txt", "groups", List.of("Blue"),
                    "expiration", name.equals("expired") ? 1000L : -1L));
        }
        String listed = Json.str(live.server.files.get("listed"), "hash", "");
        live.server.missions.put(Json.map("name", "Kept", "groups", List.of("Blue"), "contents", List.of(Json.map("uid", "listed", "hash", listed))));
        live.server.missions.put(Json.map("name", "Over", "groups", List.of("Blue"), "expiration", 1000L));
        Map<String, Object> done = live.server.runRetention();
        assertEquals(List.of(1, 1), List.of(done.get("filesRemoved"), done.get("missionsRemoved")), done.toString());
        assertNull(live.server.files.get("expired"));
        assertNotNull(live.server.files.get("listed"));
        assertNotNull(live.server.files.get("plain"));
        assertNotNull(live.server.missions.get("Kept"));
        assertNull(live.server.missions.get("Over"));
    }

    @Test
    void namesOfAVpnAreAddedToTheCertificateOnce() throws Exception {
        live.server.syncVpnNames();
        assertEquals(List.of(), live.server.config().extraHostNames);
        Map<String, Object> tailscale = Json.map("addresses", List.of("100.64.0.7", "127.0.0.1"), "dnsName", "box.net.ts");
        Map<String, Object> zerotier = Json.map("networks", List.of(Json.map("addresses", List.of("10.9.8.7"))));
        Path status = Files.createDirectories(live.server.agentFiles.results()).resolve("agent.json");
        for (String alive : List.of("not a time", Instant.now().minusSeconds(3600).toString(), Instant.now().toString())) {
            assertEquals(List.of(), live.server.config().extraHostNames);
            Files.writeString(status, Json.write(Json.map("alive", alive, "vpn", Json.map("tailscale", tailscale, "zerotier", zerotier))));
            live.server.syncVpnNames();
        }
        live.server.syncVpnNames();
        assertEquals(List.of("100.64.0.7", "box.net.ts", "10.9.8.7"), live.server.config().extraHostNames);
        assertEquals(live.server.config().extraHostNames, Config.load(live.dir.resolve("config.json")).extraHostNames);
    }

    @Test
    void aServerWithoutAnAddressNamesOneOfItsOwn() throws Exception {
        assertEquals("127.0.0.1", live.server.publicHost());
        live.server.changeConfig(c -> c.address = " ");
        String host = live.server.publicHost();
        assertTrue(host.equals("localhost") || live.server.hostNames().contains(host) && !host.startsWith("127."), host);
    }
}
