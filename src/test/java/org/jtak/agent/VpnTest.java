package org.jtak.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jtak.ChildJava;
import org.jtak.util.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Drives the VPN tools through made-up ones, so no real network is joined. */
class VpnTest {
    private static final String KEY = "tskey-auth-private";
    private static final String UP = "case \"$1\" in status) echo '{\"BackendState\":\"STATE\",\"Self\":{\"DNSName\":\"tak.example.ts.net.\",\"HostName\":\"tak\",\"TailscaleIPs\":[\"100.64.0.1\",\"127.0.0.1\"]},"
            + "\"CurrentTailnet\":{\"Name\":\"example\"}}';; *) echo \"done $*\";; esac";
    private static final String NETWORK = "8056c2e21c000001";
    private static final String ZEROTIER = "case \"$*\" in '-j info') echo '{\"address\":\"abcdef1234\",\"online\":true}';; '-j listnetworks') echo '[{\"nwid\":\"" + NETWORK
            + "\",\"name\":\"field\",\"status\":\"OK\",\"assignedAddresses\":[\"10.1.1.5/24\",\"fd00::5\"]},7]';; esac";

    @TempDir
    Path dir;
    private Path downloads;
    private ChildJava child;
    private DownloadSite site;

    @BeforeEach
    void start() throws Exception {
        downloads = Files.createDirectories(dir.resolve("downloads"));
        child = new ChildJava(dir.resolve("tools")).sandboxed();
        child.tool("sh", "exec /bin/sh \"$@\"");
    }

    /** Runs inside the child program. */
    public static final class Program {
        private Program() {
        }

        public static void main(String[] args) throws Exception {
            if (!Files.exists(ChildJava.SANDBOX_MARK)) {
                throw new IllegalStateException("refusing to set up a VPN outside the sandbox");
            }
            Agent agent = new Agent(Path.of(args[0]), Path.of(args[0]));
            Agent.Outcome o;
            try {
                o = outcome(agent, args);
            } catch (IOException e) {
                o = new Agent.Outcome(false, "stopped by " + e.getMessage(), "");
            }
            System.out.println(o.ok() + "|" + o.message() + "|" + o.output());
        }

        private static Agent.Outcome outcome(Agent agent, String... args) throws Exception {
            return switch (args[1]) {
                case "up" -> Vpn.tailscaleUp(agent, args[2], args[3]);
                case "down" -> Vpn.tailscaleDown();
                case "status" -> new Agent.Outcome(true, Json.write(Json.map("tailscale", Vpn.tailscaleStatus(), "zerotier", Vpn.zerotierStatus())),
                        Vpn.names(Json.map("tailscale", Vpn.tailscaleStatus(), "zerotier", Vpn.zerotierStatus())).toString());
                case "addresses" -> new Agent.Outcome(true, "", Vpn.addressesOn(args[2], java.time.Duration.ofMillis(1)).toString());
                default -> Vpn.zerotier(agent, args[1], args[2]);
            };
        }
    }

    private String run(String os, String... args) throws Exception {
        String[] all = new String[args.length + 1];
        all[0] = dir.toString();
        System.arraycopy(args, 0, all, 1, args.length);
        String options = (os.isEmpty() ? "" : "-Dos.name=" + os + " ") + (site == null ? "" : site.options()) + " -Djava.io.tmpdir=" + downloads;
        return child.run(Program.class, Map.of("JAVA_TOOL_OPTIONS", options), all);
    }

    private static void contains(String text, String... parts) {
        assertTrue(Arrays.stream(parts).allMatch(text::contains), text);
    }

