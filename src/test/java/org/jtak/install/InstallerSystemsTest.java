package org.jtak.install;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jtak.Config;
import org.jtak.install.Installer.Manager;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Installs and removes the service on made-up computers with every kind of service manager. */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "service files of the other systems need POSIX permissions")
class InstallerSystemsTest {
    private static final String INIT = "cat /proc/1/comm";
    private static final String RC_CONF = "# my own settings\nsshd_enable=\"YES\"\n";
    private static final int[] TCP = {8088, 8089};
    private static final int[] UDP = {8087};

    @TempDir
    private Path dir;
    private int made;

    private MadeUpComputer computer() throws IOException {
        return new MadeUpComputer(Files.createDirectories(dir.resolve("computer-" + made++)));
    }

    private static Installer.Layout layout(MadeUpComputer c, String os) {
        return new Installer.Layout(c.at("/opt/jtak"), c.at("/opt/jtak/bin/jtak"), c.at("/data"), c.at("/data.log"), os);
    }

    private static Installer installer(MadeUpComputer c, String os) {
        return new Installer(layout(c, os), false, c);
    }

    // Installs twice, as an update does, and checks that removing the service leaves only what was there before.
    private static List<String> installed(MadeUpComputer c, String os, Manager manager, String... files) throws Exception {
        Set<String> before = c.files();
        assertEquals(manager, installer(c, os).install(TCP, UDP));
        List<String> first = c.changes();
        Set<String> added = c.files();
        added.removeAll(before);
        added.remove("/data.log");
        assertEquals(new TreeSet<>(List.of(files)), added);
        for (String file : files) {
            if (!Files.isSymbolicLink(c.at(file))) {
                boolean isUnit = file.endsWith(".service") || file.endsWith(".plist");
                assertEquals(isUnit ? "rw-r--r--" : "rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(c.at(file))), file);
                assertTrue(c.text(file).contains(file.contains("/log/") ? "svlogd" : "/opt/jtak/bin/jtak"), file);
            }
        }
        assertEquals(manager, installer(c, os).install(TCP, UDP));
        added.add("/data.log");
        added.addAll(before);
        assertEquals(added, c.files());
        c.changes();
        installer(c, os).uninstall();
        before.add("/data.log");
        assertEquals(before, c.files(), "something stayed behind");
        assertTrue(Files.isDirectory(c.at("/data")), "removing the service deleted the data");
        return first;
    }

    private static void has(List<String> calls, String... wanted) {
        int from = 0;
        for (String call : wanted) {
            int at = calls.subList(from, calls.size()).indexOf(call);
            assertTrue(at >= 0, "no \"" + call + "\" in its place among " + calls);
            from += at + 1;
        }
    }

    @Test
    void systemd() throws Exception {
        MadeUpComputer c = computer().folder("/run/systemd/system").with("useradd").file("/usr/sbin/nologin", "");
        has(installed(c, "linux", Manager.SYSTEMD, "/etc/systemd/system/jtak.service", "/etc/systemd/system/jtak-agent.service"),
                "useradd --system --home-dir /data --no-create-home --shell /usr/sbin/nologin --user-group jtak", "chown -R jtak:jtak /data", "chmod 750 /data",
                "chown jtak:jtak /data.log", "systemctl daemon-reload", "systemctl enable jtak jtak-agent", "systemctl restart jtak-agent", "systemctl restart jtak");
        has(c.changes(), "systemctl disable --now jtak jtak-agent", "systemctl daemon-reload");
        assertEquals(Manager.SYSTEMD, installer(computer().answers(INIT, "systemd\n"), "linux").detect());
    }

    @Test
    void openrc() throws Exception {
        MadeUpComputer c = computer().folder("/run/openrc").with("openrc-run", "adduser");
        has(installed(c, "linux", Manager.OPENRC, "/etc/init.d/jtak", "/etc/init.d/jtak-agent"), "addgroup -S jtak",
                "adduser -S -D -H -h /data -s /sbin/nologin -G jtak jtak", "rc-update add jtak default", "rc-service jtak-agent restart", "rc-service jtak restart");
        has(c.changes(), "rc-service jtak stop", "rc-update del jtak default", "rc-update del jtak-agent default");
        assertEquals(Manager.OPENRC, installer(computer().with("openrc-run").file("/sbin/openrc", "").answers(INIT, "init"), "linux").detect());
        assertEquals(Manager.NONE, installer(computer().with("openrc-run").file("/sbin/openrc", "").answers(INIT, "sh"), "linux").detect());
        assertEquals(Manager.NONE, installer(computer().with("openrc-run").answers(INIT, "init"), "linux").detect());
        assertEquals(Manager.NONE, installer(computer().folder("/run/openrc"), "linux").detect());
    }

    @Test
    void runit() throws Exception {
        for (boolean isArtix : new boolean[] {false, true}) {
            MadeUpComputer c = computer().answers(INIT, isArtix ? "runsvdir" : "runit").answers("id jtak", "uid=999(jtak)");
            String services = isArtix ? "/etc/runit/sv/" : "/etc/sv/";
            String enabled = isArtix ? "/var/service/" : "/etc/runit/runsvdir/default/";
            if (isArtix) {
                c.folder("/etc/runit/sv").folder("/var/service");
            }
            List<String> calls = installed(c, "linux", Manager.RUNIT, services + "jtak/run", services + "jtak/log/run", services + "jtak-agent/run",
                    services + "jtak-agent/log/run", enabled + "jtak", enabled + "jtak-agent");
            has(calls, "chown -R jtak:jtak /data", "ln -s " + services + "jtak-agent " + enabled + "jtak-agent", "ln -s " + services + "jtak " + enabled + "jtak");
            assertFalse(calls.stream().anyMatch(call -> call.contains("add")), "an account that exists was made again");
            has(c.changes(), "sv stop jtak", "sv stop jtak-agent");
        }
        assertEquals(Manager.RUNIT, installer(computer().folder("/run/runit"), "linux").detect());
    }

    @Test
    void initScripts() throws Exception {
        for (String tool : List.of("update-rc.d", "chkconfig", "/etc/rc.d/rc3.d", "/etc/rc3.d")) {
            MadeUpComputer c = computer().answers(INIT, "init").folder("/etc/init.d").with("useradd");
            boolean hasTool = !tool.startsWith("/");
            if (hasTool) {
                c.with(tool);
            } else {
                for (int level = 2; level <= 5; level++) {
                    c.folder(tool.replace('3', (char) ('0' + level)));
                }
            }
            Set<String> files = new TreeSet<>(List.of("/etc/init.d/jtak", "/etc/init.d/jtak-agent", "/opt/jtak/bin/jtak-supervise", "/opt/jtak/bin/jtak-agent-supervise"));
            if (!hasTool) {
                for (int level = 2; level <= 5; level++) {
                    files.add(tool.replace('3', (char) ('0' + level)) + "/S90jtak");
                    files.add(tool.replace('3', (char) ('0' + level)) + "/S90jtak-agent");
                }
            }
            List<String> calls = installed(c, "linux", Manager.SYSVINIT, files.toArray(String[]::new));
            has(calls, "/etc/init.d/jtak-agent restart", "/etc/init.d/jtak restart");
            assertEquals(tool.equals("update-rc.d"), calls.contains("update-rc.d jtak defaults"));
            assertEquals(tool.equals("chkconfig"), calls.contains("chkconfig --add jtak"));
            has(c.changes(), "/etc/init.d/jtak stop");
        }
        assertEquals(Manager.NONE, installer(computer().answers(INIT, "init").folder("/etc/init.d"), "linux").detect());
        assertEquals(Manager.NONE, installer(computer().answers(INIT, "init"), "linux").detect());
        assertEquals(Manager.NONE, installer(computer().answers(INIT, "sh").folder("/etc/init.d"), "linux").detect());
    }

    @Test
    void anOldScriptIsStoppedOnlyWhenItKeptItsNumberElsewhere() throws Exception {
        for (Map.Entry<String, String> each : Map.of("linux", "/etc/init.d/jtak", "netbsd", "/etc/rc.d/jtak", "openbsd", "/etc/rc.d/jtak").entrySet()) {
            for (boolean isOld : new boolean[] {true, false}) {
                MadeUpComputer c = computer().answers(INIT, "init").with("update-rc.d", "useradd");
                String script = each.getValue();
                c.file(script, isOld ? "PIDFILE=" + Installer.quote(c.at("/data/jtak.pid").toString()) + "\n" : "PIDFILE=/run/jtak.pid\n");
                installer(c, each.getKey()).install(TCP, UDP);
                assertEquals(isOld, c.changes().contains(script + " stop"), each.getKey());
            }
        }
    }

    @Test
    void freebsd() throws Exception {
        String[] files = {"/usr/local/etc/rc.d/jtak", "/usr/local/etc/rc.d/jtak_agent"};
        MadeUpComputer c = computer().with("sysrc");
        has(installed(c, "freebsd", Manager.RCD, files), "pw useradd jtak -d /data -s /usr/sbin/nologin -c JTAK Server", "sysrc jtak_enable=YES",
                "sysrc jtak_agent_enable=YES", "service jtak_agent restart", "service jtak restart");
        has(c.changes(), "service jtak stop", "sysrc -x jtak_enable", "sysrc -x jtak_agent_enable");
        MadeUpComputer dragonfly = computer().file("/etc/rc.conf", RC_CONF);
        installed(dragonfly, "dragonfly", Manager.RCD, files);
        assertEquals(RC_CONF, dragonfly.text("/etc/rc.conf"));
        installer(dragonfly, "dragonfly").install(TCP, UDP);
        installer(dragonfly, "dragonfly").install(TCP, UDP);
        assertEquals(RC_CONF + "jtak_enable=\"YES\"\njtak_agent_enable=\"YES\"\n", dragonfly.text("/etc/rc.conf"));
    }

    @Test
    void openbsdAndNetbsd() throws Exception {
        String[] files = {"/etc/rc.d/jtak", "/etc/rc.d/jtak_agent", "/opt/jtak/bin/jtak-supervise", "/opt/jtak/bin/jtak-agent-supervise"};
        MadeUpComputer open = computer();
        has(installed(open, "openbsd", Manager.OPENBSD_RC, files), "useradd -g =uid -d /data -s /sbin/nologin -c JTAK Server jtak", "rcctl enable jtak", "rcctl restart jtak");
        has(open.changes(), "rcctl stop jtak", "rcctl disable jtak", "rcctl stop jtak_agent");
        MadeUpComputer net = computer().file("/etc/rc.conf", RC_CONF);
        has(installed(net, "netbsd", Manager.NETBSD_RC, files), "useradd -g =uid -d /data -s /sbin/nologin -c JTAK Server jtak", "/etc/rc.d/jtak_agent restart", "/etc/rc.d/jtak restart");
        has(net.changes(), "/etc/rc.d/jtak stop", "/etc/rc.d/jtak_agent stop");
        assertEquals(RC_CONF, net.text("/etc/rc.conf"));
        MadeUpComputer fresh = computer();
        installer(fresh, "netbsd").install(TCP, UDP);
        assertEquals("jtak_agent=YES\njtak=YES\n", fresh.text("/etc/rc.conf"));
        Files.delete(fresh.at("/etc/rc.conf"));
        installer(fresh, "netbsd").uninstall();
        assertFalse(fresh.exists("/etc/rc.conf"));
    }

    @Test
    void macos() throws Exception {
        MadeUpComputer c = computer();
        Installer mac = installer(c, "macos");
        assertEquals(Manager.LAUNCHD, mac.install(TCP, UDP));
        assertEquals(Set.of("/Library/LaunchDaemons/org.jtak.agent.plist", "/Library/LaunchDaemons/org.jtak.server.plist"), c.files());
        has(c.changes(), "launchctl bootout system/org.jtak.server", "launchctl bootstrap system /Library/LaunchDaemons/org.jtak.server.plist");
        mac.uninstall();
        assertEquals(Set.of(), c.files());
        has(c.changes(), "launchctl bootout system/org.jtak.server", "launchctl bootout system/org.jtak.agent");
    }

    @Test
    void windowsTasks() throws Exception {
        MadeUpComputer c = computer();
        String tool = org.jtak.util.Proc.windowsTool("schtasks");
        assertEquals(Manager.WINDOWS, installer(c, "windows").install(TCP, new int[0]));
        assertEquals(Set.of("/data/jtak-task.xml", "/data/jtak-agent-task.xml"), c.files());
        List<String> calls = c.changes();
        has(calls, tool + " /End /TN JTAK Server Control", tool + " /Create /F /TN JTAK Server Control /XML /data/jtak-agent-task.xml", tool + " /Run /TN JTAK Server");
        assertFalse(calls.stream().anyMatch(call -> call.contains("chown") || call.contains("UDP dir=in")), calls.toString());
        installer(c, "windows").uninstall();
        has(c.changes(), tool + " /Delete /F /TN JTAK Server");
        c.failing.add(tool + " /Create /F /TN JTAK Server Control /XML /data/jtak-agent-task.xml");
        assertEquals("could not create the startup task JTAK Server Control", assertThrows(IOException.class, () -> installer(c, "windows").install(TCP, UDP)).getMessage());
    }

    @Test
    void withoutAServiceManagerTheServerStartsInTheBackground() throws Exception {
        MadeUpComputer c = computer().file("/opt/jtak/bin/jtak", "#!/bin/sh\necho \"$@\"\n");
        Files.setPosixFilePermissions(c.at("/opt/jtak/bin/jtak"), PosixFilePermissions.fromString("rwxr-xr-x"));
        assertEquals(Manager.NONE, installer(c, "linux").install(TCP, UDP));
        Interruptible.pauseUntil(Duration.ofSeconds(10), () -> c.exists("/data.log") && !c.at("/data.log").toFile().canExecute() && c.at("/data.log").toFile().length() > 0);
        assertEquals("run --data " + c.at("/data") + "\n", c.text("/data.log"));
        Installer gone = installer(c, "linux");
        gone.uninstall();
        assertTrue(gone.actions().contains("no service manager, stop the background process by hand"), gone.actions().toString());
    }

    @Test
    void theAccountIsAddedByHandWithoutChangingOthers() throws Exception {
        String passwd = "root:x:0:0::/root:/bin/sh\nother:x:999:998::/:/bin/sh\nbroken\n";
        String group = "root:x:0:\nother:x:998:\n";
        for (boolean hasShadow : new boolean[] {true, false}) {
            MadeUpComputer c = computer().folder("/run/systemd/system").file("/etc/passwd", passwd).file("/etc/group", group);
            if (hasShadow) {
                c.file("/etc/shadow", "root:*:::::::\n");
            }
            installer(c, "linux").install(TCP, UDP);
            assertEquals(passwd + "jtak:x:997:997:JTAK Server:" + c.at("/data") + ":/sbin/nologin\n", c.text("/etc/passwd"));
            assertEquals(group + "jtak:x:997:\n", c.text("/etc/group"));
            assertEquals(hasShadow, c.exists("/etc/shadow") && c.text("/etc/shadow").matches("(?s)root:\\*:::::::\njtak:!:\\d+::::::\n"));
        }
        StringBuilder full = new StringBuilder();
        for (int id = 100; id < 1000; id++) {
            full.append("u").append(id).append(":x:").append(id).append(":\n");
        }
        MadeUpComputer c = computer().folder("/run/systemd/system").file("/etc/passwd", passwd).file("/etc/group", full.toString());
        assertTrue(assertThrows(IOException.class, () -> installer(c, "linux").install(TCP, UDP)).getMessage().contains("no free system user id"));
        assertEquals(passwd, c.text("/etc/passwd"));
    }

    @Test
    void aTrialRunChangesNothing() throws Exception {
        for (String os : List.of("linux", "freebsd", "openbsd", "netbsd", "macos", "windows")) {
            for (Manager linux : os.equals("linux") ? List.of(Manager.SYSTEMD, Manager.OPENRC, Manager.RUNIT, Manager.SYSVINIT, Manager.NONE) : List.of(Manager.NONE)) {
                MadeUpComputer c = computer().file("/etc/pf.conf", "block all\n").file("/etc/rc.conf", RC_CONF);
                c.answers("pfctl -s info", "Status: Enabled").with("pfctl");
                switch (linux) {
                    case SYSTEMD -> c.answers(INIT, "systemd");
                    case OPENRC -> c.folder("/run/openrc").with("openrc-run");
                    case RUNIT -> c.answers(INIT, "runit");
                    case SYSVINIT -> c.answers(INIT, "init").folder("/etc/init.d").with("chkconfig");
                    default -> {
                    }
                }
                Installer trial = new Installer(layout(c, os), true, c);
                trial.install(TCP, UDP);
                trial.uninstall();
                assertEquals(Set.of("/etc/pf.conf", "/etc/rc.conf"), c.files(), os + " " + linux);
                assertEquals("block all\n" + RC_CONF, c.text("/etc/pf.conf") + c.text("/etc/rc.conf"));
                assertEquals(List.of(), c.changes(), os + " " + linux);
                assertTrue(trial.actions().size() > 1);
            }
        }
    }

    @Test
    void aPacketFilterWithoutSettingsIsCleanedUpToo() throws Exception {
        MadeUpComputer c = computer().answers("pfctl -s info", "Status: Enabled").with("pfctl");
        installer(c, "openbsd").install(TCP, new int[0]);
        assertFalse(c.text("/etc/jtak-pf.conf").contains("udp"));
        assertFalse(c.exists("/etc/pf.conf"));
        installer(c, "openbsd").uninstall();
        assertFalse(c.exists("/etc/jtak-pf.conf"), "the rules file stayed behind");
    }

    @Test
    void rulesAreRemovedWithOnlyOneOfTheTwoRuleTools() throws Exception {
        MadeUpComputer c = computer().with("iptables").answers("iptables -V", "iptables v1.8 (legacy)")
                .answers("iptables -S INPUT", "-P INPUT DROP\n-A INPUT -p tcp -m comment --comment jtak -j ACCEPT");
        installer(c, "linux").uninstall();
        List<String> rules = c.changes().stream().filter(call -> call.contains("tables")).toList();
        assertEquals(List.of("iptables -D INPUT -p tcp -m comment --comment jtak -j ACCEPT"), rules);
    }

    @Test
    void firewallsAreFoundByWhatTheySay() throws Exception {
        MadeUpComputer c = computer().with("firewall-cmd", "ufw", "iptables", "nft", "pfctl", "npfctl");
        Installer in = installer(c, "linux");
        assertEquals(Firewall.Kind.NONE, Firewall.detect(in, "linux"));
        c.answers("iptables -V", "iptables v1.8 (legacy)");
        assertEquals(Firewall.Kind.NONE, Firewall.detect(in, "linux"), "an open firewall needs no rules");
        for (String filters : List.of("-P INPUT DROP", "-A INPUT -j DROP", "-A INPUT -j REJECT")) {
            c.answers("iptables -S INPUT", filters);
            assertEquals(Firewall.Kind.IPTABLES, Firewall.detect(in, "linux"), filters);
        }
        assertEquals(Firewall.Kind.NONE, Firewall.detect(in, "openbsd"));
        for (String[] each : new String[][] {{"# filtering: active", "NPF"}, {"# filtering: inactive", "NONE"}, {"nothing", "NONE"}}) {
            c.answers("npfctl show", each[0]);
            assertEquals(each[1], Firewall.detect(in, "netbsd").name(), each[0]);
        }
        c.programs.clear();
        assertEquals(Firewall.Kind.NONE, Firewall.detect(in, "netbsd"));
    }

    @Test
    void onlyInputChainsOfInternetTablesCount() {
        String rules = """
                type filter hook input priority 0;
                table
                type filter hook input priority 0;
                table inet a {
                type filter hook input priority 0;
                chain in {
                type filter hook input priority 0;
                table ip b {
                chain in {
                type filter hook input priority 0;
                table ip6 c {
                chain in {
                type filter hook input priority 0;
                table arp d {
                chain in {
                type filter hook input priority 0;
                """;
        assertEquals(List.of("inet a in", "ip b in", "ip6 c in"), Firewall.nftInputChains(rules));
        assertEquals(List.of("inet a in", "ip b in", "ip6 c in"), Firewall.nftInputChains("table cut\n" + rules));
        assertEquals(List.of(), Firewall.multiports(new int[0]));
    }

    @Test
    void nftablesRulesOfOthersStay() throws Exception {
        MadeUpComputer c = computer().with("nft").answers("nft list ruleset", "table inet a {\nchain in {\ntype filter hook input priority 0;")
                .answers("nft -a list chain inet a in", "tcp dport 22 accept # handle 3\ntcp dport 80 accept comment \"jtak\"\ntcp dport 90 accept comment \"jtak\" # handle 5");
        Firewall.apply(installer(c, "linux"), "linux", TCP, new int[0]);
        assertEquals(List.of("nft delete rule inet a in handle 5", "nft insert rule inet a in tcp dport { 8088, 8089 } accept comment \"jtak\""), c.changes());
    }

    @Test
    void onlyNumberedRulesOfTheServerAreDeleted() throws Exception {
        MadeUpComputer c = computer().with("ufw").answers("ufw status", "Status: active")
                .answers("ufw status numbered", "Status: active\n[ 1] 22 ALLOW IN # ssh\n[ 2] 8088/tcp ALLOW IN # jtak\nnote # jtak\n[12] 8089/tcp ALLOW IN # jtak");
        Firewall.close(installer(c, "linux"), "linux");
        assertEquals(List.of("ufw --force delete 12", "ufw --force delete 2"), c.changes());
    }

    @Test
    void ipfwOpensUdpOnlyWhenItIsUsed() throws Exception {
        MadeUpComputer c = computer().answers("sysctl -n net.inet.ip.fw.enable", "1");
        for (int[] udp : new int[][] {UDP, new int[0]}) {
            Firewall.apply(installer(c, "freebsd"), "freebsd", TCP, udp);
            assertEquals(udp.length > 0, c.changes().stream().anyMatch(call -> call.contains("allow udp")));
        }
    }

    @Test
    void theFirewallOpensEveryPortOnceAndNoneThatIsOff() throws Exception {
        Config c = new Config();
        c.tcpPort = 8087;
        c.tlsPort = 8089;
        c.httpPort = 8087;
        c.httpsPort = 0;
        c.enrollPort = -1;
        c.udpPort = 0;
        c.video.putAll(Json.map("rtspPort", 8089, "rtmpPort", 70_000, "rtpPort", 65_535));
        c.voice.putAll(Json.map("port", 0));
        c.calls.putAll(Json.map("turnPort", -1));
        c.meshtastic.putAll(Json.map("enabled", true, "brokerPort", -5));
        c.acme.putAll(Json.map("enabled", true, "challengePort", 80));
        assertArrayEquals(new int[] {8087, 8089, 80}, Installer.ports(c, dir)[0]);
        assertArrayEquals(new int[0], Installer.ports(c, dir)[1]);
        c.udpPort = 8087;
        c.video.putAll(Json.map("rtmpPort", 0, "rtpPort", 5004));
        c.voice.putAll(Json.map("port", 64_738));
        c.calls.putAll(Json.map("turnPort", 3478, "relayPorts", "5000-5005"));
        c.acme.put("enabled", false);
        assertArrayEquals(new int[] {8087, 8089, 64_738}, Installer.ports(c, dir)[0]);
        int[] udp = Installer.ports(c, dir)[1];
        assertEquals(List.of(3478, 5000, 5001, 5002, 5003, 5004, 5005, 8087, 64_738), Arrays.stream(udp).sorted().boxed().toList());
        c.calls.put("disabled", true);
        c.video.put("rtpPort", -1);
        c.voice.put("enabled", false);
        c.meshtastic.put("enabled", false);
        assertArrayEquals(new int[] {8087}, Installer.ports(c, dir)[1]);
        c.video.put("enabled", false);
        assertArrayEquals(new int[] {8087, 8089}, Installer.ports(c, dir)[0]);
    }

    @Test
    void systemsAndProgramsAreRecognized() throws Exception {
        for (String[] each : new String[][] {{"Windows 11", "windows"}, {"Mac OS X", "macos"}, {"Darwin", "macos"}, {"FreeBSD", "freebsd"},
                {"DragonFly", "dragonfly"}, {"OpenBSD", "openbsd"}, {"NetBSD", "netbsd"}, {"Linux", "linux"}, {"", "linux"}}) {
            assertEquals(each[1], Installer.osNamed(each[0]), each[0]);
        }
        assertEquals("a b b", String.join(" ", Installer.orElse("a", "b"), Installer.orElse(" ", "b"), Installer.orElse(null, "b")));
        Path one = Files.createDirectories(dir.resolve("one"));
        Path two = Files.createDirectories(dir.resolve("two"));
        Computer real = new Computer(dir, one + java.io.File.pathSeparator + two);
        for (String name : List.of("tool", "other.exe", "text")) {
            Path file = Files.write(two.resolve(name), "x".getBytes(StandardCharsets.UTF_8));
            assertTrue(name.equals("text") || file.toFile().setExecutable(true));
        }
        assertTrue(real.have("tool") && real.have("other"));
        assertFalse(real.have("text") || real.have("missing"));
        assertNull(installer(computer(), "linux").followUp);
    }
}
