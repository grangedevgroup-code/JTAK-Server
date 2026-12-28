package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProcTest {
    private static final int LIMIT_SECONDS = 60;
    private static final Duration LEFT_RUNNING = Duration.ofSeconds(40);
    private static final Duration SOON = Duration.ofSeconds(30);

    /** A small program that does what its first word says. */
    public static final class Program {
        private Program() {
        }

        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "ask" -> System.out.println(System.in.read() < 0 ? "no input " + System.getenv("ASSUME_ALWAYS_YES") : "input");
                case "fail" -> System.exit(3);
                case "wait" -> Thread.sleep(LEFT_RUNNING);
                default -> {
                    new ProcessBuilder(command("wait")).inheritIO().start();
                    System.out.println("started");
                    if (args[0].equals("wait with a helper")) {
                        Thread.sleep(LEFT_RUNNING);
                    }
                }
            }
        }
    }

    private static List<String> command(String word) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ArrayList<>(List.of(java, "-cp", System.getProperty("java.class.path"), Program.class.getName(), word));
    }

    @Test
    void returnsWhileAProgramItStartedKeepsTheOutputOpen() throws Exception {
        long start = System.nanoTime();
        Proc.Result r = Proc.run(LIMIT_SECONDS, command("start"));
        assertTrue(System.nanoTime() - start < SOON.toNanos(), "waited for the program left running");
        assertEquals("0 started", r.code() + " " + r.output().strip());
    }

    /** An ended program shares its number with the parent of strangers on Windows, so nothing may count as started by it. */
    @Test
    void anEndedProgramHasStartedNothing() throws Exception {
        Process parent = new ProcessBuilder(command("start")).start();
        assertEquals("started", new String(parent.getInputStream().readNBytes("started".length()), java.nio.charset.StandardCharsets.UTF_8));
        parent.waitFor();
        assertEquals(List.of(), Proc.startedBy(parent.toHandle()));
    }

    @Test
    void whatARunningProgramStartedIsFound() throws Exception {
        Process parent = new ProcessBuilder(command("wait with a helper")).start();
        List<ProcessHandle> started = List.of();
        try {
            assertEquals("started", new String(parent.getInputStream().readNBytes("started".length()), java.nio.charset.StandardCharsets.UTF_8));
            started = Proc.startedBy(parent.toHandle());
            // Windows adds a console window to the family of each program.
            assertEquals(1, started.stream().filter(p -> p.info().command().orElse("").contains("java")).count());
        } finally {
            started.forEach(ProcessHandle::destroyForcibly);
            parent.destroyForcibly();
        }
    }

    @Test
    void questionsSeeEndOfInput() throws Exception {
        assertEquals("no input yes", Proc.run(LIMIT_SECONDS, command("ask")).output().strip());
    }

    @Test
    void aCommandThatRunsTooLongIsKilledWithAllItStarted() throws Exception {
        Proc.Result r = Proc.run(5, command("wait with a helper"));
        assertEquals(-1, r.code());
        assertTrue(r.output().contains("started") && r.output().endsWith("(timed out)"), r.output());
        assertFalse(ProcessHandle.current().descendants().anyMatch(p -> p.info().commandLine().orElse("").contains(Program.class.getName() + " wait with")));
    }

    @Test
    void aCheckThatCannotRunFails() {
        assertTrue(Proc.succeeds(command("ask").toArray(String[]::new)));
        assertFalse(Proc.succeeds(command("fail").toArray(String[]::new)));
        assertFalse(Proc.succeeds("/no/such/program"));
    }
}
