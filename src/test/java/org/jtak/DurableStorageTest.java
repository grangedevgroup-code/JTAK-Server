package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.store.Collection;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

/** Stored records and event streams survive damaged, odd and very large input. */
class DurableStorageTest {
    private static final String LONE_SURROGATE = "\ud800";
    private static final byte HALF_A_CHARACTER = (byte) 0xe2;
    private static final int LARGE_EVENT_CHARS = 6_000_000;
    private static final int SMALL_READ_BYTES = 512;

    @TempDir
    private Path dir;

    private interface Use {
        void on(Collection c) throws Exception;
    }

    private static void with(Path file, Use use) throws Exception {
        Collection c = new Collection(file);
        try {
            use.on(c);
        } finally {
            c.close();
        }
    }

    @Test
    void anUnpairedSurrogateDoesNotStopLaterRecordsFromBeingSaved() throws Exception {
        with(dir.resolve("a.jsonl"), c -> {
            c.put("odd", Json.map("text", "before" + LONE_SURROGATE + "after"));
            c.put("next", Json.map("text", "kept"));
        });
        with(dir.resolve("a.jsonl"), c -> {
            assertNotNull(c.get("odd"));
            assertEquals("kept", Json.str(c.get("next"), "text", ""));
        });
    }

    @Test
    void aFileCutInTheMiddleOfACharacterStillOpens() throws Exception {
        Path file = dir.resolve("cut.jsonl");
        with(file, c -> {
            c.put("first", Json.map("text", "kept"));
        });
        Files.write(file, new byte[] {'{', '"', 'k', '"', ':', '"', HALF_A_CHARACTER}, StandardOpenOption.APPEND);
        with(file, c -> {
            assertEquals("kept", Json.str(c.get("first"), "text", ""));
        });
    }

