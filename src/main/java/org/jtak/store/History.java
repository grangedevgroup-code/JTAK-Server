package org.jtak.store;

import org.jtak.Config;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.util.Xml;
import org.jtak.util.Json;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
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

    private final Collection latest;
    private final Path logDir;
    private final Supplier<Config> config;
    private LocalDate day;
    private final Set<String> chatPurged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private BufferedWriter out;

    public History(Path dir, Supplier<Config> config) throws IOException {
        this.latest = new Collection(dir.resolve("latest-events.jsonl"));
        this.logDir = dir.resolve("history");
        this.config = config;
        java.nio.file.Files.createDirectories(logDir);
    }

    /** One stored event with the groups it was written to. */
    public record Entry(CotEvent event, Set<String> groups, Instant received) {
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
        Map<String, Object> rec = Json.map("uid", e.uid, "type", e.type, "groups", new ArrayList<>(m.groups),
                "received", now.toString(), "xml", e.toXmlString());
        latest.put(e.uid, rec);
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
                    out = java.nio.file.Files.newBufferedWriter(logDir.resolve(today + ".jsonl"),
                            StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
                out.write(Json.write(rec));
                out.write('\n');
                out.flush();
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "could not write history", ex);
            }
        }
    }

    /** Drops the item a delete message names when the sender shares a group with it. */
    private void deleted(Message m) {
        Xml link = m.event.detail.child("link");
        String target = link == null ? "" : link.attr("uid");
        if (target.isEmpty() || target.equals(m.event.uid)) {
            return;
        }
        Map<String, Object> rec = latest.get(target);
        if (rec != null && !java.util.Collections.disjoint(Json.strings(rec, "groups"), m.groups)) {
            latest.delete(target);
        }
    }

    private static Entry entry(Map<String, Object> rec) {
        return new Entry(CotEvent.parse(Json.str(rec, "xml", "")), Set.copyOf(Json.strings(rec, "groups")),
                Instant.parse(Json.str(rec, "received", Instant.EPOCH.toString())));
    }

    public Entry latest(String uid) {
        Map<String, Object> rec = latest.get(uid);
        return rec == null ? null : entry(rec);
    }

    /** Drops the latest event for a uid so it no longer lists, returning false when there was none. */
    public boolean forget(String uid) {
        return latest.delete(uid);
    }

    public List<Entry> latestAll() {
        List<Entry> out = new ArrayList<>();
        for (Map<String, Object> rec : latest.values()) {
            try {
                out.add(entry(rec));
            } catch (RuntimeException e) {
                LOG.log(Level.FINE, "skipped bad history record", e);
            }
        }
        return out;
    }

    /** Scans the daily logs between two times for matching events, newest last. */
    public List<Entry> search(Instant from, Instant to, Predicate<Map<String, Object>> filter, int limit)
            throws IOException {
        List<Entry> out = new ArrayList<>();
        LocalDate first = LocalDate.ofInstant(from, ZoneOffset.UTC);
        LocalDate last = LocalDate.ofInstant(to, ZoneOffset.UTC);
        synchronized (this) {
            if (this.out != null) {
                this.out.flush();
            }
        }
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            Path f = logDir.resolve(d + ".jsonl");
            if (!java.nio.file.Files.exists(f)) {
                continue;
            }
            try (BufferedReader r = java.nio.file.Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                String line;
                while ((line = r.readLine()) != null) {
                    try {
                        Map<String, Object> rec = Json.parseObject(line);
                        Instant t = Instant.parse(Json.str(rec, "received", ""));
                        if (t.isBefore(from) || t.isAfter(to) || !filter.test(rec)) {
                            continue;
                        }
                        out.add(entry(rec));
                        if (out.size() >= limit) {
                            return out;
                        }
                    } catch (RuntimeException e) {
                        LOG.log(Level.FINE, "skipped bad history line", e);
                    }
                }
            }
        }
        return out;
    }

    /** Deletes daily logs older than the retention period. */
    public void prune() throws IOException {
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
                List<String> keep = new ArrayList<>();
                int n = 0;
                for (String line : java.nio.file.Files.readAllLines(p, StandardCharsets.UTF_8)) {
                    if (line.contains("\"type\":\"b-t-f")) {
                        n++;
                    } else {
                        keep.add(line);
                    }
                }
                if (n > 0) {
                    Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
                    java.nio.file.Files.write(tmp, keep, StandardCharsets.UTF_8);
                    java.nio.file.Files.move(tmp, p, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                }
                chatPurged.add(p.getFileName().toString());
                removed += n;
            }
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