    @Test
    void tailscaleConnectsWithoutShowingItsKey() throws Exception {
        child.tool("tailscale", UP.replace("STATE", "Running"));
        String up = run("", "up", KEY, "tak-server");
        contains(up, "true|connected to Tailscale as tak.example.ts.net", "--authkey=tskey-...", "--hostname=tak-server");
        assertFalse(up.contains(KEY), up);
        assertEquals("tailscale up --timeout=90s --authkey=" + KEY + " --hostname=tak-server", child.calls().getFirst());
        contains(run("", "down"), "true|disconnected from Tailscale");
        child.tool("tailscale", UP.replace("STATE", "NeedsLogin"));
        contains(run("", "up", "", ""), "false|Tailscale needs a sign-in");
        contains(run("", "up", KEY, ""), "false|Tailscale did not connect");
        child.tool("tailscale", "exit 1");
        contains(run("", "down"), "false|tailscale down failed");
    }

    @Test
    void zerotierNetworksAreJoinedAndLeft() throws Exception {
        child.tool("zerotier-cli", ZEROTIER);
        contains(run("", "join", NETWORK), "true|joined ZeroTier network " + NETWORK + " as 10.1.1.5, fd00::5");
        contains(run("", "leave", NETWORK), "true|left ZeroTier network " + NETWORK);
        assertTrue(child.calls().containsAll(List.of("zerotier-cli join " + NETWORK, "zerotier-cli leave " + NETWORK)));
        child.tool("zerotier-cli", "echo refused; exit 2");
        contains(run("", "join", NETWORK), "false|zerotier-cli join failed|refused");
    }

    @Test
    void theStatusSurvivesToolsThatAnswerNonsense() throws Exception {
        child.tool("tailscale", UP.replace("STATE", "Running")).tool("zerotier-cli", ZEROTIER);
        contains(run("", "status"), "\"state\":\"Running\"", "\"tailnet\":\"example\"", "\"online\":true", "|[100.64.0.1, tak.example.ts.net, 10.1.1.5, fd00::5]");
        child.tool("tailscale", "echo broken").tool("zerotier-cli", "echo broken");
        contains(run("", "status"), "\"state\":\"unknown\"", "\"online\":false");
    }

    @Test
    void missingToolsAreReported() throws Exception {
        contains(run("", "down"), "false|Tailscale is not installed");
        contains(run("", "leave", NETWORK), "false|ZeroTier is not installed");
        contains(run("", "status"), "\"tailscale\":{\"installed\":false}", "\"zerotier\":{\"installed\":false}", "|[]");
    }

    private void installs(String installer, String made, String script) throws Exception {
        Path target = dir.resolve("tools").resolve(made);
        child.tool(installer, "printf '%s\\n' '#!/bin/sh' \"" + script.replace("\"", "\\\"").replace("$", "\\$") + "\" > '" + target + "'; /bin/chmod +x '" + target + "'");
    }

    @Test
    void missingToolsAreInstalledWithTheSystemsPackages() throws Exception {
        child.tool("sysrc", "").tool("service", "").tool("rcctl", "");
        installs("pkg", "tailscale", "echo {}");
        contains(run("FreeBSD", "up", KEY, ""), "false|Tailscale did not connect");
        List<String> calls = child.calls();
        assertEquals("pkg install -y tailscale", calls.getFirst());
        assertTrue(calls.contains("sysrc tailscaled_enable=YES") && calls.contains("service tailscaled start"), calls.toString());
        Files.delete(dir.resolve("tools").resolve("tailscale"));

        installs("pkg_add", "zerotier-cli", "exit 3");
        contains(run("OpenBSD", "join", NETWORK), "false|zerotier-cli join failed");
        calls = child.calls();
        assertTrue(calls.contains("pkg_add -I zerotier") && calls.contains("rcctl enable zerotier") && calls.contains("rcctl start zerotier"), calls.toString());
        Files.delete(dir.resolve("tools").resolve("zerotier-cli"));

        installs("winget", "tailscale", "echo {}");
        contains(run("Windows", "up", KEY, ""), "false|Tailscale did not connect");
        assertTrue(child.calls().getFirst().startsWith("winget install --id Tailscale.Tailscale -e --silent"));
    }