    @Test
    void xmlRefusesASurrogateWrittenAsACharacterReference() {
        assertThrows(RuntimeException.class, () -> Xml.parse("<a b=\"&#xD800;\"/>".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void jsonWritesNullInsideAnArray() {
        assertEquals("[\"a\",null]", Json.write(new Object[] {"a", null}).replace(" ", ""));
    }

    @Test
    void aSearchKeepsTheNewestMatches() throws Exception {
        try (History h = new History(dir.resolve("history"), Config::new)) {
            for (int i = 0; i < 10; i++) {
                h.record(new Message(CotEvent.create("unit-" + i, "a-f-G", 60), null, Set.of("Blue")));
            }
            Instant now = Instant.now();
            List<String> found = h.search(now.minusSeconds(60), now.plusSeconds(60), r -> true, 3)
                    .stream().map(e -> e.event().uid).toList();
            assertEquals(List.of("unit-7", "unit-8", "unit-9"), found);
        }
    }

    @Test
    void oldPositionsLeaveTheLatestList() throws Exception {
        Path folder = dir.resolve("history");
        try (History h = new History(folder, Config::new)) {
            h.record(new Message(CotEvent.create("old", "a-f-G", 1), null, Set.of("Blue")));
            h.record(new Message(CotEvent.create("new", "a-f-G", 60), null, Set.of("Blue")));
        }
        Instant longAgo = Instant.now().minus(Duration.ofDays(400));
        with(latestFile(folder), latest -> {
            latest.update("old", r -> {
                r.put("received", longAgo.toString());
                r.put("xml", Json.str(r, "xml", "").replaceAll("stale=\"[^\"]*\"", "stale=\"" + longAgo + "\""));
                return r;
            });
        });
        try (History h = new History(folder, Config::new)) {
            h.prune();
            assertNull(h.latest("old"));
            assertNotNull(h.latest("new"));
        }
    }

    @Test
    void storedEventsThatCannotBeReadAreSkippedAndDropped() throws Exception {
        Path folder = dir.resolve("history");
        try (History h = new History(folder, Config::new)) {
            h.record(new Message(CotEvent.create("bad", "a-f-G", 60), null, Set.of("Blue")));
            h.record(new Message(CotEvent.create("good", "a-f-G", 60), null, Set.of("Blue")));
        }
        with(latestFile(folder), latest -> latest.update("bad", r -> {
            r.put("xml", "<event uid='bad'/>");
            return r;
        }));
        try (History h = new History(folder, Config::new)) {
            assertNull(h.latest("bad"));
            assertEquals(1, h.latestAll().size());
            h.prune();
            assertFalse(h.forget("bad"), "an event that cannot be read was kept");
            assertTrue(h.forget("good"));
        }
    }

    @Test
    void itemsForEveryoneAreStoredForEveryoneAndCanBeDeleted() throws Exception {
        try (History h = new History(dir.resolve("history"), Config::new)) {
            for (String uid : List.of("all", "blue")) {
                Message m = new Message(CotEvent.create(uid, "a-f-G", 60), null, Set.of("Blue"));
                m.everyone = uid.equals("all");
                h.record(m);
            }
            assertEquals(List.of(Set.of(), Set.of("Blue")), List.of(h.latest("all").groups(), h.latest("blue").groups()));
            for (String uid : List.of("all", "blue", "none")) {
                CotEvent delete = CotEvent.create("delete-" + uid, "t-x-d-d", 60);
                delete.detail.add("link").attr("uid", uid);
                h.record(new Message(delete, null, Set.of("Red")));
            }
            assertNull(h.latest("all"));
            assertNotNull(h.latest("blue"), "another group deleted an item it cannot see");
        }
    }

    @Test
    void removingOldChatKeepsTheOtherEventsOfThatDay() throws Exception {
        Path folder = dir.resolve("history");
        try (History h = new History(folder, Config::new)) {
            h.record(new Message(CotEvent.create("chat", "b-t-f", 60), null, Set.of("Blue")));
            h.record(new Message(CotEvent.create("unit", "a-f-G", 60), null, Set.of("Blue")));
        }
        Path today = dailyLog(folder);
        Path old = today.resolveSibling(today.getFileName().toString()
                .replace(LocalDate.now(ZoneOffset.UTC).toString(), LocalDate.now(ZoneOffset.UTC).minusDays(3).toString()));
        Files.move(today, old);
        try (History h = new History(folder, Config::new)) {
            assertEquals(1, h.purgeChat(1));
            List<String> left = Files.readAllLines(old);
            assertEquals(1, left.size());
            assertTrue(left.getFirst().contains("a-f-G"), left.getFirst());
        }
    }

    private static Path dailyLog(Path folder) throws Exception {
        String day = LocalDate.now(ZoneOffset.UTC).toString();
        try (var files = Files.walk(folder)) {
            return files.filter(p -> p.getFileName().toString().contains(day)).findFirst().orElseThrow();
        }
    }

    @Test
    void replacingAnUploadKeepsTheContentAMissionLists() throws Exception {
        org.jtak.store.Files files = new org.jtak.store.Files(dir.resolve("files"));
        try {
            String first = upload(files, "first");
            files.stillListed = first::equals;
            String second = upload(files, "second");
            upload(files, "third");
            assertTrue(files.exists(first));
            assertNotNull(files.get(first));
            assertTrue(!files.exists(second), "content nothing lists is still removed");
        } finally {
            files.close();
        }
    }

    private static String upload(org.jtak.store.Files files, String text) throws Exception {
        String hash = files.put(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), Long.MAX_VALUE).hash();
        files.record(Json.map("uid", "report", "hash", hash));
        return hash;
    }

    private static Path latestFile(Path folder) throws Exception {
        try (var files = Files.walk(folder)) {
            return files.filter(p -> p.getFileName().toString().startsWith("latest")).findFirst().orElseThrow();
        }
    }

    @Test
    void aLargeEventInSmallPiecesIsReadQuickly() {
        String event = "<event uid=\"big\"><detail><remarks>" + "x".repeat(LARGE_EVENT_CHARS) + "</remarks></detail></event>";
        InputStream slow = new ByteArrayInputStream((event + "<event uid=\"after\"/>").getBytes(StandardCharsets.UTF_8)) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, SMALL_READ_BYTES));
            }
        };
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            StreamReader r = new StreamReader(slow, 2 * LARGE_EVENT_CHARS);
            assertEquals(event.length(), r.next().data().length);
            assertTrue(new String(r.next().data(), StandardCharsets.UTF_8).contains("after"));
        });
    }

    @Test
    void anEventCutAnywhereIsReadWhole() throws Exception {
        String event = "<event uid=\"a>b\" how='/>'><detail/></event>";
        for (int cut = 1; cut < event.length(); cut++) {
            InputStream parts = new java.io.SequenceInputStream(
                    new ByteArrayInputStream(event.substring(0, cut).getBytes(StandardCharsets.UTF_8)),
                    new ByteArrayInputStream((event.substring(cut) + event).getBytes(StandardCharsets.UTF_8)));
            StreamReader r = new StreamReader(parts, LARGE_EVENT_CHARS);
            assertEquals(event, new String(r.next().data(), StandardCharsets.UTF_8), "cut at " + cut);
            assertEquals(event, new String(r.next().data(), StandardCharsets.UTF_8), "after a cut at " + cut);
        }
    }
}
