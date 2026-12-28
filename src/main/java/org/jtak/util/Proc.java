package org.jtak.util;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/** Runs a command with no input and a hard time limit, even when it leaves a daemon holding its output open. */
public final class Proc {
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(Proc.class.getName());
    private static final int CHECK_SECONDS = 10;
    private static final int KILL_SECONDS = 5;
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

    /** The program file this process runs from, or the folder of its classes. */
    public static Path programFile() {
        return Path.of(URI.create(Proc.class.getProtectionDomain().getCodeSource().getLocation().toString()));
    }

    /** True when this process may change the system, as root or as a Windows administrator. */
    public static boolean isAdministrator() {
        if (!System.getProperty("os.name", "").startsWith("Windows")) {
            return "root".equals(System.getProperty("user.name"));
        }
        // Windows lets only administrators list the open sessions.
        return succeeds(windowsTool("net"), "session");
    }

    /** True when a short command ends well, and false when it fails or cannot be started. */
    static boolean succeeds(String... command) {
        try {
            return Interruptible.call(() -> run(CHECK_SECONDS, command)).ok();
        } catch (IOException e) {
            LOG.log(java.util.logging.Level.FINE, "could not run " + command[0], e);
            return false;
        }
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
                kill(p);
            }
            String text = read(out);
            return done ? new Result(p.exitValue(), text) : new Result(-1, text + "\n(timed out)");
        } finally {
            delete(out);
        }
    }

    /** What a running program has started, and nothing for an ended one, because on Windows its number may belong to the parent of strangers. */
    public static List<ProcessHandle> startedBy(ProcessHandle program) {
        List<ProcessHandle> started = program.descendants().toList();
        return program.isAlive() ? started : List.of();
    }

    // Waits for the end of what it kills, because Windows keeps the output file in use until then.
    private static void kill(Process p) throws InterruptedException {
        List<ProcessHandle> family = Stream.concat(startedBy(p.toHandle()).stream(), Stream.of(p.toHandle())).toList();
        family.forEach(ProcessHandle::destroyForcibly);
        try {
            CompletableFuture.allOf(family.stream().map(ProcessHandle::onExit).toArray(CompletableFuture[]::new)).get(KILL_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            LOG.log(java.util.logging.Level.WARNING, "a command that ran too long does not end: " + family, e);
        }
    }

    private static void delete(Path out) {
        try {
            Files.deleteIfExists(out);
        } catch (IOException e) {
            LOG.log(java.util.logging.Level.FINE, "a program that is still running keeps " + out + " in use, so it is deleted when this one ends", e);
            out.toFile().deleteOnExit();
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
