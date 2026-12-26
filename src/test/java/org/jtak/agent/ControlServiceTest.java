package org.jtak.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.jtak.ChildJava;
import org.jtak.UpdatesTest;
import org.jtak.install.Installer;
import org.jtak.util.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The control service answering request files as root, in a sandbox with made-up system tools. */
class ControlServiceTest {
    private static final Duration ANSWER_WAIT = Duration.ofSeconds(20);
    private static final Path FIRST_PROCESS = Path.of("/run/first-process");
    private static final String WINDOWS_TOOLS = "C:\\Windows\\System32\\";
    private static final String STARTS = "starts";

    @TempDir
    Path dir;
    private ChildJava child;

    @BeforeEach
    void start() throws Exception {
        child = new ChildJava(dir.resolve("tools")).sandboxed();
        child.tool("cat", "while read -r line; do echo \"$line\"; done < " + FIRST_PROCESS);
        for (String tool : List.of("tailscale", "zerotier-cli")) {
            child.tool(tool, "echo '{}'");
        }
    }

    // The made-up server passes over its first start after an end, as Windows does while the last run has not quite ended.
    private void windowsTasks() throws IOException {
        String starts = "'" + dir.resolve(STARTS) + "'";
        child.tool(WINDOWS_TOOLS + "schtasks.exe", "case $1 in /End) : > " + starts + " ;; /Run) printf x >> " + starts + " ;; esac");
    }

    /** Runs inside the sandbox. */
    public static final class Program {
        private static Agent agent;
        private static AgentFiles files;

        private Program() {
        }

        public static void main(String[] args) throws Exception {
            if (!Files.exists(ChildJava.SANDBOX_MARK)) {
                throw new IllegalStateException("refusing to control a system outside the sandbox");
            }
            Path data = Files.createDirectories(Path.of(args[0]).resolve("data"));
            Files.writeString(Path.of("/etc/group"), "root:x:0:\njtak:x:0:\n");
            Files.writeString(FIRST_PROCESS, "systemd\n");
            files = new AgentFiles(data);
            agent = new Agent(data, Path.of(args[0]).resolve("home"));
            agent.swapWaitMillis = 1_500;
            agent.isServerRunning = () -> Path.of(args[0]).resolve(STARTS).toFile().length() > 1;
            switch (args[1]) {
                case "requests" -> requests();
                case "folders" -> folders();
                case "traps" -> traps(data, Path.of(args[0]).resolve("home"));
                case "managers" -> managers();
                case "elsewhere" -> elsewhere();
                case "update" -> update(Path.of(args[2]));
                case "replaced" -> replaced(Path.of(args[2]));
                case "lost" -> lost();
                case "control" -> System.out.println("a control task " + Installer.hasWindowsControl());
                case "ask" -> {
                    Thread t = running();
                    ask(args[2], request(args[2]));
                    agent.stop();
                    t.join();
                }
                default -> act(args[1]);
            }
        }

        private static void act(String action) throws Exception {
            try {
                String[] r = agent.runNow(action, Map.of());
                System.out.println(action + " " + r[0] + " " + r[1]);
            } catch (IOException e) {
                System.out.println(action + " stopped " + e.getMessage());
            }
        }

        private static void ask(String name, String body) throws Exception {
            ask(Map.of(name, body));
        }

        // Leaves request files the way the server does and prints the answers.
        private static void ask(Map<String, String> bodies) throws Exception {
            Map<String, String> ids = new LinkedHashMap<>();
            for (Map.Entry<String, String> asked : bodies.entrySet()) {
                String id = UUID.randomUUID().toString();
                Files.writeString(files.requests().resolve(id + ".json"), asked.getValue());
                ids.put(asked.getKey(), id);
            }
            for (Map.Entry<String, String> asked : ids.entrySet()) {
                answer(asked.getKey(), asked.getValue());
            }
        }

        private static void answer(String name, String id) throws Exception {
            Instant end = Instant.now().plus(ANSWER_WAIT);
            Map<String, Object> answer = null;
            while ((answer == null || Json.bool(answer, "running", false)) && Instant.now().isBefore(end)) {
                Thread.sleep(50);
                answer = files.readResult(id);
            }
            System.out.println(name + " " + (answer == null ? "no answer" : answer.get("ok") + " " + answer.get("message")));
        }

