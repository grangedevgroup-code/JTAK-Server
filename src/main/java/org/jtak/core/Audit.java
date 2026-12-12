package org.jtak.core;

import org.jtak.util.Json;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

// Appends security events as JSON lines to one owner-only file per month that the server never prunes.
public final class Audit {
    private static final Logger LOG = Logger.getLogger(Audit.class.getName());
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC);
    private static final ThreadLocal<String[]> CONTEXT = new ThreadLocal<>();
    private static final int ACTOR = 0;
    private static final int FROM = 1;

    private final Path dir;
    private String month = "";
    private FileChannel out;

    public Audit(Path dir) {
        this.dir = dir;
    }

    // Names the account and address that this thread's events come from until the context is cleared.
    public static void context(String actor, String from) {
        CONTEXT.set(new String[] {actor == null ? "" : actor, from == null ? "" : from});
    }

    // Names the account acting on this thread, keeping the address already set.
    public static void actor(String actor) {
        String[] c = CONTEXT.get();
        context(actor, c == null ? "" : c[FROM]);
    }

    public static void clearContext() {
        CONTEXT.remove();
    }

    // Records an event with its details, which must never include a password, key or token.
    public void record(String event, Map<String, Object> detail) {
        String[] c = CONTEXT.get();
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("time", Instant.now().toString());
        line.put("event", event);
        line.put("actor", c == null || c[ACTOR].isEmpty() ? "server" : c[ACTOR]);
        line.put("from", c == null ? "" : c[FROM]);
        line.putAll(detail);
        write(Json.write(line) + "\n");
    }

    // Records an event that has no details besides who and where.
    public void record(String event) {
        record(event, Map.of());
    }

    private synchronized void write(String line) {
        try {
            String now = MONTH.format(Instant.now());
            if (out == null || !now.equals(month)) {
                open(now);
            }
            ByteBuffer b = ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8));
            while (b.hasRemaining()) {
                out.write(b);
            }
            out.force(false);
        } catch (IOException e) {
            LOG.log(Level.SEVERE, "could not write the audit log in " + dir + ": " + line.strip(), e);
        }
    }

    private void open(String now) throws IOException {
        close();
        Path file = dir.resolve("audit-" + now + ".jsonl");
        if (!Files.exists(file)) {
            org.jtak.util.PrivateFiles.write(file, new byte[0]);
        }
        out = FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        month = now;
    }

    // The folder that holds the monthly audit files.
    public Path dir() {
        return dir;
    }

    public synchronized void close() {
        if (out != null) {
            try {
                out.close();
            } catch (IOException e) {
                LOG.log(Level.FINE, "could not close the audit log", e);
            }
            out = null;
        }
    }
}
