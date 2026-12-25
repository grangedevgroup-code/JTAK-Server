package org.jtak.store;

import org.jtak.util.Json;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/** A keyed set of JSON objects kept in memory and persisted as an append-only log. */
public final class Collection {
    private static final Logger LOG = Logger.getLogger(Collection.class.getName());

    private final Path path;
    private final Map<String, Map<String, Object>> data = new LinkedHashMap<>();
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

    public Collection(Path path) throws IOException {
        this.path = path;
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
            for (String line : new String(Files.readAllBytes(path), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    Map<String, Object> rec = Json.parseObject(line);
                    String k = Json.str(rec, "k", "");
                    if (k.isEmpty()) {
                        skipped++;
                    } else if (Json.bool(rec, "d", false)) {
                        data.remove(k);
                    } else {
                        data.put(k, Json.obj(rec, "v"));
                    }
                    writes++;
                } catch (Json.ParseException e) {
                    skipped++;
                }
            }
            if (skipped > 0) {
                LOG.warning("skipped " + skipped + " damaged records in " + path);
            }
        }
        compact();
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
        Map<String, Object> v = data.get(key);
        return v == null ? null : copy(v);
    }

    public synchronized boolean has(String key) {
        return data.containsKey(key);
    }

    public synchronized List<Map<String, Object>> values() {
        List<Map<String, Object>> out = new ArrayList<>(data.size());
        for (Map<String, Object> v : data.values()) {
            out.add(copy(v));
        }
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
        data.remove(key);
        data.put(key, v);
        try {
            append(Json.map("k", key, "v", v));
        } finally {
            changed(key, v, false);
        }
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
        if (data.remove(key) == null) {
            return false;
        }
        try {
            append(Json.map("k", key, "d", true));
        } finally {
            changed(key, null, true);
        }
        return true;
    }

    private static Map<String, Object> copy(Map<String, Object> v) {
        return Json.parseObject(Json.write(v));
    }

    // A change that cannot be saved stays in memory and is saved with the next one.
    private void append(Map<String, Object> rec) {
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
            out.write(line(rec));
            writes++;
        } catch (IOException e) {
            behind = true;
            throw new UncheckedIOException(e);
        }
        if (writes > 1000 && writes > data.size() * 4) {
            try {
                compact();
            } catch (IOException e) {
                LOG.log(java.util.logging.Level.WARNING, "could not compact " + path + "; free some disk space", e);
            }
        }
    }

    private static byte[] line(Map<String, Object> rec) {
        return (Json.write(rec) + "\n").getBytes(StandardCharsets.UTF_8);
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
        behind = false;
        out = openForAppend();
    }

    private void writeAll(Path tmp) throws IOException {
        try (FileOutputStream file = new FileOutputStream(tmp.toFile()); OutputStream w = new BufferedOutputStream(file)) {
            for (Map.Entry<String, Map<String, Object>> e : data.entrySet()) {
                w.write(line(Json.map("k", e.getKey(), "v", e.getValue())));
            }
            w.flush();
            // Without this a power cut after the move can leave an empty file.
            file.getFD().sync();
        }
    }

    public synchronized void close() throws IOException {
        if (behind && !closed) {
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
        if (!closed) {
            closed = true;
            OPEN.decrementAndGet();
            OWNED.remove(owned(path));
            Map<String, Collection> m = BY_DIR.get(dirKey(path));
            if (m != null) {
                m.remove(name(), this);
            }
        }
    }
}