        private static String request(String action, Object... args) {
            return Json.write(Json.map("action", action, "args", Json.map(args), "by", "test"));
        }

        private static Thread running() throws Exception {
            Thread t = Thread.ofPlatform().daemon().start(agent);
            Instant end = Instant.now().plus(ANSWER_WAIT);
            while (files.agentStatus() == null && Instant.now().isBefore(end)) {
                Thread.sleep(50);
            }
            return t;
        }

        private static void requests() throws Exception {
            Thread t = running();
            System.out.println("status " + files.agentStatus().get("serviceManager"));
            for (Path p : List.of(files.base(), files.requests(), files.staged(), files.results())) {
                System.out.println("folder " + p.getFileName() + " " + PosixFilePermissions.toString(Files.getPosixFilePermissions(p)));
            }
            Map<String, String> asked = new LinkedHashMap<>();
            asked.put("restart", request("restart"));
            asked.put("huge", "x".repeat(70_000));
            asked.put("broken", "{");
            asked.put("list", "[]");
            asked.put("unknown", request("format-disk"));
            asked.put("host", request("tailscale-up", "hostname", "bad name"));
            asked.put("key", request("tailscale-up", "authKey", "secret"));
            asked.put("extra", request("restart", "now", true));
            asked.put("jar", request("update", "file", "../evil.jar"));
            asked.put("missing", request("update", "file", "a".repeat(64) + ".jar"));
            asked.put("network", request("zerotier-leave", "network", "8056C2E21C000001"));
            asked.put("vpn", request("vpn-status"));
            asked.put("firewall", request("firewall"));
            ask(asked);
            agent.stop();
            t.join();
            System.out.println("replaced " + agent.programReplaced());
        }

        // Leaves things under the name of a request that the server never writes, in front of a good request.
        private static void traps(Path data, Path home) throws Exception {
            files.prepare(false);
            Path pipe = files.base().resolveSibling("pipe");
            new ProcessBuilder("/usr/bin/mkfifo", pipe.toString()).inheritIO().start().waitFor();
            for (String trap : List.of("link", "folder", "text")) {
                Path request = files.requests().resolve("00000000-0000-0000-0000-000000000000.json");
                switch (trap) {
                    case "link" -> Files.createSymbolicLink(request, pipe);
                    case "folder" -> Files.createDirectories(request.resolve("full"));
                    default -> Files.write(request, new byte[] {'"', (byte) 0xff, '"'});
                }
                Thread service = running();
                ask(trap, request("vpn-status"));
                agent.stop();
                service.join(ANSWER_WAIT);
                agent = new Agent(data, home);
                if (Files.isDirectory(request)) {
                    Files.delete(request.resolve("full"));
                }
                Files.deleteIfExists(request);
            }
        }

        private static void folders() throws Exception {
            Thread t = running();
            Path writing = Files.writeString(files.requests().resolve(".req-new.tmp"), "half");
            Path left = Files.writeString(files.requests().resolve(".req-old.tmp"), "half");
            Files.setLastModifiedTime(left, FileTime.from(Instant.now().minus(Duration.ofHours(2))));
            ask("first", request("vpn-status"));
            ask("second", request("vpn-status"));
            System.out.println("writing " + Files.exists(writing) + " left " + Files.exists(left));
            try (Stream<Path> old = Files.list(files.requests())) {
                for (Path p : old.toList()) {
                    Files.delete(p);
                }
            }
            Files.delete(files.requests());
            Thread.sleep(5_000);
            ask("again", request("vpn-status"));
            agent.stop();
            t.join();
        }

        // Moves the shutdown command to a folder the service does not list for its programs.
        private static void elsewhere() throws Exception {
            Path command = Path.of(System.getenv("PATH")).resolve("shutdown");
            Files.createDirectories(Path.of("/usr/local/sbin"));
            Files.copy(command, Path.of("/usr/local/sbin/shutdown"), StandardCopyOption.COPY_ATTRIBUTES);
            Files.delete(command);
            act("reboot");
        }

        private static void managers() throws Exception {
            act("restart");
            act("reboot");
            for (String[] system : new String[][] {{"tini", "/etc"}, {"init", "/etc/init.d"}, {"runit", "/etc"}, {"other", "/run/openrc"}}) {
                Files.writeString(FIRST_PROCESS, system[0] + "\n");
                Files.createDirectories(Path.of(system[1]));
                Path script = Path.of("/etc/init.d/jtak");
                if (system[0].equals("init")) {
                    Files.writeString(script, "#!/bin/sh\necho script $1\n");
                    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
                }
                act("restart");
            }
        }

