package org.jtak.install;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Opens and closes the server's ports in whichever firewall is active. */
public final class Firewall {
    private static final String TAG = "jtak";
    private static final String PF_MARK = "# JTAK Server";
    private static final Path PF_CONF = Path.of("/etc/pf.conf");
    private static final Path PF_RULES = Path.of("/etc/jtak-pf.conf");
    private static final int IPFW_TCP = 4100;
    private static final int IPFW_UDP = 4101;
    // The most ports one iptables multiport rule holds, where a range counts as two.
    private static final int MULTIPORT_SLOTS = 15;
    private static final int SHORTEST_RANGE = 3;

    private Firewall() {
    }

    /** The firewalls this class can manage. */
    enum Kind { NETSH, MACOS, FIREWALLD, UFW, NFTABLES, IPTABLES, PF, IPFW, NPF, NONE }

    /** Finds the active firewall, preferring the front end the administrator uses over the packet filter under it. */
    static Kind detect(Installer in, String os) {
        switch (os) {
            case "windows":
                return Kind.NETSH;
            case "macos":
                return Kind.MACOS;
            case "linux":
                if (Installer.have("firewall-cmd") && in.output("firewall-cmd", "--state").contains("running")) {
                    return Kind.FIREWALLD;
                }
                if (Installer.have("ufw") && in.output("ufw", "status").contains("Status: active")) {
                    return Kind.UFW;
                }
                if (Installer.have("iptables") && in.output("iptables", "-V").contains("legacy")
                        && filtersInput(in.output("iptables", "-S", "INPUT"))) {
                    return Kind.IPTABLES;
                }
                if (Installer.have("nft") && !nftInputChains(in.output("nft", "list", "ruleset")).isEmpty()) {
                    return Kind.NFTABLES;
                }
                if (Installer.have("iptables") && filtersInput(in.output("iptables", "-S", "INPUT"))) {
                    return Kind.IPTABLES;
                }
                return Kind.NONE;
            default:
                if (Installer.have("pfctl") && in.output("pfctl", "-s", "info").contains("Status: Enabled")) {
                    return Kind.PF;
                }
                if (os.equals("freebsd") || os.equals("dragonfly")) {
                    if (in.output("sysctl", "-n", "net.inet.ip.fw.enable").strip().equals("1")) {
                        return Kind.IPFW;
                    }
                }
                if (Installer.have("npfctl") && in.output("npfctl", "show").contains("filtering:")
                        && !in.output("npfctl", "show").contains("inactive")) {
                    return Kind.NPF;
                }
                return Kind.NONE;
        }
    }

    /** True when an iptables INPUT chain drops or rejects anything. */
    public static boolean filtersInput(String rules) {
        return rules.contains("-P INPUT DROP") || rules.contains("-j DROP") || rules.contains("-j REJECT");
    }

    /** Lists "family table chain" for every nftables base chain on the input hook. */
    public static List<String> nftInputChains(String ruleset) {
        List<String> out = new ArrayList<>();
        String family = null;
        String table = null;
        String chain = null;
        for (String raw : ruleset.split("\n")) {
            String line = raw.strip();
            if (line.startsWith("table ")) {
                String[] p = line.split("\\s+");
                if (p.length >= 3) {
                    family = p[1];
                    table = p[2];
                }
            } else if (line.startsWith("chain ")) {
                chain = line.split("\\s+")[1];
            } else if (line.startsWith("type filter hook input") && family != null && chain != null
                    && (family.equals("inet") || family.equals("ip") || family.equals("ip6"))) {
                out.add(family + " " + table + " " + chain);
            }
        }
        return out;
    }

    /** Opens the ports, returning a line to show the administrator when the firewall needs a manual step. */
    static String open(Installer in, String os, int[] tcp, int[] udp) throws IOException, InterruptedException {
        Kind k = detect(in, os);
        switch (k) {
            case NETSH -> {
                close(in, os);
                in.run(org.jtak.util.Proc.windowsTool("netsh"), "advfirewall", "firewall", "add", "rule", "name=JTAK Server TCP", "dir=in",
                        "action=allow", "protocol=TCP", "localport=" + join(tcp, "-", ","));
                if (udp.length > 0) {
                    in.run(org.jtak.util.Proc.windowsTool("netsh"), "advfirewall", "firewall", "add", "rule", "name=JTAK Server UDP", "dir=in",
                            "action=allow", "protocol=UDP", "localport=" + join(udp, "-", ","));
                }
            }
            case MACOS -> {
                String fw = "/usr/libexec/ApplicationFirewall/socketfilterfw";
                if (Installer.exists(fw)) {
                    String java = ProcessHandle.current().info().command().orElse("");
                    if (!java.isEmpty()) {
                        in.run(fw, "--add", java);
                        in.run(fw, "--unblockapp", java);
                    }
                }
            }
            case FIREWALLD -> {
                for (String p : ranges(tcp, "-")) {
                    in.run("firewall-cmd", "--permanent", "--add-port=" + p + "/tcp");
                }
                for (String p : ranges(udp, "-")) {
                    in.run("firewall-cmd", "--permanent", "--add-port=" + p + "/udp");
                }
                in.run("firewall-cmd", "--reload");
            }
            case UFW -> {
                for (String p : ranges(tcp, ":")) {
                    in.run("ufw", "allow", p + "/tcp", "comment", TAG);
                }
                for (String p : ranges(udp, ":")) {
                    in.run("ufw", "allow", p + "/udp", "comment", TAG);
                }
            }
            case NFTABLES, IPTABLES, IPFW -> apply(in, os, tcp, udp);
            case PF -> openPf(in, tcp, udp);
            case NPF -> {
                return "NPF is active: add a rule such as \"pass in final proto tcp to any port { "
                        + join(tcp, "-", " ") + " }\" and the UDP port " + join(udp, "-", " ")
                        + " to /etc/npf.conf, then run npfctl reload";
            }
            case NONE -> {
            }
            default -> throw new IllegalStateException();
        }
        return null;
    }

