package org.jtak.store;

import org.jtak.Config;
import org.jtak.core.Broker;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.util.Xml;
import org.jtak.util.Json;
import org.jtak.util.LineReader;
import org.jtak.util.MemoryBudget;
import org.jtak.util.MemoryShare;
import org.jtak.util.Turns;
import org.jtak.util.LineFile;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/** Keeps the latest event of every uid for each audience and a daily log of every routed event for search and replay. */
public final class History implements java.io.Closeable {
    private static final Logger LOG = Logger.getLogger(History.class.getName());

    // Saved as the group of a message that nobody may see, since no group can have a blank name.
    private static final String NOBODY = "";
    private static final String USER = "user";
    private static final String READERS = "readers";

    // Two searches at once leave no memory for others when each takes all it may.
    private static final int SEARCHES_AT_ONCE = 2;
    private final long mostSearched;
    private final LatestEvents latest;
    private final Path logDir;
    private final Supplier<Config> config;
    private LocalDate day;
    private final Set<String> chatPurged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private LineFile out;

    public History(Path dir, Supplier<Config> config) throws IOException {
        this(dir, config, MemoryShare.bytes(MemoryShare.LATEST_EVENTS_PERCENT), MemoryShare.bytes(MemoryShare.REQUESTS_PERCENT) / SEARCHES_AT_ONCE);
    }

    // The last report of a device goes last, because it tells which user the device belongs to.
    History(Path dir, Supplier<Config> config, long mostBytes, long mostSearched) throws IOException {
        this.mostSearched = mostSearched;
        this.latest = new LatestEvents(new Collection(dir.resolve("latest-events.jsonl"),
                new Collection.Limit(mostBytes, stored -> LatestEvents.anyMatches(stored, event -> !Json.str(event, USER, "").isEmpty()))));
        this.logDir = dir.resolve("history");
        this.config = config;
        java.nio.file.Files.createDirectories(logDir);
    }

    /** One stored event with the groups it was written to and the user whose device reported itself with it. */
    public record Entry(CotEvent event, Set<String> groups, Instant received, List<String> readers, String user) {
    }

    /** Stores a routed message unless it is a control message. */
    public void record(Message m) {
        CotEvent e = m.event;
        if (e.type.equals("t-x-d-d")) {
            deleted(m);
            return;
        }
        if (m.noCache || m.noHistory || e.type.startsWith("t-x-") || e.type.startsWith("t-b")) {
            return;
        }
        Instant now = Instant.now();
        Map<String, Object> rec = Json.map("uid", e.uid, "type", e.type, "groups", audience(m),
                "received", now.toString(), "xml", e.toXmlString());
        if (m.readers() != null) {
            rec.put(READERS, List.copyOf(m.readers()));
        }
        if (Broker.endsAlert(e)) {
            dropEndedAlert(m);
        } else {
            keepLatest(m, rec);
        }
        if (config.get().saveHistory) {
            append(LocalDate.ofInstant(now, ZoneOffset.UTC), rec);
        }
    }