    // An install script that leaves the named tool behind.
    private String leaves(String tool, String script) {
        Path target = dir.resolve("tools").resolve(tool);
        return "printf '%s\\n' '#!/bin/sh' '" + script + "' > '" + target + "'; /bin/chmod +x '" + target + "'\n";
    }

    private void nothingIsLeftBehind() throws IOException {
        try (Stream<Path> left = Files.list(downloads)) {
            assertEquals(List.of(), left.toList());
        }
    }

    @Test
    void linuxRunsTheInstallScriptsOfTheMakers() throws Exception {
        try (DownloadSite s = new DownloadSite(dir.resolve("site"))) {
            site = s;
            s.page("https://tailscale.com/install.sh", leaves("tailscale", "echo {}"));
            contains(run("Linux", "up", KEY, ""), "false|Tailscale did not connect");
            assertTrue(child.calls().getFirst().startsWith("sh "));

            contains(run("Linux", "join", NETWORK), "stopped by download of https://install.zerotier.com failed with status 404");
            nothingIsLeftBehind();
            child.tool("bash", "exec /bin/sh \"$@\"");
            s.page("https://install.zerotier.com/", "echo no repository; exit 7\n");
            contains(run("Linux", "join", NETWORK), "false|ZeroTier could not be installed|no repository");
            s.page("https://install.zerotier.com/", leaves("zerotier-cli", "exit 3"));
            contains(run("Linux", "join", NETWORK), "false|zerotier-cli join failed");
            assertTrue(child.calls().stream().anyMatch(c -> c.startsWith("bash ") && c.endsWith("zerotier-install.sh")));
            nothingIsLeftBehind();
        }
    }

    @Test
    void windowsAndMacUseTheMakersPackages() throws Exception {
        try (DownloadSite s = new DownloadSite(dir.resolve("site"))) {
            site = s;
            String arch = System.getProperty("os.arch").contains("aarch64") ? "arm64" : "amd64";
            s.page("https://pkgs.tailscale.com/stable/tailscale-setup-latest-" + arch + ".msi", "package");
            s.page("https://download.zerotier.com/dist/ZeroTier%20One.pkg", "package");
            child.tool("winget", "exit 1").tool("msiexec", leaves("tailscale", "echo {}"));
            contains(run("Windows", "up", KEY, ""), "false|Tailscale did not connect");
            List<String> calls = child.calls();
            assertTrue(calls.get(1).startsWith("msiexec /i ") && calls.get(1).endsWith("setup.msi /qn /norestart"), calls.toString());

            child.tool("installer", leaves("zerotier-cli", "exit 3"));
            contains(run("Mac", "join", NETWORK), "false|zerotier-cli join failed");
            assertTrue(child.calls().getFirst().endsWith("setup.pkg -target /"));
            nothingIsLeftBehind();
            child.remove("tailscale");
            contains(run("Mac", "up", KEY, ""), "false|Tailscale could not be installed|install the Tailscale app from");
        }
    }

    @Test
    void aFailedPackageInstallShowsItsOwnError() throws Exception {
        child.tool("pkg", "echo no space left; exit 1").tool("sysrc", "").tool("service", "echo unknown service; exit 1");
        contains(run("FreeBSD", "up", KEY, ""), "false|Tailscale could not be installed|no space left");
        assertEquals(List.of("pkg install -y tailscale"), child.calls());
    }

    @Test
    void aNodeThatWaitsForApprovalIsToldWhereToGetIt() throws Exception {
        child.tool("zerotier-cli", ZEROTIER.replace("\"OK\"", "\"ACCESS_DENIED\"").replace("{\"nwid\"", "{\"nwid\":\"other\"},{\"nwid\""));
        contains(run("", "join", NETWORK), "true|joined ZeroTier network " + NETWORK + "; authorize node abcdef1234 at https://my.zerotier.com/network/" + NETWORK);
        String count = dir.resolve("count").toString();
        child.tool("zerotier-cli", "echo x >> '" + count + "'\n" + ZEROTIER.replace("\"OK\"", "\"'$([ $(/usr/bin/wc -l < " + count + ") -gt 4 ] && echo OK || echo REQUESTING_CONFIGURATION)'\""));
        contains(run("", "join", NETWORK), "true|joined ZeroTier network " + NETWORK + " as 10.1.1.5, fd00::5");
    }

