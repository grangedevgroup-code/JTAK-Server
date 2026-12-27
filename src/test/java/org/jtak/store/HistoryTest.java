package org.jtak.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;
import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.jtak.util.MemoryBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The latest events and the daily logs, with days that end, logs that cannot be opened and records that cannot be read. */
class HistoryTest {
    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
    private static final int LITTLE_MEMORY = 200_000;
    private static final int MANY = 1000;
    private static final int LARGE_CHARS = 100_000;
    private final Config config = new Config();
    private History history;
    @TempDir
    private Path dir;

    @BeforeEach
    void start() throws IOException {
        history = new History(dir, () -> config);
    }

    @AfterEach
    void stop() throws IOException {
        history.close();
    }

    private Path log(LocalDate day) {
        return dir.resolve("history").resolve(day + ".jsonl");
    }

    private static Map<String, Object> saved(String uid, String type, Instant received) {
        CotEvent event = CotEvent.create(uid, type, 60);
        return Json.map("uid", uid, "type", type, "groups", List.of(), "received", received.toString(), "xml", event.toXmlString());
    }

    private static Instant noon(LocalDate day) {
        return day.atTime(12, 0).toInstant(ZoneOffset.UTC);
    }

    private static Message message(CotEvent event, String... groups) {
        return new Message(event, null, Set.of(groups));
    }

    private static List<String> uids(Iterable<History.Entry> entries) {
        return StreamSupport.stream(entries.spliterator(), false).map(e -> e.event().uid).toList();
    }

    /** Every object with a new id adds an event, and somebody can send as many ids as they like. */
    @Test
    void theOldestEventsGoWhenMemoryRunsShort() throws Exception {
        Client phone = new Client("tls", "test", new Identity("ann", false, Set.of("Blue"), Set.of("Blue"), "tcp"), null, 1);
        phone.uid = "ANNS-PHONE";
        Path folder = dir.resolve("small");
        History small = new History(folder, () -> config, LITTLE_MEMORY, LITTLE_MEMORY);
        small.record(new Message(CotEvent.create("ANNS-PHONE", "a-f-G", 60), phone, Set.of("Blue")));
        IntStream.range(0, MANY).forEach(number -> small.record(message(CotEvent.create("object " + number, "a-f-G", 60), "Blue")));
        assertTrue(small.latestCount() > 50 && small.latestCount() < MANY / 5, "it holds " + small.latestCount() + " events");
        assertNotNull(small.latest("object " + (MANY - 1)));
        assertNull(small.latest("object 0"));
        assertEquals("ann", small.latest("ANNS-PHONE").user(), "nobody knows any more whose device it is");
        assertEquals(List.of("object 0"), uids(small.search(Instant.EPOCH, Instant.now(), r -> "object 0".equals(r.get("uid")), 10, MemoryBudget.UNLIMITED)));
        List<String> before = uids(small.latestAll(MemoryBudget.UNLIMITED));
        small.close();
        History again = new History(folder, () -> config, LITTLE_MEMORY, LITTLE_MEMORY);
        assertEquals(before, uids(again.latestAll(MemoryBudget.UNLIMITED)));
        CotEvent huge = CotEvent.create("huge", "a-f-G", 60);
        huge.detail.add("remarks").text = "x".repeat(LITTLE_MEMORY);
        again.record(message(huge, "Blue"));
        assertEquals(List.of("huge"), uids(again.latestAll(MemoryBudget.UNLIMITED)));
        again.close();
    }

    /** Anybody may search, and a day may hold more than there is memory. */
    @Test
    void aListOfTheLatestEventsStopsWhenThereIsNoMemory() {
        CotEvent large = CotEvent.create("large", "a-f-G", 600);
        large.detail.add("remarks").text = "x".repeat(LARGE_CHARS);
        history.record(message(large, "Blue"));
        try (MemoryBudget.Holding none = MemoryBudget.of(1).holding(() -> { })) {
            UncheckedIOException e = assertThrows(UncheckedIOException.class, () -> uids(history.latestAll(none)));
            assertTrue(e.getMessage().contains("the server has no memory left for"), e.getMessage());
        }
    }

