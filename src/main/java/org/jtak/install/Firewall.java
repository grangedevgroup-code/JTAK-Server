package org.jtak.install;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Opens and closes the server's ports in whichever firewall is active. */
final class Firewall {
    private static final String TAG = "jtak";

    private Firewall() {
    }

    static void open(Installer in, String os, int[] tcp, int[] udp) throws IOException, InterruptedException {
        switch (os) {
            case "windows" -> {
                close(in, os);
                in.run("netsh", "advfirewall", "firewall", "add", "rule", "name=JTAK Server TCP", "dir=in",
                        "action=allow", "protocol=TCP", "localport=" + join(tcp, ","));
                if (udp.length > 0) {
                    in.run("netsh", "advfirewall", "firewall", "add", "rule", "name=JTAK Server UDP", "dir=in",
                            "action=allow", "protocol=UDP", "localport=" + join(udp, ","));
                }
            }
            case "macos" -> {
                String fw = "/usr/libexec/ApplicationFirewall/socketfilterfw";
                if (Installer.exists(fw)) {
                    String java = ProcessHandle.current().info().command().orElse("");
                    if (!java.isEmpty()) {
                        in.run(fw, "--add", java);
                        in.run(fw, "--unblockapp", java);
                    }
                }
            }
            case "freebsd" -> {
            }
            default -> openLinux(in, tcp, udp);
        }
    }

    private static void openLinux(Installer in, int[] tcp, int[] udp) throws IOException, InterruptedException {
        if (Installer.have("firewall-cmd") && in.output("firewall-cmd", "--state").contains("running")) {
            for (int p : tcp) {
                in.run("firewall-cmd", "--permanent", "--add-port=" + p + "/tcp");
            }
            for (int p : udp) {
                in.run("firewall-cmd", "--permanent", "--add-port=" + p + "/udp");
            }
            in.run("firewall-cmd", "--reload");
            return;
        }
        if (Installer.have("ufw") && in.output("ufw", "status").contains("Status: active")) {
            for (int p : tcp) {
                in.run("ufw", "allow", p + "/tcp", "comment", TAG);
            }
            for (int p : udp) {
                in.run("ufw", "allow", p + "/udp", "comment", TAG);
            }
        }
    }

    static void close(Installer in, String os) throws IOException, InterruptedException {
        switch (os) {
            case "windows" -> {
                in.run("netsh", "advfirewall", "firewall", "delete", "rule", "name=JTAK Server TCP");
                in.run("netsh", "advfirewall", "firewall", "delete", "rule", "name=JTAK Server UDP");
            }
            case "macos", "freebsd" -> {
            }
            default -> {
                if (Installer.have("ufw") && in.output("ufw", "status").contains("Status: active")) {
                    String status = in.output("ufw", "status", "numbered");
                    List<String> rules = new ArrayList<>();
                    for (String line : status.split("\n")) {
                        if (line.contains("# " + TAG) && line.startsWith("[")) {
                            rules.add(line.substring(1, line.indexOf(']')).trim());
                        }
                    }
                    for (int k = rules.size() - 1; k >= 0; k--) {
                        in.run("ufw", "--force", "delete", rules.get(k));
                    }
                }
            }
        }
    }

    private static String join(int[] ports, String sep) {
        StringBuilder b = new StringBuilder();
        for (int p : ports) {
            if (!b.isEmpty()) {
                b.append(sep);
            }
            b.append(p);
        }
        return b.toString();
    }
}