    /** Adds rules to firewalls that forget them at reboot; the service runs this as root each time it starts. */
    public static void apply(Installer in, String os, int[] tcp, int[] udp) throws IOException, InterruptedException {
        switch (detect(in, os)) {
            case NFTABLES -> {
                removeNft(in);
                for (String c : nftInputChains(in.output("nft", "list", "ruleset"))) {
                    String[] p = c.split(" ");
                    if (udp.length > 0) {
                        in.run("nft", "insert", "rule", p[0], p[1], p[2], "udp", "dport", "{ " + join(udp, "-", ", ") + " }",
                                "accept", "comment", "\"" + TAG + "\"");
                    }
                    in.run("nft", "insert", "rule", p[0], p[1], p[2], "tcp", "dport", "{ " + join(tcp, "-", ", ") + " }",
                            "accept", "comment", "\"" + TAG + "\"");
                }
            }
            case IPTABLES -> {
                for (String tool : List.of("iptables", "ip6tables")) {
                    if (!Installer.have(tool)) {
                        continue;
                    }
                    removeIptables(in, tool);
                    for (String ports : multiports(udp)) {
                        in.run(iptablesRule(tool, "udp", ports));
                    }
                    for (String ports : multiports(tcp)) {
                        in.run(iptablesRule(tool, "tcp", ports));
                    }
                }
            }
            case IPFW -> {
                in.run("ipfw", "-q", "delete", String.valueOf(IPFW_TCP), String.valueOf(IPFW_UDP));
                in.run("ipfw", "-q", "add", String.valueOf(IPFW_TCP), "allow", "tcp", "from", "any", "to", "me",
                        "dst-port", join(tcp, "-", ","), "in");
                if (udp.length > 0) {
                    in.run("ipfw", "-q", "add", String.valueOf(IPFW_UDP), "allow", "udp", "from", "any", "to", "me",
                            "dst-port", join(udp, "-", ","), "in");
                }
            }
            default -> {
            }
        }
    }

    private static String[] iptablesRule(String tool, String proto, String ports) {
        return new String[] {tool, "-I", "INPUT", "-p", proto, "-m", "multiport", "--dports", ports,
            "-m", "comment", "--comment", TAG, "-j", "ACCEPT"};
    }

    private static void removeIptables(Installer in, String tool) throws IOException, InterruptedException {
        for (String line : in.output(tool, "-S", "INPUT").split("\n")) {
            if (line.startsWith("-A INPUT") && line.contains("--comment " + TAG + " ")) {
                List<String> args = new ArrayList<>(List.of(tool, "-D", "INPUT"));
                args.addAll(List.of(line.substring("-A INPUT ".length()).strip().split("\\s+")));
                in.run(args.toArray(String[]::new));
            }
        }
    }

    private static void removeNft(Installer in) throws IOException, InterruptedException {
        for (String c : nftInputChains(in.output("nft", "list", "ruleset"))) {
            String[] p = c.split(" ");
            for (String line : in.output("nft", "-a", "list", "chain", p[0], p[1], p[2]).split("\n")) {
                int h = line.indexOf("# handle ");
                if (h > 0 && line.contains("comment \"" + TAG + "\"")) {
                    in.run("nft", "delete", "rule", p[0], p[1], p[2], "handle", line.substring(h + 9).strip());
                }
            }
        }
    }