    @Test
    void aSearchReturnsTheNewestEventsThatFitIntoTheMemory() throws Exception {
        Path folder = dir.resolve("searched");
        History large = new History(folder, () -> config, LITTLE_MEMORY, 10L * LARGE_CHARS);
        for (LocalDate day : List.of(TODAY.minusDays(1), TODAY)) {
            for (int number = 0; number < 8; number++) {
                Map<String, Object> record = saved(day + "/" + number, "a-f-G", noon(day));
                record.put("xml", Json.str(record, "xml", "").replace("</event>", "<!--" + "x".repeat(LARGE_CHARS) + "--></event>"));
                large.append(day, record);
            }
        }
        List<Long> asked = new ArrayList<>();
        MemoryBudget.Room forHits = new MemoryBudget.Room() {
            @Override
            public void resize(long bytes) {
                asked.add(bytes);
            }

            @Override
            public MemoryBudget.Room part() {
                return MemoryBudget.UNLIMITED;
            }
        };
        List<String> found = uids(large.search(Instant.EPOCH, noon(TODAY), r -> true, 100, forHits));
        assertEquals(9, found.size());
        assertEquals(TODAY.minusDays(1) + "/7", found.getFirst());
        assertEquals(TODAY + "/7", found.getLast());
        assertTrue(asked.getLast() >= 9L * LARGE_CHARS && asked.getLast() <= 10L * LARGE_CHARS, "the search asked for " + asked);
        assertEquals(found, uids(large.searchNewest(Instant.EPOCH, noon(TODAY), r -> true, 100, MemoryBudget.UNLIMITED)));
        assertEquals(List.of(), uids(large.search(Instant.EPOCH, noon(TODAY), r -> true, 0, MemoryBudget.UNLIMITED)));
        assertThrows(HttpException.class, () -> large.search(Instant.EPOCH, noon(TODAY), r -> true, 100, bytes -> {
            throw new HttpException(503, "no memory");
        }), "a refusal was taken for a damaged line");
        large.close();
    }

    /** An object that reports often must not push the others out of the result. */
    @Test
    void onlyTheNewestReportOfAnObjectCounts() throws Exception {
        History small = new History(dir.resolve("often"), () -> config, LITTLE_MEMORY, LITTLE_MEMORY);
        small.append(TODAY, saved("ONCE", "a-f-G", noon(TODAY)));
        IntStream.range(0, MANY).forEach(number -> small.append(TODAY, saved("OFTEN", "a-f-G", noon(TODAY).plusSeconds(number))));
        assertEquals(List.of("ONCE", "OFTEN"), uids(small.searchNewest(Instant.EPOCH, noon(TODAY).plusSeconds(MANY), r -> true, 10, MemoryBudget.UNLIMITED)));
        assertTrue(uids(small.search(Instant.EPOCH, noon(TODAY).plusSeconds(MANY), r -> true, 2 * MANY, MemoryBudget.UNLIMITED)).size() < MANY);
        small.close();
    }

    @Test
    void aFoundEventKeepsItsGroupsReadersAndUser() throws Exception {
        Map<String, Object> record = saved("known", "a-f-G", noon(TODAY));
        record.putAll(Json.map("groups", List.of("Blue"), "readers", List.of("ann"), "user", "bo"));
        history.append(TODAY, record);
        List<Long> asked = new ArrayList<>();
        History.Entry found = history.search(Instant.EPOCH, noon(TODAY), r -> true, 10, asked::add).getFirst();
        assertEquals(Set.of("Blue"), found.groups());
        assertEquals(List.of("ann"), found.readers());
        assertEquals("bo", found.user());
        assertFalse(asked.isEmpty(), "a found event is parsed without asking for memory");
    }

    @Test
    void aLogThatCannotBeOpenedIsTriedAgain() throws Exception {
        LocalDate yesterday = TODAY.minusDays(1);
        history.append(yesterday, saved("a", "a-f-G", noon(yesterday)));
        Files.createDirectory(log(TODAY));
        try (KeptLog log = new KeptLog(History.class)) {
            history.append(TODAY, saved("lost", "a-f-G", noon(TODAY)));
            assertTrue(log.lines.toString().contains("could not write history"), log.lines.toString());
        }
        Files.delete(log(TODAY));
        history.append(TODAY, saved("b", "a-f-G", noon(TODAY)));
        assertEquals(List.of("a", "b"), uids(history.search(Instant.EPOCH, noon(TODAY), r -> true, 10, MemoryBudget.UNLIMITED)), "events after a failed start of the day were lost");
    }

