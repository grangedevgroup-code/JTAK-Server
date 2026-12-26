package org.jtak;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.store.Collection;
import org.jtak.store.DataFolderLock;
import org.jtak.store.History;
import org.jtak.util.MemoryBudget;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
            List<String> found = h.search(now.minusSeconds(60), now.plusSeconds(60), r -> true, 3, MemoryBudget.UNLIMITED)
                    .stream().map(e -> e.event().uid).toList();
            assertEquals(List.of("unit-7", "unit-8", "unit-9"), found);
        }
    }

    @Test
    void anEventAfterAPowerCutIsNotLostWithTheLineItCut() throws Exception {
        Path folder = dir.resolve("history");
        Instant now = Instant.now();
        try (History h = new History(folder, Config::new)) {
            h.record(new Message(CotEvent.create("before", "a-f-G", 60), null, Set.of("Blue")));
        }
        Files.writeString(dailyLog(folder), "{\"received\":\"2026-", StandardOpenOption.APPEND);
        try (History h = new History(folder, Config::new)) {
            h.record(new Message(CotEvent.create("after", "a-f-G", 60), null, Set.of("Blue")));
            List<String> found = h.search(now.minusSeconds(60), now.plusSeconds(60), r -> true, 10, MemoryBudget.UNLIMITED).stream().map(e -> e.event().uid).toList();
            assertEquals(List.of("before", "after"), found);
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
    void historyIsKeptForeverWithNoNumberOfDays() throws Exception {
        Path folder = dir.resolve("history");
        Config config = new Config();
        config.historyDays = 0;
        Instant now = Instant.now();
        try (History h = new History(folder, () -> config)) {
            h.record(new Message(CotEvent.create("kept", "a-f-G", 1), null, Set.of("Blue")));
            Path today;
            try (Stream<Path> files = Files.walk(folder)) {
                today = files.filter(p -> p.getFileName().toString().equals(LocalDate.now(ZoneOffset.UTC) + ".jsonl")).findFirst().orElseThrow();
            }
            Path old = today.resolveSibling("2020-02-03.jsonl");
            Files.writeString(old, Files.readString(today).replaceAll("\"received\":\"[^\"]*\"", "\"received\":\"2020-02-03T04:05:06Z\""));
            Files.writeString(today.resolveSibling("notes.jsonl"), "x");
            h.prune();
            assertEquals(2, h.search(config.historyStart(now), Instant.now(), r -> true, 10, MemoryBudget.UNLIMITED).size());
            List<History.Entry> newest = h.searchNewest(config.historyStart(now), Instant.now(), r -> true, 10, MemoryBudget.UNLIMITED);
            assertEquals(1, newest.size());
            assertTrue(newest.getFirst().received().isAfter(now.minusSeconds(5)), "the older of two events was returned");
            config.saveHistory = false;
            h.record(new Message(CotEvent.create("unsaved", "a-f-G", 1), null, Set.of("Blue")));
            assertEquals(2, h.search(Instant.EPOCH, Instant.now(), r -> true, 10, MemoryBudget.UNLIMITED).size(), "history was saved while it is off");
            config.historyDays = 1;
            h.prune();
            assertFalse(Files.exists(old));
            assertTrue(Files.exists(today));
        }
    }

    @Test
    void anOldSettingOfZeroDaysTurnsSavingOff() {
        Config old = new Config();
        old.apply(Json.map("retention", Json.map("historyDays", 0)));
        assertFalse(old.saveHistory);
        assertTrue(old.historyDays > 0);
        Config saved = new Config();
        saved.apply(Json.map("retention", Json.map("historyDays", 0, "saveHistory", true)));
        assertTrue(saved.saveHistory);
        assertEquals(0, saved.historyDays);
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
            List<String> readable = new ArrayList<>();
            h.latestAll(MemoryBudget.UNLIMITED).forEach(entry -> readable.add(entry.event().uid));
            assertEquals(List.of("good"), readable);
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

    // Puts a folder where the data file belongs, so every save fails until the folder is gone.
    private static Path blockSaving(Path file, Collection c) throws Exception {
        Files.delete(file);
        Path inTheWay = Files.createDirectories(file.resolve("in-the-way"));
        assertThrows(IOException.class, c::compact);
        return inTheWay;
    }

    private static void allowSaving(Path inTheWay) throws Exception {
        Files.delete(inTheWay);
        Files.delete(inTheWay.getParent());
    }

    @Test
    void aChangeThatCouldNotBeSavedIsSavedWithTheNextOne() throws Exception {
        Path file = dir.resolve("full.jsonl");
        with(file, c -> {
            c.put("old", Json.map("text", "old"));
            c.put("gone", Json.map("text", "gone"));
            Path inTheWay = blockSaving(file, c);
            assertThrows(UncheckedIOException.class, () -> c.put("late", Json.map("text", "late")));
            assertThrows(UncheckedIOException.class, () -> c.delete("gone"));
            assertEquals("late", Json.str(c.get("late"), "text", ""), "the change stays in use");
            allowSaving(inTheWay);
            c.put("next", Json.map("text", "next"));
        });
        with(file, c -> assertEquals(List.of("old", "late", "next"), c.keys()));
    }

    @Test
    void aChangeThatCouldNotBeSavedIsSavedWhenTheServerStops() throws Exception {
        Path file = dir.resolve("stop.jsonl");
        with(file, c -> {
            Path inTheWay = blockSaving(file, c);
            assertThrows(UncheckedIOException.class, () -> c.put("late", Json.map("text", "late")));
            allowSaving(inTheWay);
        });
        with(file, c -> assertEquals(List.of("late"), c.keys()));
        Collection full = new Collection(file);
        blockSaving(file, full);
        assertThrows(UncheckedIOException.class, () -> full.put("lost", Json.map("text", "lost")));
        full.close();
        try (var left = Files.list(dir)) {
            assertEquals(List.of("stop.jsonl"), left.map(p -> p.getFileName().toString()).toList(), "a failed save leaves no temporary file");
        }
    }

    @Test
    void otherNodesHearOfAChangeThatCouldNotBeSavedHere() throws Exception {
        Path file = dir.resolve("node.jsonl");
        List<String> told = new java.util.ArrayList<>();
        Collection.hook(dir, (collection, key, value, deleted) -> {
            told.add(collection + " " + key + " " + deleted);
            throw new IllegalStateException("the other node is away");
        });
        try {
            with(file, c -> {
                c.put("a", Json.map("text", "a"));
                Path inTheWay = blockSaving(file, c);
                assertThrows(UncheckedIOException.class, () -> c.delete("a"));
                allowSaving(inTheWay);
                c.applyRemote("b", Json.map("text", "b"), false);
                c.applyRemote("b", null, true);
            });
        } finally {
            Collection.hook(dir, null);
        }
        assertEquals(List.of("node.jsonl a false", "node.jsonl a true"), told);
    }

    @Test
    void aDataFileBelongsToOneCollectionAndNeedsKeys() throws Exception {
        Path file = dir.resolve("one.jsonl");
        with(file, c -> {
            assertThrows(IllegalStateException.class, () -> new Collection(file));
            assertThrows(IllegalArgumentException.class, () -> c.put("", Json.map()));
            assertFalse(c.updateIfPresent("none", r -> r));
            c.close();
            assertThrows(IllegalStateException.class, () -> c.put("late", Json.map()));
        });
        Files.writeString(file, "{\"k\":\"\",\"v\":{}}\nnot json\n\n{\"k\":\"kept\",\"v\":{}}");
        with(file, c -> assertEquals(List.of("kept"), c.keys()));
        Path folder = Files.createDirectories(dir.resolve("two.jsonl"));
        assertThrows(IOException.class, () -> new Collection(folder));
        Files.delete(folder);
        with(folder, c -> assertEquals(0, c.size()));
    }

    @Test
    void uploadsAreCheckedAndExpire() throws Exception {
        Path folder = dir.resolve("uploads");
        org.jtak.store.Files files = new org.jtak.store.Files(folder);
        try {
            Instant now = Instant.now();
            String hash = files.put("same".getBytes(StandardCharsets.UTF_8)).hash();
            assertEquals(hash, Json.str(files.record(Json.map("hash", hash)), "uid", ""), "an upload without a uid is named by its hash");
            assertThrows(org.jtak.store.Files.TooLargeException.class, () -> files.put(new ByteArrayInputStream(new byte[2]), 1));
            assertThrows(IllegalArgumentException.class, () -> files.blob("../../config.json"));
            files.record(Json.map("uid", "over", "hash", "", "expiration", now.getEpochSecond() - 60));
            files.record(Json.map("uid", "later", "hash", "", "expiration", now.getEpochSecond() + 60));
            assertEquals(1, files.expire(now));
            assertNull(files.get("over"));
            files.record(Json.map("uid", "kept", "hash", "", "keywords", List.of("Keep"), "submitted", "2020-01-01T00:00:00Z"));
            files.record(Json.map("uid", "aged", "hash", "", "submitted", "2020-01-01T00:00:00Z"));
            files.record(Json.map("uid", "undated", "hash", "", "submitted", "long ago"));
            Instant cutoff = now.minus(Duration.ofDays(1));
            assertEquals(1, files.expireOlderThan(cutoff, null, List.of("keep"), h -> false));
            assertNull(files.get("aged"));
            assertEquals(1, files.expireOlderThan(cutoff));
            assertNotNull(files.get("undated"));
        } finally {
            files.close();
        }
        org.jtak.store.Files again = new org.jtak.store.Files(folder);
        try {
            long highest = again.all().stream().mapToLong(m -> Json.num(m, "primaryKey", 0)).max().orElseThrow();
            assertEquals(highest + 1, Json.num(again.record(Json.map("uid", "new", "hash", "")), "primaryKey", 0));
        } finally {
            again.close();
        }
    }

    private static void onlyReading(Path folder, Use use, Collection c) throws Exception {
        try (LockedFolder locked = LockedFolder.readOnly(folder)) {
            use.on(c);
            assertNotNull(locked);
        }
    }

    @Test
    void aFileThatCannotBeCompactedKeepsEveryChange() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("closed"));
        Path file = folder.resolve("busy.jsonl");
        int changes = 1200;
        with(file, c -> {
            c.put("one", Json.map("n", 0));
            onlyReading(folder, same -> {
                for (int i = 1; i <= changes; i++) {
                    same.put("one", Json.map("n", i));
                }
            }, c);
            assertTrue(Files.readAllLines(file).size() > changes, "the file was compacted in a folder that cannot be written to");
        });
        with(file, c -> assertEquals(changes, Json.num(c.get("one"), "n", 0)));
    }

    @Test
    void replacedContentThatCannotBeDeletedDoesNotStopTheUpload() throws Exception {
        org.jtak.store.Files files = new org.jtak.store.Files(dir.resolve("stuck"));
        try {
            String first = upload(files, "first");
            files.record(Json.map("uid", "doc", "hash", first));
            String second = upload(files, "second");
            onlyReading(files.blob(first).getParent(), nothing -> files.record(Json.map("uid", "doc", "hash", second)), null);
            assertEquals(second, Json.str(files.get("doc"), "hash", ""));
            assertTrue(files.exists(first), "the old content is gone although its folder was closed");
        } finally {
            files.close();
        }
    }

    @Test
    void someFilesAreKeptPastTheirTime() throws Exception {
        org.jtak.store.Files files = new org.jtak.store.Files(dir.resolve("aged"));
        try {
            String old = "2020-01-01T00:00:00Z";
            files.record(Json.map("uid", "file", "hash", "aa", "submitted", old));
            files.record(Json.map("uid", "package", "hash", "bb", "submitted", old, "package", true));
            files.record(Json.map("uid", "listed", "hash", "cc", "submitted", old));
            assertEquals(1, files.expireOlderThan(Instant.now(), null, List.of(), "cc"::equals));
            assertNull(files.get("file"));
            assertNotNull(files.get("package"), "a package went with the cutoff of other files");
            assertNotNull(files.get("listed"), "a file that is still needed was removed");
        } finally {
            files.close();
        }
    }

    @Test
    void savingGoesOnAfterAFileThatCouldNotBeReplaced() throws Exception {
        Path file = dir.resolve("kept.jsonl");
        with(file, c -> {
            c.put("first", Json.map("n", 1));
            Path aside = Files.move(file, dir.resolve("aside"));
            Files.createDirectories(file.resolve("in the way"));
            assertThrows(IOException.class, c::compact);
            Files.delete(file.resolve("in the way"));
            Files.delete(file);
            Files.move(aside, file);
            c.put("second", Json.map("n", 2));
        });
        with(file, c -> assertEquals(Set.of("first", "second"), Set.copyOf(c.keys())));
    }

    @Test
    void aFolderInUseIsWaitedForUntilItIsFree() throws Exception {
        try (KeptLog log = new KeptLog(DataFolderLock.class)) {
            DataFolderLock first = DataFolderLock.acquire(dir);
            CompletableFuture<DataFolderLock> second = CompletableFuture.supplyAsync(() -> {
                try {
                    return DataFolderLock.acquire(dir, Duration.ofSeconds(30));
                } catch (IOException | InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            Interruptible.pauseUntil(Duration.ofSeconds(10), () -> log.has("another server in this process holds"));
            assertTrue(log.has("another server in this process holds"), "the second server never tried");
            assertFalse(second.isDone(), "two servers hold one folder");
            first.close();
            second.get(10, TimeUnit.SECONDS).close();
        }
        assertTrue(DataFolderLock.isFree(dir));
    }

    @Test
    void aFolderThatCannotBeWrittenToStopsTheStart() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("locked"));
        Path file = folder.resolve("settings.jsonl");
        with(file, c -> c.put("one", Json.map("n", 1)));
        onlyReading(folder, none -> assertThrows(IOException.class, () -> new Collection(file)), null);
        with(file, c -> assertEquals(1L, Json.num(c.get("one"), "n", 0)));
    }

    @Test
    void aRecordNeedsAKeyAndClosingTwiceIsHarmless() throws Exception {
        Path file = dir.resolve("db/x.jsonl");
        Collection c = new Collection(file);
        for (String key : new String[] {null, ""}) {
            assertThrows(IllegalArgumentException.class, () -> c.put(key, Json.map("a", 1)));
        }
        c.put("one", Json.map("a", 1));
        c.close();
        c.close();
        assertThrows(IllegalStateException.class, () -> c.put("two", Json.map("a", 2)), "a closed file took a record");
        Collection again = new Collection(file);
        c.close();
        assertEquals(again, Collection.find(dir.resolve("db"), "x.jsonl"), "closing the old one twice hid the new one");
        assertEquals(1, again.size());
        again.close();
    }
}
