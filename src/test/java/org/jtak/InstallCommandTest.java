package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Installs and removes the service for every service manager, in a sandbox with made-up system tools. */
class InstallCommandTest {
    private static final String NEXT = "--then--";
    private static final String WRITE = "write";
    private static final long WAIT_MILLIS = 20_000;

    @TempDir
    Path dir;
    private ChildJava child;

    @BeforeEach
    void start() throws Exception {
        child = new ChildJava(dir.resolve("tools")).sandboxed();
        for (String tool : List.of("chown", "chmod", "ln", "rm", "useradd")) {
            child.tool(tool, "");
        }
        for (String launcher : List.of("jtak", "jtak.cmd")) {
            Path file = Files.createDirectories(dir.resolve("home/bin")).resolve(launcher);
            assertTrue(Files.writeString(file, "#!/bin/sh\necho \"launched $*\"\n").toFile().setExecutable(true));
        }
    }

    /** Runs inside the sandbox, taking folders to make first and then command lines. */
    public static final class Program {
        private Program() {
        }

        public static void main(String[] args) throws Exception {
            if (!Files.exists(ChildJava.SANDBOX_MARK)) {
                throw new IllegalStateException("refusing to install outside the sandbox");
            }
            for (String folder : args[0].split(",")) {
                Files.createDirectories(Path.of(folder));
            }
            List<String> line = new ArrayList<>();
            for (String arg : Arrays.asList(args).subList(1, args.length)) {
                if (!arg.equals(NEXT)) {
                    line.add(arg);
                    continue;
                }
                if (line.getFirst().equals(WRITE)) {
                    Path file = Files.write(Path.of(line.get(1)), line.get(2).getBytes(StandardCharsets.ISO_8859_1));
                    if (line.get(2).startsWith("#!")) {
                        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
                    }
                    line.clear();
                    continue;
                }
                System.out.println("exit " + Main.execute(line.toArray(String[]::new)) + " data in " + Main.defaultData());
                line.clear();
                listFiles();
            }
        }

        private static void listFiles() throws IOException {
            for (String root : List.of("/etc", "/usr/local")) {
                try (Stream<Path> files = Files.walk(Path.of(root))) {
                    for (Path f : files.filter(Files::isRegularFile).sorted().toList()) {
                        System.out.println("file " + f + " " + PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
                        if (f.endsWith("passwd") || f.endsWith("rc.conf")) {
                            System.out.println(Files.readString(f, StandardCharsets.ISO_8859_1));
                        }
                    }
                }
            }
        }
    }

    // Installs and then uninstalls, and returns what each step printed.
    private String[] installAndRemove(String os, String folders, String... options) throws Exception {
        List<String> args = new ArrayList<>(List.of(folders, "install", "--address", "tak.example.org", "--data", data().toString()));
        args.addAll(List.of(options));
        args.addAll(List.of(NEXT, "uninstall"));
        args.addAll(Arrays.asList(options).contains("--dry-run") ? List.of("--dry-run", NEXT) : List.of(NEXT));
        String printed = program(os, args.toArray(String[]::new));
        String[] steps = printed.split("(?m)^exit ");
        assertEquals(3, steps.length, printed);
        assertTrue(steps[1].startsWith("0") && steps[2].startsWith("0"), printed);
        return steps;
    }

    private Path data() {
        return dir.resolve("data");
    }

    private String program(String os, String... args) throws Exception {
        String options = "-Djtak.home=" + dir.resolve("home") + (os.isEmpty() ? "" : " -Dos.name=" + os);
        return child.run(Program.class, Map.of("JAVA_TOOL_OPTIONS", options, "ProgramData", dir.resolve("programs").toString()), args);
    }

    private static void contains(String text, String... parts) {
        for (String part : parts) {
            assertTrue(text.contains(part), "no " + part + " in " + text);
        }
    }

    private static void inOrder(List<String> calls, String... expected) {
        assertEquals(List.of(expected), calls.stream().filter(c -> Arrays.asList(expected).contains(c)).toList(), calls.toString());
    }