        // Puts a newer program where the running one was, as an update does.
        private static void replaced(Path jars) throws Exception {
            Thread t = running();
            Path installed = jars.resolve("home/lib/jtak-server.jar");
            Files.copy(jars.resolve("newer.jar"), installed, StandardCopyOption.REPLACE_EXISTING);
            Files.setLastModifiedTime(installed, FileTime.from(Instant.now().plusSeconds(60)));
            boolean ended = t.join(Duration.ofSeconds(5));
            System.out.println("ended " + ended + " replaced " + agent.programReplaced());
            agent.stop();
            t.join();
        }

        // Starts with a file where the folder for requests should be.
        private static void lost() throws Exception {
            Files.writeString(files.base(), "not a folder");
            Thread t = Thread.ofPlatform().start(agent);
            Thread.sleep(1_000);
            agent.stop();
            t.join();
            System.out.println("the service went on");
        }

        private static void update(Path jars) throws Exception {
            for (String jar : List.of("not-jtak.jar", "new.jar", "newer.jar")) {
                String staged = agent.stageFile(jars.resolve(jar));
                String sum = jar.equals("newer.jar") ? "" : staged.replace(".jar", "");
                String[] r = agent.runNow("update", Json.map("file", staged, "sha256", sum));
                Path version = jars.resolve("home/VERSION");
                System.out.println(jar + " " + r[0] + " " + r[1] + " " + (Files.exists(version) ? Files.readString(version).strip() : "no version file"));
            }
            String staged = agent.stageFile(jars.resolve("new.jar"));
            String[] r = agent.runNow("update", Json.map("file", staged, "sha256", "0".repeat(64)));
            System.out.println("checksum " + r[0] + " " + r[1]);
            Path installed = jars.resolve("home/lib/jtak-server.jar");
            if (Files.isDirectory(installed)) {
                Files.delete(installed.resolve("in-use"));
            }
            Files.delete(installed);
            r = agent.runNow("update", Json.map("file", agent.stageFile(jars.resolve("new.jar"))));
            System.out.println("gone " + r[0] + " " + r[1]);
        }
    }

    private String run(String os, String... args) throws Exception {
        return run(Map.of("JAVA_TOOL_OPTIONS", os.isEmpty() ? "-Dx=1" : "-Dos.name=" + os), args);
    }

    private String run(Map<String, String> environment, String... args) throws Exception {
        List<String> all = new ArrayList<>(List.of(dir.toString()));
        all.addAll(List.of(args));
        return child.run(Program.class, environment, all.toArray(String[]::new));
    }

    private static void contains(String text, String... lines) {
        for (String line : lines) {
            assertTrue(text.contains(line), "no \"" + line + "\" in " + text);
        }
    }

    @Test
    void requestsAreCheckedAndAnswered() throws Exception {
        child.tool("systemctl", "");
        contains(run("", "requests"), "status systemd", "folder data-agent rwxr-x---", "folder requests rwx-wx---", "folder staged rwx-wx---", "folder results rwxr-x---", "restart true restarted",
                "huge false request too large", "broken false unreadable request", "list false unreadable request", "unknown false unknown action format-disk",
                "host false the host name may hold letters, digits and dashes", "key false a Tailscale auth key starts with tskey-", "extra false restart takes no arguments",
                "jar false update needs a staged jar", "missing false the staged update is missing", "network true left ZeroTier network 8056c2e21c000001", "vpn true status refreshed",
                "firewall true firewall opened for TCP", "replaced false");
    }

    @Test
    void whatIsNotARequestDoesNotStopTheService() throws Exception {
        contains(run("", "traps"), "link true status refreshed", "folder true status refreshed", "text true status refreshed");
    }

    @Test
    void aRequestBeingWrittenIsLeftAloneAndLostFoldersComeBack() throws Exception {
        String printed = run("", "folders");
        contains(printed, "writing true left false", "again true status refreshed");
        long warnings = printed.lines().filter(l -> l.contains("agent loop error")).count();
        assertTrue(warnings <= 3, "a missing folder was reported " + warnings + " times in five seconds");
    }