    /** Prints which commands the child program finds. */
    public static final class Paths {
        private Paths() {
        }

        public static void main(String[] args) {
            System.out.println("[" + Vpn.tailscaleCli() + "|" + Vpn.zerotierCli() + "]");
        }
    }

    @Test
    void windowsProgramsAreFoundInTheirFolders() throws Exception {
        String programs = dir.resolve("Programs").toString();
        Map<String, String> windows = Map.of("ProgramFiles", programs, "ProgramData", programs);
        contains(child.run(Paths.class, windows), "[null|null]");
        List<String> names = List.of("\\Tailscale\\tailscale.exe", "\\ZeroTier\\One\\zerotier-one_x86.exe");
        for (String name : names) {
            assertTrue(Files.writeString(Path.of(programs + name), "#!/bin/sh\necho \"called with $*\"\nexit 1\n").toFile().setExecutable(true));
        }
        contains(child.run(Paths.class, windows), "[" + programs + names.get(0) + "|" + programs + names.get(1) + "]");
        contains(child.run(Program.class, windows, dir.toString(), "leave", NETWORK), "false|zerotier-cli leave failed|called with -q leave " + NETWORK);
    }

    @Test
    void anInstalledProgramMayTakeAWhileToAppear() throws Exception {
        java.util.concurrent.atomic.AtomicInteger looks = new java.util.concurrent.atomic.AtomicInteger();
        java.time.Duration pause = java.time.Duration.ofMillis(1);
        Agent.Run installed = new Agent.Run(0, "");
        assertEquals("/usr/bin/late", Vpn.waitFor(installed, () -> looks.incrementAndGet() < 5 ? null : "/usr/bin/late", pause));
        assertEquals(null, Vpn.waitFor(installed, () -> null, pause));
        assertEquals(null, Vpn.waitFor(new Agent.Run(1, "failed"), () -> null, java.time.Duration.ofHours(1)), "a failed install was waited for");
    }

    @Test
    void aDownloadFolderWithSomethingElseInItIsKept() throws Exception {
        Path download = Files.writeString(downloads.resolve("setup.sh"), "");
        Path other = Files.writeString(downloads.resolve("someone-elses.txt"), "keep");
        Vpn.cleanup(download);
        assertFalse(Files.exists(download));
        assertEquals("keep", Files.readString(other));
    }

    @Test
    void aZerotierNetworkIsAskedAgainUntilItAnswers() throws Exception {
        String later = "[ \"$2\" = listnetworks ] && [ ! -e '" + dir + "/asked' ] && { : > '" + dir + "/asked'; echo '[{\"nwid\":\"" + NETWORK + "\",\"status\":\"REQUESTING_CONFIGURATION\"}]'; exit 0; }\n";
        child.tool("zerotier-cli", later + ZEROTIER);
        contains(run("", "join", NETWORK), "true|joined ZeroTier network " + NETWORK + " as 10.1.1.5, fd00::5");
        assertEquals(2, child.calls().stream().filter("zerotier-cli -j listnetworks"::equals).count());
    }

    @Test
    void joiningWaitsUntilTheNetworkGivesAnAddress() throws Exception {
        Path asked = dir.resolve("asked");
        String waiting = "[{\"nwid\":\"" + NETWORK + "\",\"status\":\"REQUESTING_CONFIGURATION\",\"assignedAddresses\":[]}]";
        child.tool("zerotier-cli", "if [ \"$*\" = '-j listnetworks' ] && [ ! -e " + asked + " ]; then : > " + asked + "; echo '" + waiting + "'; exit; fi; " + ZEROTIER);
        contains(run("", "join", NETWORK), "true|joined ZeroTier network " + NETWORK + " as 10.1.1.5, fd00::5");
        assertTrue(Files.exists(asked), "the first answer was never asked for");
    }