    @Test
    void systemdServices() throws Exception {
        child.tool("cat", "echo systemd").tool("systemctl", "").tool("id", "exit 1");
        String[] steps = installAndRemove("", "/etc/systemd/system");
        contains(steps[0], "is installed (systemd)", "https://tak.example.org:", "admin password:", "Scan in iTAK");
        contains(steps[1], "file /etc/systemd/system/jtak.service rw-r--r--", "file /etc/systemd/system/jtak-agent.service rw-r--r--");
        assertFalse(steps[2].contains("jtak.service"), steps[2]);
        inOrder(child.calls(), "chown -R jtak:jtak " + data(), "systemctl daemon-reload", "systemctl enable jtak jtak-agent", "systemctl restart jtak-agent", "systemctl restart jtak",
                "systemctl disable --now jtak jtak-agent", "systemctl daemon-reload");
        assertTrue(Files.exists(data().resolve("config.json")), "uninstalling removed the data");
        String again = installAndRemove("", "/etc/systemd/system")[0];
        contains(again, "admin password:  unchanged");
    }

    @Test
    void openrcServices() throws Exception {
        child.tool("cat", "echo init").tool("openrc-run", "").tool("rc-update", "").tool("rc-service", "").tool("addgroup", "").tool("adduser", "");
        child.remove("useradd");
        String[] steps = installAndRemove("", "/run/openrc");
        contains(steps[0], "is installed (openrc)");
        contains(steps[1], "file /etc/init.d/jtak rwxr-xr-x", "file /etc/init.d/jtak-agent rwxr-xr-x");
        assertFalse(steps[2].contains("/etc/init.d/"), steps[2]);
        inOrder(child.calls(), "addgroup -S jtak", "rc-update add jtak default", "rc-service jtak-agent restart", "rc-service jtak restart", "rc-service jtak stop", "rc-update del jtak default");
    }

    @Test
    void runitServicesAndAnAccountMadeByHand() throws Exception {
        child.tool("cat", "echo runit").tool("sv", "");
        child.remove("useradd");
        for (String folders : List.of("/etc/sv", "/etc/runit/sv")) {
            String[] steps = installAndRemove("", folders);
            contains(steps[0], "is installed (runit)");
            contains(steps[1], "file " + folders + "/jtak/run rwxr-xr-x", "file " + folders + "/jtak-agent/log/run rwxr-xr-x", "jtak:x:999:999:JTAK Server:" + data() + ":");
            inOrder(child.calls(), "ln -s " + folders + "/jtak /etc/runit/runsvdir/default/jtak", "sv stop jtak", "sv stop jtak-agent", "rm -rf " + folders + "/jtak", "rm -rf " + folders + "/jtak-agent");
        }
        installAndRemove("", "/etc/sv,/etc/runit/runsvdir/default/jtak,/etc/runit/runsvdir/default/jtak-agent");
        inOrder(child.calls(), "sv restart jtak-agent", "sv restart jtak");
    }

    @Test
    void anAccountMadeByHandLeavesTheOtherAccountsAsTheyWere() throws Exception {
        child.tool("cat", "echo runit").tool("sv", "");
        child.remove("useradd");
        String others = "root:x:0:0::/root:/bin/sh\nren\u00e9:x:999:998:Ren\u00e9:/home/rene:/bin/sh\nodd\nlast:x:none:1::/:/bin/sh";
        String printed = program("", "/etc/sv", WRITE, "/etc/passwd", others, NEXT, WRITE, "/etc/shadow", "root:!:1::::::", NEXT, "install", "--data", data().toString(), NEXT);
        contains(printed, "exit 0", "last:x:none:1::/:/bin/sh\njtak:x:998:998:JTAK Server:" + data() + ":", "file /etc/shadow");
        StringBuilder full = new StringBuilder();
        for (int id = 0; id < 1000; id++) {
            full.append("user").append(id).append(":x:").append(id).append(":\n");
        }
        contains(program("", "/etc/sv", WRITE, "/etc/group", full.toString(), NEXT, "install", "--data", data().toString(), NEXT), "no free system user id for the jtak user", "exit 1");
    }

