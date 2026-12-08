package org.jtak.store;

import org.jtak.Config;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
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
public final class History {
    private static final Logger LOG = Logger.getLogger(History.class.getName());

    private final Collection latest;
    private final Path logDir;
    private final Supplier<Config> config;
    private LocalDate day;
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

    private static Entry entry(Map<String, Object> rec) {
        return new Entry(CotEvent.parse(Json.str(rec, "xml", "")), Set.copyOf(Json.strings(rec, "groups")),
                Instant.parse(Json.str(rec, "received", Instant.EPOCH.toString())));
    }

    public Entry latest(String uid) {
        Map<String, Object> rec = latest.get(uid);
        return rec == null ? null : entry(rec);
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

    public synchronized void close() throws IOException {
        if (out != null) {
            out.close();
            out = null;
        }
        latest.close();
    }
}
