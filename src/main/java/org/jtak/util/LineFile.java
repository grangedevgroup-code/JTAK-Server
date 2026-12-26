package org.jtak.util;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Appends lines to a file, starting a new line after one that a power cut or a full disk left unfinished. */
public final class LineFile implements Closeable {
    private final FileChannel out;
    private boolean isLineCut;

    /** Opens a file for more lines, creating it when it is missing. */
    public LineFile(Path file) throws IOException {
        isLineCut = endsInsideALine(file);
        out = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static boolean endsInsideALine(Path path) throws IOException {
        if (!Files.exists(path)) {
            return false;
        }
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
            if (file.length() == 0) {
                return false;
            }
            file.seek(file.length() - 1);
            return file.read() != '\n';
        }
    }

    /** Adds one line, which must not hold a line break itself. */
    public void append(String line) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(((isLineCut ? "\n" : "") + line + "\n").getBytes(StandardCharsets.UTF_8));
        try {
            while (bytes.hasRemaining()) {
                out.write(bytes);
            }
        } finally {
            if (bytes.position() > 0) {
                isLineCut = bytes.get(bytes.position() - 1) != '\n';
            }
        }
    }

    /** Waits until every line is on the disk, so that a power cut cannot take it away. */
    public void force() throws IOException {
        out.force(false);
    }

    @Override
    public void close() throws IOException {
        out.close();
    }
}
