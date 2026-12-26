package org.jtak.util;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Keeps the most recent log lines in memory for the dashboard. */
public final class LogBuffer extends Handler {
    private static final LogBuffer INSTANCE = new LogBuffer(2000);
    private final Deque<Map<String, Object>> lines = new ArrayDeque<>();
    private final int max;
    private long seq;

    LogBuffer(int max) {
        this.max = max;
        setLevel(Level.INFO);
    }

    public static LogBuffer install() {
        Logger root = Logger.getLogger("");
        for (Handler h : root.getHandlers()) {
            if (h == INSTANCE) {
                return INSTANCE;
            }
        }
        root.addHandler(INSTANCE);
        return INSTANCE;
    }

    public static LogBuffer get() {
        return INSTANCE;
    }

    @Override
    public synchronized void publish(LogRecord r) {
        if (!isLoggable(r)) {
            return;
        }
        String msg = r.getMessage();
        if (r.getThrown() != null) {
            msg = msg + ": " + r.getThrown();
        }
        lines.addLast(Json.map("seq", ++seq, "time", Instant.ofEpochMilli(r.getMillis()).toString(),
                "level", r.getLevel().getName(), "source", shortName(r.getLoggerName()), "message", msg));
        while (lines.size() > max) {
            lines.removeFirst();
        }
    }

    private static String shortName(String n) {
        if (n == null) {
            return "";
        }
        int dot = n.lastIndexOf('.');
        return dot < 0 ? n : n.substring(dot + 1);
    }

    /** The sequence number of the newest line, or 0 before the first one. */
    public synchronized long last() {
        return seq;
    }

    /** Lines after the given sequence number, oldest first. */
    public synchronized List<Map<String, Object>> since(long after, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            if (Json.num(l, "seq", 0) > after) {
                out.add(l);
            }
        }
        return out.size() > limit ? out.subList(out.size() - limit, out.size()) : out;
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
    }
}
