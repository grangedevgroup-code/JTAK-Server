package org.jtak.store;

import org.jtak.util.Json;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.stream.Stream;

/** A keyed set of JSON objects kept in memory and persisted as an append-only log. */
public final class Collection {
    private static final Logger LOG = Logger.getLogger(Collection.class.getName());

    private static final int CLEANED_FROM_WRITES = 1000;
    private static final long CLEANED_FROM_BYTES = 64L << 20;
    // How many times larger than its live records a file may become.
    private static final int CLEANED_AT_FACTOR = 4;
    // About what a record takes in memory besides its text.
    private static final int RECORD_BYTES = 1 << 10;
    // Room is made for a tenth of the limit at once, so that a full collection does not look for old records at every change.
    private static final int SHARE_FREED = 10;
    private static final Limit NO_LIMIT = new Limit(Long.MAX_VALUE, record -> false);

    /** A record that never changes once it is stored, with the length of its line in the file. */
    private record Kept(Map<String, Object> value, int bytes) {
    }

    /** About how much memory the records may take before the oldest are dropped, and which records go only when no others are left. */
    public record Limit(long bytes, Predicate<Map<String, Object>> isDroppedLast) {
    }

    private final Limit limit;
    private final Path path;
    // The record that changed longest ago comes first.
    private final Map<String, Kept> data = new LinkedHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger OPEN =
            new java.util.concurrent.atomic.AtomicInteger();

    /** Called after a local write to a collection, for replication between cluster nodes. */
    public interface ChangeHook {
        void changed(String collection, String key, Map<String, Object> value, boolean deleted);
    }

    private static final Map<Path, Map<String, Collection>> BY_DIR = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<Path, ChangeHook> HOOKS = new java.util.concurrent.ConcurrentHashMap<>();
    // The files an open collection owns, since a second one would compact the file out from under the first.
    private static final java.util.Set<Path> OWNED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Boolean> REMOTE = ThreadLocal.withInitial(() -> false);

    private OutputStream out;
    // Set when a write failed, so the next one saves everything from memory again.
    private boolean behind;
    private boolean closed;
    private int writes;
    private int skipped;
    private long liveBytes;
    private long fileBytes;

    public Collection(Path path) throws IOException {
        this(path, NO_LIMIT);
    }

    public Collection(Path path, Limit limit) throws IOException {
        this.path = path;
        this.limit = limit;
        if (!OWNED.add(owned(path))) {
            throw new IllegalStateException(path + " is already open in this program");
        }
        try {
            load();
        } catch (IOException | RuntimeException e) {
            OWNED.remove(owned(path));
            throw e;
        }
        OPEN.incrementAndGet();
        BY_DIR.computeIfAbsent(dirKey(path), k -> new java.util.concurrent.ConcurrentHashMap<>()).put(name(), this);
    }

    private static Path owned(Path p) {
        return p.toAbsolutePath().normalize();
    }