    @Test
    void sysvinitServices() throws Exception {
        child.tool("cat", "echo init");
        String[] steps = installAndRemove("", "/etc/init.d,/etc/rc3.d");
        contains(steps[0], "is installed (sysvinit)");
        contains(steps[1], "file /etc/init.d/jtak rwxr-xr-x");
        assertFalse(steps[2].contains("/etc/init.d/"), steps[2]);
        assertTrue(child.calls().contains("ln -sf /etc/init.d/jtak /etc/rc3.d/S90jtak"));
        installAndRemove("", "/etc/init.d,/etc/rc.d/rc3.d");
        assertTrue(child.calls().contains("ln -sf /etc/init.d/jtak /etc/rc.d/rc3.d/S90jtak"));
        String old = "#!/bin/sh\nPIDFILE=" + data().resolve("jtak.pid") + "\nchild=\"$1\"\necho \"old script $1\" >> '" + dir + "/old'\n";
        String replaced = program("", "/etc/init.d,/etc/rc3.d", WRITE, "/etc/init.d/jtak", old, NEXT, "install", "--data", data().toString(), NEXT);
        assertTrue(Files.exists(dir.resolve("old")), "a server started by an older script was not stopped in " + replaced);
        child.calls();
        child.tool("chkconfig", "");
        installAndRemove("", "/etc/init.d");
        inOrder(child.calls(), "chkconfig --add jtak", "chkconfig jtak on", "chkconfig --del jtak");
        child.tool("update-rc.d", "");
        installAndRemove("", "/etc/init.d");
        inOrder(child.calls(), "update-rc.d jtak defaults", "update-rc.d -f jtak remove");
    }

    @Test
    void aSystemWithoutAServiceManagerStartsTheServerInTheBackground() throws Exception {
        child.tool("cat", "echo tini");
        contains(installAndRemove("", "/etc")[0], "is installed (none)");
        assertFalse(child.calls().stream().anyMatch(c -> c.startsWith("useradd")));
    }

    @Test
    void bsdServices() throws Exception {
        child.tool("pw", "").tool("service", "");
        String[] steps = installAndRemove("FreeBSD", "/etc");
        contains(steps[0], "is installed (rcd)");
        contains(steps[1], "file /usr/local/etc/rc.d/jtak rwxr-xr-x", "jtak_enable=\"YES\"\njtak_agent_enable=\"YES\"");
        assertFalse(steps[2].contains("jtak_enable") || steps[2].contains("rc.d/jtak"), steps[2]);
        String comment = "# caf\u00e9";
        String printed = program("FreeBSD", "/etc", WRITE, "/etc/rc.conf", comment, NEXT, "install", "--data", data().toString(), NEXT, "uninstall", "--data", data().toString(), NEXT);
        assertEquals(2, printed.split("exit 0", -1).length - 1, printed);
        child.tool("sysrc", "");
        installAndRemove("DragonFly", "/etc");
        inOrder(child.calls(), "sysrc jtak_enable=YES", "sysrc -x jtak_enable");
        child.tool("rcctl", "");
        steps = installAndRemove("OpenBSD", "/etc");
        contains(steps[0], "is installed (openbsd_rc)");
        contains(steps[1], "file /etc/rc.d/jtak rwxr-xr-x", "file /etc/rc.d/jtak_agent rwxr-xr-x");
        inOrder(child.calls(), "rcctl enable jtak_agent", "rcctl restart jtak_agent", "rcctl enable jtak", "rcctl restart jtak", "rcctl stop jtak", "rcctl disable jtak");
        steps = installAndRemove("NetBSD", "/etc");
        contains(steps[0], "is installed (netbsd_rc)");
        contains(steps[1], "jtak=YES", "jtak_agent=YES");
        assertFalse(steps[2].contains("=YES") || steps[2].contains("/etc/rc.d/jtak"), steps[2]);
    }

