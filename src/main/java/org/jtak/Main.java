package org.jtak;

import org.jtak.api.Packages;
import org.jtak.auth.Directory;
import org.jtak.pki.CertAuthority;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Command line entry point. */
public final class Main {
    private static final PrintStream OUT = System.out;

    private Main() {
    }

    public static String version() {
        try (InputStream in = Main.class.getResourceAsStream("/jtak-version.properties")) {
            Properties p = new Properties();
            if (in != null) {
                p.load(in);
            }
            return p.getProperty("version", "dev");
        } catch (IOException e) {
            // A build without version details reports itself as a development build.
            return "dev";
        }
    }

    private static final String USAGE = """
            usage: jtak <command> [options]

            commands:
              run                          start the server (default)
              init                         create the configuration, certificates and an admin user
              user add NAME [--admin] [--groups A,B] [--password P]
              user passwd NAME [--password P]
              user list
              user del NAME
              plugin list
              plugin add NAME [--admin] [--groups A,B] [--dir D] [--disabled] -- COMMAND [ARGS...]
              plugin del NAME
              users import FILE            import an official UserAuthenticationFile.xml
              package tcp|enroll|cert [--user NAME] [--host HOST] --out FILE.zip
              install [--address HOST] [--tailscale KEY|login] [--tailscale-hostname NAME] [--zerotier ID]
                                           install as a service that restarts after crashes and reboots,
                                           open the firewall and optionally join a VPN (run as root)
              uninstall                    remove the service, keeping the data folder
              restart                      restart the JTAK service (run as root)
              reboot                       reboot this computer (run as root)
              update FILE.jar              install a new lib/jtak-server.jar and restart (run as root)
              tailscale status|up [KEY] [--hostname NAME]|down
                                           install Tailscale and join your tailnet (run as root)
              zerotier status|join ID|leave ID
                                           install ZeroTier and join a network (run as root)
              agent                        run server control as root (the installer sets this up)
              qr [--host HOST]             print QR codes for the dashboard and iTAK
              version

            options:
              --data DIR                   data folder (default: JTAK_DATA or ./data)
              --log FILE                   also write the log to FILE, rotated at 10 MB
            """;

    public static void main(String[] args) throws Exception {
        List<String> rest = new ArrayList<>(Arrays.asList(args));
        Map<String, String> opts = new HashMap<>();
        List<String> flags = new ArrayList<>();
        for (int k = 0; k < rest.size(); k++) {
            String a = rest.get(k);
            if (a.equals("--")) {
                rest.remove(k);
                break;
            }
            if (a.startsWith("--")) {
                String name = a.substring(2);
                int eq = name.indexOf('=');
                if (eq > 0) {
                    opts.put(name.substring(0, eq), name.substring(eq + 1));
                } else if (k + 1 < rest.size() && !rest.get(k + 1).startsWith("--") && !name.equals("admin")) {
                    opts.put(name, rest.get(k + 1));
                    rest.remove(k + 1);
                } else {
                    flags.add(name);
                }
                rest.remove(k);
                k--;
            }
        }
        if (flags.contains("help") || !rest.isEmpty() && rest.getFirst().equals("help")) {
            OUT.print(USAGE);
            return;
        }
        String env = System.getenv("JTAK_DATA");
        Path data = Path.of(opts.getOrDefault("data", env != null && !env.isBlank() ? env : defaultData()))
                .toAbsolutePath();
        String cmd = rest.isEmpty() ? "run" : rest.getFirst();
        setupLogging(opts.get("log"));
        int code;
        try {
            code = command(cmd, data, rest, opts, flags);
        } catch (Exception | Error e) {
            Logger.getLogger(Main.class.getName()).log(Level.SEVERE, "JTAK Server stopped: " + e, e);
            code = 1;
        }
        if (code != 0) {
            System.exit(code);
        }
    }

    private static int command(
            String cmd, Path data, List<String> rest, Map<String, String> opts, List<String> flags)
            throws Exception {
        return switch (cmd) {
            case "run" -> run(data);
            case "init" -> init(data);
            case "qr" -> qr(data, opts);
            case "user" -> user(data, rest, opts, flags);
            case "users" -> importUsers(data, rest);
            case "package" -> pkg(data, rest, opts);
            case "install" -> install(opts, flags);
            case "uninstall" -> uninstall(flags);
            case "firewall" -> firewall(data);
            case "plugin" -> plugin(data, rest, opts, flags);
            case "agent" -> agent(data);
            case "restart", "reboot", "update", "tailscale", "zerotier" -> control(data, rest, opts);
            case "version" -> {
                OUT.println("JTAK Server " + version());
                yield 0;
            }
            default -> {
                System.err.print(USAGE);
                yield 2;
            }
        };
    }

