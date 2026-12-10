package org.jtak.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Runs a command with no input and a hard time limit, even when it leaves a daemon holding its output open. */
public final class Proc {
    private static final int MAX_OUTPUT_BYTES = 256 * 1024;

    private Proc() {
    }

    /** A finished command; code is -1 when it timed out. */
    public record Result(int code, String output) {
        public boolean ok() {
            return code == 0;
        }
    }

    /** The full path of a Windows system tool, so a same-named program in the working folder is never run instead. */
    public static String windowsTool(String name) {
        String root = System.getenv().getOrDefault("SystemRoot", "C:\\Windows");
        return root + "\\System32\\" + name + ".exe";
    }

    public static Result run(long seconds, List<String> cmd) throws IOException, InterruptedException {
        Path out = Files.createTempFile("jtak-proc", ".out");
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(out.toFile());
            pb.environment().put("ASSUME_ALWAYS_YES", "yes");
            pb.environment().put("DEBIAN_FRONTEND", "noninteractive");
            Process p = pb.start();
            p.getOutputStream().close();
            boolean done = p.waitFor(seconds, TimeUnit.SECONDS);
            if (!done) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
            String text = read(out);
            return done ? new Result(p.exitValue(), text) : new Result(-1, text + "\n(timed out)");
        } finally {
            Files.deleteIfExists(out);
        }
    }

    public static Result run(long seconds, String... cmd) throws IOException, InterruptedException {
        return run(seconds, List.of(cmd));
    }

    private static String read(Path p) throws IOException {
        try (InputStream in = Files.newInputStream(p)) {
            return new String(in.readNBytes(MAX_OUTPUT_BYTES), StandardCharsets.UTF_8);
        }
    }
}
