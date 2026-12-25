package org.jtak.agent;

import org.jtak.util.Json;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Installs, joins and reports Tailscale and ZeroTier so devices can reach the server without open ports. */
final class Vpn {
    // How long VPN commands may run, from quick status checks to package installs.
    private static final int STATUS_TIMEOUT_SECONDS = 20;
    private static final int JOIN_TIMEOUT_SECONDS = 120;
    private static final int SCRIPT_TIMEOUT_SECONDS = 600;
    private static final int PACKAGE_TIMEOUT_SECONDS = 900;
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(5);
    // A fresh install gets this many checks, this far apart, for its command to appear.
    private static final int INSTALL_CHECKS = 30;
    private static final int INSTALL_CHECK_MS = 2000;
    // Joining a ZeroTier network gets this many checks, this far apart, for an address to be assigned.
    private static final int JOIN_CHECKS = 20;
    private static final int JOIN_CHECK_MS = 3000;
    // The status of a private network whose owner has not let this node in yet.
    private static final String NOT_AUTHORIZED = "ACCESS_DENIED";

    private Vpn() {
    }

    static String tailscaleCli() {
        String p = Agent.which("tailscale");
        if (p != null) {
            return p;
        }
        for (String c : List.of("/Applications/Tailscale.app/Contents/MacOS/Tailscale",
                System.getenv().getOrDefault("ProgramFiles", "C:\\Program Files") + "\\Tailscale\\tailscale.exe")) {
            if (Files.isExecutable(Path.of(c))) {
                return c;
            }
        }
        return null;
    }

    static String zerotierCli() {
        String p = Agent.which("zerotier-cli");
        if (p != null) {
            return p;
        }
        String pd = System.getenv().getOrDefault("ProgramData", "C:\\ProgramData");
        for (String c : List.of("/Library/Application Support/ZeroTier/One/zerotier-cli",
                pd + "\\ZeroTier\\One\\zerotier-one_x64.exe", pd + "\\ZeroTier\\One\\zerotier-one_x86.exe")) {
            if (Files.isExecutable(Path.of(c))) {
                return c;
            }
        }
        return null;
    }

    private static String[] zt(String cli, String... args) {
        List<String> cmd = new ArrayList<>(List.of(cli));
        if (cli.endsWith(".exe") && cli.contains("zerotier-one")) {
            cmd.add("-q");
        }
        cmd.addAll(List.of(args));
        return cmd.toArray(String[]::new);
    }

    static Map<String, Object> tailscaleStatus() {
        String cli = tailscaleCli();
        if (cli == null) {
            return Json.map("installed", false);
        }
        try {
            Agent.Run r = Agent.exec(STATUS_TIMEOUT_SECONDS, cli, "status", "--json");
            Map<String, Object> st = Json.parseObject(r.output());
            Map<String, Object> self = Json.obj(st, "Self");
            String dns = Json.str(self, "DNSName", "");
            if (dns.endsWith(".")) {
                dns = dns.substring(0, dns.length() - 1);
            }
            return Json.map("installed", true, "state", Json.str(st, "BackendState", ""),
                    "addresses", Json.strings(self, "TailscaleIPs"), "dnsName", dns,
                    "hostName", Json.str(self, "HostName", ""), "tailnet", Json.str(Json.obj(st, "CurrentTailnet"), "Name", ""));
        } catch (IOException | Json.ParseException | ClassCastException e) {
            return Json.map("installed", true, "state", "unknown");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Json.map("installed", true, "state", "unknown");
        }
    }