    static void setupLogging(String logFile) throws IOException {
        Logger root = Logger.getLogger("");
        for (var h : root.getHandlers()) {
            root.removeHandler(h);
        }
        java.util.logging.StreamHandler h =
                new java.util.logging.StreamHandler(
                        System.out, new java.util.logging.SimpleFormatter()) {
                    @Override
                    public synchronized void publish(LogRecord r) {
                        super.publish(r);
                        flush();
                    }

                    @Override
                    public synchronized void close() {
                        flush();
                    }
                };
        String level = System.getenv("JTAK_LOG");
        Level lv = Level.INFO;
        if ("debug".equalsIgnoreCase(level)) {
            lv = Level.FINE;
        }
        h.setLevel(lv);
        root.setLevel(lv);
        DateTimeFormatter f = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
        h.setFormatter(new Formatter() {
            @Override
            public String format(LogRecord r) {
                StringBuilder b = new StringBuilder();
                b.append(f.format(r.getInstant())).append(' ').append(r.getLevel().getName()).append(' ')
                        .append(formatMessage(r)).append('\n');
                if (r.getThrown() != null && r.getLevel().intValue() >= Level.SEVERE.intValue()) {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    r.getThrown().printStackTrace(new java.io.PrintWriter(sw));
                    b.append(sw);
                } else if (r.getThrown() != null && r.getLevel().intValue() >= Level.WARNING.intValue()) {
                    b.append("  ").append(r.getThrown()).append('\n');
                }
                return b.toString();
            }
        });
        root.addHandler(h);
        org.jtak.util.LogBuffer.install();
        if (logFile != null && !logFile.isBlank()) {
            org.jtak.util.LogFile fh = new org.jtak.util.LogFile(Path.of(logFile), 10L << 20, 3);
            fh.setLevel(lv);
            fh.setFormatter(h.getFormatter());
            root.addHandler(fh);
        }
    }