    @Test
    void windowsTasks() throws Exception {
        String system = "C:\\Windows\\System32\\";
        for (String tool : List.of("net", "netsh", "schtasks", "icacls")) {
            child.tool(system + tool + ".exe", "");
        }
        contains(installAndRemove("Windows", "/etc")[0], "is installed (windows)");
        List<String> calls = child.calls();
        String tasks = system + "schtasks.exe ";
        inOrder(calls, tasks + "/Create /F /TN JTAK Server /XML " + data().resolve("jtak-task.xml"), tasks + "/Run /TN JTAK Server", tasks + "/Delete /F /TN JTAK Server");
        child.tool(system + "schtasks.exe", "case \"$1\" in /Create) exit 1;; esac");
        contains(program("Windows", "/etc", "install", "--data", data().toString(), NEXT), "could not create the startup task", "exit 1");
        child.tool(system + "net.exe", "exit 2");
        contains(program("Windows", "/etc", "install", NEXT, "uninstall", NEXT), "install needs root or administrator rights", "uninstall needs root or administrator rights");
    }

    @Test
    void aDryRunOnlyTellsWhatItWouldDo() throws Exception {
        contains(installAndRemove("Mac", "/etc", "--dry-run")[0], "would run: write /Library/LaunchDaemons/org.jtak.server.plist", "would run: launchctl bootstrap system /Library/LaunchDaemons/org.jtak.agent.plist");
        contains(installAndRemove("FreeBSD", "/etc", "--dry-run")[0], "would run: add jtak_enable=\"YES\" to /etc/rc.conf");
        child.tool("cat", "echo runit").tool("sv", "");
        child.remove("useradd");
        String[] steps = installAndRemove("", "/etc/sv", "--dry-run");
        contains(steps[0], "would run: add the jtak user to /etc/passwd and /etc/group");
        assertFalse(steps[1].contains("jtak:x:"), steps[1]);
        assertEquals(List.of(), child.calls().stream().filter(c -> c.startsWith("chown")).toList());
    }

    @Test
    void theServicesOfAMacAreRemoved() throws Exception {
        child.tool("launchctl", "");
        contains(program("Mac", "/etc", "uninstall", "--data", data().toString(), NEXT), "exit 0");
        inOrder(child.calls(), "launchctl bootout system/org.jtak.server", "launchctl bootout system/org.jtak.agent");
    }

    @Test
    void installingCanJoinVpns() throws Exception {
        child.tool("cat", "echo systemd").tool("systemctl", "").tool("id", "echo uid=999");
        child.tool("tailscale", "[ \"$1\" = status ] && echo '{\"BackendState\":\"Running\",\"Self\":{\"DNSName\":\"tak.example.ts.net.\",\"TailscaleIPs\":[\"100.64.0.1\"]}}'; exit 0");
        child.tool("zerotier-cli", "exit 1");
        String printed = program("", "/etc/systemd/system", "install", "--data", data().toString(), "--tailscale", "tskey-auth-test", "--tailscale-hostname", "tak", "--zerotier", "8056c2e21c000001", NEXT);
        contains(printed, "connected to Tailscale as tak.example.ts.net", "zerotier-cli join failed", "https://tak.example.ts.net:", "VPN names");
        assertFalse(printed.contains("tskey-auth-test"), printed);
        assertTrue(child.calls().contains("tailscale up --timeout=90s --authkey=tskey-auth-test --hostname=tak"));
    }