    // Reads the file into memory and rewrites it without the replaced and deleted records.
    private void load() throws IOException {
        Files.createDirectories(path.getParent());
        if (Files.exists(path)) {
            // Decoding this way replaces a character that a power cut left half written.
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(Files.newInputStream(path), StandardCharsets.UTF_8))) {
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    if (!line.isBlank()) {
                        load(line);
                    }
                }
            }
            if (skipped > 0) {
                LOG.warning("skipped " + skipped + " damaged records in " + path);
            }
        }
        try {
            compact();
        } catch (IOException e) {
            // A full disk must not keep the server from starting, but a folder that cannot be written to at all must.
            if (!Files.isWritable(path.getParent())) {
                throw e;
            }
            behind = true;
            LOG.log(java.util.logging.Level.WARNING, "could not save " + path + "; free some disk space", e);
        }
    }

    private void load(String line) {
        try {
            Map<String, Object> rec = Json.parseObject(line);
            String k = Json.str(rec, "k", "");
            if (k.isEmpty()) {
                skipped++;
            } else if (Json.bool(rec, "d", false)) {
                remove(k);
            } else {
                keep(k, new Kept(Json.obj(rec, "v"), line.getBytes(StandardCharsets.UTF_8).length + 1));
                makeRoom(k);
            }
            writes++;
        } catch (Json.ParseException e) {
            skipped++;
        }
    }

    private void keep(String key, Kept record) {
        remove(key);
        data.put(key, record);
        liveBytes += record.bytes();
    }

    private boolean remove(String key) {
        Kept old = data.remove(key);
        if (old != null) {
            liveBytes -= old.bytes();
        }
        return old != null;
    }

    /** About how many bytes the records take in memory. */
    public synchronized long memory() {
        return liveBytes + (long) data.size() * RECORD_BYTES;
    }

    // Drops what changed longest ago once the records take too much memory, and returns the keys of what went.
    private List<String> makeRoom(String newest) {
        List<String> gone = new ArrayList<>();
        if (memory() > limit.bytes()) {
            dropOldest(record -> !limit.isDroppedLast().test(record), newest, gone);
            dropOldest(record -> true, newest, gone);
            LOG.info("dropped the " + gone.size() + " oldest records of " + path + " because they take too much memory");
        }
        return gone;
    }

    private void dropOldest(Predicate<Map<String, Object>> which, String newest, List<String> gone) {
        long wanted = limit.bytes() - limit.bytes() / SHARE_FREED;
        Iterator<Map.Entry<String, Kept>> oldest = data.entrySet().iterator();
        while (memory() > wanted && oldest.hasNext()) {
            Map.Entry<String, Kept> next = oldest.next();
            if (!next.getKey().equals(newest) && which.test(next.getValue().value())) {
                oldest.remove();
                liveBytes -= next.getValue().bytes();
                gone.add(next.getKey());
            }
        }
    }

    private static Path dirKey(Path p) {
        return p.toAbsolutePath().normalize().getParent();
    }

    /** The file name this collection is known by between cluster nodes. */
    public String name() {
        return path.getFileName().toString();
    }

    /** The open collection with this file name in a data folder, or null. */
    public static Collection find(Path dbDir, String name) {
        Map<String, Collection> m = BY_DIR.get(dbDir.toAbsolutePath().normalize());
        return m == null ? null : m.get(name);
    }

    /** Sets or clears the hook told about local writes to collections in this folder. */
    public static void hook(Path dbDir, ChangeHook h) {
        if (h == null) {
            HOOKS.remove(dbDir.toAbsolutePath().normalize());
        } else {
            HOOKS.put(dbDir.toAbsolutePath().normalize(), h);
        }
    }

    /** Writes a change that came from another node without reporting it back as a local change. */
    public void applyRemote(String key, Map<String, Object> value, boolean deleted) {
        REMOTE.set(true);
        try {
            if (deleted) {
                delete(key);
            } else {
                put(key, value);
            }
        } finally {
            REMOTE.set(false);
        }
    }

    private void changed(String key, Map<String, Object> value, boolean deleted) {
        if (REMOTE.get()) {
            return;
        }
        ChangeHook h = HOOKS.get(dirKey(path));
        if (h != null) {
            try {
                h.changed(name(), key, value, deleted);
            } catch (RuntimeException e) {
                LOG.log(java.util.logging.Level.WARNING, "replication hook failed for " + name(), e);
            }
        }
    }

    /** Number of collections opened in this process and not yet closed. */
    public static int openCount() {
        return OPEN.get();
    }

    public synchronized Map<String, Object> get(String key) {
        Kept found = data.get(key);
        return found == null ? null : copy(found.value());
    }

    public synchronized boolean has(String key) {
        return data.containsKey(key);
    }

    public synchronized List<Map<String, Object>> values() {
        List<Map<String, Object>> out = new ArrayList<>(data.size());
        for (Kept record : data.values()) {
            out.add(copy(record.value()));
        }
        return out;
    }

    /** Copies of every record, each made when it is read, so that a large collection does not take its memory twice. */
    public Stream<Map<String, Object>> stream() {
        List<Kept> now;
        synchronized (this) {
            now = new ArrayList<>(data.values());
        }
        return now.stream().map(record -> copy(record.value()));
    }

    /** A copy of every record with its key. */
    public synchronized Map<String, Map<String, Object>> entries() {
        Map<String, Map<String, Object>> out = new java.util.LinkedHashMap<>();
        data.forEach((key, record) -> out.put(key, copy(record.value())));
        return out;
    }

    public synchronized List<String> keys() {
        return new ArrayList<>(data.keySet());
    }

    public synchronized int size() {
        return data.size();
    }

    public synchronized void put(String key, Map<String, Object> value) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("empty key");
        }
        Map<String, Object> v = copy(value);
        byte[] line = line(Json.map("k", key, "v", v));
        keep(key, new Kept(v, line.length));
        List<String> gone = makeRoom(key);
        try {
            append(line);
            gone.forEach(old -> append(deletion(old)));
        } finally {
            changed(key, v, false);
        }
    }

    /** Adds a record, or returns false when the key is taken. */
    public synchronized boolean putIfAbsent(String key, Map<String, Object> value) {
        if (has(key)) {
            return false;
        }
        put(key, value);
        return true;
    }

    /** Reads, changes and writes back one record in a single step, starting from an empty record when missing. */
    public synchronized void update(String key, java.util.function.UnaryOperator<Map<String, Object>> change) {
        Map<String, Object> cur = get(key);
        put(key, change.apply(cur == null ? new java.util.LinkedHashMap<>() : new java.util.LinkedHashMap<>(cur)));
    }

    /** Changes one record in a single step, or returns false when it is gone. */
    public synchronized boolean updateIfPresent(String key, java.util.function.UnaryOperator<Map<String, Object>> change) {
        if (!has(key)) {
            return false;
        }
        update(key, change);
        return true;
    }

    public synchronized boolean delete(String key) {
        if (!remove(key)) {
            return false;
        }
        try {
            append(deletion(key));
        } finally {
            changed(key, null, true);
        }
        return true;
    }

    private static Map<String, Object> copy(Map<String, Object> v) {
        return Json.parseObject(Json.write(v));
    }

    // A change that cannot be saved stays in memory and is saved with the next one.
    private void append(byte[] line) {
        if (closed) {
            throw new IllegalStateException("the data file " + path + " is closed; restart the server");
        }
        try {
            if (behind) {
                compact();
                return;
            }
            if (out == null) {
                out = openForAppend();
            }
            out.write(line);
            writes++;
            fileBytes += line.length;
        } catch (IOException e) {
            behind = true;
            throw new UncheckedIOException(e);
        }
        if (isMostlyOld()) {
            try {
                compact();
            } catch (IOException e) {
                LOG.log(java.util.logging.Level.WARNING, "could not compact " + path + "; free some disk space", e);
            }
        }
    }

    private boolean isMostlyOld() {
        return writes > CLEANED_FROM_WRITES && writes > data.size() * CLEANED_AT_FACTOR
                || fileBytes > CLEANED_FROM_BYTES && fileBytes > liveBytes * CLEANED_AT_FACTOR;
    }

    private static byte[] line(Map<String, Object> rec) {
        return (Json.write(rec) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] deletion(String key) {
        return line(Json.map("k", key, "d", true));
    }

    private OutputStream openForAppend() throws IOException {
        return Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Rewrites the log with only the live records. */
    public synchronized void compact() throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            writeAll(tmp);
            if (out != null) {
                out.close();
                out = null;
            }
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        writes = data.size();
        fileBytes = liveBytes;
        behind = false;
        out = openForAppend();
    }

    private void writeAll(Path tmp) throws IOException {
        try (FileOutputStream file = new FileOutputStream(tmp.toFile()); OutputStream w = new BufferedOutputStream(file)) {
            for (Map.Entry<String, Kept> e : data.entrySet()) {
                w.write(line(Json.map("k", e.getKey(), "v", e.getValue().value())));
            }
            w.flush();
            // Without this a power cut after the move can leave an empty file.
            file.getFD().sync();
        }
    }

    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        OPEN.decrementAndGet();
        OWNED.remove(owned(path));
        BY_DIR.get(dirKey(path)).remove(name(), this);
        if (behind) {
            try {
                compact();
            } catch (IOException e) {
                LOG.log(java.util.logging.Level.WARNING, "the last changes to " + path + " could not be saved; free some disk space", e);
            }
        }
        if (out != null) {
            out.close();
            out = null;
        }
    }
}
