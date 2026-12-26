package org.jtak.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Stored files, how they are found and when they go. */
class FilesTest {
    private static final Instant CUTOFF = Instant.parse("2026-12-01T00:00:00Z");
    @TempDir
    Path dir;
    private Files files;

    @BeforeEach
    void open() throws IOException {
        files = new Files(dir);
    }

    @AfterEach
    void close() throws IOException {
        files.close();
    }

    /** A server that is killed during an upload leaves the part it had received. */
    @Test
    void halfAnUploadIsGoneAfterTheNextStart() throws IOException {
        String hash = add("whole", "2026-12-24T00:00:00Z");
        Path half = files.newUpload();
        java.nio.file.Files.writeString(half, "half");
        files.close();
        files = new Files(dir);
        assertFalse(java.nio.file.Files.exists(half));
        assertTrue(files.exists(hash));
    }

    private String add(String uid, String submitted, Object... more) throws IOException {
        String hash = files.put(uid.getBytes(StandardCharsets.UTF_8)).hash();
        java.util.Map<String, Object> rec = Json.map("uid", uid, "hash", hash, "name", uid);
        rec.putAll(Json.map(more));
        files.record(rec);
        rec.put("submitted", submitted);
        files.update(uid, rec);
        return hash;
    }

    @Test
    void aFileIsFoundByItsIdOrContent() throws IOException {
        String hash = add("plan", "2026-12-24T00:00:00Z");
        assertEquals("plan", files.get(hash.toUpperCase(java.util.Locale.ROOT)).get("uid"));
        assertEquals(hash, files.get("plan").get("hash"));
        for (String none : new String[] {null, "", "unknown"}) {
            assertNull(files.get(none));
            assertFalse(files.exists(none));
        }
        assertTrue(files.exists(hash));
        assertFalse(files.delete("unknown"));
        assertTrue(files.delete("plan"));
        assertFalse(files.exists(hash));
    }

    @Test
    void replacedContentLeavesTheDiskUnlessAnotherFileHasIt() throws IOException {
        for (boolean isShared : new boolean[] {false, true}) {
            String before = files.put("first".getBytes(StandardCharsets.UTF_8)).hash();
            files.record(Json.map("uid", "plan", "hash", before));
            if (isShared) {
                files.record(Json.map("uid", "copy", "hash", before));
            }
            String after = files.put("second".getBytes(StandardCharsets.UTF_8)).hash();
            files.record(Json.map("uid", "plan", "hash", after));
            assertEquals(isShared, java.nio.file.Files.exists(files.blob(before)));
            assertTrue(java.nio.file.Files.exists(files.blob(after)));
        }
    }

    @Test
    void contentThatIsStillBeingRecordedStays() throws IOException {
        String hash = add("same", "2026-12-24T00:00:00Z");
        assertEquals(hash, files.put("same".getBytes(StandardCharsets.UTF_8)).hash());
        files.delete("same");
        files.record(Json.map("uid", "new", "hash", hash));
        assertTrue(java.nio.file.Files.exists(files.blob(hash)), "an upload lost its content to a cleanup");
        files.delete("new");
        assertFalse(java.nio.file.Files.exists(files.blob(hash)));
    }

    @Test
    void onlyOldFilesWithAReadableTimeGo() throws IOException {
        add("old", "2026-11-30T00:00:00Z");
        add("new", "2026-12-02T00:00:00Z");
        add("no-time", "");
        add("odd-time", "last week");
        add("old-package", "2026-11-30T00:00:00Z", "package", true);
        add("tagged-package", "2026-11-30T00:00:00Z", "keywords", List.of("missionpackage"));
        add("kept", "2026-11-30T00:00:00Z", "keywords", List.of("Keep"));
        assertEquals(1, files.expireOlderThan(CUTOFF, null, List.of("keep"), hash -> false));
        assertNull(files.get("old"));
        assertEquals(2, files.expireOlderThan(null, CUTOFF, List.of(), hash -> false));
        assertEquals(List.of("new", "no-time", "odd-time", "kept"), files.all().stream().map(m -> m.get("uid")).toList());
        assertEquals(0, files.expireOlderThan(CUTOFF, CUTOFF, List.of(), hash -> true));
    }
}
