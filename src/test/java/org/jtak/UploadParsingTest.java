package org.jtak;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.api.Packages;
import org.jtak.http.Multipart;
import org.jtak.store.Files;
import org.jtak.util.Cron;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipInputStream;

/** Uploads, packages and schedules written in every form their formats allow. */
class UploadParsingTest {
    @TempDir
    private Path dir;

    private static Multipart form(String body) {
        return new Multipart(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), "line");
    }

    @Test
    void fileNamesKeepAccentsAndSemicolons() throws IOException {
        Multipart m = form("--line\r\nContent-Disposition: form-data; name=\"f\"; filename=\"Zürich; north.kml\"\r\n\r\nmap\r\n--line--\r\n");
        Multipart.Part p = m.next();
        assertEquals("Zürich; north.kml", p.filename);
        assertEquals("map", new String(p.readAllBytes(), StandardCharsets.UTF_8));
        assertNull(m.next());
    }

    @Test
    void aCutOffUploadIsAFormatError() throws IOException {
        Multipart.Part p = form("--line\r\nContent-Disposition: form-data; name=\"f\"; filename=\"a\"\r\n\r\nmap").next();
        assertThrows(Multipart.FormatException.class, p::readAllBytes);
    }

    @Test
    void textBeforeTheFirstBoundaryIsSkipped() throws IOException {
        Multipart m = form("a note for old readers\r\n--line\r\nContent-Disposition: form-data; name=\"f\"\r\n\r\nmap\r\n--line--\r\n");
        assertArrayEquals("map".getBytes(StandardCharsets.UTF_8), m.next().readAllBytes());
        assertNull(m.next());
    }

    @Test
    void aPackageMayHoldTwoFilesWithOneName() throws IOException {
        byte[] data = {1};
        byte[] zip = Packages.zip(List.of(new Packages.Entry("a/map.xml", data), new Packages.Entry("a/map.xml", data)));
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            assertEquals("a/map.xml", z.getNextEntry().getName());
            assertEquals("a/map-2.xml", z.getNextEntry().getName());
        }
    }

    @Test
    void aScheduleMayRunFromFridayToSunday() {
        assertDoesNotThrow(() -> Cron.validate("0 0 3 ? * FRI-SUN"));
    }

    @Test
    void cleaningUpKeepsAnUploadThatIsNotRecordedYet() throws IOException {
        Files files = new Files(dir);
        try {
            byte[] content = "shared".getBytes(StandardCharsets.UTF_8);
            files.record(Json.map("uid", "old", "hash", files.put(content).hash(), "name", "old"));
            String hash = files.put(content).hash();
            files.delete("old");
            assertTrue(files.exists(hash), "the new upload lost its content");
        } finally {
            files.close();
        }
    }

    @Test
    void aFormWithoutPartsIsEmpty() throws IOException {
        Multipart m = form("--line--\r\n");
        assertNull(m.next());
        assertNull(m.next(), "the end was not remembered");
    }

    @Test
    void boundaryLinesAreReadStrictly() throws IOException {
        assertEquals("f", form("--line \t\r\nContent-Disposition: form-data; name=f\r\n\r\n\r\n--line--").next().name);
        for (String end : List.of("-x\r\n", "\rx", "x\n", "")) {
            assertThrows(Multipart.FormatException.class, () -> form("--line" + end).next(), end);
        }
    }

    @Test
    void quotedValuesAreReadAsBrowsersWriteThem() throws IOException {
        assertEquals("a\"b;c.txt", form("--line\r\nContent-Disposition: \"form; data\"; name=f; filename=\"a\\\"b;c.txt\"\r\n\r\n\r\n--line--").next().filename);
        java.util.Map<String, String> boundaries = java.util.Map.of("a", "a", "\"a;b\"", "a;b", "\"", "\"", "\"a", "\"a", "a\"", "a\"");
        boundaries.forEach((written, meant) -> assertEquals(meant, Multipart.boundary("multipart/form-data; boundary=" + written), written));
    }
}
