package org.jtak;

import org.jtak.core.Voice;
import org.jtak.install.Installer;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstallerTest {
    static final Installer.Layout L = new Installer.Layout(Path.of("/opt/jtak"), Path.of("/opt/jtak/bin/jtak"),
            Path.of("/var/lib/jtak"), Path.of("/var/log/jtak.log"), "linux");

    @Test
    void serviceFilesRunAsTheServiceUser() {
        String unit = Installer.systemdUnit(L);
        assertTrue(unit.contains("User=jtak"));
        assertTrue(unit.contains("ExecStart=/opt/jtak/bin/jtak run --data /var/lib/jtak"));
        assertTrue(unit.contains("ReadWritePaths=/var/lib/jtak"));
        assertTrue(unit.contains("SuccessExitStatus=143"));
        assertTrue(Installer.openrcScript(L).contains("command_user=\"jtak:jtak\""));
        assertTrue(Installer.runitScript(L).contains("chpst -u jtak:jtak"));
        assertTrue(Installer.rcdScript(L).contains("command_args=\"-r -R 5 -u jtak"));
        assertTrue(Installer.launchdPlist(L).contains("<string>/var/lib/jtak</string>"));
    }

    @Test
    void servicesComeBackAfterCrashesAndReboots() {
        assertTrue(Installer.systemdUnit(L).contains("Restart=always"));
        assertTrue(Installer.systemdUnit(L).contains("StartLimitIntervalSec=0"));
        assertTrue(Installer.openrcScript(L).contains("supervisor=supervise-daemon"));
        assertTrue(Installer.launchdPlist(L).contains("<key>KeepAlive</key><true/>"));
        String agent = Installer.agentSystemdUnit(L);
        assertTrue(agent.contains("ExecStart=/opt/jtak/bin/jtak agent --data /var/lib/jtak"));
        assertTrue(agent.contains("Restart=always"));
        assertTrue(!agent.contains("User="), "the agent runs as root");
        assertTrue(Installer.agentOpenrcScript(L).contains("respawn_max=0"));
        assertTrue(Installer.agentRcdScript(L).contains("-r -R 5"));
        String task = Installer.windowsTaskXml(L);
        assertTrue(task.contains("<RestartOnFailure>"));
        assertTrue(task.contains("<BootTrigger>"));
        assertTrue(task.contains("S-1-5-18"));
    }

    @Test
    void windowsTaskXmlIsLittleEndianUtf16() {
        byte[] b = Installer.taskXmlBytes("<?xml");
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                new byte[] {(byte) 0xFF, (byte) 0xFE, '<', 0, '?', 0},
                java.util.Arrays.copyOf(b, 6));
    }

    @Test
    void windowsTaskQuotesTheLauncherPath() {
        Installer.Layout w = new Installer.Layout(Path.of("C:/Program Files/JTAK"), Path.of("C:/Program Files/JTAK/bin/../bin/jtak.cmd"),
                Path.of("C:/ProgramData/JTAK"), Path.of("C:/ProgramData/JTAK/jtak.log"), "windows");
        String xml = Installer.windowsTaskXml(w);
        assertTrue(xml.contains("<Command>\"" + Path.of("C:/Program Files/JTAK/bin/jtak.cmd") + "\"</Command>"), xml);
    }

    @Test
    void findsNftablesInputChainsInEveryFamily() {
        String ruleset = """
                table inet filter {
                	chain input {
                		type filter hook input priority filter; policy drop;
                		ct state established,related accept
                	}
                	chain forward {
                		type filter hook forward priority filter; policy drop;
                	}
                }
                table ip nat {
                	chain prerouting {
                		type nat hook prerouting priority dstnat; policy accept;
                	}
                }
                table ip6 legacy {
                	chain INPUT {
                		type filter hook input priority filter; policy accept;
                	}
                }
                table bridge br {
                	chain in {
                		type filter hook input priority filter; policy accept;
                	}
                }
                """;
        assertEquals(List.of("inet filter input", "ip6 legacy INPUT"), org.jtak.install.Firewall.nftInputChains(ruleset));
        assertTrue(org.jtak.install.Firewall.nftInputChains("").isEmpty());
    }

    @Test
    void onlyFilteringIptablesChainsCount() {
        assertTrue(org.jtak.install.Firewall.filtersInput("-P INPUT DROP\n-A INPUT -i lo -j ACCEPT\n"));
        assertTrue(org.jtak.install.Firewall.filtersInput("-P INPUT ACCEPT\n-A INPUT -p tcp -j REJECT\n"));
        assertFalse(org.jtak.install.Firewall.filtersInput("-P INPUT ACCEPT\n"));
    }

    @Test
    void firewallPortsFollowTheConfiguration() throws Exception {
        Config c = new Config();
        c.calls.put("disabled", true);
        Path data = Files.createTempDirectory("jtak-fw");
        int[][] p = Installer.ports(c, data);
        assertArrayEquals(new int[] {c.tcpPort, c.tlsPort, c.httpPort, c.httpsPort, c.enrollPort, 8554, 1935, Voice.DEFAULT_PORT}, p[0]);
        assertArrayEquals(new int[] {c.udpPort, 8000, 8001, Voice.DEFAULT_PORT}, p[1]);
        c.video.put("enabled", false);
        c.acme.put("enabled", true);
        p = Installer.ports(c, data);
        assertArrayEquals(new int[] {c.tcpPort, c.tlsPort, c.httpPort, c.httpsPort, c.enrollPort, Voice.DEFAULT_PORT, 80}, p[0]);
        assertArrayEquals(new int[] {c.udpPort, Voice.DEFAULT_PORT}, p[1]);
        c.voice.put("enabled", false);
        c.acme.put("enabled", false);
        Files.writeString(data.resolve("federation.json"), "{\"enabled\":false,\"v1Port\":9000,\"v2Port\":9001}");
        assertEquals(5, Installer.ports(c, data)[0].length);
        Files.writeString(data.resolve("federation.json"),
                "{\"enabled\":true,\"v1Port\":0,\"v2Port\":9101,\"tokenAuth\":{\"enabled\":true,\"port\":9102}}");
        c.udpPort = 0;
        p = Installer.ports(c, data);
        assertArrayEquals(new int[] {c.tcpPort, c.tlsPort, c.httpPort, c.httpsPort, c.enrollPort, 9101, 9102}, p[0]);
        assertEquals(0, p[1].length);
    }

    @Test
    void firewallOpensTheCallRelayUnlessCallsAreOff() throws Exception {
        Config c = new Config();
        Path data = Files.createTempDirectory("jtak-fw-calls");
        c.calls.put("turnPort", 3478);
        c.calls.put("relayPorts", "50000-50002");
        assertTrue(udpPorts(c, data).containsAll(List.of(3478, 50000, 50001, 50002)));
        c.calls.put("disabled", true);
        assertFalse(udpPorts(c, data).contains(3478));
    }

    @Test
    void neighboringPortsBecomeOneRange() {
        assertEquals(List.of("80", "8000", "8001", "49160-49200"), org.jtak.install.Firewall.ranges(
                java.util.stream.IntStream.concat(java.util.stream.IntStream.of(8001, 80, 8000),
                        java.util.stream.IntStream.rangeClosed(49160, 49200)).toArray(), "-"));
        assertEquals(List.of(), org.jtak.install.Firewall.ranges(new int[0], "-"));
    }

    @Test
    void iptablesRulesStayWithinTheirPortLimit() throws Exception {
        int[] udp = Installer.ports(new Config(), Files.createTempDirectory("jtak-fw-rules"))[1];
        assertEquals(1, org.jtak.install.Firewall.multiports(udp).size());
        int[] scattered = java.util.stream.IntStream.range(0, 40).map(i -> 2000 + i * 2).toArray();
        List<String> rules = org.jtak.install.Firewall.multiports(scattered);
        assertTrue(rules.stream().allMatch(r -> r.split("[,:]").length <= 15), rules.toString());
        assertEquals(40, rules.stream().mapToInt(r -> r.split(",").length).sum());
    }

    private static List<Integer> udpPorts(Config c, Path data) {
        return java.util.Arrays.stream(Installer.ports(c, data)[1]).boxed().toList();
    }

    @Test
    void everyInitSystemGetsTheServerAndItsControlAgent() {
        Installer.Layout bsd = new Installer.Layout(Path.of("/usr/local/jtak"), Path.of("/usr/local/jtak/bin/jtak"),
                Path.of("/var/db/jtak"), Path.of("/var/log/jtak.log"), "openbsd");
        assertTrue(Installer.systemdUnit(L).contains("ExecStartPre=-+/opt/jtak/bin/jtak firewall --data /var/lib/jtak"));
        assertTrue(Installer.openrcScript(L).contains("firewall --data"));
        assertTrue(Installer.runitScript(L).contains("firewall --data"));
        assertTrue(Installer.rcdScript(L).contains("start_precmd=jtak_precmd"));
        String sysv = Installer.sysvinitScript(L, "run");
        assertTrue(sysv.contains("# Provides:          jtak"));
        assertTrue(sysv.contains("su -s /bin/sh jtak -c"));
        assertTrue(sysv.contains("firewall --data"));
        String sysvAgent = Installer.sysvinitScript(L, "agent");
        assertTrue(sysvAgent.contains("# Provides:          jtak-agent"));
        assertFalse(sysvAgent.contains("su -s"), "the agent runs as root");
        assertTrue(Installer.superviseScript(L, "agent").contains("/opt/jtak/bin/jtak agent --data /var/lib/jtak"));
        String open = Installer.openbsdRcScript(bsd, "run");
        assertTrue(open.contains("daemon_user=\"jtak\""));
        assertTrue(open.contains("rc_bg=YES"));
        assertFalse(Installer.openbsdRcScript(bsd, "agent").contains("daemon_user"));
        String net = Installer.netbsdRcScript(bsd, "agent");
        assertTrue(net.contains("name=\"jtak_agent\""));
        assertTrue(net.contains("start_cmd=\"do_start\""));
        assertTrue(Installer.launchdPlist(L, "agent").contains("<string>org.jtak.agent</string>"));
        assertTrue(Installer.windowsTaskXml(L, "agent").contains("agent --data"));
    }

    @Test
    void generatedShellScriptsParse() throws Exception {
        Path sh = Path.of("/bin/sh");
        if (!Files.isExecutable(sh)) {
            return;
        }
        Installer.Layout bsd = new Installer.Layout(Path.of("/usr/local/jtak"), Path.of("/usr/local/jtak/bin/jtak"),
                Path.of("/var/db/jtak"), Path.of("/var/log/jtak.log"), "netbsd");
        Map<String, String> scripts = new java.util.LinkedHashMap<>();
        scripts.put("runit", Installer.runitScript(L));
        scripts.put("rcd", Installer.rcdScript(L));
        scripts.put("agent-rcd", Installer.agentRcdScript(L));
        for (String cmd : List.of("run", "agent")) {
            scripts.put("sysv-" + cmd, Installer.sysvinitScript(L, cmd));
            scripts.put("supervise-" + cmd, Installer.superviseScript(L, cmd));
            scripts.put("netbsd-" + cmd, Installer.netbsdRcScript(bsd, cmd));
            scripts.put("openbsd-" + cmd, Installer.openbsdRcScript(bsd, cmd));
        }
        Path dir = Files.createTempDirectory("jtak-scripts");
        try {
            for (Map.Entry<String, String> e : scripts.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.writeString(f, e.getValue());
                Process p = new ProcessBuilder(sh.toString(), "-n", f.toString()).redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes());
                assertTrue(p.waitFor(20, TimeUnit.SECONDS));
                assertEquals(0, p.exitValue(), e.getKey() + " does not parse: " + out);
            }
        } finally {
            try (var s = Files.list(dir)) {
                for (Path f : s.toList()) {
                    Files.delete(f);
                }
            }
            Files.delete(dir);
        }
    }
}
