package org.jtak;

import org.jtak.api.Packages;
import org.jtak.auth.Bcrypt;
import org.jtak.auth.Directory;
import org.jtak.store.DataFolderLock;
import org.jtak.store.Restore;
import org.jtak.util.Folders;
import org.jtak.util.Proc;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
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
    // The options that take no value.
    private static final java.util.Set<String> SWITCHES = java.util.Set.of("admin", "disabled", "dry-run", "help");
    private static final int ADMIN_ATTEMPTS = 3;
    private static final Duration RUN_LOCK_WAIT = Duration.ofSeconds(60);

    private Main() {
    }

    public static String version() {
        return version(Main.class.getResourceAsStream("/jtak-version.properties"));
    }

    static String version(InputStream details) {
        try (InputStream in = details) {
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

    static final String USAGE = """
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
              restore BACKUP.zip           go back to a backup from the dashboard and restart (run as root)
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
        int code = execute(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    /** Runs one command line and returns its exit code. */
    static int execute(String... args) throws Exception {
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
                } else if (k + 1 < rest.size() && !rest.get(k + 1).startsWith("--") && !SWITCHES.contains(name)) {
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
            System.out.print(USAGE);
            return 0;
        }
        String env = System.getenv("JTAK_DATA");
        Path data = Path.of(opts.getOrDefault("data", env != null && !env.isBlank() ? env : defaultData()))
                .toAbsolutePath();
        String cmd = rest.isEmpty() ? "run" : rest.getFirst();
        setupLogging(opts.get("log"));
        Logger.getLogger(Main.class.getName()).fine("running " + cmd + " with the data folder " + data);
        try {
            return command(cmd, data, rest, opts, flags);
        } catch (Exception | Error e) {
            Logger.getLogger(Main.class.getName()).log(Level.SEVERE, "JTAK Server stopped: " + e, e);
            if (e instanceof AccessDeniedException || e instanceof FileNotFoundException) {
                explainClosedData(data);
            }
            return 1;
        }
    }

    // Names the first file this account may not change, which happens when an administrator copied the data folder by hand.
    private static void explainClosedData(Path data) throws IOException {
        List<Path> all = new ArrayList<>();
        if (Files.isDirectory(data)) {
            all.add(data);
        }
        if (Files.isReadable(data) && Files.isExecutable(data)) {
            Folders.Found found = Folders.below(data);
            all.addAll(found.folders());
            all.addAll(found.files());
        }
        for (Path path : all) {
            if (Files.exists(path) && !Files.isWritable(path)) {
                Logger.getLogger(Main.class.getName()).severe("the account " + System.getProperty("user.name") + " may not change " + path + ", which belongs to "
                        + Files.getOwner(path) + ". Make it the owner of everything in " + data + " and start JTAK Server again.");
                return;
            }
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
            case "restore" -> restore(data, rest, opts);
            case OwnerAccount.ANSWER -> OwnerAccount.answer(data);
            case "restart", "reboot", "update", "tailscale", "zerotier" -> control(data, rest, opts);
            case "version" -> {
                System.out.println("JTAK Server " + version());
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
        try (DataFolderLock lock = DataFolderLock.acquire(data, RUN_LOCK_WAIT)) {
            Logger.getLogger(Main.class.getName()).log(Level.FINE, "looking for a backup to restore while holding {0}", lock);
            Restore.finish(data);
        }
        boolean fresh = !Files.exists(data.resolve("db").resolve("users.jsonl"));
        Server s = new Server(data, version(), RUN_LOCK_WAIT);
        if (fresh) {
            createFirstAdmin(s.directory, data);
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

    /** Creates the administrator of a new data folder, unless a command made an account while the server waited for the folder. */
    static void createFirstAdmin(Directory dir, Path data) throws IOException {
        if (dir.userCount() == 0) {
            createAdmin(dir, data);
        }
    }

    static String createAdmin(Directory dir, Path data) throws IOException {
        String pw = randomPassword();
        Path f = data.resolve("admin-password.txt");
        // The password is saved before the account exists, so a failure never leaves an account nobody can sign in to.
        org.jtak.util.PrivateFiles.write(f, "admin\n" + pw + "\n");
        dir.putUser("admin", pw, true, List.of(), List.of());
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
        AdminCommands.Result r = adminResult(data, "qr", List.of("qr"), opts, List.of());
        int code = report(r);
        if (code == 0) {
            printQrCodes(Config.load(data.resolve("config.json")), r.values().get("host"));
        }
        return code;
    }

    static int init(Path data) throws Exception {
        return report(adminResult(data, "init", List.of("init"), Map.of(), List.of()));
    }

    // Runs a data folder command in this process, or hands it to the server process that holds the folder.
    static AdminCommands.Result adminResult(Path data, String cmd, List<String> rest, Map<String, String> opts,
                                            List<String> flags) throws Exception {
        return adminResult(data, cmd, rest, opts, flags, ADMIN_ATTEMPTS);
    }

    // Tries again when a server lets go of the folder meanwhile, because a restarting server soon takes it back.
    static AdminCommands.Result adminResult(Path data, String cmd, List<String> rest, Map<String, String> opts,
                                            List<String> flags, int attempts) throws Exception {
        java.util.Optional<String> owner = OwnerAccount.of(data);
        if (owner.isPresent()) {
            return OwnerAccount.run(owner.get(), data, new OwnerAccount.Request(cmd, rest, opts, flags));
        }
        for (int attempt = 1; ; attempt++) {
            try (Server s = new Server(data, version())) {
                return AdminCommands.run(s, cmd, rest, opts, flags);
            } catch (org.jtak.store.DataFolderLock.InUseException e) {
                java.util.Optional<AdminCommands.Result> answer = AdminRequests.send(data, cmd, rest, opts, flags, AdminRequests.ANSWER_TIMEOUT);
                if (answer.isPresent()) {
                    return answer.get();
                }
                if (attempt == attempts) {
                    throw e;
                }
            }
        }
    }

    // Prints what a command that makes no file said and returns its exit code.
    private static int report(AdminCommands.Result r) throws IOException {
        return report(r, null);
    }

    // Saves only the wanted file, because the answer may come from an account with fewer rights than this one.
    private static int report(AdminCommands.Result r, String wanted) throws IOException {
        System.out.print(r.out());
        System.err.print(r.err());
        for (Map.Entry<String, byte[]> f : r.files().entrySet()) {
            if (!f.getKey().equals(wanted)) {
                System.err.println("The server's answer holds the file " + f.getKey() + ", which this command did not ask for. It was not saved. Check the server's account for intruders.");
                return 1;
            }
            org.jtak.util.PrivateFiles.write(Path.of(wanted), f.getValue());
            System.out.println("wrote " + wanted);
        }
        return r.code();
    }

    // Checks a new password and hashes it here, so a request handed to a running server never holds it in plain text.
    static String hashForSending(String password) {
        if (password.isEmpty() || Bcrypt.isHash(password)) {
            return password;
        }
        Directory.checkPassword(password);
        return Bcrypt.hash(password);
    }

    // A password and whether this command made it up, in which case the person has to be shown it.
    private record Password(String text, boolean generated) {
    }

    private static Password readPassword(Map<String, String> opts) throws IOException {
        if (opts.containsKey("password")) {
            return new Password(opts.get("password"), false);
        }
        if (System.console() != null) {
            char[] pw = System.console().readPassword("password: ");
            return new Password(pw == null ? "" : new String(pw), false);
        }
        String line = new String(System.in.readAllBytes(), StandardCharsets.UTF_8).strip();
        return line.isEmpty() ? new Password(randomPassword(), true) : new Password(line, false);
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
                    System.out.println("No server plugins. Add one with: jtak plugin add NAME -- COMMAND [ARGS...]");
                }
                for (org.jtak.core.ServerPlugins.Def d : defs) {
                    System.out.println(d.name() + (d.enabled() ? "" : " (disabled)") + (d.admin() ? " (admin)" : "") + ": "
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
                List<String> groups = groupNames(opts);
                org.jtak.core.ServerPlugins.Def d = new org.jtak.core.ServerPlugins.Def(name, rest.get(3),
                        List.copyOf(rest.subList(4, rest.size())), opts.getOrDefault("dir", ""), Map.of(),
                        flags.contains("admin"), groups, !flags.contains("disabled"));
                defs.removeIf(x -> x.name().equalsIgnoreCase(name));
                defs.add(d);
                OwnerAccount.shareFolder(data, data.resolve("plugins"));
                org.jtak.core.ServerPlugins.writeDefs(file, defs);
                System.out.println("Saved plugin " + name + ". A running server starts it within a few seconds; "
                        + "its output is on the dashboard under Server plugins.");
            }
            case "del" -> {
                String name = rest.size() > 2 ? rest.get(2) : "";
                if (!defs.removeIf(x -> x.name().equalsIgnoreCase(name))) {
                    System.err.println("no server plugin named " + name);
                    return 1;
                }
                org.jtak.core.ServerPlugins.writeDefs(file, defs);
                System.out.println("Removed plugin " + name + "; the running server stops it and deletes its account.");
            }
            default -> {
                System.err.print(USAGE);
                return 2;
            }
        }
        return 0;
    }

    // The group names given with the groups option.
    static List<String> groupNames(Map<String, String> opts) {
        return Arrays.stream(opts.getOrDefault("groups", "").split(",")).map(String::trim).filter(g -> !g.isEmpty()).toList();
    }

    static int user(Path data, List<String> rest, Map<String, String> opts, List<String> flags) throws Exception {
        if (rest.size() < 2) {
            System.err.print(USAGE);
            return 2;
        }
        String sub = rest.get(1);
        if (sub.equals("add") && rest.size() < 3) {
            System.err.println("user add needs a name");
            return 2;
        }
        Map<String, String> sent = new HashMap<>(opts);
        Password pw = null;
        if (sub.equals("add") || sub.equals("passwd")) {
            pw = readPassword(opts);
            try {
                sent.put("password", hashForSending(pw.text()));
            } catch (IllegalArgumentException e) {
                System.err.println("user failed: " + e.getMessage());
                return 1;
            }
        }
        int code = report(adminResult(data, "user", rest, sent, flags));
        if (code == 0 && pw != null && pw.generated()) {
            System.out.println("password: " + pw.text());
        }
        return code;
    }

    static int importUsers(Path data, List<String> rest) throws Exception {
        if (rest.size() < 3 || !rest.get(1).equals("import")) {
            System.err.print(USAGE);
            return 2;
        }
        Map<String, String> sent = Map.of("fileContent", Files.readString(Path.of(rest.get(2))));
        return report(adminResult(data, "users", rest, sent, List.of()));
    }

    static int agent(Path data) throws InterruptedException {
        if (!Proc.isAdministrator()) {
            System.err.println("the agent needs root or administrator rights");
            return 1;
        }
        org.jtak.agent.Agent a = new org.jtak.agent.Agent(data, home());
        Runtime.getRuntime().addShutdownHook(new Thread(a::stop));
        Logger.getLogger("jtak.agent").info("server control agent started for " + data);
        a.run();
        return a.programReplaced() ? org.jtak.agent.Agent.RELAUNCH_EXIT_CODE : 0;
    }

    /** Hands a backup to the next start of the server and restarts the service when this account may do that. */
    static int restore(Path data, List<String> rest, Map<String, String> opts) throws Exception {
        if (rest.size() != 2) {
            System.err.println("usage: restore BACKUP.zip");
            return 2;
        }
        try {
            Restore.prepare(Path.of(rest.get(1)), data);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return 1;
        }
        System.out.println("The backup is complete and takes effect when JTAK Server starts. The data it replaces is kept in a folder replaced-DATE in " + data + ".");
        if (!Proc.isAdministrator()) {
            System.out.println("Restart JTAK Server or its container now.");
            return 0;
        }
        return control(data, List.of("restart"), opts);
    }

    static int control(Path data, List<String> rest, Map<String, String> opts) throws Exception {
        if (!Proc.isAdministrator()) {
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
                        System.out.println(org.jtak.util.Json.pretty(org.jtak.util.Json.obj(a.status(), "vpn").get("tailscale")));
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
                        System.out.println(org.jtak.util.Json.pretty(org.jtak.util.Json.obj(a.status(), "vpn").get("zerotier")));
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
                System.out.println(r[2].strip());
            }
            System.out.println(r[1]);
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
        return Proc.programFile().getParent().getParent();
    }

    static int install(Map<String, String> opts, List<String> flags) throws Exception {
        boolean dry = flags.contains("dry-run");
        if (!dry && !Proc.isAdministrator()) {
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
        Map<String, String> prepare = opts.containsKey("address") ? Map.of("address", opts.get("address")) : Map.of();
        AdminCommands.Result prepared = adminResult(l.data(), AdminCommands.INSTALL_PREPARE, List.of(), prepare,
                List.of());
        if (prepared.code() != 0) {
            return report(prepared);
        }
        c = Config.load(l.data().resolve("config.json"));
        password = prepared.values().get("password");
        fingerprint = prepared.values().get("fingerprint");
        host = prepared.values().get("host");
        String vpnHost = dry ? null : joinVpns(l, opts);
        if (vpnHost != null) {
            host = vpnHost;
        }
        org.jtak.install.Installer in = new org.jtak.install.Installer(l, dry);
        int[][] ports = org.jtak.install.Installer.ports(c, l.data());
        org.jtak.install.Installer.Manager m = in.install(ports[0], ports[1]);
        if (dry) {
            in.actions().forEach(a -> System.out.println("would run: " + a));
            return 0;
        }
        System.out.println();
        System.out.println("JTAK Server " + version() + " is installed (" + m.name().toLowerCase(java.util.Locale.ROOT)
                + ").");
        System.out.println("  data folder:     " + l.data());
        String shown = org.jtak.util.Hosts.forUrl(host);
        System.out.println("  web dashboard:   https://" + shown + ":" + c.httpsPort + "/  and  http://" + shown + ":"
                + c.httpPort + "/");
        System.out.println("  TAK clients:     " + shown + ":" + c.tlsPort + " (TLS), " + shown + ":" + c.tcpPort + " (TCP)");
        System.out.println("  enrollment:      " + shown + ":" + c.enrollPort);
        System.out.println("  CA fingerprint:  " + fingerprint);
        System.out.println("  admin user:      admin");
        System.out.println("  admin password:  " + (password != null ? password + "   (also in " : "unchanged (see ")
                + l.data().resolve("admin-password.txt") + ")");
        if (in.followUp != null) {
            System.out.println();
            System.out.println("One step is left: " + in.followUp);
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
        System.out.flush();
        String h = org.jtak.util.Hosts.forUrl(host);
        System.out.println();
        PrintStream utf8 = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        String itak = Packages.itakString(c, host, false);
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
            System.out.println("Connecting to Tailscale" + (ts.equals("login") ? "; sign in with the link below" : ""));
            Map<String, Object> args = new java.util.LinkedHashMap<>();
            if (!ts.isBlank() && !ts.equals("login")) {
                args.put("authKey", ts);
            }
            if (opts.containsKey("tailscale-hostname")) {
                args.put("hostname", opts.get("tailscale-hostname"));
            }
            String[] r = a.runNow("tailscale-up", args);
            System.out.println("  " + r[1]);
        }
        if (zt != null) {
            System.out.println("Joining ZeroTier network " + zt);
            String[] r = a.runNow("zerotier-join", Map.of("network", zt));
            System.out.println("  " + r[1]);
        }
        List<String> names = org.jtak.agent.Agent.vpnNames(a.status());
        if (names.isEmpty()) {
            return null;
        }
        AdminCommands.Result added = adminResult(l.data(), AdminCommands.ADD_HOST_NAMES, List.of(),
                Map.of("names", String.join(",", names)), List.of());
        if (added.code() != 0) {
            System.err.print(added.err());
        } else {
            System.out.println("  VPN names added to the server certificate: " + String.join(", ", names));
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
        if (!dry && !Proc.isAdministrator()) {
            System.err.println("uninstall needs root or administrator rights");
            return 1;
        }
        org.jtak.install.Installer in = new org.jtak.install.Installer(
                org.jtak.install.Installer.defaults(home()), dry);
        in.uninstall();
        if (dry) {
            in.actions().forEach(a -> System.out.println("would run: " + a));
        } else {
            System.out.println("JTAK Server service removed. The data folder was kept.");
        }
        return 0;
    }

    static int pkg(Path data, List<String> rest, Map<String, String> opts) throws Exception {
        if (rest.size() < 2 || !opts.containsKey("out")) {
            System.err.print(USAGE);
            return 2;
        }
        return report(adminResult(data, "package", rest, opts, List.of()), opts.get("out"));
    }
}
