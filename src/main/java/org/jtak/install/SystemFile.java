package org.jtak.install;

import org.jtak.util.PrivateFiles;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/** Changes single lines of a system's own text files and leaves every other byte alone, whatever encoding the file uses. */
final class SystemFile {
    private SystemFile() {
    }

    /** The lines of a file, where characters outside ASCII only stand for their bytes. */
    static List<String> lines(Path file) throws IOException {
        return Files.exists(file) ? Files.readAllLines(file, StandardCharsets.ISO_8859_1) : List.of();
    }

    /** Adds lines at the end, ending the last line first when it is open. */
    static void append(Path file, String... lines) throws IOException {
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        text.writeBytes(Files.readAllBytes(file));
        if (text.size() > 0 && text.toByteArray()[text.size() - 1] != '\n') {
            text.write('\n');
        }
        for (String line : lines) {
            text.writeBytes((line + "\n").getBytes(StandardCharsets.UTF_8));
        }
        PrivateFiles.update(file, text.toByteArray());
    }

    static void removeLines(Path file, Predicate<String> unwanted) throws IOException {
        StringBuilder kept = new StringBuilder();
        for (String line : lines(file)) {
            if (!unwanted.test(line)) {
                kept.append(line).append('\n');
            }
        }
        PrivateFiles.update(file, kept.toString().getBytes(StandardCharsets.ISO_8859_1));
    }
}
