package org.jtak;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jtak.media.FakeCamera;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.jtak.LiveServer.event;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the server does while its disk has no room left, on a small disk of its own that the test fills up. */
class FullDiskTest {
    private static final Path BALLAST = ChildJava.SMALL_DISK.resolve("ballast");
    private static final int WAIT_MILLIS = 10_000;
    private static final String FULL = "free some disk space";
    // More groups than fit in the room a small file still has.
    private static final List<String> MANY_GROUPS = IntStream.range(0, 1000).mapToObj(i -> "Group-" + i).toList();

    @TempDir
    Path dir;

    private interface Check {
        void run(LiveServer live) throws Exception;
    }

    private static void fill() throws IOException {
        try (OutputStream out = Files.newOutputStream(BALLAST, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            while (true) {
                out.write(new byte[4096]);
            }
        } catch (IOException e) {
            assertTrue(ChildJava.SMALL_DISK.toFile().getUsableSpace() < 4096, "the disk is not full: " + e);
        }
    }

    private static void empty() throws IOException {
        Files.delete(BALLAST);
    }

    // Runs a check against a server on the small disk and ends the program with its result.
    private static void check(Check check) {
        int result = 1;
        try (LiveServer live = new LiveServer(config -> { })) {
            check.run(live);
            result = 0;
        } catch (Exception | AssertionError e) {
            Logger.getLogger(FullDiskTest.class.getName()).log(Level.SEVERE, "the check failed", e);
        } finally {
            System.exit(result);
        }
    }

    private void run(Class<?> check) throws Exception {
        new ChildJava(dir.resolve("tools")).sandboxed().run(check, Map.of("JAVA_TOOL_OPTIONS", "-Djava.io.tmpdir=" + ChildJava.SMALL_DISK));
    }

    /** Devices, pages and changes on a server whose disk fills up and is freed again. */
    static final class Running {
        public static void main(String[] args) {
            check(live -> {
                try (ServerTest.TakClient sender = live.device(BLUE, "SENDER", "Sender"); ServerTest.TakClient other = live.device(BLUE, "OTHER", "Other")) {
                    Path settings = live.dir.resolve("config.json");
                    String before = Files.readString(settings);
                    fill();
                    for (int i = 0; i < 100; i++) {
                        sender.send(event("MARK-" + i, "a-h-G", 47, -122));
                        int number = i;
                        assertNotNull(other.next(e -> e.uid.equals("MARK-" + number), WAIT_MILLIS), "event " + i + " did not reach the other device");
                    }
                    live.expect(200, ADMIN, "POST", "/api/login", json("username", ADMIN, "password", PASSWORD));
                    live.expect(507, ADMIN, "POST", "/Marti/sync/upload?name=big.txt", "x".repeat(20_000), FULL);
                    try (Stream<Path> files = Files.walk(live.dir.resolve("files"))) {
                        assertEquals(List.of(), files.filter(p -> p.toString().endsWith(".tmp")).toList(), "a failed upload left its file");
                    }
                    live.expect(507, ADMIN, "PUT", "/api/config", json("name", "Other name"), FULL);
                    live.get(ADMIN, "/api/config", "!Other name");
                    assertEquals(before, Files.readString(settings));
                    live.expect(507, ADMIN, "POST", "/api/users", json("name", "late", "password", PASSWORD, "groups", MANY_GROUPS), FULL);
                    empty();
                    live.addUser("next", false, "Blue");
                    live.expect(200, ADMIN, "PUT", "/api/config", json("name", "Other name"));
                }
                live.close();
                try (Server again = new Server(live.dir, "test")) {
                    assertEquals("Other name", again.config().name);
                    assertTrue(again.directory.user("late") != null && again.directory.user("next") != null, "a change made while the disk was full is gone");
                    assertNotNull(again.history.latest("MARK-99"), "the last event is gone");
                }
            });
        }
    }

    /** A server that is started while its disk is full. */
    static final class Starting {
        public static void main(String[] args) {
            check(live -> {
                live.server.directory.putUser("before", PASSWORD, false, MANY_GROUPS, MANY_GROUPS);
                fill();
                live.close();
                try (Server again = new Server(live.dir, "test")) {
                    again.start();
                    assertNotNull(again.directory.authenticate(BLUE, PASSWORD), "nobody can sign in");
                    assertNotNull(again.directory.user("before"));
                    empty();
                    again.directory.putUser("after", PASSWORD, false, List.of(), List.of());
                }
                try (Server last = new Server(live.dir, "test")) {
                    assertEquals(MANY_GROUPS, List.copyOf(last.directory.user("before").inGroups()));
                    assertNotNull(last.directory.user("after"));
                }
            });
        }
    }

    /** The logs of events and of security, whose last line a full disk cuts off. */
    static final class Logs {
        private static List<String> readable(Path folder) throws IOException {
            try (Stream<Path> files = Files.list(folder)) {
                return files.flatMap(LiveLines::of).filter(line -> {
                    try {
                        return !Json.parseObject(line).isEmpty();
                    } catch (Json.ParseException e) {
                        return false;
                    }
                }).toList();
            }
        }

        public static void main(String[] args) {
            check(live -> {
                fill();
                String text = "a".repeat(5000);
                live.server.audit.record("test.cut", Json.map("text", text));
                live.server.audit.record("test.cut", Json.map("text", text));
                empty();
                live.server.audit.record("test.after", Json.map("text", "readable"));
                Path folder = live.server.audit.dir();
                assertTrue(readable(folder).stream().anyMatch(line -> line.contains("test.after")), "the event after a cut one is not readable");
                assertTrue(readable(folder).stream().noneMatch(line -> line.contains("test.cut")), "the disk was not full");
            });
        }
    }

    private static final class LiveLines {
        static Stream<String> of(Path file) {
            try {
                return Files.readAllLines(file).stream();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    /** A stream that is recorded until the disk is full. */
    static final class Recording {
        private static int find(byte[] file, String box) {
            return new String(file, StandardCharsets.ISO_8859_1).indexOf(box) - Integer.BYTES;
        }

        public static void main(String[] args) {
            check(live -> {
                var video = live.server.liveVideo;
                FakeCamera camera = new FakeCamera(video.registry, "roof");
                assertTrue(video.startRecording(camera.stream));
                Interruptible.pauseUntil(Duration.ofMillis(WAIT_MILLIS), () -> camera.stream.readers() == 1);
                Instant end = Instant.now().plusMillis(3L * WAIT_MILLIS);
                int sent = 0;
                while (video.isRecording("roof") && Instant.now().isBefore(end)) {
                    camera.bigFrame(sent++ % 10 == 0 ? FakeCamera.KEY_FRAME : FakeCamera.OTHER_FRAME);
                    Interruptible.pause(20);
                }
                Map<String, Object> saved = video.recordings().getFirst();
                byte[] file = Files.readAllBytes(live.dir.resolve("recordings/roof").resolve(Json.str(saved, "file", "")));
                assertEquals((long) file.length, Json.num(saved, "size", 0));
                assertTrue(file.length > 1 << 20, "only " + file.length + " bytes were saved");
                int media = find(file, "mdat");
                long mediaBytes = ByteBuffer.wrap(file, media + 8, Long.BYTES).getLong();
                int index = find(file, "moov");
                assertEquals(index, media + mediaBytes, "the video does not end where the index starts");
                assertEquals(file.length - index, ByteBuffer.wrap(file, index, Integer.BYTES).getInt(), "the index does not end with the file");
                try (Stream<Path> left = Files.list(live.dir.resolve("recordings/roof"))) {
                    assertEquals(2, left.count(), "a working file was left");
                }
                assertNull(live.server.directory.user("nobody"));
            });
        }
    }

    @Test
    void devicesStayConnectedAndChangesAreSavedLater() throws Exception {
        run(Running.class);
    }

    @Test
    void theServerStartsAndSignsUsersIn() throws Exception {
        run(Starting.class);
    }

    @Test
    void anEntryAfterACutOneIsReadable() throws Exception {
        run(Logs.class);
    }

    @Test
    void aRecordingIsKeptUpToTheMomentTheDiskWasFull() throws Exception {
        run(Recording.class);
    }
}
