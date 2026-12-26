package org.jtak.store;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.jtak.ChildJava;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Data files that hold more than a small computer has memory for. */
class CollectionTest {
    private static final int MEGABYTE = 1 << 20;
    private static final int VERSIONS = 100;
    private static final Map<String, String> SMALL_COMPUTER = Map.of("JAVA_TOOL_OPTIONS", "-Xmx64m");
    @TempDir
    private Path dir;

    private static Map<String, Object> large(int version) {
        return Json.map("version", version, "text", "x".repeat(MEGABYTE));
    }

    private static List<Object> versions(Collection from) {
        return from.values().stream().map(record -> record.get("version")).toList();
    }

    /** A record that changed often leaves a file that is much larger than what the server keeps of it. */
    @Test
    void aFileLargerThanTheMemoryIsRead() throws Exception {
        Path file = dir.resolve("large.jsonl");
        try (BufferedWriter out = Files.newBufferedWriter(file)) {
            for (int version = 1; version <= VERSIONS; version++) {
                out.write(Json.write(Json.map("k", "one", "v", large(version))) + "\n");
            }
        }
        String printed = new ChildJava(dir.resolve("tools")).run(CollectionTest.class, SMALL_COMPUTER, file.toString());
        assertTrue(printed.contains("the newest version is " + VERSIONS), printed);
        assertTrue(Files.size(file) < 2 * MEGABYTE, "the old versions stayed in the file");
    }

    /** The file was written on a computer with more memory, or before there was a limit. */
    @Test
    void aFileThatHoldsTooMuchIsCutToTheNewestRecords() throws Exception {
        Path file = dir.resolve("limited.jsonl");
        Collection all = new Collection(file);
        IntStream.range(0, VERSIONS).forEach(version -> all.put("record " + version, large(version)));
        all.close();
        Collection some = new Collection(file, new Collection.Limit(10L * MEGABYTE, record -> false));
        assertTrue(some.size() > 5 && some.size() < 10, "it holds " + some.size() + " records of a megabyte");
        assertTrue(some.has("record " + (VERSIONS - 1)));
        assertTrue(Files.size(file) < 10L * MEGABYTE);
        some.close();
    }

    @Test
    void whatWasDroppedIsAlsoGoneFromTheFile() throws Exception {
        Path file = dir.resolve("dropped.jsonl");
        Collection some = new Collection(file, new Collection.Limit(10L * MEGABYTE, record -> false));
        IntStream.range(0, VERSIONS).forEach(version -> some.put("record " + version, large(version)));
        List<String> left = some.keys();
        some.close();
        Collection all = new Collection(file);
        assertEquals(left, all.keys());
        all.close();
    }

    /** Opens a data file in a program of its own. */
    public static void main(String[] args) throws IOException {
        Collection opened = new Collection(Path.of(args[0]));
        System.out.println("the newest version is " + opened.get("one").get("version"));
        opened.close();
    }

    @Test
    void aFileFullOfOldVersionsIsCleanedUpWhileTheServerRuns() throws Exception {
        Path file = dir.resolve("changing.jsonl");
        Collection changing = new Collection(file);
        for (int version = 1; version <= VERSIONS; version++) {
            changing.put("one", large(version));
        }
        assertTrue(Files.size(file) < VERSIONS * MEGABYTE / 4L * 3, "the file holds " + Files.size(file) + " bytes for one record");
        assertEquals("[" + VERSIONS + "]", versions(changing).toString());
        changing.close();
        Collection again = new Collection(file);
        assertEquals(1, again.size());
        again.close();
    }

    @Test
    void theOrderOfChangesOutlivesARestart() throws Exception {
        Path file = dir.resolve("order.jsonl");
        Collection first = new Collection(file);
        IntStream.rangeClosed(1, 3).forEach(version -> first.put("record " + version, Json.map("version", version)));
        first.put("record 1", Json.map("version", 4));
        assertEquals("[2, 3, 4]", versions(first).toString());
        first.close();
        Collection second = new Collection(file);
        assertEquals("[2, 3, 4]", versions(second).toString());
        second.close();
    }
}