    static Map<String, Object> zerotierStatus() {
        String cli = zerotierCli();
        if (cli == null) {
            return Json.map("installed", false);
        }
        try {
            Map<String, Object> info = Json.parseObject(Agent.exec(STATUS_TIMEOUT_SECONDS, zt(cli, "-j", "info")).output());
            Object nets = Json.parse(Agent.exec(STATUS_TIMEOUT_SECONDS, zt(cli, "-j", "listnetworks")).output());
            List<Map<String, Object>> out = new ArrayList<>();
            if (nets instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof Map<?, ?> raw) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> n = (Map<String, Object>) raw;
                        List<String> ips = new ArrayList<>();
                        for (String a : Json.strings(n, "assignedAddresses")) {
                            ips.add(a.contains("/") ? a.substring(0, a.indexOf('/')) : a);
                        }
                        out.add(Json.map("id", Json.str(n, "nwid", Json.str(n, "id", "")), "name", Json.str(n, "name", ""),
                                "status", Json.str(n, "status", ""), "addresses", ips));
                    }
                }
            }
            return Json.map("installed", true, "node", Json.str(info, "address", ""), "online", Json.bool(info, "online", false),
                    "networks", out);
        } catch (IOException | Json.ParseException | ClassCastException e) {
            return Json.map("installed", true, "online", false, "networks", List.of());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Json.map("installed", true, "online", false, "networks", List.of());
        }
    }

    private static Path download(String url, String name) throws IOException, InterruptedException {
        HttpClient c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(STATUS_TIMEOUT_SECONDS)).build();
        Path f = Files.createTempDirectory("jtak-vpn-").resolve(name);
        boolean complete = false;
        try {
            HttpResponse<Path> r = c.send(HttpRequest.newBuilder(URI.create(url)).timeout(DOWNLOAD_TIMEOUT).build(),
                    HttpResponse.BodyHandlers.ofFile(f));
            if (r.statusCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("download of " + url + " failed with status " + r.statusCode());
            }
            complete = true;
            return f;
        } finally {
            if (!complete) {
                cleanup(f);
            }
        }
    }

    private static void cleanup(Path f) {
        try {
            Files.deleteIfExists(f);
            Files.deleteIfExists(f.getParent());
        } catch (IOException e) {
            f.toFile().deleteOnExit();
        }
    }

    // The command that turns a FreeBSD service on at boot, also where sysrc is missing.
    private static String[] startAtBoot(String service) {
        String setting = service + "_enable";
        String append = "grep -q '^" + setting + "=' /etc/rc.conf || echo '" + setting + "=\"YES\"' >> /etc/rc.conf";
        return new String[] {"sh", "-c", "sysrc " + setting + "=YES || " + append};
    }

    private static Agent.Run install(String os, String[] linux, String[][] freebsd, String winget, String msiUrl,
            String macPkgUrl) throws IOException, InterruptedException {
        switch (os) {
            case "freebsd", "dragonfly" -> {
                Agent.Run step = null;
                for (String[] c : freebsd) {
                    step = Agent.exec(SCRIPT_TIMEOUT_SECONDS, c);
                    if (!step.ok()) {
                        return step;
                    }
                }
                return step;
            }
            case "openbsd", "netbsd" -> {
                String pkg = freebsd[0][freebsd[0].length - 1];
                String daemon = pkg.equals("tailscale") ? "tailscaled" : pkg;
                String script = os.equals("openbsd")
                        ? "pkg_add -I " + pkg + " && rcctl enable " + daemon + " && rcctl start " + daemon
                        : "pkgin -y install " + pkg + " && cp /usr/pkg/share/examples/rc.d/" + daemon + " /etc/rc.d/"
                                + " && (grep -q '^" + daemon + "=YES' /etc/rc.conf || echo " + daemon
                                + "=YES >> /etc/rc.conf) && /etc/rc.d/" + daemon + " start";
                return Agent.exec(SCRIPT_TIMEOUT_SECONDS, "sh", "-c", script);
            }
            case "windows" -> {
                if (Agent.which("winget") != null) {
                    Agent.Run r = Agent.exec(PACKAGE_TIMEOUT_SECONDS, "winget", "install", "--id", winget, "-e", "--silent",
                            "--accept-package-agreements", "--accept-source-agreements");
                    if (r.ok()) {
                        return r;
                    }
                }
                Path msi = download(msiUrl, "setup.msi");
                try {
                    return Agent.exec(PACKAGE_TIMEOUT_SECONDS, "msiexec", "/i", msi.toString(), "/qn", "/norestart");
                } finally {
                    cleanup(msi);
                }
            }
            case "macos" -> {
                if (macPkgUrl == null) {
                    return new Agent.Run(1, "install the Tailscale app from https://tailscale.com/download/mac first");
                }
                Path pkg = download(macPkgUrl, "setup.pkg");
                try {
                    return Agent.exec(PACKAGE_TIMEOUT_SECONDS, "installer", "-pkg", pkg.toString(), "-target", "/");
                } finally {
                    cleanup(pkg);
                }
            }
            default -> {
                Path script = download(linux[0], linux[1]);
                try {
                    return Agent.exec(
                            SCRIPT_TIMEOUT_SECONDS,
                            Agent.which("bash") != null && linux[1].contains("zerotier")
                                    ? "bash"
                                    : "sh",
                            script.toString());
                } finally {
                    cleanup(script);
                }
            }
        }
    }

    // The new command, which a finished installer may still be putting in place.
    private static String waitFor(Agent.Run installed, java.util.function.Supplier<String> find) throws InterruptedException {
        if (!installed.ok()) {
            return find.get();
        }
        for (int i = 0; i < INSTALL_CHECKS; i++) {
            String p = find.get();
            if (p != null) {
                return p;
            }
            Thread.sleep(INSTALL_CHECK_MS);
        }
        return null;
    }

    static Agent.Outcome tailscaleUp(Agent a, String key, String hostname) throws IOException, InterruptedException {
        String cli = tailscaleCli();
        StringBuilder log = new StringBuilder();
        if (cli == null) {
            Agent.Run r = install(a.os(), new String[] {"https://tailscale.com/install.sh", "tailscale-install.sh"},
                    new String[][] {{"pkg", "install", "-y", "tailscale"}, startAtBoot("tailscaled"),
                            {"service", "tailscaled", "start"}},
                    "Tailscale.Tailscale", "https://pkgs.tailscale.com/stable/tailscale-setup-latest-"
                            + (System.getProperty("os.arch").contains("aarch64") ? "arm64" : "amd64") + ".msi",
                    null);
            log.append(r.output());
            cli = waitFor(r, Vpn::tailscaleCli);
            if (cli == null) {
                return new Agent.Outcome(false, "Tailscale could not be installed", log.toString());
            }
        }
        List<String> cmd = new ArrayList<>(List.of(cli, "up", "--timeout=90s"));
        if (!key.isEmpty()) {
            cmd.add("--authkey=" + key);
        }
        if (!hostname.isEmpty()) {
            cmd.add("--hostname=" + hostname);
        }
        Agent.Run r = Agent.exec(JOIN_TIMEOUT_SECONDS, cmd.toArray(String[]::new));
        log.append(r.output().replace(key.isEmpty() ? "\u0000" : key, "tskey-..."));
        Map<String, Object> st = tailscaleStatus();
        boolean up = "Running".equals(Json.str(st, "state", ""));
        if (!up && key.isEmpty()) {
            return new Agent.Outcome(false, "Tailscale needs a sign-in; open the link in the output or use an auth key",
                    log.toString());
        }
        return new Agent.Outcome(up, up ? "connected to Tailscale as " + Json.str(st, "dnsName", "")
                : "Tailscale did not connect", log.toString());
    }

    static Agent.Outcome tailscaleDown() throws IOException, InterruptedException {
        String cli = tailscaleCli();
        if (cli == null) {
            return new Agent.Outcome(false, "Tailscale is not installed", "");
        }
        Agent.Run r = Agent.exec(60, cli, "down");
        return new Agent.Outcome(r.ok(), r.ok() ? "disconnected from Tailscale" : "tailscale down failed", r.output());
    }

    static Agent.Outcome zerotier(Agent a, String verb, String network) throws IOException, InterruptedException {
        String cli = zerotierCli();
        StringBuilder log = new StringBuilder();
        if (cli == null) {
            if (verb.equals("leave")) {
                return new Agent.Outcome(false, "ZeroTier is not installed", "");
            }
            Agent.Run r = install(a.os(), new String[] {"https://install.zerotier.com", "zerotier-install.sh"},
                    new String[][] {{"pkg", "install", "-y", "zerotier"}, startAtBoot("zerotier"),
                            {"service", "zerotier", "start"}},
                    "ZeroTier.ZeroTierOne", "https://download.zerotier.com/dist/ZeroTier%20One.msi",
                    "https://download.zerotier.com/dist/ZeroTier%20One.pkg");
            log.append(r.output());
            cli = waitFor(r, Vpn::zerotierCli);
            if (cli == null) {
                return new Agent.Outcome(false, "ZeroTier could not be installed", log.toString());
            }
        }
        Agent.Run r = Agent.exec(60, zt(cli, verb, network));
        log.append(r.output());
        if (!r.ok()) {
            return new Agent.Outcome(false, "zerotier-cli " + verb + " failed", log.toString());
        }
        if (verb.equals("leave")) {
            return new Agent.Outcome(true, "left ZeroTier network " + network, log.toString());
        }
        String node = Json.str(zerotierStatus(), "node", "");
        boolean denied = false;
        for (int i = 0; i < JOIN_CHECKS && !denied; i++) {
            for (Map<String, Object> n : Json.objects(zerotierStatus(), "networks")) {
                if (!network.equalsIgnoreCase(Json.str(n, "id", ""))) {
                    continue;
                }
                if ("OK".equals(Json.str(n, "status", "")) && !Json.strings(n, "addresses").isEmpty()) {
                    return new Agent.Outcome(true, "joined ZeroTier network " + network + " as "
                            + String.join(", ", Json.strings(n, "addresses")), log.toString());
                }
                denied = NOT_AUTHORIZED.equals(Json.str(n, "status", ""));
            }
            if (!denied) {
                Thread.sleep(JOIN_CHECK_MS);
            }
        }
        return new Agent.Outcome(true, "joined ZeroTier network " + network + "; authorize node " + node
                + " at https://my.zerotier.com/network/" + network + " if the network is private", log.toString());
    }

    /** Addresses and names this host has on Tailscale and ZeroTier, from an agent status report. */
    static List<String> names(Map<String, Object> vpn) {
        List<String> out = new ArrayList<>();
        Map<String, Object> ts = Json.obj(vpn, "tailscale");
        out.addAll(Json.strings(ts, "addresses"));
        if (!Json.str(ts, "dnsName", "").isEmpty()) {
            out.add(Json.str(ts, "dnsName", ""));
        }
        for (Map<String, Object> n : Json.objects(Json.obj(vpn, "zerotier"), "networks")) {
            out.addAll(Json.strings(n, "addresses"));
        }
        out.removeIf(s -> s.isBlank() || s.startsWith("127.") || s.equals("::1"));
        return out;
    }
}
