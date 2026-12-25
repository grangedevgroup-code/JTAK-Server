package org.jtak;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs a test's main method in a new Java program that only finds the system tools the test made up. */
public final class ChildJava {
    private static final int TIMEOUT_SECONDS = 60;
    private static final String CALLS = "calls.log";
    private static final int NO_SANDBOX = 97;
    /** A file that exists only in the sandbox. */
    public static final Path SANDBOX_MARK = Path.of("/etc/jtak-test-sandbox");
    // Installed programs that would reach a real network, so the sandbox hides them.
    private static final List<String> REAL_TOOLS = List.of("/usr/bin/tailscale", "/usr/sbin/tailscale", "/usr/bin/zerotier-cli", "/usr/sbin/zerotier-cli");
    // Covers the system's folders with empty ones that only the child sees, and becomes root in there.
    private static final String SANDBOX = """
            for folder in /etc /run /usr/local /var/lib /var/log; do mount -t tmpfs none "$folder" || exit 97; done
            for real in %s; do if [ -e "$real" ]; then mount --bind /dev/null "$real" || exit 97; fi; done
            echo root:x:0:0::/root:/bin/sh > /etc/passwd
            echo root:x:0: > /etc/group
            : > %s
            PATH="$1"; export PATH; shift; exec "$@"
            """.formatted(String.join(" ", REAL_TOOLS), SANDBOX_MARK);

    private final Path tools;
    private boolean sandboxed;

    /** Starts with an empty folder of tools. */
    public ChildJava(Path tools) throws IOException {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "made-up tools are shell scripts");
        this.tools = Files.createDirectories(tools);
    }

    /** The command that starts a Java program with the coverage tools this one has. */
    static List<String> java() {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        ManagementFactory.getRuntimeMXBean().getInputArguments().stream().filter(a -> a.startsWith("-javaagent:")).forEach(command::add);
        return command;
    }

    /** Runs later programs as root of a sandbox whose system folders are empty and private. */
    public ChildJava sandboxed() {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/unshare")), "this system has no unshare");
        sandboxed = true;
        return this;
    }

    /** Takes a tool away again. */
    public void remove(String name) throws IOException {
        Files.delete(tools.resolve(name));
    }

    /** Adds a tool that notes how it was called and then runs a shell script. */
    public ChildJava tool(String name, String script) throws IOException {
        Path file = Files.writeString(tools.resolve(name), "#!/bin/sh\nprintf '%s\\n' '" + name + "'\" $*\" >> '" + tools.resolve(CALLS) + "'\n" + script + "\n");
        assertTrue(file.toFile().setExecutable(true));
        return this;
    }

    /** Every call the tools received, in order, and forgets them. */
    public List<String> calls() throws IOException {
        Path log = tools.resolve(CALLS);
        List<String> seen = Files.exists(log) ? Files.readAllLines(log) : List.of();
        Files.deleteIfExists(log);
        return seen;
    }

    /** Runs the class with these arguments and returns what it printed. */
    public String run(Class<?> main, Map<String, String> environment, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        if (sandboxed) {
            command.addAll(List.of("/usr/bin/unshare", "--user", "--map-root-user", "--mount", "--pid", "--fork", "--kill-child", "/bin/sh", "-c", SANDBOX, "sandbox", tools.toString()));
        }
        command.addAll(java());
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), main.getName()));
        command.addAll(List.of(args));
        Path output = Files.createTempFile(tools, "output", ".txt");
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().putAll(environment);
        if (!sandboxed) {
            builder.environment().put("PATH", tools.toString());
        }
        Process child = builder.start();
        assertTrue(child.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the program did not end");
        String printed = Files.readString(output, StandardCharsets.UTF_8);
        Files.delete(output);
        assumeTrue(!sandboxed || child.exitValue() != NO_SANDBOX && !printed.startsWith("unshare:"), "this system refuses private folders");
        assertTrue(child.exitValue() == 0, "the program ended with " + child.exitValue() + " and " + printed);
        return printed;
    }
}
