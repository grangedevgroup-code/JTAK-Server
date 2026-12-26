package org.jtak.fed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jtak.Server;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.util.Digests;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Mission messages between this server and partners whose connections are only pretended. */
class RolTest {
    private static final int QUEUE = 10;
    private static final int WAIT_MS = 10_000;
    private static final List<String> BLUE = List.of("Blue");
    private static final byte[] FILE = "a plan".getBytes(StandardCharsets.UTF_8);
    private static final String HASH = Digests.sha256Hex(FILE);

    private Server server;
    private Rol rol;

    @BeforeEach
    void start() throws Exception {
        server = FederatePeerTest.quiet("India");
        server.federation.config.update(c -> {
            c.put("enabled", true);
            c.put("v1Port", 0);
            c.put("v2Port", 0);
        });
        rol = server.federation.rol();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    /** Where a pretended partner receives mission messages. */
    private static final class Received implements Federation.Out {
        final List<FigProto.Rol> programs = new ArrayList<>();
        // After this many messages the connection ends.
        int limit = Integer.MAX_VALUE;
        boolean broken;
        Client client;

        @Override
        public void rol(byte[] encoded) throws IOException {
            if (broken) {
                throw new IOException("the cable was cut");
            }
            programs.add(FigProto.decodeRol(encoded));
            if (programs.size() >= limit) {
                client.close();
            }
        }

        @Override
        public void event(byte[] encoded) {
            throw new IllegalStateException("only mission messages are expected");
        }

        @Override
        public void flush() {
            // Nothing is buffered.
        }

        @Override
        public void close() {
            // Nothing is open.
        }

        List<String> texts() {
            return programs.stream().map(p -> p.program().split("\n")[0]).toList();
        }
    }

    private static Client.Sink nowhere() {
        return new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) {
                // The messages of these tests do not go this way.
            }

            @Override
            public void flush() {
                // Nothing is buffered.
            }

            @Override
            public void close() {
                // Nothing is open.
            }
        };
    }

    private static Federation.Policy policy(String name, List<String> groups, Map<String, List<String>> groupMap) {
        return new Federation.Policy(name, name, "", groups, groups, groupMap, false, false, 3, Map.of(), false, false, false);
    }

    private Federation.Session partner(String name, Federation.Policy policy, Received out) {
        return partner(name, "v2", policy, out);
    }

    private Federation.Session partner(String name, String version, Federation.Policy policy, Received out) {
        Client client = new Client("federate", "test", Identity.anonymous("__ANON__"), nowhere(), QUEUE);
        Federation.Session session = new Federation.Session(client, "INBOUND", version, policy, new Federation.Access("", () -> true), out);
        session.node = name;
        out.client = client;
        server.federation.sessions.put(client, session);
        return session;
    }

    private Federation.Session partner(String name, List<String> groups, Received out) {
        return partner(name, policy(name, groups, Map.of()), out);
    }

    private static byte[] encoded(String op, String resource, Map<String, Object> params, List<String> groups, String... passed) {
        List<FedProto.Provenance> servers = new ArrayList<>();
        for (String node : passed) {
            servers.add(new FedProto.Provenance(node, node));
        }
        return FigProto.encodeRol(new FigProto.Rol(Rol.Program.text(op, resource, params), List.of(), groups, servers, 0, passed.length));
    }

    private Map<String, Object> mission(String name, Object... more) {
        Map<String, Object> m = Json.map("name", name, "guid", name + "-guid", "tool", "public", "created", Instant.now().toString(), "groups", BLUE, "expiration", -1L);
        m.putAll(Json.map(more));
        return server.missions.put(m);
    }

    private void fullMission() throws IOException {
        server.files.put(FILE);
        server.files.record(Json.map("uid", "plan", "hash", HASH, "name", "plan.txt", "groups", BLUE));
        server.inputs.save(Json.map("kind", "feed", "uuid", "feed-1", "name", "Weather", "type", "Streaming", "enabled", false, "port", 0, "protocol", "tcp"), null);
        mission("Above");
        mission("Full", "contents", List.of(Json.map("uid", "plan", "hash", HASH)), "items", List.of(Json.map("uid", "ITEM-1")),
                "logs", List.of(Json.map("id", "log-1", "content", "arrived")), "mapLayers", List.of(Json.map("uid", "layer-1", "name", "Roads", "type", "WMS")),
                "feeds", List.of(Json.map("uid", "mf-1", "dataFeedUid", "feed-1"), Json.map("uid", "mf-2", "dataFeedUid", "gone")), "parent", "Above");
    }

    /** A partner that leaves while it is told about every mission gets nothing more, at any point. */
    @Test
    void theOverviewOfAllMissionsStopsWithTheConnection() throws Exception {
        fullMission();
        Received all = new Received();
        rol.app.snapshot(rol.new Target(partner("all", BLUE, all)));
        assertEquals(List.of("create mission", "create mission", "create resource", "update mission", "update mission", "update mission", "create data_feed", "assign mission"), all.texts());
        assertTrue(all.programs.get(3).program().contains("ITEM-1") && all.programs.get(3).program().contains(HASH), all.programs.get(3).program());
        for (int limit = 0; limit < all.programs.size(); limit++) {
            Received some = new Received();
            some.limit = limit;
            Federation.Session leaving = partner("leaving" + limit, BLUE, some);
            if (limit == 0) {
                leaving.client.close();
            }
            rol.app.snapshot(rol.new Target(leaving));
            assertEquals(all.texts().subList(0, limit), some.texts());
        }
        server.federation.config.update(c -> c.put("allowDataFeedFederation", false));
        Received noFeeds = new Received();
        rol.app.snapshot(rol.new Target(partner("no feeds", BLUE, noFeeds)));
        assertFalse(noFeeds.texts().contains("create data_feed"), noFeeds.texts().toString());
    }

    @Test
    void aBrokenConnectionIsLoggedAndEndsNothingElse() throws Exception {
        fullMission();
        Received cut = new Received();
        cut.broken = true;
        Federation.Session session = partner("cut", BLUE, cut);
        CotEvent share = CotEvent.create("SHARE", "b-f-t-r", 60);
        share.detail.add("fileshare").attr("sha256", HASH);
        try (KeptLog log = new KeptLog(Rol.class)) {
            assertTrue(rol.new Target(session).push(new Rol.Program("create", "mission", Json.map("name", "Full"), BLUE)));
            assertTrue(rol.announce(session, Message.server(share)));
            assertEquals(2, log.lines.stream().filter(line -> line.startsWith("FINE sending a") && line.endsWith("the cable was cut")).count(), log.lines.toString());
        }
    }

    /** A message goes on to other partners, but never back, in circles, too far or to people it is not for. */
    @Test
    void messagesArePassedOnWithinTheirLimits() {
        Received second = new Received();
        Received red = new Received();
        Federation.Session from = partner("first", BLUE, new Received());
        partner("second", BLUE, second);
        partner("red", List.of("Red"), red);
        rol.receive(from, encoded("create", "mission", Json.map("name", "One"), BLUE, "first"));
        assertEquals(List.of("create mission"), second.texts());
        FigProto.Rol passed = second.programs.getFirst();
        assertEquals(List.of("first", server.config().nodeId), passed.provenance().stream().map(FedProto.Provenance::serverId).toList());
        assertEquals(2, passed.currentHops());
        rol.receive(from, encoded("create", "mission", Json.map("name", "Two"), BLUE, "first", "second"));
        rol.receive(from, encoded("create", "mission", Json.map("name", "Three"), BLUE, "first", "x", "y"));
        assertNotNull(server.missions.get("Three"), "a message that may go no further still counts here");
        assertEquals(1, second.programs.size());
        rol.receive(from, encoded("create", "mission", Json.map("name", "Four"), BLUE, server.config().nodeId));
        assertNull(server.missions.get("Four"), "a message came back to the server it started from");
        assertEquals(List.of(), red.texts());
    }

    @Test
    void messagesThatAreNotAllowedHereAreDropped() throws IOException {
        Federation.Session mapped = partner("mapped", policy("mapped", BLUE, Map.of("Theirs", BLUE)), new Received());
        try (KeptLog log = new KeptLog(Rol.class)) {
            rol.receive(mapped, encoded("create", "mission", Json.map("name", "Unmapped"), List.of("Other")));
            assertTrue(log.lines.toString().contains("its groups are not mapped"), log.lines.toString());
        }
        rol.receive(mapped, encoded("create", "mission", Json.map("name", "Mapped"), List.of("Theirs")));
        assertNull(server.missions.get("Unmapped"));
        assertEquals(BLUE, Json.strings(server.missions.get("Mapped"), "groups"));
        server.federation.config.update(c -> c.put("allowDataFeedFederation", false));
        rol.receive(mapped, encoded("create", "data_feed", Json.map("dataFeedUid", "feed-9", "feedName", "Nine"), List.of("Theirs")));
        assertNull(server.inputs.find("feed-9", true));
        server.federation.config.update(c -> c.put("allowMissionFederation", false));
        rol.receive(mapped, encoded("create", "mission", Json.map("name", "Off"), List.of("Theirs")));
        assertNull(server.missions.get("Off"));
        rol.snapshot(mapped);
    }

    @Test
    void changesWithoutWhatTheyNeedAreIgnored() throws Exception {
        fullMission();
        mission("Red Op", "groups", List.of("Red"));
        Federation.Session from = partner("partner", BLUE, new Received());
        Map<String, Object> before = server.missions.get("Full");
        Map<String, Object> twice = Json.map("missionName", "Full", "changeType", "ADD_CONTENT", "content", Json.map("hashes", List.of(HASH, "x"), "uids", List.of("ITEM-1", "")));
        rol.receive(from, encoded("update", "mission", twice, BLUE));
        rol.receive(from, encoded("update", "mission", Json.map("missionUpdateDetailsForLogEntryType", "ADD_UPDATE_LOG_ENTRY", "logEntry", Json.map("missionNames", List.of("Full"))), BLUE));
        rol.receive(from, encoded("update", "mission", Json.map("missionName", "Full", "mapLayer", Json.map("name", "no uid")), BLUE));
        assertEquals(before, server.missions.get("Full"));
        rol.receive(from, encoded("update", "mission", Json.map("missionName", "Red Op", "mapLayer", Json.map("uid", "layer-9", "name", "Nine", "type", "WMS")), BLUE));
        rol.receive(from, encoded("create", "data_feed", Json.map("missionName", "Red Op", "missionFeedUid", "mf-9", "dataFeedUid", "feed-9"), BLUE));
        assertEquals(List.of(), Missions.list(server.missions.get("Red Op"), "mapLayers"));
        assertEquals(List.of(), Missions.list(server.missions.get("Red Op"), "feeds"));
    }

    private static byte[] packageMessage(String name, byte[] data) {
        String program = Rol.Program.text("announce", "package", Json.map("sha256", Digests.sha256Hex(data), "filename", name));
        return FigProto.encodeRol(new FigProto.Rol(program, List.of(new FigProto.Blob(0, data, name)), BLUE, List.of(), 3, 1));
    }

    @Test
    void packagesGetAUsableNameAndAFullDiskIsReported() throws Exception {
        Federation.Session from = partner("partner", BLUE, new Received());
        rol.receive(from, packageMessage("..", FILE));
        assertEquals(HASH + ".zip", server.files.get(HASH).get("name"));
        byte[] other = "another plan".getBytes(StandardCharsets.UTF_8);
        Path folder = server.files.blob(Digests.sha256Hex(other)).getParent();
        assertFalse(Files.exists(folder.resolve("in the way")));
        Path moved = folder.resolveSibling(folder.getFileName() + "-moved");
        boolean wasThere = Files.exists(folder);
        if (wasThere) {
            Files.move(folder, moved);
        }
        Files.writeString(folder, "in the way");
        try (KeptLog log = new KeptLog(rol.app.getClass())) {
            rol.receive(from, packageMessage("other.zip", other));
            assertTrue(log.lines.toString().contains("could not save federated data package other.zip from partner"), log.lines.toString());
        } finally {
            Files.delete(folder);
            if (wasThere) {
                Files.move(moved, folder);
            }
        }
        assertNull(server.files.get(Digests.sha256Hex(other)));
    }

    private static byte[] fileMessage(String op, Map<String, Object> details, byte[]... files) {
        List<FigProto.Blob> blobs = java.util.Arrays.stream(files).map(f -> new FigProto.Blob(0, f, "file")).toList();
        return FigProto.encodeRol(new FigProto.Rol(Rol.Program.text(op, "resource", details), blobs, BLUE, List.of(), 3, 1));
    }

    @Test
    void aFileFromAPartnerIsSavedOnceWithItsDetails() throws Exception {
        Federation.Session from = partner("partner", BLUE, new Received());
        Received next = new Received();
        partner("next", BLUE, next);
        try (KeptLog log = new KeptLog(rol.app.getClass())) {
            rol.receive(from, fileMessage("create", Json.map("name", "no content")));
            rol.receive(from, fileMessage("create", Json.map("name", "wrong", "hash", "0".repeat(64)), FILE));
            assertTrue(log.lines.toString().contains("federated file wrong from partner does not match its hash"), log.lines.toString());
            server.config().maxUploadMB = 0;
            rol.receive(from, fileMessage("create", Json.map("name", "large"), FILE));
            server.config().maxUploadMB = 1;
            rol.receive(from, fileMessage("delete", Json.map("hash", HASH), FILE));
            assertNull(server.files.get(HASH));
            assertEquals(List.of(), next.programs);
        }
        rol.receive(from, fileMessage("create", Json.map("name", "a/plan.txt", "hash", HASH, "latitude", 1.5, "longitude", 2.5, "altitude", 30.5, "expiration", 99), FILE));
        Map<String, Object> saved = server.files.get(HASH);
        assertEquals(List.of("a_plan.txt", HASH, 1.5, 2.5, 30.5, 99L, BLUE),
                List.of(saved.get("name"), saved.get("uid"), saved.get("lat"), saved.get("lon"), saved.get("alt"), saved.get("expiration"), saved.get("groups")));
        rol.receive(from, fileMessage("create", Json.map("name", "again"), FILE));
        assertEquals(saved, server.files.get(HASH), "a file that is already here was saved again");
        assertEquals(List.of("create resource"), next.texts());
        byte[] flat = "on the ground".getBytes(StandardCharsets.UTF_8);
        rol.receive(from, fileMessage("create", Json.map("uid", "flat", "filename", "..", "latitude", 1, "longitude", 2), flat));
        assertEquals(List.of(Digests.sha256Hex(flat), "flat", -1L), List.of(server.files.get("flat").get("name"), server.files.get("flat").get("uid"), server.files.get("flat").get("expiration")));
        assertNull(server.files.get("flat").get("alt"));
    }

    @Test
    void aPartnerChangesOnlyTheDetailsItMay() throws Exception {
        fullMission();
        server.files.put(FILE);
        Federation.Session from = partner("partner", BLUE, new Received());
        Received next = new Received();
        partner("next", BLUE, next);
        Map<String, Object> before = server.files.get("plan");
        rol.receive(from, fileMessage("update", Json.map("hash", "x")));
        rol.receive(from, fileMessage("update", Json.map("hash", "1".repeat(64), "name", "unknown")));
        rol.receive(from, fileMessage("update", Json.map("hash", HASH)));
        rol.receive(from, fileMessage("update", Json.map("hash", HASH, "name", "..")));
        assertEquals(before, server.files.get("plan"), "a change without a usable value was made");
        assertEquals(List.of(), next.programs);
        rol.receive(from, fileMessage("update", Json.map("hash", HASH, "name", "b/plan.txt", "mimeType", "text/plain", "tool", "public", "keywords", List.of("k"), "expiration", 1)));
        Map<String, Object> after = server.files.get("plan");
        assertEquals(List.of("b_plan.txt", "text/plain", "public", List.of("k")), List.of(after.get("name"), after.get("mimeType"), after.get("tool"), after.get("keywords")));
        assertEquals(before.get("expiration"), after.get("expiration"), "a partner that may not delete made a file end sooner");
        assertEquals(List.of("update resource"), next.texts());
    }

    /** A file too large for one message, or one that cannot be read, is offered without its content. */
    @Test
    void filesThatCannotBeSentAreOfferedByNameOnly() throws Exception {
        byte[] large = new byte[8 << 20];
        server.files.put(large);
        String hash = Digests.sha256Hex(large);
        server.files.record(Json.map("uid", "large", "hash", hash, "name", "large.bin", "tool", "t", "submitted", "2026-01-02T03:04:05Z", "lat", 1.0, "lon", 2.0, "groups", BLUE));
        server.files.put(FILE);
        server.files.record(Json.map("uid", "plan", "hash", HASH, "name", "plan.txt", "groups", BLUE));
        Files.delete(server.files.blob(HASH));
        Files.createDirectory(server.files.blob(HASH));
        mission("Files", "contents", List.of(Json.map("uid", "large", "hash", hash), Json.map("uid", "plan", "hash", HASH)));
        Received all = new Received();
        rol.app.snapshot(rol.new Target(partner("all", BLUE, all)));
        List<FigProto.Rol> files = all.programs.stream().filter(p -> p.program().startsWith("create resource")).toList();
        assertEquals(List.of(0, 0), files.stream().map(p -> p.payload().size()).toList());
        assertTrue(files.getFirst().program().contains("\"latitude\"") && files.getFirst().program().contains("\"submissionTime\""), files.getFirst().program());
    }

    @Test
    void aFileThatIsGoneIsSharedAsAPlainEvent() throws Exception {
        fullMission();
        Files.delete(server.files.blob(HASH));
        CotEvent share = CotEvent.create("SHARE", "b-f-t-r", 60);
        share.detail.add("fileshare").attr("sha256", HASH);
        assertFalse(rol.announce(partner("partner", BLUE, new Received()), Message.server(share)));
    }

    /** Whatever goes wrong inside while a partner's message is handled must not end its connection. */
    @Test
    void failuresInsideAreLogged() throws Exception {
        Rol own = new Rol(server.federation);
        Federation.Session from = partner("partner", BLUE, new Received());
        byte[] message = encoded("create", "mission", Json.map("name", "Any"), BLUE);
        own.receive(from, message);
        own.snapshot(from);
        assertFalse(own.announce(from, Message.server(CotEvent.create("X", "b-f-t-r", 60))));
        own.app(new Rol.App() {
            @Override
            public boolean apply(Rol.Incoming in) {
                throw new IllegalStateException("apply broke");
            }

            @Override
            public void snapshot(Rol.Target t) {
                throw new IllegalStateException("snapshot broke");
            }

            @Override
            public Rol.Program announce(Message m) {
                return null;
            }
        });
        try (KeptLog log = new KeptLog(Rol.class)) {
            own.receive(from, message);
            own.snapshot(from);
            Instant end = Instant.now().plusMillis(WAIT_MS);
            while (log.lines.size() < 2 && Instant.now().isBefore(end)) {
                Thread.sleep(10);
            }
            assertEquals(List.of("WARNING applying a ROL program from partner failed apply broke", "WARNING sending missions to federate partner failed snapshot broke"), log.lines);
        }
        assertNull(server.missions.get("Any"));
    }

    @Test
    void whatAPartnerMayNotSeeIsNotSentToIt() throws Exception {
        Received kept = new Received();
        server.federation.config.update(c -> FedConfig.list(c, "federates").add(Json.map("id", "kept", "name", "kept", "missions", Json.map("secret", false))));
        partner("kept", BLUE, kept);
        Received open = new Received();
        partner("open", BLUE, open);
        rol.broadcast(new Rol.Program("create", "mission", Json.map("name", "Secret"), BLUE));
        assertEquals(List.of(), kept.texts());
        assertEquals(List.of("create mission"), open.texts());
        server.federation.config.update(c -> c.put("allowDataFeedFederation", false));
        rol.broadcast(new Rol.Program("create", "data_feed", Json.map("name", "Weather"), BLUE));
        assertEquals(List.of("create mission"), open.texts(), "a feed was sent while feeds are not shared");
    }

    /** The old connection has no mission messages, and a partner that did not say who it is still gets them. */
    @Test
    void onlyPartnersThatKnowMissionMessagesGetThem() {
        Received old = new Received();
        Received unnamed = new Received();
        partner("old", "v1", policy("old", BLUE, Map.of()), old);
        partner("", BLUE, unnamed);
        Federation.Session from = partner("first", BLUE, new Received());
        rol.broadcast(new Rol.Program("create", "mission", Json.map("name", "Mine"), BLUE));
        rol.receive(from, encoded("create", "mission", Json.map("name", "Theirs"), BLUE, "first", ""));
        assertEquals(List.of("create mission", "create mission"), unnamed.texts());
        assertEquals(List.of(), old.texts());
    }

    @Test
    void aFileShareStaysWithinTheLimitsOfAPartner() throws Exception {
        fullMission();
        CotEvent share = CotEvent.create("SHARE", "b-f-t-r", 60);
        share.detail.add("fileshare").attr("sha256", HASH);
        Received out = new Received();
        Federation.Session near = partner("near", BLUE, out);
        near.policy = new Federation.Policy("near", "near", "", BLUE, BLUE, Map.of(), false, false, 3, Map.of("Blue", 1), false, false, false);
        Message far = Message.server(share);
        far.hops = 1;
        assertTrue(rol.announce(near, far));
        near.policy = policy("near", BLUE, Map.of());
        far.hops = 3;
        assertTrue(rol.announce(near, far));
        far.hops = 1;
        far.passed = List.of(new FedProto.Provenance("elsewhere", "Elsewhere"), new FedProto.Provenance("near", "Near"));
        assertTrue(rol.announce(near, far));
        assertEquals(List.of(), out.programs, "a file went further than allowed or back to where it was");
        far.passed = List.of(new FedProto.Provenance("elsewhere", "Elsewhere"));
        assertTrue(rol.announce(near, far));
        assertEquals(List.of("announce package"), out.texts());
        assertEquals(List.of("elsewhere", server.config().nodeId), out.programs.getFirst().provenance().stream().map(FedProto.Provenance::serverId).toList());
    }
}
