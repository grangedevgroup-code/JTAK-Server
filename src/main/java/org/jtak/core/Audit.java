package org.jtak.core;

import org.jtak.util.Closing;
import org.jtak.util.Json;
import org.jtak.util.LineFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.InstantSource;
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
    private static final ThreadLocal<String[]> CONTEXT = ThreadLocal.withInitial(() -> new String[] {"", ""});
    private static final int ACTOR = 0;
    private static final int FROM = 1;

    InstantSource clock = InstantSource.system();
    private final Path dir;
    private String month = "";
    private LineFile out;

    public Audit(Path dir) {
        this.dir = dir;
    }

    // Names the account and address that this thread's events come from until the context is cleared.
    public static void context(String actor, String from) {
        CONTEXT.set(new String[] {actor, from});
    }

    // Names the account acting on this thread, keeping the address already set.
    public static void actor(String actor) {
        context(actor, CONTEXT.get()[FROM]);
    }

    public static void clearContext() {
        CONTEXT.remove();
    }

    // Records an event with its details, which must never include a password, key or token.
    public void record(String event, Map<String, Object> detail) {
        String[] c = CONTEXT.get();
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("time", clock.instant().toString());
        line.put("event", event);
        line.put("actor", c[ACTOR].isEmpty() ? "server" : c[ACTOR]);
        line.put("from", c[FROM]);
        line.putAll(detail);
        write(Json.write(line));
    }

    private synchronized void write(String line) {
        try {
            String now = MONTH.format(clock.instant());
            if (out == null || !now.equals(month)) {
                open(now);
            }
            out.append(line);
            out.force();
        } catch (IOException e) {
            LOG.log(Level.SEVERE, "could not write the audit log in " + dir + "; free some disk space: " + line, e);
        }
    }

    private void open(String now) throws IOException {
        close();
        Path file = dir.resolve("audit-" + now + ".jsonl");
        if (!Files.exists(file)) {
            org.jtak.util.PrivateFiles.write(file, new byte[0]);
        }
        out = new LineFile(file);
        month = now;
    }

    // The folder that holds the monthly audit files.
    public Path dir() {
        return dir;
    }

    public synchronized void close() {
        Closing.quietly(out);
        out = null;
    }
}
