package org.jtak.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.jtak.ChildJava;
import org.jtak.UpdatesTest;
import org.jtak.util.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The control service answering request files as root, in a sandbox with made-up system tools. */
class ControlServiceTest {
    private static final Duration ANSWER_WAIT = Duration.ofSeconds(20);
    private static final Path FIRST_PROCESS = Path.of("/run/first-process");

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
            switch (args[1]) {
                case "requests" -> requests();
                case "folders" -> folders();
                case "managers" -> managers();
                case "update" -> update(Path.of(args[2]));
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

        // Leaves a request file the way the server does and prints the answer.
        private static void ask(String name, String body) throws Exception {
            String id = UUID.randomUUID().toString();
            Files.writeString(files.requests().resolve(id + ".json"), body);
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
            ask("restart", request("restart"));
            ask("huge", "x".repeat(70_000));
            ask("broken", "{");
            ask("list", "[]");
            ask("unknown", request("format-disk"));
            ask("host", request("tailscale-up", "hostname", "bad name"));
            ask("key", request("tailscale-up", "authKey", "secret"));
            ask("extra", request("restart", "now", true));
            ask("jar", request("update", "file", "../evil.jar"));
            ask("missing", request("update", "file", "a".repeat(64) + ".jar"));
            ask("network", request("zerotier-leave", "network", "8056C2E21C000001"));
            ask("vpn", request("vpn-status"));
            ask("firewall", request("firewall"));
            agent.stop();
            t.join();
            System.out.println("replaced " + agent.programReplaced());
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

        private static void update(Path jars) throws Exception {
            for (String jar : List.of("not-jtak.jar", "new.jar", "newer.jar")) {
                String staged = agent.stageFile(jars.resolve(jar));
                String sum = jar.equals("newer.jar") ? "" : staged.replace(".jar", "");
                String[] r = agent.runNow("update", Json.map("file", staged, "sha256", sum));
                System.out.println(jar + " " + r[0] + " " + r[1] + " " + Files.readString(jars.resolve("home/VERSION")).strip());
            }
            String staged = agent.stageFile(jars.resolve("new.jar"));
            String[] r = agent.runNow("update", Json.map("file", staged, "sha256", "0".repeat(64)));
            System.out.println("checksum " + r[0] + " " + r[1]);
            Files.delete(jars.resolve("home/lib/jtak-server.jar"));
            r = agent.runNow("update", Json.map("file", agent.stageFile(jars.resolve("new.jar"))));
            System.out.println("gone " + r[0] + " " + r[1]);
        }
    }

    private String run(String os, String... args) throws Exception {
        List<String> all = new ArrayList<>(List.of(dir.toString()));
        all.addAll(List.of(args));
        return child.run(Program.class, Map.of("JAVA_TOOL_OPTIONS", os.isEmpty() ? "-Dx=1" : "-Dos.name=" + os), all.toArray(String[]::new));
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
        String system = "C:\\Windows\\System32\\";
        for (String tool : List.of("service", "rcctl", "launchctl", "shutdown", "net", system + "cmd.exe")) {
            child.tool(tool, "");
        }
        for (String[] os : new String[][] {{"FreeBSD", "service jtak restart", "shutdown -r +1"}, {"OpenBSD", "rcctl restart jtak", "shutdown -r +1"},
            {"Mac", "launchctl kickstart -k system/org.jtak.server", "shutdown -r +1"}, {"Windows", system + "cmd.exe /c", "shutdown /r /t 10"}}) {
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

    private boolean leftovers() throws IOException {
        return Files.exists(dir.resolve("home/lib/jtak-server.jar.new"));
    }

    @Test
    void windowsSwapsTheProgramWhileTheServerIsStopped() throws Exception {
        programs();
        child.tool("net", "").tool("C:\\Windows\\System32\\schtasks.exe", "");
        contains(run("Windows", "update", dir.toString()), "new.jar ok updated to 0.9.1 and restarting 0.9.1");
        List<String> calls = child.calls().stream().filter(c -> c.contains("schtasks")).toList();
        assertTrue(calls.get(0).endsWith("/End /TN JTAK Server") && calls.get(1).endsWith("/Run /TN JTAK Server"), calls.toString());
        child.tool("net", "exit 2");
        contains(run("Windows", "restart"), "restart failed restart needs the control service to run with administrator rights");
    }
}
