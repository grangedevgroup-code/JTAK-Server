package org.jtak.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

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
    private ChildJava child;

    @BeforeEach
    void start() throws Exception {
        child = new ChildJava(dir.resolve("tools"));
    }

    // A test that expects a missing tool must never reach a real one.
    private static void needsMissing(String tool) {
        assumeTrue(Agent.which(tool) == null, "a real " + tool + " is installed here");
    }

    /** Runs inside the child program. */
    public static final class Program {
        private Program() {
        }

        public static void main(String[] args) throws Exception {
            Agent agent = new Agent(Path.of(args[0]), Path.of(args[0]));
            Agent.Outcome o = switch (args[1]) {
                case "up" -> Vpn.tailscaleUp(agent, args[2], args[3]);
                case "down" -> Vpn.tailscaleDown();
                case "status" -> new Agent.Outcome(true, Json.write(Json.map("tailscale", Vpn.tailscaleStatus(), "zerotier", Vpn.zerotierStatus())),
                        Vpn.names(Json.map("tailscale", Vpn.tailscaleStatus(), "zerotier", Vpn.zerotierStatus())).toString());
                default -> Vpn.zerotier(agent, args[1], args[2]);
            };
            System.out.println(o.ok() + "|" + o.message() + "|" + o.output());
        }
    }

    private String run(String os, String... args) throws Exception {
        String[] all = new String[args.length + 1];
        all[0] = dir.toString();
        System.arraycopy(args, 0, all, 1, args.length);
        return child.run(Program.class, Map.of("JAVA_TOOL_OPTIONS", os.isEmpty() ? "-Dx=1" : "-Dos.name=" + os), all);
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
        needsMissing("tailscale");
        needsMissing("zerotier-cli");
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
        needsMissing("tailscale");
        needsMissing("zerotier-cli");
        child.tool("sh", "exec /bin/sh \"$@\"").tool("sysrc", "").tool("service", "").tool("rcctl", "");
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
}