    @Test
    void everyServiceManagerIsRestartedItsOwnWay() throws Exception {
        for (String tool : List.of("systemctl", "sv", "update-rc.d", "openrc-run", "rc-service")) {
            child.tool(tool, "");
        }
        contains(run("", "managers"), "restart ok restarted", "reboot ok the host is rebooting", "restart failed JTAK is not running as a service here");
        List<String> calls = child.calls();
        for (String expected : List.of("systemctl restart jtak", "systemctl reboot", "sv restart jtak", "rc-service jtak restart")) {
            assertTrue(calls.contains(expected), expected + " missing in " + calls);
        }
        for (String tool : List.of("service", "rcctl", "launchctl", "shutdown", WINDOWS_TOOLS + "shutdown.exe", WINDOWS_TOOLS + "net.exe")) {
            child.tool(tool, "");
        }
        windowsTasks();
        for (String[] os : new String[][] {{"FreeBSD", "service jtak restart", "shutdown -r +1"}, {"OpenBSD", "rcctl restart jtak", "shutdown -r +1"},
            {"Mac", "launchctl kickstart -k system/org.jtak.server", "shutdown -r +1"}, {"Windows", WINDOWS_TOOLS + "schtasks.exe /End /TN JTAK Server", WINDOWS_TOOLS + "shutdown.exe /r /t 10"}}) {
            contains(run(os[0], "restart"), "restart ok");
            contains(run(os[0], "reboot"), "reboot ok the host is rebooting");
            String made = String.join("\n", child.calls());
            contains(made, os[1], os[2]);
        }
        contains(run("NetBSD", "restart"), "restart stopped Cannot run program \"/etc/rc.d/jtak\"");
    }

    private void programs() throws Exception {
        Files.createDirectories(dir.resolve("home/lib"));
        Files.writeString(dir.resolve("home/VERSION"), "0.9.0\n");
        Files.write(dir.resolve("home/lib/jtak-server.jar"), UpdatesTest.jar("0.9.0"));
        Files.write(dir.resolve("new.jar"), UpdatesTest.jar("0.9.1"));
        Files.write(dir.resolve("newer.jar"), UpdatesTest.jar("0.9.2"));
        Files.writeString(dir.resolve("not-jtak.jar"), "not a program");
    }

    @Test
    void anAdministratorsOwnProgramIsInstalled() throws Exception {
        programs();
        child.tool("systemctl", "");
        contains(run("", "update", dir.toString()), "not-jtak.jar failed the file is not a JTAK Server program 0.9.0", "new.jar ok updated to 0.9.1 and restarting 0.9.1",
                "newer.jar ok updated to 0.9.2 and restarting 0.9.2", "checksum failed the staged update does not match its checksum", "gone failed the installed program was not found");
        assertEquals("0.9.1", Agent.jarVersion(dir.resolve("home/lib/jtak-server.jar.prev")));
        assertFalse(leftovers(), "a refused program was left behind");
        programs();
        child.tool("systemctl", "exit 1");
        contains(run("", "update", dir.toString()), "new.jar failed updated to 0.9.1 but the restart failed; restart the service by hand 0.9.1");
    }

    @Test
    void theServiceStartsAgainFromANewProgramWhereSomethingRestartsIt() throws Exception {
        programs();
        child.tool("systemctl", "").tool(WINDOWS_TOOLS + "net.exe", "");
        contains(run("", "replaced", dir.toString()), "the agent is restarting into the new program", "ended true replaced true");
        programs();
        contains(run("Windows", "replaced", dir.toString()), "ended false replaced false");
        programs();
        contains(run(Map.of("JAVA_TOOL_OPTIONS", "-Dos.name=Windows", "JTAK_RELAUNCH", "1"), "replaced", dir.toString()), "ended true replaced true");
        programs();
        child.tool("cat", "echo other");
        contains(run("", "replaced", dir.toString()), "ended false replaced false");
    }

