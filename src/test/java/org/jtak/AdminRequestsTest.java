package org.jtak;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.jtak.store.DataFolderLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        return AdminRequests.send(live.dir, "user", List.of("user", "list"), Map.of(), List.of(), AdminRequests.ANSWER_TIMEOUT).orElseThrow().out();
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
    void aFolderThatCannotBeReadIsNotAProblem() throws Exception {
        Path requests = AdminRequests.requests(live.dir);
        assertTrue(requests.toFile().setReadable(false) || Files.isReadable(requests));
        try {
            AdminRequests.serve(live.server);
        } finally {
            assertTrue(requests.toFile().setReadable(true));
        }
        assertTrue(userList().contains(LiveServer.ADMIN));
    }

    /** The command that asked may give up between the look into the folder and the answer. */
    @Test
    void aRequestThatWasTakenBackIsNotRun() throws Exception {
        AdminRequests.answer(live.server, AdminRequests.requests(live.dir).resolve("gone.json"));
        assertEquals(List.of(), answers());
    }

    @Test
    void anAnswerThatCannotBeWrittenDoesNotStopTheNextOne() throws Exception {
        Path results = AdminRequests.results(live.dir);
        Path aside = results.resolveSibling("results-aside");
        Files.move(results, aside);
        Files.writeString(results, "not a folder");
        Path lost = request("lost", "{\"id\":\"" + UUID.randomUUID() + "\",\"command\":\"user\",\"rest\":[\"user\",\"list\"]}");
        assertEquals("false", ServerTest.waitFor(() -> String.valueOf(Files.exists(lost)), "false", DROP_WAIT_MS));
        AdminRequests.serve(live.server);
        Files.delete(results);
        Files.move(aside, results);
        assertTrue(userList().contains(LiveServer.ADMIN));
    }

    private static AdminCommands.Result initialize(Path data, int attempts) throws Exception {
        return Main.adminResult(data, "init", List.of("init"), Map.of(), List.of(), attempts);
    }

    /** A server that lets go of its folder as soon as a command asks it for something. */
    private static Thread stoppingServer(Path data) throws Exception {
        DataFolderLock held = DataFolderLock.acquire(data);
        return Thread.ofVirtual().start(() -> {
            Path requests = AdminRequests.requests(data);
            org.jtak.util.Interruptible.finished(() -> org.jtak.util.Interruptible.pauseUntil(Duration.ofSeconds(20), () -> requests.toFile().list() != null && requests.toFile().list().length > 0));
            org.jtak.util.Closing.orWarn(held, "the lock was kept");
        });
    }

    @Test
    void aCommandRunsItselfWhenTheServerStopsMeanwhile(@TempDir Path data) throws Exception {
        Thread first = stoppingServer(data);
        assertThrows(DataFolderLock.InUseException.class, () -> initialize(data, 1));
        first.join();
        Thread second = stoppingServer(data);
        assertTrue(initialize(data, 2).out().contains("CA fingerprint: "));
        second.join();
    }

    @Test
    void aServerThatNeverAnswersIsReported(@TempDir Path data) throws Exception {
        DataFolderLock held = DataFolderLock.acquire(data);
        try {
            String reason = assertThrows(IOException.class, () -> AdminRequests.send(data, "init", List.of("init"), Map.of(), List.of(), Duration.ofSeconds(1))).getMessage();
            assertTrue(reason.contains("did not answer within 1 seconds; check that it is running"), reason);
        } finally {
            held.close();
        }
        held.close();
        try (Stream<Path> left = Files.list(AdminRequests.requests(data))) {
            assertEquals(List.of(), left.toList(), "the request stayed for a later server");
        }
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

    /** The server that stops may have taken the request already, so the command must not run a second time. */
    @Test
    void aRequestSomeoneTookIsNotRunAgain(@TempDir Path data) throws Exception {
        DataFolderLock held = DataFolderLock.acquire(data);
        Thread taker = Thread.ofVirtual().start(() -> {
            boolean isTaken = false;
            while (!isTaken) {
                try (Stream<Path> all = Files.list(AdminRequests.requests(data))) {
                    Path asked = all.filter(p -> p.toString().endsWith(".json")).findFirst().orElse(null);
                    isTaken = asked != null && Files.deleteIfExists(asked);
                } catch (IOException e) {
                    Thread.onSpinWait();
                }
            }
            org.jtak.util.Closing.orWarn(held, "the lock was kept");
        });
        String reason = assertThrows(IOException.class, () -> AdminRequests.send(data, "init", List.of("init"), Map.of(), List.of(), Duration.ofSeconds(2))).getMessage();
        taker.join();
        assertTrue(DataFolderLock.isFree(data));
        assertTrue(reason.contains("did not answer within 2 seconds"), reason);
    }
}