    @Test
    void searchesReturnTheNewestEventsAndSkipWhatTheyCannotRead() throws Exception {
        for (int age = 3; age > 0; age--) {
            LocalDate day = TODAY.minusDays(age);
            history.append(day, saved("day-" + age, "a-f-G", noon(day)));
            history.append(day, saved("same", "a-f-G", noon(day).plusSeconds(1)));
        }
        Files.writeString(log(TODAY.minusDays(1)), "not json\n{\"received\":\"never\"}\n", StandardOpenOption.APPEND);
        Files.writeString(dir.resolve("history").resolve("notes.txt"), "not a log");
        Files.writeString(dir.resolve("history").resolve("someday.jsonl"), "not a day");
        Files.createFile(log(TODAY));
        history.append(TODAY, saved("now", "a-f-G", noon(TODAY)));
        Instant end = noon(TODAY).plusSeconds(1);
        assertEquals(List.of("same", "now"), uids(history.search(Instant.EPOCH, end, r -> true, 2, MemoryBudget.UNLIMITED)));
        assertEquals(List.of("day-1", "same", "now"), uids(history.searchNewest(Instant.EPOCH, end, r -> true, 3, MemoryBudget.UNLIMITED)));
        assertEquals(List.of("day-3", "day-2", "day-1", "same", "now"), uids(history.searchNewest(Instant.EPOCH, end, r -> true, 10, MemoryBudget.UNLIMITED)));
        Instant middle = noon(TODAY.minusDays(2));
        assertEquals(List.of("day-2"), uids(history.search(middle, middle, r -> true, 10, MemoryBudget.UNLIMITED)));
        assertEquals(List.of(), uids(history.search(middle.plusSeconds(2), middle.plusSeconds(3), r -> true, 10, MemoryBudget.UNLIMITED)));
        assertEquals(List.of(), uids(history.search(middle, middle, r -> false, 10, MemoryBudget.UNLIMITED)));
    }

    @Test
    void oldEventsGoAfterTheirRetentionTime() throws Exception {
        Instant old = Instant.now().minus(10, ChronoUnit.DAYS);
        Instant fresh = Instant.now().minus(1, ChronoUnit.HOURS);
        CotEvent stale = CotEvent.create("stale", "a-f-G", 60);
        stale.stale = old;
        Map<String, Object> staleRecord = saved("stale", "a-f-G", old);
        staleRecord.put("xml", stale.toXmlString());
        history.close();
        Collection latest = new Collection(dir.resolve("latest-events.jsonl"));
        for (Map<String, Object> rec : List.of(saved("old-chat", "b-t-f", old), saved("new-chat", "b-t-f", fresh), saved("not-stale", "a-f-G", old),
                saved("new", "a-f-G", fresh), staleRecord, Json.map("uid", "damaged", "xml", "<event"))) {
            latest.put(Json.str(rec, "uid", ""), rec);
        }
        latest.close();
        history = new History(dir, () -> config);
        assertNull(history.latest("damaged"));
        assertEquals(5, uids(history.latestAll(MemoryBudget.UNLIMITED)).size(), "a record that cannot be read was listed");
        config.historyDays = 0;
        config.geochatDays = 0;
        history.prune();
        assertEquals(5, uids(history.latestAll(MemoryBudget.UNLIMITED)).size(), "events were dropped although they are kept without a limit");
        config.geochatDays = 5;
        history.prune();
        assertNull(history.latest("old-chat"));
        assertNotNull(history.latest("stale"));
        config.historyDays = 5;
        history.append(TODAY.minusDays(9), saved("logged", "a-f-G", old));
        history.append(TODAY, saved("kept", "a-f-G", fresh));
        history.prune();
        assertEquals(Set.of("new-chat", "not-stale", "new"), Set.copyOf(uids(history.latestAll(MemoryBudget.UNLIMITED))));
        assertEquals(List.of(false, true), List.of(Files.exists(log(TODAY.minusDays(9))), Files.exists(log(TODAY))));
    }

