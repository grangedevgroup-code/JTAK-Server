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
        if (this.file.getParent() != null) {
            Files.createDirectories(this.file.getParent());
        }
        open();
    }

    private void open() throws IOException {
        out = Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        size = Files.size(file);
    }

    // A log that cannot be rotated keeps growing, so no message is lost.
    private void tryToRotate() {
        try {
            rotate();
        } catch (IOException e) {
            reportError("could not start a new log file", e, ErrorManager.GENERIC_FAILURE);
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
        try {
            byte[] b = getFormatter().format(r).getBytes(StandardCharsets.UTF_8);
            if (size > 0 && size + b.length > limit) {
                tryToRotate();
            }
            out.write(b);
            out.flush();
            size += b.length;
        } catch (IOException | UncheckedIOException e) {
            reportError("could not write the log file", e, ErrorManager.WRITE_FAILURE);
        }
    }

    @Override
    public synchronized void flush() {
        try {
            if (out != null) {
                out.flush();
            }
        } catch (IOException e) {
            reportError("could not flush the log file", e, ErrorManager.FLUSH_FAILURE);
        }
    }

    @Override
    public synchronized void close() {
        try {
            if (out != null) {
                out.close();
                out = null;
            }
        } catch (IOException e) {
            reportError("could not close the log file", e, ErrorManager.CLOSE_FAILURE);
        }
    }
}
