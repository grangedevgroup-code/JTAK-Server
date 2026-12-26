package org.jtak.util;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Keeps what one class logs until it is closed. */
public final class KeptLog extends Handler implements AutoCloseable {
    /** The level, the text and the message of the failure, if there is one, of every entry. */
    public final List<String> lines = new CopyOnWriteArrayList<>();
    private final Logger log;

    public KeptLog(Class<?> of) {
        log = Logger.getLogger(of.getName());
        log.addHandler(this);
        log.setLevel(Level.ALL);
    }

    /** True when an entry has this text. */
    public boolean has(String part) {
        return count(part) > 0;
    }

    /** How many entries have this text. */
    public long count(String part) {
        return lines.stream().filter(l -> l.contains(part)).count();
    }

    @Override
    public void publish(LogRecord entry) {
        Throwable failure = entry.getThrown();
        lines.add(entry.getLevel() + " " + entry.getMessage() + (failure == null ? "" : " " + failure.getMessage()));
    }

    @Override
    public void flush() {
        // Every line is kept as soon as it arrives.
    }

    @Override
    public void close() {
        log.removeHandler(this);
        log.setLevel(null);
    }
}