    /** Adds a record to the log of a day, and tries that log again with the next record when it cannot be opened. */
    synchronized void append(LocalDate today, Map<String, Object> rec) {
        try {
            if (!today.equals(day) || out == null) {
                closeLog();
                day = today;
                out = new LineFile(logDir.resolve(today + ".jsonl"));
            }
            out.append(Json.write(rec));
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "could not write history; free some disk space", ex);
        }
    }

    private void closeLog() throws IOException {
        LineFile old = out;
        out = null;
        if (old != null) {
            old.close();
        }
    }

    // An event takes the place of those that share a group with it or come from the same device, and others stay as they are.
    private void keepLatest(Message m, Map<String, Object> rec) {
        String user = deviceUser(m);
        latest.update(m.event.uid, stored -> {
            List<Map<String, Object>> replaced = stored.stream()
                    .filter(old -> isShared(old, m) || !user.isEmpty() && user.equals(Json.str(old, USER, ""))).toList();
            if (m.readers() != null && replaced.stream().anyMatch(old -> readers(old) == null)) {
                return stored;
            }
            String earlierUser = replaced.stream().map(old -> Json.str(old, USER, "")).filter(name -> !name.isEmpty()).findFirst().orElse("");
            rec.put(USER, user.isEmpty() ? earlierUser : user);
            stored.removeAll(replaced);
            stored.addFirst(rec);
            return stored;
        });
    }

    // The signed-in user of a device that reports itself, or an empty string for any other message.
    private static String deviceUser(Message m) {
        boolean isOwnReport = m.from != null && m.event.uid.equals(m.from.uid) && !m.from.identity().anonymous();
        return isOwnReport ? m.from.identity().name() : "";
    }

    // The groups saved with a message, where an empty list means everyone.
    private static List<String> audience(Message m) {
        if (m.everyone) {
            return List.of();
        }
        return m.groups.isEmpty() ? List.of(NOBODY) : List.copyOf(m.groups);
    }

    /** Drops the item a delete message names when the message reaches someone who could see the item. */
    private void deleted(Message m) {
        Xml link = m.event.detail.child("link");
        String target = link == null ? "" : link.attr("uid");
        if (!target.isEmpty() && !target.equals(m.event.uid)) {
            latest.remove(target, rec -> isShared(rec, m));
        }
    }

    // The link can name the alert or the person who raised it, and that person stays on the map.
    private void dropEndedAlert(Message m) {
        Xml link = m.event.detail.child("link");
        String linked = link == null ? "" : link.attr("uid");
        for (String uid : List.of(m.event.uid, linked)) {
            latest.remove(uid, rec -> Broker.isAlert(Json.str(rec, "type", "")) && isShared(rec, m));
        }
    }

    // True when the message reaches someone who could see the stored event.
    private static boolean isShared(Map<String, Object> rec, Message m) {
        List<String> groups = Json.strings(rec, "groups");
        return m.everyone || groups.isEmpty() || !java.util.Collections.disjoint(groups, m.groups);
    }

    /** Who a stored direct message is for, or null when its groups decide. */
    public static List<String> readers(Map<String, Object> rec) {
        if (rec.containsKey(READERS)) {
            return Json.strings(rec, READERS);
        }
        String xml = Json.str(rec, "xml", "");
        return xml.contains("<dest ") && Message.isDirect(CotEvent.parse(xml)) ? List.of() : null;
    }

    private static Entry entry(Map<String, Object> rec) {
        return new Entry(CotEvent.parse(Json.str(rec, "xml", "")), Set.copyOf(Json.strings(rec, "groups")),
                Instant.parse(Json.str(rec, "received", Instant.EPOCH.toString())), readers(rec), Json.str(rec, USER, ""));
    }

    // Null when the record holds no event that can be read.
    private static Entry entryOrNull(Map<String, Object> rec) {
        try {
            return entry(rec);
        } catch (RuntimeException e) {
            LOG.log(Level.FINE, "skipped bad history record", e);
            return null;
        }
    }

    /** The latest event of a uid, whoever it was sent to, or null. */
    public Entry latest(String uid) {
        return latest(uid, any -> true);
    }

    /** The latest event of a uid among those that match, or null. */
    public Entry latest(String uid, Predicate<Entry> matches) {
        return latest.of(uid).stream().map(History::entryOrNull).filter(Objects::nonNull).filter(matches).findFirst().orElse(null);
    }

    /** The user whose device last reported itself with this uid, or an empty string. */
    public String latestUser(String uid) {
        Entry last = latest(uid, entry -> !entry.user().isEmpty());
        return last == null ? "" : last.user();
    }

    /** Drops the latest events of a uid so that they no longer list, returning false when there were none. */
    public boolean forget(String uid) {
        return latest.remove(uid, any -> true);
    }

    /** Drops the latest events of a uid that match. */
    public void forget(String uid, Predicate<Entry> matches) {
        latest.remove(uid, rec -> {
            Entry entry = entryOrNull(rec);
            return entry != null && matches.test(entry);
        });
    }

    /** Every latest event, where groups that share nothing have one of their own, each read when its turn comes. */
    public Iterable<Entry> latestAll(MemoryBudget.Room room) {
        return () -> latest.stream().flatMap(events -> entries(events, room)).iterator();
    }

    /** The latest event of every object among those that match, each read when its turn comes. */
    public Iterable<Entry> latestAll(MemoryBudget.Room room, Predicate<Entry> matches) {
        return () -> latestStream(room, matches).iterator();
    }

    public Stream<Entry> latestStream(MemoryBudget.Room room, Predicate<Entry> matches) {
        Turns turns = new Turns();
        return latest.stream().map(events -> {
            turns.next();
            return entries(events, room).filter(matches).findFirst().orElse(null);
        }).filter(Objects::nonNull);
    }

    private static Stream<Entry> entries(List<Map<String, Object>> events, MemoryBudget.Room room) {
        return events.stream().map(event -> {
            holdFor(Json.str(event, "xml", "").getBytes(StandardCharsets.UTF_8), room);
            return entryOrNull(event);
        }).filter(Objects::nonNull);
    }

    /** Holds memory for the next event of a list, whose reader cannot pass on an ordinary error. */
    static void holdFor(byte[] xml, MemoryBudget.Room room) {
        try {
            room.holdDocument(xml);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** How many objects have a latest event. */
    public int latestCount() {
        return latest.size();
    }

    /** The newest matching events between two times, up to the limit and in the order they arrived. */
    public List<Entry> search(Instant from, Instant to, Predicate<Map<String, Object>> filter, int limit, MemoryBudget.Room room)
            throws IOException {
        NewestHits hits = new NewestHits(limit, mostSearched, room);
        return search(from, to, filter, hits, hits::add, room.part());
    }

    /** The newest matching event of each object between two times, up to the limit and oldest first. */
    public List<Entry> searchNewest(Instant from, Instant to, Predicate<Map<String, Object>> filter, int limit, MemoryBudget.Room room)
            throws IOException {
        NewestHits hits = new NewestHits(limit, mostSearched, room);
        return search(from, to, filter, hits, hits::addNewest, room.part());
    }

    private List<Entry> search(Instant from, Instant to, Predicate<Map<String, Object>> filter, NewestHits hits, Found found, MemoryBudget.Room lines)
            throws IOException {
        for (Path log : logs(from, to)) {
            if (hits.isFull()) {
                break;
            }
            try (LineReader reader = new LineReader(java.nio.file.Files.newInputStream(log), lines)) {
                readLog(reader, from, to, filter, found);
            }
            hits.nextOlderDay();
        }
        lines.resize(0);
        if (hits.isShortened()) {
            LOG.info("a search shows only the newest events because all of them take too much memory");
        }
        return hits.entries();
    }

    /** Told about every event that was found, also as the text in the log. */
    private interface Found {
        void accept(Entry entry, String xml) throws IOException;
    }

    // The daily logs that may hold events between two times, newest first.
    private List<Path> logs(Instant from, Instant to) throws IOException {
        LocalDate first = LocalDate.ofInstant(from, ZoneOffset.UTC);
        LocalDate last = LocalDate.ofInstant(to, ZoneOffset.UTC);
        try (Stream<Path> files = java.nio.file.Files.list(logDir)) {
            return files.filter(p -> {
                LocalDate d = dayOf(p);
                return d != null && !d.isBefore(first) && !d.isAfter(last);
            }).sorted(Comparator.reverseOrder()).toList();
        }
    }

    // The day a daily log belongs to, or null for any other file.
    private static LocalDate dayOf(Path file) {
        String name = file.getFileName().toString();
        if (!name.endsWith(".jsonl")) {
            return null;
        }
        try {
            return LocalDate.parse(name.substring(0, name.length() - ".jsonl".length()));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static void readLog(LineReader reader, Instant from, Instant to, Predicate<Map<String, Object>> filter, Found found)
            throws IOException {
        for (String line = reader.next(); line != null; line = reader.next()) {
            Map<String, Object> record = matching(line, from, to, filter);
            Entry entry = record == null ? null : entryOrNull(record);
            if (entry != null) {
                found.accept(entry, Json.str(record, "xml", ""));
            }
        }
    }

    // The record in a line of the log, or null when it is not wanted or cannot be read.
    private static Map<String, Object> matching(String line, Instant from, Instant to, Predicate<Map<String, Object>> filter) {
        try {
            Map<String, Object> rec = Json.parseObject(line);
            Instant t = Instant.parse(Json.str(rec, "received", ""));
            return !t.isBefore(from) && !t.isAfter(to) && filter.test(rec) ? rec : null;
        } catch (RuntimeException e) {
            LOG.log(Level.FINE, "skipped bad history line", e);
            return null;
        }
    }

    // Replaces characters it cannot decode, so one damaged line does not end the search.
    private static BufferedReader reader(Path file) throws IOException {
        return new BufferedReader(new java.io.InputStreamReader(java.nio.file.Files.newInputStream(file), StandardCharsets.UTF_8));
    }

    /** Deletes daily logs older than the retention period, or none when it is 0. */
    public void prune() throws IOException {
        expireLatest();
        int days = config.get().historyDays;
        if (days <= 0) {
            return;
        }
        LocalDate newest = LocalDate.now(ZoneOffset.UTC).minusDays(days + 1L);
        for (Path log : logs(Instant.EPOCH, newest.atStartOfDay(ZoneOffset.UTC).toInstant())) {
            java.nio.file.Files.delete(log);
        }
    }

    /** Drops the newest event of each uid once it is stale and past the retention period for its kind. */
    private int expireLatest() {
        int days = config.get().historyDays;
        int chatDays = config.get().geochatDays;
        int removed = 0;
        for (List<Map<String, Object>> events : (Iterable<List<Map<String, Object>>>) latest.stream()::iterator) {
            Predicate<Map<String, Object>> isOver = event -> isOver(event, days, chatDays);
            if (events.stream().anyMatch(isOver) && latest.remove(Json.str(events.getFirst(), "uid", ""), isOver)) {
                removed++;
            }
        }
        return removed;
    }

    // True for a stored event that cannot be read, or that is out of date and older than its kind is kept.
    private static boolean isOver(Map<String, Object> rec, int days, int chatDays) {
        Entry e = entryOrNull(rec);
        if (e == null) {
            return true;
        }
        boolean chat = e.event().type.startsWith("b-t-f");
        int keep = chat && chatDays > 0 ? chatDays : days;
        Instant now = Instant.now();
        boolean old = keep > 0 && e.received().isBefore(now.minus(java.time.Duration.ofDays(keep)));
        return old && (chat || e.event().isStale(now));
    }

    /** Removes GeoChat lines from daily logs older than the given days and returns how many went. */
    public int purgeChat(int days) throws IOException {
        if (days <= 0) {
            return 0;
        }
        LocalDate newest = LocalDate.now(ZoneOffset.UTC).minusDays(days + 1L);
        int removed = 0;
        for (Path log : logs(Instant.EPOCH, newest.atStartOfDay(ZoneOffset.UTC).toInstant())) {
            if (!chatPurged.contains(log.getFileName().toString())) {
                removed += removeChat(log);
                chatPurged.add(log.getFileName().toString());
            }
        }
        return removed;
    }

    // Copies a daily log without its chat, line by line because a busy day does not fit in memory.
    private static int removeChat(Path log) throws IOException {
        Path tmp = log.resolveSibling(log.getFileName() + ".tmp");
        try {
            int removed = copyWithoutChat(log, tmp);
            if (removed > 0) {
                java.nio.file.Files.move(tmp, log, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
            return removed;
        } finally {
            java.nio.file.Files.deleteIfExists(tmp);
        }
    }

    private static int copyWithoutChat(Path log, Path tmp) throws IOException {
        int removed = 0;
        try (BufferedReader r = reader(log);
                java.io.BufferedWriter w = java.nio.file.Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            for (String line = r.readLine(); line != null; line = r.readLine()) {
                if (line.contains("\"type\":\"b-t-f")) {
                    removed++;
                } else {
                    w.write(line);
                    w.write('\n');
                }
            }
        }
        return removed;
    }

    @Override
    public synchronized void close() throws IOException {
        closeLog();
        latest.close();
    }
}