    @Test
    void bsdSystemsStartTheirNewServices() throws Exception {
        for (String tool : List.of("pkgin", "cp", "pkg_add")) {
            child.tool(tool, "");
        }
        child.tool("rcctl", "[ $1 = enable ]");
        child.tool("grep", "exit 0");
        contains(run("OpenBSD", "up", KEY, ""), "false|Tailscale could not be installed");
        assertTrue(child.calls().containsAll(List.of("pkg_add -I tailscale", "rcctl enable tailscaled", "rcctl start tailscaled")));
        contains(run("NetBSD", "up", KEY, ""), "false|Tailscale could not be installed");
        assertTrue(child.calls().containsAll(List.of("pkgin -y install tailscale", "cp /usr/pkg/share/examples/rc.d/tailscaled /etc/rc.d/")));
        contains(run("NetBSD", "join", NETWORK), "false|ZeroTier could not be installed");
        assertTrue(child.calls().containsAll(List.of("pkgin -y install zerotier", "cp /usr/pkg/share/examples/rc.d/zerotier /etc/rc.d/")));
    }

    @Test
    void windowsWithoutWingetGetsThePackageForItsProcessor() throws Exception {
        try (DownloadSite s = new DownloadSite(dir.resolve("site"))) {
            site = s;
            s.page("https://pkgs.tailscale.com/stable/tailscale-setup-latest-arm64.msi", "package");
            child.tool("msiexec", leaves("tailscale", "echo {}"));
            contains(run("Windows -Dos.arch=aarch64", "up", KEY, ""), "false|Tailscale did not connect");
            assertTrue(child.calls().getFirst().startsWith("msiexec /i "));
            child.remove("tailscale");
            s.page("https://pkgs.tailscale.com/stable/tailscale-setup-latest-amd64.msi", "package");
            contains(run("Windows -Dos.arch=amd64", "up", KEY, ""), "false|Tailscale did not connect");
        }
    }

    @Test
    void eachInstallScriptRunsInTheShellItWasWrittenFor() throws Exception {
        try (DownloadSite s = new DownloadSite(dir.resolve("site"))) {
            site = s;
            child.tool("bash", "exec /bin/sh \"$@\"");
            s.page("https://tailscale.com/install.sh", leaves("tailscale", "echo {}"));
            contains(run("Linux", "up", KEY, ""), "false|Tailscale did not connect");
            assertTrue(child.calls().getFirst().startsWith("sh "));
            // Only the system's own bash is left, which is not in the folders this program looks in by itself.
            child.remove("bash");
            s.page("https://install.zerotier.com/", leaves("zerotier-cli", "exit 3"));
            contains(run("Linux", "join", NETWORK), "false|zerotier-cli join failed");
        }
    }

    @Test
    void aNetworkThatNeverGivesAnAddressIsGivenUp() throws Exception {
        child.tool("zerotier-cli", "case \"$*\" in '-j listnetworks') echo '[{\"nwid\":\"" + NETWORK + "\",\"status\":\"OK\",\"assignedAddresses\":[]}]';; *) echo '{}';; esac");
        contains(run("", "addresses", NETWORK), "true||[]");
        assertEquals(20, child.calls().stream().filter("zerotier-cli -j listnetworks"::equals).count());
    }

    @Test
    void addressesOfThisComputerOnlyAreLeftOut() {
        java.util.Map<String, Object> status = org.jtak.util.Json.map("tailscale", org.jtak.util.Json.map("addresses", List.of(" ", "127.0.0.1", "::1", "100.64.0.9")),
                "zerotier", org.jtak.util.Json.map("networks", List.of(org.jtak.util.Json.map("addresses", List.of("::12", "12.7.0.1")))));
        assertEquals(List.of("100.64.0.9", "::12", "12.7.0.1"), Vpn.names(status));
    }
}