    private static void openPf(Installer in, int[] tcp, int[] udp) throws IOException, InterruptedException {
        StringBuilder rules = new StringBuilder(PF_MARK + " ports, managed by the installer\n");
        rules.append("pass in quick proto tcp to port { ").append(join(tcp, ":", " ")).append(" } keep state\n");
        if (udp.length > 0) {
            rules.append("pass in quick proto udp to port { ").append(join(udp, ":", " ")).append(" } keep state\n");
        }
        in.write(PF_RULES, rules.toString(), "rw-r--r--");
        if (in.dryRun || !Files.exists(PF_CONF)) {
            in.run("pfctl", "-a", TAG, "-f", PF_RULES.toString());
            return;
        }
        String conf = Files.readString(PF_CONF, StandardCharsets.UTF_8);
        if (!conf.contains(PF_MARK)) {
            String before = conf;
            String add = (conf.endsWith("\n") ? "" : "\n") + PF_MARK + "\nanchor \"" + TAG + "\"\nload anchor \""
                    + TAG + "\" from \"" + PF_RULES + "\"\n";
            Files.writeString(PF_CONF, conf + add, StandardCharsets.UTF_8);
            if (in.run("pfctl", "-nf", PF_CONF.toString()) != 0) {
                Files.writeString(PF_CONF, before, StandardCharsets.UTF_8);
                in.run("pfctl", "-a", TAG, "-f", PF_RULES.toString());
                return;
            }
            in.run("pfctl", "-f", PF_CONF.toString());
        }
        in.run("pfctl", "-a", TAG, "-f", PF_RULES.toString());
    }

    static void close(Installer in, String os) throws IOException, InterruptedException {
        Kind k = detect(in, os);
        switch (k) {
            case NETSH -> {
                in.quiet(org.jtak.util.Proc.windowsTool("netsh"), "advfirewall", "firewall", "delete", "rule", "name=JTAK Server TCP");
                in.quiet(org.jtak.util.Proc.windowsTool("netsh"), "advfirewall", "firewall", "delete", "rule", "name=JTAK Server UDP");
            }
            case FIREWALLD -> {
                int[][] ports = in.ports();
                for (String p : ranges(ports[0], "-")) {
                    in.run("firewall-cmd", "--permanent", "--remove-port=" + p + "/tcp");
                }
                for (String p : ranges(ports[1], "-")) {
                    in.run("firewall-cmd", "--permanent", "--remove-port=" + p + "/udp");
                }
                in.run("firewall-cmd", "--reload");
            }
            case UFW -> {
                String status = in.output("ufw", "status", "numbered");
                List<String> rules = new ArrayList<>();
                for (String line : status.split("\n")) {
                    if (line.strip().endsWith("# " + TAG) && line.startsWith("[")) {
                        rules.add(line.substring(1, line.indexOf(']')).trim());
                    }
                }
                for (int i = rules.size() - 1; i >= 0; i--) {
                    in.run("ufw", "--force", "delete", rules.get(i));
                }
            }
            case NFTABLES -> removeNft(in);
            case IPTABLES -> {
                for (String tool : List.of("iptables", "ip6tables")) {
                    if (Installer.have(tool)) {
                        removeIptables(in, tool);
                    }
                }
            }
            case IPFW -> in.run("ipfw", "-q", "delete", String.valueOf(IPFW_TCP), String.valueOf(IPFW_UDP));
            case PF -> {
                in.run("pfctl", "-a", TAG, "-F", "rules");
                if (!in.dryRun && Files.exists(PF_CONF)) {
                    StringBuilder kept = new StringBuilder();
                    for (String line : Files.readAllLines(PF_CONF, StandardCharsets.UTF_8)) {
                        if (line.equals(PF_MARK) || line.equals("anchor \"" + TAG + "\"")
                                || line.startsWith("load anchor \"" + TAG + "\"")) {
                            continue;
                        }
                        kept.append(line).append('\n');
                    }
                    Files.writeString(PF_CONF, kept.toString(), StandardCharsets.UTF_8);
                    in.run("pfctl", "-f", PF_CONF.toString());
                    Files.deleteIfExists(PF_RULES);
                }
            }
            default -> {
            }
        }
    }

    private static String join(int[] ports, String dash, String separator) {
        return String.join(separator, ranges(ports, dash));
    }

    /** The ports in ascending order, with each longer run of neighbors written as one range. */
    public static List<String> ranges(int[] ports, String dash) {
        int[] sorted = Arrays.stream(ports).sorted().distinct().toArray();
        List<String> out = new ArrayList<>();
        int start = 0;
        while (start < sorted.length) {
            int end = start;
            while (end + 1 < sorted.length && sorted[end + 1] == sorted[end] + 1) {
                end++;
            }
            if (end - start + 1 >= SHORTEST_RANGE) {
                out.add(sorted[start] + dash + sorted[end]);
            } else {
                Arrays.stream(sorted, start, end + 1).mapToObj(String::valueOf).forEach(out::add);
            }
            start = end + 1;
        }
        return out;
    }

    /** The port lists of as many iptables multiport rules as the ports need. */
    public static List<String> multiports(int[] ports) {
        List<String> rules = new ArrayList<>();
        List<String> rule = new ArrayList<>();
        int used = 0;
        for (String p : ranges(ports, ":")) {
            int slots = p.contains(":") ? 2 : 1;
            if (used + slots > MULTIPORT_SLOTS) {
                rules.add(String.join(",", rule));
                rule.clear();
                used = 0;
            }
            rule.add(p);
            used += slots;
        }
        if (!rule.isEmpty()) {
            rules.add(String.join(",", rule));
        }
        return rules;
    }
}
