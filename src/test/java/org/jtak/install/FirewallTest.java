package org.jtak.install;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.jtak.ChildJava;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Opens and closes ports with made-up firewall tools, so no real firewall is touched. */
class FirewallTest {
    private static final int[] TCP = {8087, 8088, 8089, 8443};
    private static final int[] UDP = {8087};
    private static final String CONFIG = "{\"ports\":{\"tcp\":8087,\"tls\":8089,\"udp\":8087,\"http\":0,\"https\":0,\"enroll\":0},\"calls\":{\"enabled\":false}}";

    @TempDir
    Path dir;
    private ChildJava child;

    @BeforeEach
    void start() throws Exception {
        child = new ChildJava(dir.resolve("tools"));
        Files.writeString(Files.createDirectories(dir.resolve("data")).resolve("config.json"), CONFIG);
    }

    /** Runs inside the child program. */
    public static final class Program {
        private Program() {
        }

        public static void main(String[] args) throws Exception {
            Path data = Path.of(args[1]);
            String os = args[2];
            Installer installer = new Installer(new Installer.Layout(data, data, data, data, os), args[0].startsWith("dry"));
            int[] udp = args[0].contains("tcp-only") ? new int[0] : UDP;
            switch (args[0].replaceAll("^(dry-)?(tcp-only-)?", "")) {
                case "allow" -> Firewall.allowOnMac(installer, args[3]);
                case "open" -> System.out.println(Firewall.detect(installer, os) + " " + Firewall.open(installer, os, TCP, udp));
                case "close" -> Firewall.close(installer, os);
                default -> throw new IllegalArgumentException(args[0]);
            }
            if (installer.dryRun) {
                installer.actions().forEach(System.out::println);
            }
        }
    }

    private String run(String action, String os) throws Exception {
        return child.run(Program.class, Map.of(), action, dir.resolve("data").toString(), os).strip();
    }

    private List<String> changes(String... reads) throws Exception {
        List<String> skipped = List.of(reads);
        return child.calls().stream().filter(c -> !skipped.contains(c)).toList();
    }

    @Test
    void firewalldKeepsPortsAcrossReboots() throws Exception {
        child.tool("firewall-cmd", "[ \"$1\" = --state ] && echo running");
        assertEquals("FIREWALLD null", run("open", "linux"));
        assertEquals(List.of("firewall-cmd --permanent --add-port=8087-8089/tcp", "firewall-cmd --permanent --add-port=8443/tcp", "firewall-cmd --permanent --add-port=8087/udp",
                "firewall-cmd --reload"), changes("firewall-cmd --state"));
        run("close", "linux");
        List<String> closed = changes("firewall-cmd --state");
        assertTrue(closed.contains("firewall-cmd --permanent --remove-port=8087/udp") && closed.getLast().equals("firewall-cmd --reload"), closed.toString());
    }

    @Test
    void ufwRulesAreRemovedFromTheLastToTheFirst() throws Exception {
        child.tool("firewall-cmd", "echo not running; exit 252");
        child.tool("ufw", "case \"$*\" in status) echo 'Status: active';; 'status numbered') printf '[ 1] 8087/tcp ALLOW IN Anywhere # jtak\\n[ 2] 22/tcp ALLOW IN Anywhere\\n"
                + "[ 3] 9/tcp ALLOW IN Anywhere # jtak-other\\n[10] 8087/udp ALLOW IN Anywhere # jtak\\n';; esac");
        assertEquals("UFW null", run("open", "linux"));
        assertEquals(List.of("ufw allow 8087:8089/tcp comment jtak", "ufw allow 8443/tcp comment jtak", "ufw allow 8087/udp comment jtak"), changes("firewall-cmd --state", "ufw status"));
        run("close", "linux");
        assertEquals(List.of("ufw --force delete 10", "ufw --force delete 1"), changes("firewall-cmd --state", "ufw status", "ufw status numbered"));
    }

