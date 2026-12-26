package org.jtak.media;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.jtak.util.Json;
import org.jtak.util.LineFile;

/** Lists the pictures of an unfinished recording, so that a server that was killed can still save it at its next start. */
final class RecordingIndex implements Closeable {
    private static final String SUFFIX = ".index";
    private final Path file;
    private final LineFile lines;

    /** What an index says about the recording it belongs to, with the size, duration and kind of each picture. */
    record Contents(String fileName, Live.Picture picture, Map<String, Object> details, List<long[]> pictures) {
    }

    /** Opens the index of a working file. */
    RecordingIndex(Path working) throws IOException {
        file = of(working);
        lines = new LineFile(file);
    }

    Path file() {
        return file;
    }

    // Keeps the ending of the working file, by which unfinished files are recognized.
    private static Path of(Path working) {
        String name = working.getFileName().toString();
        int end = name.lastIndexOf('.');
        return working.resolveSibling(name.substring(0, end) + SUFFIX + name.substring(end));
    }

    static boolean isIndex(Path p) {
        String name = p.getFileName().toString();
        return name.contains(SUFFIX + ".");
    }

    static boolean existsFor(Path working) {
        return Files.exists(of(working));
    }

    /** Writes what a recording needs besides its pictures. */
    void begin(String fileName, Live.Picture picture, Map<String, Object> details) throws IOException {
        Base64.Encoder text = Base64.getEncoder();
        lines.append(Json.write(Json.map("file", fileName, "sps", text.encodeToString(picture.sps()), "pps", text.encodeToString(picture.pps()), "details", details)));
    }

    /** Adds pictures whose data is already in the working file. */
    void add(List<long[]> pictures) throws IOException {
        lines.append(pictures.stream().map(p -> p[0] + "," + p[1] + "," + p[2]).collect(Collectors.joining(";")));
    }

    /** Reads the index of a working file up to its first damaged line, which a power cut can leave at the end. */
    static Contents read(Path working) throws IOException {
        String text = new String(Files.readAllBytes(of(working)), StandardCharsets.UTF_8);
        List<String> whole = text.substring(0, text.lastIndexOf('\n') + 1).lines().toList();
        if (whole.isEmpty()) {
            throw new IOException("nothing was recorded yet");
        }
        Map<String, Object> head = Json.parseObject(whole.getFirst());
        byte[] sps = Base64.getDecoder().decode(Json.str(head, "sps", ""));
        byte[] pps = Base64.getDecoder().decode(Json.str(head, "pps", ""));
        List<long[]> pictures = new ArrayList<>();
        for (String line : whole.subList(1, whole.size())) {
            List<long[]> more = parse(line);
            if (more.isEmpty()) {
                break;
            }
            pictures.addAll(more);
        }
        return new Contents(Json.str(head, "file", ""), new Live.Picture(sps, pps, H264.parseSps(sps)), Json.obj(head, "details"), pictures);
    }

    // The pictures of one line, or none when the line is damaged.
    private static List<long[]> parse(String line) {
        if (!line.matches("\\d{1,10},\\d{1,10},[01](;\\d{1,10},\\d{1,10},[01])*")) {
            return List.of();
        }
        List<long[]> pictures = new ArrayList<>();
        for (String picture : line.split(";")) {
            String[] values = picture.split(",");
            pictures.add(new long[] {Long.parseLong(values[0]), Long.parseLong(values[1]), Long.parseLong(values[2])});
        }
        return pictures;
    }

    @Override
    public void close() throws IOException {
        lines.close();
        Files.deleteIfExists(file);
    }
}
