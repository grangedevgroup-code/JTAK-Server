package org.jtak.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The monthly files of the audit log. */
class AuditFilesTest {
    private static Map<String, Object> only(Path file) throws Exception {
        List<String> lines = Files.readAllLines(file);
        assertEquals(1, lines.size(), file + " holds " + lines);
        return Json.parseObject(lines.getFirst());
    }

    @Test
    void eachMonthHasItsOwnFile(@TempDir Path dir) throws Exception {
        Audit audit = new Audit(dir);
        try {
            Audit.clearContext();
            audit.clock = () -> Instant.parse("2027-01-31T23:59:59Z");
            audit.record("last", Map.of("user", "bea"));
            audit.clock = () -> Instant.parse("2027-02-01T00:00:00Z");
            Audit.actor("ann");
            audit.record("first", Map.of());
        } finally {
            Audit.clearContext();
            audit.close();
        }
        assertEquals(Json.map("time", "2027-01-31T23:59:59Z", "event", "last", "actor", "server", "from", "", "user", "bea"), only(dir.resolve("audit-2027-01.jsonl")));
        assertEquals(Json.map("time", "2027-02-01T00:00:00Z", "event", "first", "actor", "ann", "from", ""), only(dir.resolve("audit-2027-02.jsonl")));
    }
}