    private static final String NFT = "case \"$*\" in 'list ruleset') printf 'table inet filter {\\n chain input {\\n  type filter hook input priority 0; policy drop;\\n }\\n}\\n';;"
            + " '-a list chain inet filter input') printf 'tcp dport 1 accept comment \"jtak\" # handle 7\\ntcp dport 22 accept # handle 8\\nudp dport 1 accept comment \"jtak\" # handle 9\\n';; esac";

    @Test
    void nftablesRulesAreReplacedNotRepeated() throws Exception {
        child.tool("nft", NFT);
        List<String> removed = List.of("nft delete rule inet filter input handle 7", "nft delete rule inet filter input handle 9");
        String[] reads = {"nft list ruleset", "nft -a list chain inet filter input"};
        assertEquals("NFTABLES null", run("open", "linux"));
        List<String> all = changes(reads);
        assertEquals(removed, all.subList(0, 2));
        assertEquals(List.of("nft insert rule inet filter input udp dport { 8087 } accept comment \"jtak\"",
                "nft insert rule inet filter input tcp dport { 8087-8089, 8443 } accept comment \"jtak\""), all.subList(2, all.size()));
        run("tcp-only-open", "linux");
        assertEquals(3, changes(reads).size());
        run("close", "linux");
        assertEquals(removed, changes(reads));
    }

    @Test
    void iptablesRulesAreReplacedInBothFamilies() throws Exception {
        String rules = "case \"$*\" in -V) echo 'iptables v1.8 (KIND)';; '-S INPUT') printf -- '-P INPUT DROP\\n-A INPUT -p tcp -m comment --comment jtak -j ACCEPT\\n"
                + "-A INPUT -p tcp -m comment --comment jtak-other -j ACCEPT\\n';; esac";
        for (String kind : List.of("legacy", "nf_tables")) {
            child.tool("iptables", rules.replace("KIND", kind)).tool("ip6tables", rules);
            assertEquals("IPTABLES null", run("open", "linux"), kind);
            List<String> all = changes("iptables -V", "iptables -S INPUT", "ip6tables -S INPUT");
            assertEquals(6, all.size(), all.toString());
            assertEquals("iptables -D INPUT -p tcp -m comment --comment jtak -j ACCEPT", all.get(0));
            assertEquals("iptables -I INPUT -p udp -m multiport --dports 8087 -m comment --comment jtak -j ACCEPT", all.get(1));
            assertEquals("ip6tables -I INPUT -p tcp -m multiport --dports 8087:8089,8443 -m comment --comment jtak -j ACCEPT", all.get(5));
            run("close", "linux");
            assertEquals(2, changes("iptables -V", "iptables -S INPUT", "ip6tables -S INPUT").size());
        }
        child.remove("ip6tables");
        assertEquals("IPTABLES null", run("open", "linux"));
        assertEquals(3, changes("iptables -V", "iptables -S INPUT").size(), "a system with only one of the tools");
        child.tool("iptables", "echo '-P INPUT ACCEPT'").tool("ip6tables", "");
        assertEquals("NONE null", run("open", "linux"));
        run("close", "linux");
    }

    @Test
    void bsdFirewallsAreHandled() throws Exception {
        child.tool("sysctl", "echo 1").tool("ipfw", "");
        assertEquals("IPFW null", run("open", "freebsd"));
        assertEquals(List.of("ipfw -q delete 4100 4101", "ipfw -q add 4100 allow tcp from any to me dst-port 8087-8089,8443 in",
                "ipfw -q add 4101 allow udp from any to me dst-port 8087 in"), changes("sysctl -n net.inet.ip.fw.enable"));
        run("close", "dragonfly");
        assertEquals(List.of("ipfw -q delete 4100 4101"), changes("sysctl -n net.inet.ip.fw.enable"));
        child.tool("sysctl", "echo 0");
        assertEquals("NONE null", run("open", "freebsd"));
        child.tool("npfctl", "echo '# filtering: active'");
        String told = run("open", "netbsd");
        assertTrue(told.startsWith("NPF NPF is active: add a rule") && told.contains("8087-8089 8443"), told);
        child.tool("pfctl", "echo 'Status: Enabled'");
        String opened = run("dry-open", "openbsd");
        assertTrue(opened.contains("PF null") && opened.contains("write " + Path.of("/etc/jtak-pf.conf")) && opened.contains("pfctl -a jtak -f /etc/jtak-pf.conf"), opened);
        assertTrue(run("dry-close", "openbsd").contains("pfctl -a jtak -F rules"));
    }

