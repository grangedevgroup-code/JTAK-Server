package org.jtak.store;

import org.jtak.util.Json;

import java.io.BufferedWriter;
import java.io.IOException;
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
    private static final java.util.concurrent.atomic.AtomicInteger OPEN = new java.util.concurrent.atomic.AtomicInteger();

    private BufferedWriter out;
    private boolean closed;
    private int writes;
    private int skipped;

    public Collection(Path path) throws IOException {
        this.path = path;
        Files.createDirectories(path.getParent());
        if (Files.exists(path)) {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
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
        OPEN.incrementAndGet();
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
        append(Json.map("k", key, "v", v));
    }

    /** Reads, changes and writes back one record in a single step, starting from an empty record when missing. */
    public synchronized void update(String key, java.util.function.UnaryOperator<Map<String, Object>> change) {
        Map<String, Object> cur = get(key);
        put(key, change.apply(cur == null ? new java.util.LinkedHashMap<>() : new java.util.LinkedHashMap<>(cur)));
    }

    public synchronized boolean delete(String key) {
        if (data.remove(key) == null) {
            return false;
        }
        append(Json.map("k", key, "d", true));
        return true;
    }

    private static Map<String, Object> copy(Map<String, Object> v) {
        return Json.parseObject(Json.write(v));
    }

    private void append(Map<String, Object> rec) {
        try {
            out.write(Json.write(rec));
            out.write('\n');
            out.flush();
            writes++;
            if (writes > 1000 && writes > data.size() * 4) {
                compact();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Rewrites the log with only the live records. */
    public synchronized void compact() throws IOException {
        if (out != null) {
            out.close();
        }
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, Map<String, Object>> e : data.entrySet()) {
                w.write(Json.write(Json.map("k", e.getKey(), "v", e.getValue())));
                w.write('\n');
            }
        }
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        writes = data.size();
        out = Files.newBufferedWriter(path, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    }

    public synchronized void close() throws IOException {
        if (out != null) {
            out.close();
            out = null;
        }
        if (!closed) {
            closed = true;
            OPEN.decrementAndGet();
        }
    }
}