    static int run(Path data) throws Exception {
        boolean fresh = !Files.exists(data.resolve("db").resolve("users.jsonl"));
        Server s = new Server(data, version());
        if (fresh && s.directory.userCount() == 0) {
            createAdmin(s.directory, data);
        }
        s.start();
        CountDownLatch done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            s.close();
            done.countDown();
        }));
        done.await();
        return 0;
    }

    private static String createAdmin(Directory dir, Path data) throws IOException {
        String pw = randomPassword();
        dir.putUser("admin", pw, true, List.of(), List.of());
        Path f = data.resolve("admin-password.txt");
        Files.writeString(f, "admin\n" + pw + "\n");
        try {
            Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            Logger.getLogger(Main.class.getName()).fine("no POSIX permissions on " + f);
        }
        Logger.getLogger(Main.class.getName()).info("created user admin, password saved in " + f);
        return pw;
    }

    public static String randomPassword() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < 16; k++) {
            b.append(chars.charAt(r.nextInt(chars.length())));
        }
        return b.toString();
    }

    static int qr(Path data, Map<String, String> opts) throws Exception {
        try (Server s = new Server(data, version())) {
            printQrCodes(s.config(), opts.getOrDefault("host", s.publicHost()));
        }
        return 0;
    }

    static int init(Path data) throws Exception {
        try (Server s = new Server(data, version())) {
            if (s.directory.userCount() == 0) {
                createAdmin(s.directory, data);
            }
            OUT.println("data folder:    " + data);
            OUT.println("CA fingerprint: " + CertAuthority.fingerprint(s.ca.cert()));
            OUT.println("server address: " + s.publicHost());
        }
        return 0;
    }

    private static String readPassword(Map<String, String> opts) throws IOException {
        if (opts.containsKey("password")) {
            return opts.get("password");
        }
        if (System.console() != null) {
            char[] pw = System.console().readPassword("password: ");
            return pw == null ? "" : new String(pw);
        }
        String line = new String(System.in.readAllBytes(), StandardCharsets.UTF_8).strip();
        return line.isEmpty() ? randomPassword() : line;
    }

    /** The installed data folder when this is an installed copy that has one, else ./data. */
    static String defaultData() {
        if (System.getProperty("jtak.home") != null) {
            Path installed = org.jtak.install.Installer.defaults(home()).data();
            if (Files.isDirectory(installed)) {
                return installed.toString();
            }
        }
        return "data";
    }

    /** Lists, adds and removes server plugins in plugins.json, which the running server picks up by itself. */
    static int plugin(Path data, List<String> rest, Map<String, String> opts, List<String> flags) throws Exception {
        Path file = data.resolve("plugins.json");
        List<org.jtak.core.ServerPlugins.Def> defs = new ArrayList<>(org.jtak.core.ServerPlugins.readDefs(file));
        String sub = rest.size() > 1 ? rest.get(1) : "list";
        switch (sub) {
            case "list" -> {
                if (defs.isEmpty()) {
                    OUT.println("No server plugins. Add one with: jtak plugin add NAME -- COMMAND [ARGS...]");
                }
                for (org.jtak.core.ServerPlugins.Def d : defs) {
                    OUT.println(d.name() + (d.enabled() ? "" : " (disabled)") + (d.admin() ? " (admin)" : "") + ": "
                            + d.command() + (d.args().isEmpty() ? "" : " " + String.join(" ", d.args())));
                }
            }
            case "add" -> {
                if (rest.size() < 4) {
                    System.err.println("plugin add needs a name and a command");
                    return 2;
                }
                String name = rest.get(2);
                if (!org.jtak.core.ServerPlugins.NAME.matcher(name).matches()) {
                    System.err.println("plugin names use letters, digits, dot, dash and underscore");
                    return 2;
                }
                List<String> groups = opts.containsKey("groups")
                        ? Arrays.stream(opts.get("groups").split(",")).map(String::trim).filter(g -> !g.isEmpty()).toList()
                        : List.of();
                org.jtak.core.ServerPlugins.Def d = new org.jtak.core.ServerPlugins.Def(name, rest.get(3),
                        List.copyOf(rest.subList(4, rest.size())), opts.getOrDefault("dir", ""), Map.of(),
                        flags.contains("admin"), groups, !flags.contains("disabled"));
                defs.removeIf(x -> x.name().equalsIgnoreCase(name));
                defs.add(d);
                org.jtak.core.ServerPlugins.writeDefs(file, defs);
                OUT.println("Saved plugin " + name + ". A running server starts it within a few seconds; "
                        + "its output is on the dashboard under Server plugins.");
            }
            case "del" -> {
                String name = rest.size() > 2 ? rest.get(2) : "";
                if (!defs.removeIf(x -> x.name().equalsIgnoreCase(name))) {
                    System.err.println("no server plugin named " + name);
                    return 1;
                }
                org.jtak.core.ServerPlugins.writeDefs(file, defs);
                OUT.println("Removed plugin " + name + "; the running server stops it and deletes its account.");
            }
            default -> {
                System.err.print(USAGE);
                return 2;
            }
        }
        return 0;
    }

    static int user(Path data, List<String> rest, Map<String, String> opts, List<String> flags) throws Exception {
        if (rest.size() < 2) {
            System.err.print(USAGE);
            return 2;
        }
        try (Server s = new Server(data, version())) {
            Directory d = s.directory;
            switch (rest.get(1)) {
                case "add" -> {
                    if (rest.size() < 3) {
                        System.err.println("user add needs a name");
                        return 2;
                    }
                    String pw = readPassword(opts);
                    List<String> groups = opts.containsKey("groups")
                            ? Arrays.stream(opts.get("groups").split(",")).map(String::trim).toList() : List.of();
                    d.putUser(rest.get(2), pw, flags.contains("admin"), groups, groups);
                    OUT.println("saved user " + rest.get(2));
                    if (!opts.containsKey("password") && System.console() == null) {
                        OUT.println("password: " + pw);
                    }
                }
                case "passwd" -> {
                    Directory.User u = d.user(rest.size() > 2 ? rest.get(2) : "");
                    if (u == null) {
                        System.err.println("no such user");
                        return 1;
                    }
                    d.putUser(u.name(), readPassword(opts), u.admin(), u.inGroups(), u.outGroups());
                    OUT.println("password changed for " + u.name());
                }
                case "list" -> {
                    for (Directory.User u : d.users()) {
                        OUT.println(u.name() + (u.admin() ? " (admin)" : "") + (u.disabled() ? " (disabled)" : "")
                                + " in=" + u.inGroups() + " out=" + u.outGroups());
                    }
                }
                case "del" -> {
                    if (rest.size() < 3 || !d.deleteUser(rest.get(2))) {
                        System.err.println("no such user");
                        return 1;
                    }
                    OUT.println("deleted " + rest.get(2));
                }
                default -> {
                    System.err.print(USAGE);
                    return 2;
                }
            }
        }
        return 0;
    }

    static int importUsers(Path data, List<String> rest) throws Exception {
        if (rest.size() < 3 || !rest.get(1).equals("import")) {
            System.err.print(USAGE);
            return 2;
        }
        try (Server s = new Server(data, version())) {
            int n = s.directory.importUserFile(Files.readString(Path.of(rest.get(2))));
            OUT.println("imported " + n + " users");
        }
        return 0;
    }

    static int agent(Path data) throws InterruptedException {
        if (!isAdmin()) {
            System.err.println("the agent needs root or administrator rights");
            return 1;
        }
        org.jtak.agent.Agent a = new org.jtak.agent.Agent(data, home());
        Runtime.getRuntime().addShutdownHook(new Thread(a::stop));
        Logger.getLogger("jtak.agent").info("server control agent started for " + data);
        a.run();
        return 0;
    }

    static int control(Path data, List<String> rest, Map<String, String> opts) throws Exception {
        if (!isAdmin()) {
            System.err.println(rest.getFirst() + " needs root or administrator rights; run it with sudo");
            return 1;
        }
        org.jtak.agent.Agent a = new org.jtak.agent.Agent(data, home());
        String cmd = rest.getFirst();
        String sub = rest.size() > 1 ? rest.get(1) : "status";
        String action;
        Map<String, Object> args = new java.util.LinkedHashMap<>();
        switch (cmd) {
            case "restart", "reboot" -> action = cmd;
            case "update" -> {
                if (rest.size() < 2) {
                    System.err.println("usage: update FILE.jar");
                    return 2;
                }
                action = "update";
                String staged = a.stageFile(Path.of(rest.get(1)));
                args.put("file", staged);
                args.put("sha256", staged.replace(".jar", ""));
            }
            case "tailscale" -> {
                switch (sub) {
                    case "status" -> {
                        OUT.println(org.jtak.util.Json.pretty(org.jtak.util.Json.obj(a.status(), "vpn").get("tailscale")));
                        return 0;
                    }
                    case "up" -> {
                        action = "tailscale-up";
                        String key = rest.size() > 2 ? rest.get(2) : opts.getOrDefault("auth-key", "");
                        if (!key.isEmpty() && !key.equals("login")) {
                            args.put("authKey", key);
                        }
                        if (opts.containsKey("hostname")) {
                            args.put("hostname", opts.get("hostname"));
                        }
                    }
                    case "down" -> action = "tailscale-down";
                    default -> {
                        System.err.println("usage: tailscale status|up [KEY] [--hostname NAME]|down");
                        return 2;
                    }
                }
            }
            default -> {
                switch (sub) {
                    case "status" -> {
                        OUT.println(org.jtak.util.Json.pretty(org.jtak.util.Json.obj(a.status(), "vpn").get("zerotier")));
                        return 0;
                    }
                    case "join", "leave" -> {
                        if (rest.size() < 3) {
                            System.err.println("usage: zerotier " + sub + " NETWORK_ID");
                            return 2;
                        }
                        action = "zerotier-" + sub;
                        args.put("network", rest.get(2));
                    }
                    default -> {
                        System.err.println("usage: zerotier status|join ID|leave ID");
                        return 2;
                    }
                }
            }
        }
        try {
            String[] r = a.runNow(action, args);
            if (!r[2].isBlank()) {
                OUT.println(r[2].strip());
            }
            OUT.println(r[1]);
            return r[0].equals("ok") ? 0 : 1;
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return 2;
        }
    }

    /** The folder the program was installed into, from the launcher or the jar location. */
    static Path home() {
        String h = System.getProperty("jtak.home");
        if (h != null && !h.isBlank()) {
            return Path.of(h).toAbsolutePath();
        }
        try {
            Path jar = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return jar.getParent().getParent();
        } catch (java.net.URISyntaxException | SecurityException e) {
            return Path.of(".").toAbsolutePath();
        }
    }

    static boolean isAdmin() {
        if (org.jtak.install.Installer.os().equals("windows")) {
            try {
                Process p =
                        new ProcessBuilder(org.jtak.util.Proc.windowsTool("net"), "session")
                                .redirectErrorStream(true)
                                .start();
                p.getInputStream().readAllBytes();
                return p.waitFor() == 0;
            } catch (IOException e) {
                // When the check cannot run, the process is treated as not elevated.
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return "root".equals(System.getProperty("user.name"));
    }

    static int install(Map<String, String> opts, List<String> flags) throws Exception {
        boolean dry = flags.contains("dry-run");
        if (!dry && !isAdmin()) {
            System.err.println("install needs root or administrator rights");
            return 1;
        }
        org.jtak.install.Installer.Layout l = org.jtak.install.Installer.defaults(home());
        if (opts.containsKey("data")) {
            l = new org.jtak.install.Installer.Layout(l.home(), l.launcher(), Path.of(opts.get("data")), l.log(),
                    l.os());
        }
        if (!Files.isExecutable(l.launcher()) && !dry) {
            System.err.println("launcher not found at " + l.launcher() + "; install from a release archive");
            return 1;
        }
        Config c;
        String password = null;
        String fingerprint;
        String host;
        try (Server s = new Server(l.data(), version())) {
            c = s.config();
            if (opts.containsKey("address")) {
                c.address = opts.get("address");
                s.updateConfig(c);
            }
            if (s.directory.userCount() == 0) {
                password = createAdmin(s.directory, l.data());
            }
            fingerprint = CertAuthority.fingerprint(s.ca.cert());
            host = s.publicHost();
        }
        String vpnHost = dry ? null : joinVpns(l, opts);
        if (vpnHost != null) {
            host = vpnHost;
        }
        org.jtak.install.Installer in = new org.jtak.install.Installer(l, dry);
        int[][] ports = org.jtak.install.Installer.ports(c, l.data());
        org.jtak.install.Installer.Manager m = in.install(ports[0], ports[1]);
        if (dry) {
            in.actions().forEach(a -> OUT.println("would run: " + a));
            return 0;
        }
        OUT.println();
        OUT.println("JTAK Server " + version() + " is installed (" + m.name().toLowerCase(java.util.Locale.ROOT)
                + ").");
        OUT.println("  data folder:     " + l.data());
        OUT.println("  web dashboard:   https://" + host + ":" + c.httpsPort + "/  and  http://" + host + ":"
                + c.httpPort + "/");
        OUT.println("  TAK clients:     " + host + ":" + c.tlsPort + " (TLS), " + host + ":" + c.tcpPort + " (TCP)");
        OUT.println("  enrollment:      " + host + ":" + c.enrollPort);
        OUT.println("  CA fingerprint:  " + fingerprint);
        OUT.println("  admin user:      admin");
        OUT.println("  admin password:  " + (password != null ? password + "   (also in " : "unchanged (see ")
                + l.data().resolve("admin-password.txt") + ")");
        if (in.followUp != null) {
            OUT.println();
            OUT.println("One step is left: " + in.followUp);
        }
        printQrCodes(c, host);
        return 0;
    }

    /** Opens the server's ports in firewalls that forget them at reboot; services run this as root before starting. */
    static int firewall(Path data) throws Exception {
        org.jtak.install.Installer.Layout l = org.jtak.install.Installer.defaults(home());
        org.jtak.install.Installer.Layout at = new org.jtak.install.Installer.Layout(l.home(), l.launcher(), data,
                l.log(), l.os());
        int[][] ports = org.jtak.install.Installer.ports(Config.load(data.resolve("config.json")), data);
        org.jtak.install.Firewall.apply(new org.jtak.install.Installer(at, false), l.os(), ports[0], ports[1]);
        return 0;
    }

    /** Prints QR codes for the dashboard and for iTAK so a phone can connect straight from the terminal. */
    static void printQrCodes(Config c, String host) {
        OUT.flush();
        String h = org.jtak.util.Hosts.forUrl(host);
        OUT.println();
        PrintStream utf8 = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true,
                java.nio.charset.StandardCharsets.UTF_8);
        String itak = org.jtak.api.Packages.itakString(c, host, false);
        utf8.println("Scan to open the dashboard (https://" + h + ":" + c.httpsPort + "/):");
        utf8.print(org.jtak.util.Qr.encode("https://" + h + ":" + c.httpsPort + "/").terminal());
        utf8.println("Scan in iTAK (Settings, Network, Servers, Add, Scan QR): " + itak);
        utf8.print(org.jtak.util.Qr.encode(itak).terminal());
        utf8.println("ATAK and TAKX codes for each user are on the dashboard under Connect a device.");
        utf8.flush();
    }

    /** Joins Tailscale or ZeroTier when the install asked for it and returns the best VPN address to show. */
    static String joinVpns(org.jtak.install.Installer.Layout l, Map<String, String> opts) throws Exception {
        String ts = opts.get("tailscale");
        String zt = opts.get("zerotier");
        if (ts == null && zt == null) {
            return null;
        }
        org.jtak.agent.Agent a = new org.jtak.agent.Agent(l.data(), home());
        if (ts != null) {
            OUT.println("Connecting to Tailscale" + (ts.equals("login") ? "; sign in with the link below" : ""));
            Map<String, Object> args = new java.util.LinkedHashMap<>();
            if (!ts.isBlank() && !ts.equals("login")) {
                args.put("authKey", ts);
            }
            if (opts.containsKey("tailscale-hostname")) {
                args.put("hostname", opts.get("tailscale-hostname"));
            }
            String[] r = a.runNow("tailscale-up", args);
            OUT.println("  " + r[1]);
        }
        if (zt != null) {
            OUT.println("Joining ZeroTier network " + zt);
            String[] r = a.runNow("zerotier-join", Map.of("network", zt));
            OUT.println("  " + r[1]);
        }
        List<String> names = org.jtak.agent.Agent.vpnNames(a.status());
        if (names.isEmpty()) {
            return null;
        }
        try (Server s = new Server(l.data(), version())) {
            Config c = s.config();
            for (String n : names) {
                if (!c.extraHostNames.contains(n)) {
                    c.extraHostNames.add(n);
                }
            }
            s.updateConfig(c);
        }
        try (Server s = new Server(l.data(), version())) {
            OUT.println("  VPN names " + (s.certNeedsRestart() ? "saved, certificate update pending: "
                    : "added to the server certificate: ") + String.join(", ", names));
        }
        for (String n : names) {
            if (n.contains(".") && !n.matches("[0-9.]+")) {
                return n;
            }
        }
        return names.getFirst();
    }

    static int uninstall(List<String> flags) throws Exception {
        boolean dry = flags.contains("dry-run");
        if (!dry && !isAdmin()) {
            System.err.println("uninstall needs root or administrator rights");
            return 1;
        }
        org.jtak.install.Installer in = new org.jtak.install.Installer(
                org.jtak.install.Installer.defaults(home()), dry);
        in.uninstall();
        if (dry) {
            in.actions().forEach(a -> OUT.println("would run: " + a));
        } else {
            OUT.println("JTAK Server service removed. The data folder was kept.");
        }
        return 0;
    }

    static int pkg(Path data, List<String> rest, Map<String, String> opts) throws Exception {
        if (rest.size() < 2 || !opts.containsKey("out")) {
            System.err.print(USAGE);
            return 2;
        }
        try (Server s = new Server(data, version())) {
            Config c = s.config();
            String host = opts.getOrDefault("host", s.publicHost());
            String user = opts.getOrDefault("user", "");
            byte[] trust = CertAuthority.trustStore(c.certPassword.toCharArray(), s.ca.cert());
            byte[] zip = switch (rest.get(1)) {
                case "tcp" -> Packages.connection(c, Packages.Kind.TCP, host, "", trust, null);
                case "enroll" -> Packages.connection(c, Packages.Kind.ENROLL, host, user, trust, null);
                case "cert" -> {
                    if (s.directory.user(user) == null) {
                        System.err.println("cert packages need an existing --user");
                        yield null;
                    }
                    CertAuthority.Issued is = s.ca.issueClient(user, Duration.ofDays(c.clientDays));
                    s.directory.recordCert(is.cert(), user, "", "package");
                    byte[] p12 = CertAuthority.keyStore(user, is.key(), c.certPassword.toCharArray(), is.cert(),
                            s.ca.cert());
                    yield Packages.connection(c, Packages.Kind.CERT, host, user, trust, p12);
                }
                default -> null;
            };
            if (zip == null) {
                return 1;
            }
            Files.write(Path.of(opts.get("out")), zip);
            OUT.println("wrote " + opts.get("out"));
        }
        return 0;
    }
}
