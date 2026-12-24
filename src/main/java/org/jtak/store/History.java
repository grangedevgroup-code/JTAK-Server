package org.jtak.store;

import org.jtak.Config;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.util.Xml;
import org.jtak.util.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Keeps the latest event per uid and a daily log of every routed event for search and replay. */
public final class History implements java.io.Closeable {
    private static final Logger LOG = Logger.getLogger(History.class.getName());

    // Saved as the group of a message that nobody may see, since no group can have a blank name.
    private static final String NOBODY = "";
    private static final String USER = "user";
    private static final String READERS = "readers";

    private final Collection latest;
    private final Path logDir;
    private final Supplier<Config> config;
    private LocalDate day;
    private final Set<String> chatPurged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private OutputStream out;

    public History(Path dir, Supplier<Config> config) throws IOException {
        this.latest = new Collection(dir.resolve("latest-events.jsonl"));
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
        String user = deviceUser(m);
        latest.update(e.uid, old -> {
            if (m.readers() != null && !old.isEmpty() && readers(old) == null) {
                return old;
            }
            rec.put(USER, user.isEmpty() ? Json.str(old, USER, "") : user);
            return rec;
        });
        if (config.get().historyDays <= 0) {
            return;
        }
        synchronized (this) {
            try {
                LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
                if (!today.equals(day) || out == null) {
                    if (out != null) {
                        out.close();
                    }
                    day = today;
                    out = java.nio.file.Files.newOutputStream(logDir.resolve(today + ".jsonl"),
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
                out.write((Json.write(rec) + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "could not write history", ex);
            }
        }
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
        if (target.isEmpty() || target.equals(m.event.uid)) {
            return;
        }
        Map<String, Object> rec = latest.get(target);
        if (rec == null) {
            return;
        }
        List<String> groups = Json.strings(rec, "groups");
        boolean isShared = m.everyone || groups.isEmpty() || !java.util.Collections.disjoint(groups, m.groups);
        if (isShared) {
            latest.delete(target);
        }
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

    public Entry latest(String uid) {
        Map<String, Object> rec = latest.get(uid);
        return rec == null ? null : entryOrNull(rec);
    }

    /** Drops the latest event for a uid so it no longer lists, returning false when there was none. */
    public boolean forget(String uid) {
        return latest.delete(uid);
    }

    public List<Entry> latestAll() {
        List<Entry> out = new ArrayList<>();
        for (Map<String, Object> rec : latest.values()) {
            Entry e = entryOrNull(rec);
            if (e != null) {
                out.add(e);
            }
        }
        return out;
    }

    /** The newest matching events between two times, up to the limit and in the order they arrived. */
    public List<Entry> search(Instant from, Instant to, Predicate<Map<String, Object>> filter, int limit)
            throws IOException {
        List<Entry> out = new ArrayList<>();
        LocalDate first = LocalDate.ofInstant(from, ZoneOffset.UTC);
        LocalDate last = LocalDate.ofInstant(to, ZoneOffset.UTC);
        for (LocalDate d = last; !d.isBefore(first) && out.size() < limit; d = d.minusDays(1)) {
            Path f = logDir.resolve(d + ".jsonl");
            if (!java.nio.file.Files.exists(f)) {
                continue;
            }
            java.util.ArrayDeque<Entry> newest = new java.util.ArrayDeque<>();
            try (BufferedReader r = reader(f)) {
                String line;
                while ((line = r.readLine()) != null) {
                    try {
                        Map<String, Object> rec = Json.parseObject(line);
                        Instant t = Instant.parse(Json.str(rec, "received", ""));
                        if (t.isBefore(from) || t.isAfter(to) || !filter.test(rec)) {
                            continue;
                        }
                        newest.add(entry(rec));
                        if (out.size() + newest.size() > limit) {
                            newest.removeFirst();
                        }
                    } catch (RuntimeException e) {
                        LOG.log(Level.FINE, "skipped bad history line", e);
                    }
                }
            }
            out.addAll(0, newest);
        }
        return out;
    }

    // Replaces characters it cannot decode, so one damaged line does not end the search.
    private static BufferedReader reader(Path file) throws IOException {
        return new BufferedReader(new java.io.InputStreamReader(java.nio.file.Files.newInputStream(file), StandardCharsets.UTF_8));
    }

    /** Deletes daily logs older than the retention period. */
    public void prune() throws IOException {
        expireLatest();
        int days = config.get().historyDays;
        LocalDate cut = LocalDate.now(ZoneOffset.UTC).minusDays(Math.max(days, 0));
        try (DirectoryStream<Path> ds = java.nio.file.Files.newDirectoryStream(logDir, "*.jsonl")) {
            for (Path p : ds) {
                String n = p.getFileName().toString().replace(".jsonl", "");
                try {
                    if (LocalDate.parse(n).isBefore(cut)) {
                        java.nio.file.Files.delete(p);
                    }
                } catch (java.time.format.DateTimeParseException e) {
                    LOG.fine("ignoring " + p);
                }
            }
        }
    }

    /** Drops the newest event of each uid once it is stale and past the retention period for its kind. */
    private int expireLatest() {
        int days = config.get().historyDays;
        int chatDays = config.get().geochatDays;
        int removed = 0;
        for (Map<String, Object> rec : latest.values()) {
            Entry e = entryOrNull(rec);
            if (e == null) {
                removed += latest.delete(Json.str(rec, "uid", "")) ? 1 : 0;
                continue;
            }
            boolean chat = e.event().type.startsWith("b-t-f");
            int keep = chat && chatDays > 0 ? chatDays : days;
            Instant now = Instant.now();
            boolean old = keep > 0 && e.received().isBefore(now.minus(java.time.Duration.ofDays(keep)));
            if (old && (chat || e.event().isStale(now)) && latest.delete(e.event().uid)) {
                removed++;
            }
        }
        return removed;
    }

    /** Removes GeoChat lines from daily logs older than the given days and returns how many went. */
    public int purgeChat(int days) throws IOException {
        if (days <= 0) {
            return 0;
        }
        LocalDate cut = LocalDate.now(ZoneOffset.UTC).minusDays(days);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        int removed = 0;
        try (DirectoryStream<Path> ds = java.nio.file.Files.newDirectoryStream(logDir, "*.jsonl")) {
            for (Path p : ds) {
                LocalDate d;
                try {
                    d = LocalDate.parse(p.getFileName().toString().replace(".jsonl", ""));
                } catch (java.time.format.DateTimeParseException e) {
                    continue;
                }
                if (!d.isBefore(cut) || d.equals(today) || chatPurged.contains(p.getFileName().toString())) {
                    continue;
                }
                removed += removeChat(p);
                chatPurged.add(p.getFileName().toString());
            }
        }
        return removed;
    }

    // Copies a daily log without its chat, line by line because a busy day does not fit in memory.
    private static int removeChat(Path log) throws IOException {
        Path tmp = log.resolveSibling(log.getFileName() + ".tmp");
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
        if (removed > 0) {
            java.nio.file.Files.move(tmp, log, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } else {
            java.nio.file.Files.delete(tmp);
        }
        return removed;
    }

    @Override
    public synchronized void close() throws IOException {
        if (out != null) {
            out.close();
            out = null;
        }
        latest.close();
    }
}
