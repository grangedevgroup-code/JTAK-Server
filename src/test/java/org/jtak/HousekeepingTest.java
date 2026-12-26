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
    void oldFilesStayWhileAMissionListsThem() throws Exception {
        live.server.changeConfig(c -> c.fileDays = 30);
        for (String name : List.of("listed", "archived", "forgotten")) {
            String hash = live.server.files.put(name.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hash();
            live.server.files.record(Json.map("uid", name, "hash", hash, "name", name + ".txt", "groups", List.of("Blue"), "submitted", "2020-01-01T00:00:00Z"));
            if (!name.equals("forgotten")) {
                live.server.missions.put(Json.map("name", name, "groups", List.of("Blue"), "contents", List.of(Json.map("uid", name, "hash", hash))));
            }
        }
        live.server.missions.archive("archived");
        live.server.runRetention();
        assertEquals(List.of("listed", "archived"), live.server.files.all().stream().map(file -> file.get("uid")).toList());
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

    private String errorOf(String job) {
        live.server.backgroundJobs.run(job);
        return live.server.backgroundJobs.views().stream().filter(j -> j.get("id").equals(job)).map(j -> Json.str(j, "error", "")).findFirst().orElseThrow();
    }

    @Test
    void aCertificateThatCannotBeRenewedIsAFailedJob() throws Exception {
        assertEquals("", errorOf("letsencrypt"));
        live.server.changeConfig(c -> c.acme = Json.map("enabled", true, "domains", List.of("192.0.2.1"), "email", "a@example.org", "agree", true));
        assertTrue(errorOf("letsencrypt").contains("DNS name"), errorOf("letsencrypt"));
    }

    @Test
    void theRenewalJobRequestsACertificateThatIsNeeded() throws Exception {
        try (FakeCertificateAuthority authority = new FakeCertificateAuthority(live.dir.resolve("authority"), TestPorts.free())) {
            java.util.Map<String, Object> settings = authority.settings("tak.example.org");
            live.server.changeConfig(c -> c.acme = settings);
            assertEquals("", errorOf("letsencrypt"));
            assertTrue(live.server.letsEncrypt.covers("tak.example.org"));
        }
    }

    @Test
    void builtInMissionsAreNeverArchived() throws Exception {
        live.server.changeConfig(c -> c.archiveAfterDays = 1);
        for (String name : List.of("exchecktemplates", "Quiet")) {
            live.server.missions.put(Json.map("name", name, "guid", name, "groups", List.of("Blue"), "created", "2020-01-01T00:00:00Z"));
        }
        assertEquals(List.of("Quiet"), live.server.runMissionArchive().get("archived"));
    }

    @Test
    void oldRecordingsGoWithTheOtherOldData() throws Exception {
        live.server.changeConfig(c -> c.video.put("recordDays", 1));
        Path folder = Files.createDirectories(live.dir.resolve("recordings/yard"));
        Files.writeString(folder.resolve("20200101-000000.mp4"), "video");
        Files.writeString(folder.resolve("20200101-000000.mp4.json"), Json.write(Json.map("path", "yard", "file", "20200101-000000.mp4", "start", "2020-01-01T00:00:00Z", "end", "2020-01-01T00:01:00Z", "groups", List.of("Blue"))));
        live.server.runRetention();
        assertTrue(Files.notExists(folder.resolve("20200101-000000.mp4")));
    }

    @Test
    void vpnNamesThatCannotBeSavedAreTriedAgain() throws Exception {
        Path settings = live.dir.resolve("config.json");
        Files.delete(settings);
        Files.createDirectories(settings.resolve("in the way"));
        Path status = Files.createDirectories(live.server.agentFiles.results()).resolve("agent.json");
        Files.writeString(status, Json.write(Json.map("alive", Instant.now().toString(), "vpn", Json.map("tailscale", Json.map("addresses", List.of("100.64.0.7"))))));
        live.server.syncVpnNames();
        assertEquals(List.of(), live.server.config().extraHostNames, "names that are not saved are used");
        Files.delete(settings.resolve("in the way"));
        Files.delete(settings);
        live.server.syncVpnNames();
        assertEquals(List.of("100.64.0.7"), live.server.config().extraHostNames);
    }

    @Test
    void missionsAreArchivedByWhatTheSettingsCount() throws Exception {
        String now = Instant.now().toString();
        for (boolean[] each : new boolean[][] {{true, false}, {false, true}, {true, true}, {false, false}}) {
            for (String name : List.of("Written", "Joined")) {
                java.util.Map<String, Object> m = Json.map("name", name, "guid", name, "groups", List.of("Blue"), "created", "2020-01-01T00:00:00Z");
                m.put(name.equals("Written") ? "changes" : "subs", List.of(Json.map("timestamp", now, "created", now)));
                live.server.missions.put(m);
            }
            live.server.changeConfig(c -> {
                c.archiveAfterDays = 1;
                c.archiveByContent = each[0];
                c.archiveBySubscription = each[1];
            });
            List<String> expected = each[0] == each[1] ? List.of() : each[0] ? List.of("Joined") : List.of("Written");
            assertEquals(expected, live.server.runMissionArchive().get("archived"), java.util.Arrays.toString(each));
        }
        live.server.changeConfig(c -> {
            c.archiveAfterDays = 0;
            c.archiveRemoveDays = 0.0000001;
        });
        java.util.Map<String, Object> done = live.server.runMissionArchive();
        assertEquals(List.of(), done.get("archived"));
        assertEquals(2, done.get("removed"));
        assertEquals(0, live.server.runMissionArchive().get("removed"));
    }

    @Test
    void onlyThePersonsOwnConnectionsFollowTheAccount() throws Exception {
        live.addUser("anonymous", false, "Blue");
        List<org.jtak.core.Client> open = new java.util.ArrayList<>();
        for (String kind : List.of("tcp", "federate", "subscription")) {
            open.add(new org.jtak.core.Client(kind, "test", live.server.directory.signedIn(LiveServer.BLUE, "password"), org.jtak.core.Client.NOWHERE, 1));
        }
        open.add(new org.jtak.core.Client("tcp", "test", org.jtak.auth.Identity.anonymous("Blue"), org.jtak.core.Client.NOWHERE, 1));
        open.add(new org.jtak.core.Client("tcp", "test", live.server.directory.signedIn(LiveServer.RED, "password"), org.jtak.core.Client.NOWHERE, 1));
        open.forEach(c -> assertTrue(live.server.broker.register(c)));
        live.server.directory.setDisabled(LiveServer.BLUE, true);
        live.server.directory.setDisabled("anonymous", true);
        org.jtak.util.Interruptible.pauseUntil(java.time.Duration.ofSeconds(10), () -> open.getFirst().isClosed());
        assertEquals(List.of(true, false, false, false, false), open.stream().map(org.jtak.core.Client::isClosed).toList());
        open.forEach(org.jtak.core.Client::close);
    }
}
