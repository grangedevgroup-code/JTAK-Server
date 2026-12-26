package org.jtak;

import org.jtak.util.Proc;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs a test's main method in a new Java program that only finds the system tools the test made up. */
public final class ChildJava {
    private static final int TIMEOUT_SECONDS = 60;
    private static final String CALLS = "calls.log";
    private static final int NO_SANDBOX = 97;
    /** A file that exists only in the sandbox. */
    public static final Path SANDBOX_MARK = Path.of("/etc/jtak-test-sandbox");
    /** A disk of a few megabytes that exists only in the sandbox, for tests that fill it up. */
    public static final Path SMALL_DISK = Path.of("/var/lib/small-disk");
    // Installed programs that would reach a real network or restart this computer, so the sandbox hides them.
    private static final List<String> REAL_TOOLS = Stream.of("tailscale", "zerotier-cli", "systemctl", "shutdown", "reboot")
            .flatMap(tool -> Stream.of("/usr/bin/", "/usr/sbin/", "/bin/", "/sbin/").map(folder -> folder + tool)).toList();
    // Covers the system's folders with empty ones that only the child sees, and becomes root in there.
    private static final String SANDBOX = """
            for folder in /etc /run /usr/local /var/lib /var/log; do mount -t tmpfs none "$folder" || exit 97; done
            mkdir %1$s && mount -t tmpfs -o size=4m none %1$s || exit 97
            for real in %2$s; do if [ -e "$real" ]; then mount --bind /dev/null "$real" || exit 97; fi; done
            echo root:x:0:0::/root:/bin/sh > /etc/passwd
            echo root:x:0: > /etc/group
            : > %3$s
            PATH="$1"; export PATH; shift; exec "$@"
            """.formatted(SMALL_DISK, String.join(" ", REAL_TOOLS), SANDBOX_MARK);

    private final Path tools;
    private String program = System.getProperty("java.class.path");
    private boolean sandboxed;
    private boolean offline;

    /** Starts with an empty folder of tools. */
    public ChildJava(Path tools) throws IOException {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "made-up tools are shell scripts");
        this.tools = Files.createDirectories(tools);
    }

    /** The command that starts a Java program with the coverage tools this one has. */
    static List<String> java() {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-XX:-UsePerfData"));
        ManagementFactory.getRuntimeMXBean().getInputArguments().stream().filter(a -> a.startsWith("-javaagent:")).forEach(command::add);
        return command;
    }

    /** Runs later programs as root of a sandbox whose system folders are empty and private. */
    public ChildJava sandboxed() {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/unshare")), "this system has no unshare");
        sandboxed = true;
        return this;
    }

    /** Runs later programs in the sandbox without any network, not even one to itself. */
    public ChildJava offline() {
        offline = true;
        return sandboxed();
    }

    /** Packs the server into one program file and runs later programs from there, as an installed server does. */
    public ChildJava packed(Path jar) throws IOException {
        Path classes = Proc.programFile();
        Files.createDirectories(jar.getParent());
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream all = new JarOutputStream(out); Stream<Path> files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                all.putNextEntry(new JarEntry(classes.relativize(file).toString()));
                Files.copy(file, all);
            }
        }
        program = jar + File.pathSeparator + program;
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
            command.add("/usr/bin/unshare");
            command.addAll(offline ? List.of("--net") : List.of());
            command.addAll(List.of("--user", "--map-root-user", "--mount", "--pid", "--fork", "--kill-child", "/bin/sh", "-c", SANDBOX, "sandbox", tools.toString()));
        }
        command.addAll(java());
        command.addAll(List.of("-cp", program, main.getName()));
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