    @Test
    void whatTheServiceCannotDoIsReported() throws Exception {
        contains(run("NetBSD", "ask", "restart"), "restart false failed: Cannot run program");
        try (Stream<Path> all = Files.walk(dir.resolve("data-agent"))) {
            for (Path p : all.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
        contains(run("", "lost"), "agent could not prepare its folders", "agent loop error", "the service went on");
        child.tool("cat", "echo other").tool("shutdown", "exit 1");
        contains(run("", "reboot"), "reboot failed reboot failed");
        assertTrue(child.calls().contains("shutdown -r +1"));
        child.tool("shutdown", "");
        contains(run("", "elsewhere"), "reboot ok the host is rebooting");
        assertEquals(List.of("shutdown -r +1"), child.calls().stream().filter(c -> c.startsWith("shutdown")).toList());
        child.tool("reboot", "");
        contains(run("", "reboot"), "reboot ok the host is rebooting");
        assertTrue(child.calls().contains("reboot "));
    }

    @Test
    void windowsKeepsAProgramThatStaysOpen() throws Exception {
        programs();
        String program = dir.resolve("home/lib/jtak-server.jar").toString();
        child.tool(WINDOWS_TOOLS + "net.exe", "").tool(WINDOWS_TOOLS + "schtasks.exe",
                "if [ \"$1\" = /End ] && [ -f '" + program + "' ]; then /usr/bin/rm '" + program + "'; /usr/bin/mkdir '" + program + "'; : > '" + program + "/in-use'; fi");
        contains(run("Windows", "update", dir.toString()), "new.jar failed the server kept its program open, so the update was not installed 0.9.0");
        assertFalse(leftovers(), "the refused program was left behind");
        programs();
        Files.delete(dir.resolve("home/VERSION"));
        child.tool(WINDOWS_TOOLS + "schtasks.exe", "[ \"$1\" = /End ]");
        contains(run("Windows", "update", dir.toString()), "new.jar failed updated to 0.9.1 but the server task did not start no version file");
    }

    @Test
    void windowsCannotReplaceTheProgramTheServiceRunsFrom() throws Exception {
        programs();
        child.packed(dir.resolve("home/lib/jtak-server.jar")).tool(WINDOWS_TOOLS + "net.exe", "");
        contains(run("Windows", "update", dir.toString()), "new.jar failed server control runs from the program it would replace; run the installer once to turn on updates 0.9.0");
    }

    @Test
    void windowsIsRestartedUntilTheServerRuns() throws Exception {
        child.tool(WINDOWS_TOOLS + "net.exe", "");
        windowsTasks();
        contains(run("Windows", "restart"), "restart ok restarted");
        List<String> calls = child.calls().stream().filter(call -> call.contains("schtasks")).map(call -> call.substring(call.indexOf('/'))).toList();
        assertEquals(List.of("/End /TN JTAK Server", "/Run /TN JTAK Server", "/Run /TN JTAK Server"), calls);
        child.tool(WINDOWS_TOOLS + "schtasks.exe", "/usr/bin/rm -f '" + dir.resolve(STARTS) + "'");
        contains(run("Windows", "restart"), "restart failed restart failed");
    }

    /** Two programs would take the same requests, and the server cannot start itself again. */
    @Test
    void windowsTellsWhetherControlHasATaskOfItsOwn() throws Exception {
        child.tool(WINDOWS_TOOLS + "schtasks.exe", "");
        contains(run("Windows", "control"), "a control task true");
        assertTrue(child.calls().getFirst().endsWith("/Query /TN JTAK Server Control"));
        contains(run("", "control"), "a control task false");
        child.tool(WINDOWS_TOOLS + "schtasks.exe", "exit 1");
        contains(run("Windows", "control"), "a control task false");
    }

    private boolean leftovers() throws IOException {
        return Files.exists(dir.resolve("home/lib/jtak-server.jar.new"));
    }

    @Test
    void windowsSwapsTheProgramWhileTheServerIsStopped() throws Exception {
        programs();
        child.tool(WINDOWS_TOOLS + "net.exe", "");
        windowsTasks();
        contains(run("Windows", "update", dir.toString()), "new.jar ok updated to 0.9.1 and restarting 0.9.1");
        List<String> calls = child.calls().stream().filter(c -> c.contains("schtasks")).toList();
        assertTrue(calls.get(0).endsWith("/End /TN JTAK Server") && calls.get(1).endsWith("/Run /TN JTAK Server"), calls.toString());
        child.tool(WINDOWS_TOOLS + "net.exe", "exit 2");
        contains(run("Windows", "restart"), "restart failed restart needs the control service to run with administrator rights");
    }
}
