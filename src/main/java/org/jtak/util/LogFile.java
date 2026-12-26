package org.jtak.util;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.logging.ErrorManager;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

/** A log handler that appends to exactly the named file and keeps a few older copies as name.1, name.2 and so on. */
public final class LogFile extends Handler {
    private final Path file;
    private final long limit;
    private final int keep;
    private OutputStream out;
    private long size;

    public LogFile(Path file, long limit, int keep) throws IOException {
        this.file = file.toAbsolutePath();
        this.limit = limit;
        this.keep = Math.max(0, keep);
        Files.createDirectories(this.file.getParent());
        open();
    }

    private void open() throws IOException {
        out = Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        size = Files.size(file);
    }

    // A log that cannot be rotated keeps growing, so no message is lost.
    private void tryToRotate() {
        attempt(this::rotate, "could not start a new log file", ErrorManager.GENERIC_FAILURE);
    }

    private interface FileAction {
        void run() throws IOException;
    }

    private void attempt(FileAction action, String problem, int kind) {
        try {
            action.run();
        } catch (IOException | UncheckedIOException e) {
            reportError(problem, e, kind);
        }
    }

    private void rotate() throws IOException {
        out.close();
        try {
            shift();
        } finally {
            open();
        }
    }

    private void shift() throws IOException {
        for (int k = keep; k >= 1; k--) {
            Path from = k == 1 ? file : file.resolveSibling(file.getFileName() + "." + (k - 1));
            Path to = file.resolveSibling(file.getFileName() + "." + k);
            if (Files.exists(from)) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        if (keep == 0) {
            Files.deleteIfExists(file);
        }
    }

    @Override
    public synchronized void publish(LogRecord r) {
        if (!isLoggable(r) || out == null) {
            return;
        }
        attempt(() -> write(getFormatter().format(r)), "could not write the log file", ErrorManager.WRITE_FAILURE);
    }

    private void write(String line) throws IOException {
        byte[] b = line.getBytes(StandardCharsets.UTF_8);
        if (size > 0 && size + b.length > limit) {
            tryToRotate();
        }
        out.write(b);
        size += b.length;
    }

    /** Does nothing, because every line goes straight to the file. */
    @Override
    public void flush() {
    }

    @Override
    public synchronized void close() {
        if (out != null) {
            attempt(out::close, "could not close the log file", ErrorManager.CLOSE_FAILURE);
            out = null;
        }
    }
}
