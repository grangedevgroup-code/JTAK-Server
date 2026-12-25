package org.jtak;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Command line requests handed to the running server through files in its data folder. */
class AdminRequestsTest {
    private static final int DROP_WAIT_MS = 5000;
    private static final Duration LONG_AGO = Duration.ofHours(1);
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static Path request(String name, String text) throws Exception {
        Path unfinished = AdminRequests.requests(live.dir).resolve(name + ".part");
        Files.writeString(unfinished, text);
        return Files.move(unfinished, AdminRequests.requests(live.dir).resolve(name + ".json"));
    }

    private static String userList() throws Exception {
        return AdminRequests.send(live.dir, "user", List.of("user", "list"), Map.of(), List.of()).orElseThrow().out();
    }

    private static List<String> answers() throws Exception {
        try (Stream<Path> all = Files.list(AdminRequests.results(live.dir))) {
            return all.map(p -> p.getFileName().toString()).toList();
        }
    }

    @Test
    void requestsThatMakeNoSenseAreDroppedAndTheNextOneIsAnswered() throws Exception {
        List<Path> bad = List.of(request("text", "not a request"), request("no-id", "{}"),
            request("outside", "{\"id\":\"../../../config\",\"command\":\"user\"}"),
            Files.createDirectory(AdminRequests.requests(live.dir).resolve("folder.json")));
        assertTrue(userList().contains(LiveServer.ADMIN), "the server stopped answering");
        assertEquals("[]", ServerTest.waitFor(() -> bad.stream().filter(Files::exists).toList().toString(), "[]", DROP_WAIT_MS), "bad requests were left behind");
        assertEquals(List.of(), answers());
    }

    @Test
    void answersNobodyCollectedAreRemoved() throws Exception {
        Path results = AdminRequests.results(live.dir);
        Path old = Files.writeString(results.resolve(UUID.randomUUID() + ".json"), "{}");
        Path fresh = Files.writeString(results.resolve(UUID.randomUUID() + ".json"), "{}");
        Files.setLastModifiedTime(old, FileTime.from(Instant.now().minus(LONG_AGO)));
        AdminRequests.serve(live.server);
        assertEquals(List.of(false, true), List.of(Files.exists(old), Files.exists(fresh)));
        Files.delete(fresh);
    }

    @Test
    void aFolderThatIsGoneIsNotAProblem() throws Exception {
        Path requests = AdminRequests.requests(live.dir);
        Path aside = requests.resolveSibling("aside");
        Files.move(requests, aside);
        AdminRequests.serve(live.server);
        assertFalse(Files.exists(requests));
        Files.move(aside, requests);
        assertTrue(userList().contains(LiveServer.ADMIN));
    }
}