    @Test
    void aVpnNameThatCannotBeSavedDoesNotStopTheInstall() throws Exception {
        String config = data().resolve("config.json").toString();
        child.tool("cat", "echo systemd").tool("systemctl", "").tool("id", "echo uid=999");
        // A file that something is mounted on can be read and not replaced.
        child.tool("tailscale", "[ \"$1\" = status ] && { /usr/bin/mount --bind " + config + " " + config + "; echo '{\"BackendState\":\"Running\",\"Self\":{\"TailscaleIPs\":[\"100.64.0.1\"]}}'; }; exit 0");
        String printed = program("", "/etc/systemd/system", "install", "--data", data().toString(), "--tailscale", "tskey-auth-test", NEXT);
        contains(printed, "connected to Tailscale as 100.64.0.1", "add-host-names failed", "exit 0");
        assertFalse(printed.contains("VPN names"), printed);
    }

    @Test
    void aFirewallThatHasToBeChangedByHandIsNamedLast() throws Exception {
        child.tool("npfctl", "echo 'filtering: active'");
        contains(program("NetBSD", "/etc", "install", "--data", data().toString(), NEXT), "One step is left: NPF is active");
    }

    @Test
    void installingStopsWhenItCannotGoOn() throws Exception {
        child.tool("cat", "echo systemd").tool("systemctl", "").tool("id", "echo uid=999");
        contains(program("", "/etc/systemd/system", "install", "--data", data().toString(), "--address", "not an address", NEXT), "install-prepare failed", "exit 1");
        Files.delete(dir.resolve("home/bin/jtak"));
        contains(program("", "/etc/systemd/system", "install", "--data", data().toString(), NEXT), "install from a release archive", "exit 1");
    }

    @Test
    void anInstalledCopyUsesItsOwnDataFolder() throws Exception {
        contains(program("", "/var/lib/jtak", "version", NEXT), "exit 0 data in /var/lib/jtak");
        contains(program("", "/etc", "version", NEXT), "exit 0 data in data");
    }

    @Test
    void aVpnWithoutAUsableNameChangesNothing() throws Exception {
        child.tool("cat", "echo systemd").tool("systemctl", "").tool("id", "echo uid=999").tool("tailscale", "echo '{}'").tool("zerotier-cli", "exit 1");
        String[] install = {"/etc/systemd/system", "install", "--data", data().toString(), "--address", "tak.example.org", "--tailscale", "tskey-auth-test", NEXT};
        String printed = program("", install);
        contains(printed, "https://tak.example.org:");
        assertFalse(printed.contains("VPN names"), printed);
        child.tool("tailscale", "[ \"$1\" = status ] && echo '{\"BackendState\":\"Running\",\"Self\":{\"TailscaleIPs\":[\"100.64.0.1\"]}}'; exit 0");
        contains(program("", install), "https://100.64.0.1:", "VPN names", "100.64.0.1");
    }

    /** Runs the control service in the sandbox, asks it for one thing and stops it. */
    public static final class ControlServiceProgram {
        private ControlServiceProgram() {
        }