    @Test
    void windowsAndMacRulesNameTheServer() throws Exception {
        String opened = run("dry-open", "windows");
        assertTrue(opened.startsWith("NETSH null") && opened.contains("name=JTAK Server TCP dir=in action=allow protocol=TCP localport=8087-8089,8443")
                && opened.contains("protocol=UDP localport=8087"), opened);
        assertTrue(!run("dry-tcp-only-open", "windows").contains("protocol=UDP"));
        assertTrue(run("dry-open", "macos").startsWith("MACOS null"));
        run("dry-close", "macos");
    }

    /** Changes the private /etc/pf.conf of the sandbox and shows it after each step. */
    public static final class PacketFilterProgram {
        private PacketFilterProgram() {
        }

        public static void main(String[] args) throws Exception {
            if (!Files.exists(ChildJava.SANDBOX_MARK)) {
                throw new IllegalStateException("refusing to change a real firewall");
            }
            Path conf = Path.of("/etc/pf.conf");
            Files.writeString(conf, "block all\npass out");
            Path data = Path.of(args[0]);
            Installer installer = new Installer(new Installer.Layout(data, data, data, data, "openbsd"), false);
            for (int i = 0; i < 2; i++) {
                Firewall.open(installer, "openbsd", TCP, UDP);
                System.out.println("OPEN\n" + Files.readString(conf) + "RULES\n" + Files.readString(Path.of("/etc/jtak-pf.conf")));
            }
            Firewall.close(installer, "openbsd");
            System.out.println("CLOSED\n" + Files.readString(conf) + "RULES " + Files.exists(Path.of("/etc/jtak-pf.conf")));
        }
    }

    @Test
    void theOwnRulesOfAPacketFilterStayInPlace() throws Exception {
        child = new ChildJava(dir.resolve("tools")).sandboxed().tool("pfctl", "echo 'Status: Enabled'");
        String added = "block all\npass out\n# JTAK Server\nanchor \"jtak\"\nload anchor \"jtak\" from \"/etc/jtak-pf.conf\"\n";
        String shown = child.run(PacketFilterProgram.class, Map.of(), dir.resolve("data").toString());
        String rules = "pass in quick proto tcp to port { 8087:8089 8443 } keep state\npass in quick proto udp to port { 8087 } keep state\n";
        assertEquals(3, shown.split(java.util.regex.Pattern.quote("OPEN\n" + added + "RULES\n"), -1).length, "the anchor was not added exactly once in " + shown);
        assertTrue(shown.contains(rules) && shown.contains("CLOSED\nblock all\npass out\nRULES false"), shown);
        List<String> calls = child.calls();
        assertTrue(calls.containsAll(List.of("pfctl -nf /etc/pf.conf", "pfctl -f /etc/pf.conf", "pfctl -a jtak -f /etc/jtak-pf.conf", "pfctl -a jtak -F rules")), calls.toString());
        child.tool("pfctl", "[ \"$1\" != -nf ] && echo 'Status: Enabled'");
        String refused = child.run(PacketFilterProgram.class, Map.of(), dir.resolve("data").toString());
        assertTrue(refused.contains("OPEN\nblock all\npass outRULES"), "rules the firewall refuses were kept in " + refused);
        assertEquals(1, child.calls().stream().filter("pfctl -f /etc/pf.conf"::equals).count(), "only removing the rules reloads the firewall");
    }

    @Test
    void theMacFirewallLetsTheServersJavaIn() throws Exception {
        child.tool("socketfilterfw", "");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        for (String tool : List.of("socketfilterfw", "missing")) {
            child.run(Program.class, Map.of(), "allow", dir.resolve("data").toString(), "macos", dir.resolve("tools").resolve(tool).toString());
        }
        assertEquals(List.of("socketfilterfw --add " + java, "socketfilterfw --unblockapp " + java), child.calls());
    }
}