    @Test
    void chatLeavesOldLogsAndNothingElseDoes() throws Exception {
        LocalDate old = TODAY.minusDays(9);
        LocalDate plain = TODAY.minusDays(8);
        history.append(old, saved("chat", "b-t-f", noon(old)));
        history.append(old, saved("position", "a-f-G", noon(old)));
        history.append(plain, saved("other", "a-f-G", noon(plain)));
        history.append(TODAY, saved("new-chat", "b-t-f", noon(TODAY)));
        assertEquals(0, history.purgeChat(0));
        assertEquals(1, history.purgeChat(5));
        assertEquals(0, history.purgeChat(5));
        assertEquals(List.of("position", "other", "new-chat"), uids(history.search(Instant.EPOCH, noon(TODAY), r -> true, 10, MemoryBudget.UNLIMITED)));
        try (var files = Files.list(dir.resolve("history"))) {
            assertEquals(List.of(), files.filter(f -> f.toString().endsWith(".tmp")).toList());
        }
    }

    private List<String> callsigns(String group) {
        List<History.Entry> shown = StreamSupport.stream(history.latestAll(MemoryBudget.UNLIMITED, e -> e.groups().contains(group)).spliterator(), false).toList();
        return shown.stream().map(e -> e.event().callsign()).toList();
    }

    private static Message named(String callsign, String... groups) {
        CotEvent event = CotEvent.create("RED-1", "a-f-G", 60);
        event.detail.add("contact").attr("callsign", callsign);
        return message(event, groups);
    }

    @Test
    void groupsThatShareNothingHaveTheirOwnLatestEventOfAUid() throws Exception {
        history.record(named("Romeo", "Red"));
        history.record(named("Fake", "Blue"));
        history.close();
        history = new History(dir, () -> config);
        assertEquals(List.of("Romeo"), callsigns("Red"));
        assertEquals(List.of("Fake"), callsigns("Blue"));
        assertEquals("Fake", history.latest("RED-1").event().callsign());
        assertEquals(List.of("RED-1", "RED-1"), uids(history.latestAll(MemoryBudget.UNLIMITED)));
        assertEquals(List.of("RED-1"), uids(history.latestAll(MemoryBudget.UNLIMITED, any -> true)), "somebody in both groups is given the uid twice");

        CotEvent delete = CotEvent.create("delete", "t-x-d-d", 60);
        delete.detail.add("link").attr("uid", "RED-1");
        history.record(message(delete, "Blue"));
        assertEquals(List.of("Romeo"), callsigns("Red"));
        assertEquals(List.of(), callsigns("Blue"));
        history.record(named("Fake", "Blue"));
        history.record(named("Everybody", "Blue", "Red"));
        assertEquals(List.of("Everybody"), callsigns("Red"));
        assertEquals(1, uids(history.latestAll(MemoryBudget.UNLIMITED)).size());
    }

    @Test
    void aUidHasALimitedNumberOfEvents() {
        IntStream.range(0, 100).forEach(number -> history.record(named("Name " + number, "Group " + number)));
        assertEquals(16, uids(history.latestAll(MemoryBudget.UNLIMITED)).size());
        assertEquals(List.of(), callsigns("Group 0"));
        assertEquals(List.of("Name 99"), callsigns("Group 99"));
    }

    @Test
    void onlyWhatPeopleMaySeeIsKeptAsLatest() {
        for (String control : List.of("t-x-c-t", "t-b")) {
            history.record(message(CotEvent.create("control", control, 60), "Blue"));
        }
        Message noCache = message(CotEvent.create("no-cache", "a-f-G", 60), "Blue");
        noCache.noCache = true;
        history.record(noCache);
        Message noHistory = message(CotEvent.create("no-history", "a-f-G", 60), "Blue");
        noHistory.noHistory = true;
        history.record(noHistory);
        assertEquals(List.of(), uids(history.latestAll(MemoryBudget.UNLIMITED)));
        history.record(message(CotEvent.create("x", "a-f-G", 60), "Blue"));
        for (String target : List.of("", "delete", "x")) {
            CotEvent delete = CotEvent.create("delete", "t-x-d-d", 60);
            if (!target.isEmpty()) {
                delete.detail.add("link").attr("uid", target);
            }
            history.record(message(delete, target.equals("x") ? "Red" : "Blue"));
        }
        assertNotNull(history.latest("x"), "a delete that names nothing, itself or another group's item removed it");
        CotEvent delete = CotEvent.create("delete", "t-x-d-d", 60);
        delete.detail.add("link").attr("uid", "x");
        history.record(message(delete, "Blue"));
        assertNull(history.latest("x"));
    }
}
