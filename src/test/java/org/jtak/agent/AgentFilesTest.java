package org.jtak.agent;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jtak.util.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The files the server and its control service exchange. */
class AgentFilesTest {
    private static final long UPLOAD_LIMIT = 10;
    private static final String FIRST_ID = "00000000-0000-0000-0000-00000000000";
    @TempDir
    Path dir;
    private AgentFiles files;

    @BeforeEach
    void start() throws IOException {
        files = new AgentFiles(dir);
        files.prepare(false);
    }

    private static List<String> names(Path folder) throws IOException {
        try (Stream<Path> listing = Files.list(folder)) {
            return listing.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void anAnswerThatCannotBeUsedCountsAsNone() throws Exception {
        assertNull(files.readResult("../config"), "a name outside the folder was read");
        assertNull(files.agentStatus());
        for (String alive : List.of("not a time", "2020-01-01T00:00:00Z")) {
            files.writeResult("agent", Json.map("alive", alive));
            assertNull(files.agentStatus(), alive);
        }
        files.writeResult("agent", Json.map("alive", Instant.now().toString()));
        assertNotNull(files.agentStatus());
        Files.writeString(files.results().resolve("agent.json"), "[broken");
        assertNull(files.agentStatus());
    }

    @Test
    void onlyTheNewestAnswersAreKept() throws Exception {
        files.writeResult("agent", Json.map());
        for (int i = 0; i < 4; i++) {
            files.writeResult(FIRST_ID + i, Json.map());
            Files.setLastModifiedTime(files.results().resolve(FIRST_ID + i + ".json"), java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(60 - i)));
        }
        files.trimResults(4);
        assertEquals(5, names(files.results()).size());
        files.trimResults(1);
        assertEquals(List.of(FIRST_ID + "3.json", "agent.json"), names(files.results()));
    }

    @Test
    void anUploadIsNamedByItsContentAndLimited() throws Exception {
        byte[] program = "program".getBytes(StandardCharsets.UTF_8);
        String name = files.stage(new ByteArrayInputStream(program), UPLOAD_LIMIT);
        assertEquals(name, files.stage(new ByteArrayInputStream(program), UPLOAD_LIMIT));
        IOException refused = assertThrows(IOException.class, () -> files.stage(new ByteArrayInputStream(new byte[(int) UPLOAD_LIMIT + 1]), UPLOAD_LIMIT));
        assertEquals("the file is larger than the limit", refused.getMessage());
        assertEquals(List.of(name), names(files.staged()));
    }

    @Test
    void anAnswerThatCannotBeWrittenLeavesNothingBehind() throws Exception {
        Files.createDirectories(files.results().resolve("agent.json/in-the-way"));
        assertThrows(IOException.class, () -> files.writeResult("agent", Json.map()));
        assertEquals(List.of("agent.json"), names(files.results()));
    }

    @Test
    void aFolderThatIsALinkIsRefused() throws Exception {
        Path other = Files.createDirectories(dir.resolve("other"));
        Files.delete(files.staged());
        try {
            Files.createSymbolicLink(files.staged(), other);
        } catch (IOException | UnsupportedOperationException e) {
            org.junit.jupiter.api.Assumptions.abort("this account may not create links");
        }
        IOException refused = assertThrows(IOException.class, () -> files.prepare(true));
        assertEquals(files.staged() + " must not be a link", refused.getMessage());
    }

    @Test
    void theSameUploadTwiceIsKeptOnce() throws Exception {
        byte[] jar = {1, 2, 3};
        String first = files.stage(new ByteArrayInputStream(jar), UPLOAD_LIMIT);
        assertEquals(first, files.stage(new ByteArrayInputStream(jar), UPLOAD_LIMIT));
        assertEquals(List.of(first), names(files.staged()));
    }

    @Test
    void aFolderWithoutPosixPermissionsIsLeftAsItIs() throws Exception {
        try (java.nio.file.FileSystem zip = java.nio.file.FileSystems.newFileSystem(dir.resolve("plain.zip"), Map.of("create", "true"))) {
            Path file = Files.writeString(zip.getPath("/file"), "text");
            AgentFiles.perms(file, "rw-------", null);
            assertEquals("text", Files.readString(file));
        }
    }
}