        public static void main(String[] args) throws Exception {
            if (!Files.exists(ChildJava.SANDBOX_MARK)) {
                throw new IllegalStateException("refusing to control a real server");
            }
            Path data = Path.of(args[0]);
            Thread service = new Thread(() -> {
                try {
                    System.out.println("ended with " + Main.execute(new String[] {"agent", "--data", data.toString()}));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            service.start();
            org.jtak.agent.AgentFiles files = new org.jtak.agent.AgentFiles(data);
            ServerTest.waitFor(() -> String.valueOf(files.agentStatus() != null), "true", WAIT_MILLIS);
            String id = files.request("restart", Map.of(), "test");
            System.out.println(ServerTest.waitFor(() -> String.valueOf(files.readResult(id)), "restarted", WAIT_MILLIS));
            if (args.length > 1) {
                Files.setLastModifiedTime(Path.of(args[1]), java.nio.file.attribute.FileTime.from(java.time.Instant.now().plusSeconds(60)));
                service.join(WAIT_MILLIS);
            }
            service.interrupt();
            service.join(WAIT_MILLIS);
        }
    }

    @Test
    void theControlServiceAnswersUntilItIsStopped() throws Exception {
        child.tool("cat", "echo systemd").tool("systemctl", "").tool("nft", "");
        String printed = child.run(ControlServiceProgram.class, Map.of("JAVA_TOOL_OPTIONS", "-Djtak.home=" + dir.resolve("home")), data().toString());
        contains(printed, "ok=true", "restarted", "ended with 0");
        assertTrue(child.calls().contains("systemctl restart jtak"));
    }

    @Test
    void controlCommandsCheckWhatTheyAreGiven() throws Exception {
        child.tool("cat", "echo systemd").tool("systemctl", "").tool("tailscale", "echo '{}'").tool("zerotier-cli", "echo '{}'").tool("nft", "");
        String[][] lines = {{"restart"}, {"update"}, {"tailscale"}, {"tailscale", "up", "login", "--hostname", "tak"}, {"tailscale", "down"}, {"tailscale", "sideways"}, {"zerotier"},
            {"zerotier", "join"}, {"zerotier", "leave", "8056c2e21c000001"}, {"zerotier", "join", "short"}, {"zerotier", "sideways"}, {"tailscale", "up", "not-a-key"}, {"tailscale", "up", "--auth-key", "not-a-key"}, {"tailscale", "up"}, {"firewall"},
            {"update", Files.writeString(dir.resolve("not-a-program.jar"), "text").toString()}};
        List<String> args = new ArrayList<>(List.of("/etc"));
        for (String[] line : lines) {
            args.addAll(List.of(line));
            args.addAll(List.of("--data", data().toString(), NEXT));
        }
        Files.createDirectories(data());
        String printed = program("", args.toArray(String[]::new));
        List<String> codes = printed.lines().filter(l -> l.startsWith("exit ")).map(l -> l.split(" ")[1]).toList();
        assertEquals(List.of("0", "2", "0", "1", "0", "2", "0", "2", "0", "2", "2", "2", "2", "1", "0", "1"), codes, printed);
        assertFalse(printed.contains("update installed"), printed);
        contains(printed, "restarted", "usage: update FILE.jar", "Tailscale needs a sign-in", "usage: tailscale status", "usage: zerotier join NETWORK_ID", "16 hexadecimal characters", "starts with tskey-");
        assertTrue(child.calls().contains("systemctl restart jtak"));
    }

    @Test
    void theControlServiceStartsAgainFromANewProgram() throws Exception {
        child.tool("cat", "echo systemd").tool("systemctl", "").tool("nft", "");
        Path program = Files.write(Files.createDirectories(dir.resolve("home/lib")).resolve("jtak-server.jar"), UpdatesTest.jar("9.9.9"));
        String printed = child.run(ControlServiceProgram.class, Map.of("JAVA_TOOL_OPTIONS", "-Djtak.home=" + dir.resolve("home")), data().toString(), program.toString());
        contains(printed, "ended with " + org.jtak.agent.Agent.RELAUNCH_EXIT_CODE);
    }

    @Test
    void addressesOfVpnsAreShownSoThatTheyCanBeOpened() throws Exception {
        child.tool("cat", "echo systemd").tool("systemctl", "").tool("id", "echo uid=999").tool("zerotier-cli", "exit 1");
        child.tool("tailscale", "[ \"$1\" = status ] && echo '{\"BackendState\":\"Running\",\"Self\":{\"DNSName\":\"tak.\",\"TailscaleIPs\":[\"fd7a:115c:a1e0::1\"]}}'; exit 0");
        String printed = program("", "/etc/systemd/system", "install", "--zerotier", "8056c2e21c000001", NEXT, "install", "--tailscale", "login", NEXT, "install", "--tailscale=", NEXT);
        contains(printed, "data folder:     /var/lib/jtak", "Joining ZeroTier network", "zerotier-cli join failed", "https://[fd7a:115c:a1e0::1]:", "fd7a:115c:a1e0::1, tak",
                "sign in with the link below", "Connecting to Tailscale\n", "added to the server certificate");
        assertFalse(printed.contains("https://fd7a"), printed);
        assertFalse(printed.contains("certificate update pending"), printed);
    }
}
