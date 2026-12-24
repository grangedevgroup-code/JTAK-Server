package org.jtak;

import org.jtak.api.Packages;
import org.jtak.auth.Directory;
import org.jtak.pki.CertAuthority;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

// Runs the command line tasks that read or change a data folder, inside whichever process holds that folder.
final class AdminCommands {
    private static final Logger LOG = Logger.getLogger(AdminCommands.class.getName());

    static final String INSTALL_PREPARE = "install-prepare";
    static final String ADD_HOST_NAMES = "add-host-names";

    private AdminCommands() {
    }

    // What a command printed, its exit code, values for the caller and files the caller should write.
    record Result(int code, String out, String err, Map<String, String> values, Map<String, byte[]> files) {
    }

    // True for the commands this class runs.
    static boolean handles(String cmd) {
        return switch (cmd) {
            case "init", "user", "users", "package", "qr", INSTALL_PREPARE, ADD_HOST_NAMES -> true;
            default -> false;
        };
    }

    static Result run(Server s, String cmd, List<String> rest, Map<String, String> opts, List<String> flags) {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, byte[]> files = new LinkedHashMap<>();
        int code;
        org.jtak.core.Audit.context("command line", "");
        s.audit.record("command.run", org.jtak.util.Json.map("command", cmd));
        try {
            code = switch (cmd) {
                case "init" -> init(s, out);
                case "user" -> user(s, rest, opts, flags, out, err);
                case "users" -> importUsers(s, rest, opts, out, err);
                case "package" -> pkg(s, rest, opts, files, err);
                case "qr" -> {
                    values.put("host", opts.getOrDefault("host", s.publicHost()));
                    yield 0;
                }
                case INSTALL_PREPARE -> installPrepare(s, opts, values);
                case ADD_HOST_NAMES -> addHostNames(s, opts, values);
                default -> {
                    err.println("unknown command " + cmd);
                    yield 2;
                }
            };
        } catch (Exception e) {
            LOG.log(Level.WARNING, "command " + cmd + " failed", e);
            err.println(cmd + " failed: " + e.getMessage());
            code = 1;
        } finally {
            org.jtak.core.Audit.clearContext();
        }
        return new Result(code, outBytes.toString(StandardCharsets.UTF_8), errBytes.toString(StandardCharsets.UTF_8),
                values, files);
    }

    private static int user(Server s, List<String> rest, Map<String, String> opts, List<String> flags,
                            PrintStream out, PrintStream err) throws Exception {
        Directory d = s.directory;
        switch (rest.get(1)) {
            case "add" -> {
                if (rest.size() < 3) {
                    err.println("user add needs a name");
                    return 2;
                }
                if (d.user(rest.get(2)) != null) {
                    err.println("user " + rest.get(2) + " already exists; change the password with user passwd");
                    return 1;
                }
                List<String> groups = opts.containsKey("groups")
                        ? Arrays.stream(opts.get("groups").split(",")).map(String::trim).toList() : List.of();
                d.putUser(rest.get(2), opts.get("password"), flags.contains("admin"), groups, groups);
                out.println("saved user " + rest.get(2));
            }
            case "passwd" -> {
                Directory.User u = d.user(rest.size() > 2 ? rest.get(2) : "");
                if (u == null) {
                    err.println("no such user");
                    return 1;
                }
                if (opts.getOrDefault("password", "").isEmpty()) {
                    err.println("user passwd needs a new password");
                    return 2;
                }
                d.putUser(u.name(), opts.get("password"), u.admin(), u.inGroups(), u.outGroups());
                out.println("password changed for " + u.name());
            }
            case "list" -> {
                for (Directory.User u : d.users()) {
                    out.println(u.name() + (u.admin() ? " (admin)" : "") + (u.disabled() ? " (disabled)" : "")
                            + " in=" + u.inGroups() + " out=" + u.outGroups());
                }
            }
            case "del" -> {
                if (rest.size() < 3 || !d.deleteUser(rest.get(2))) {
                    err.println("no such user");
                    return 1;
                }
                out.println("deleted " + rest.get(2));
            }
            default -> {
                err.print(Main.USAGE);
                return 2;
            }
        }
        return 0;
    }

    private static int importUsers(Server s, List<String> rest, Map<String, String> opts, PrintStream out,
                                   PrintStream err) throws Exception {
        if (rest.size() < 3 || !rest.get(1).equals("import") || !opts.containsKey("fileContent")) {
            err.print(Main.USAGE);
            return 2;
        }
        int n = s.directory.importUserFile(opts.get("fileContent"));
        out.println("imported " + n + " users");
        return 0;
    }

    private static int pkg(Server s, List<String> rest, Map<String, String> opts, Map<String, byte[]> files,
                           PrintStream err) throws Exception {
        Config c = s.config();
        String host = opts.getOrDefault("host", s.publicHost());
        String user = opts.getOrDefault("user", "");
        byte[] trust = CertAuthority.trustStore(c.certPassword.toCharArray(), s.ca.cert());
        byte[] zip;
        switch (rest.get(1)) {
            case "tcp" -> zip = Packages.connection(c, Packages.Kind.TCP, host, "", trust, null);
            case "enroll" -> zip = Packages.connection(c, Packages.Kind.ENROLL, host, user, trust, null);
            case "cert" -> {
                if (s.directory.user(user) == null) {
                    err.println("cert packages need an existing --user");
                    return 1;
                }
                CertAuthority.Issued is = s.ca.issueClient(user, Duration.ofDays(c.clientDays));
                s.directory.recordCert(is.cert(), user, "", "package");
                byte[] p12 = CertAuthority.keyStore(user, is.key(), c.certPassword.toCharArray(), is.cert(),
                        s.ca.cert());
                zip = Packages.connection(c, Packages.Kind.CERT, host, user, trust, p12);
            }
            default -> {
                err.println("unknown package kind " + rest.get(1) + "; use tcp, enroll or cert");
                return 2;
            }
        }
        files.put(opts.get("out"), zip);
        return 0;
    }

    private static int installPrepare(Server s, Map<String, String> opts, Map<String, String> values)
            throws Exception {
        Config c = s.config();
        if (opts.containsKey("address")) {
            c.address = opts.get("address");
            s.updateConfig(c);
        }
        if (s.directory.userCount() == 0) {
            values.put("password", Main.createAdmin(s.directory, s.dataDir));
        }
        values.put("fingerprint", CertAuthority.fingerprint(s.ca.cert()));
        values.put("host", s.publicHost());
        return 0;
    }

    private static int addHostNames(Server s, Map<String, String> opts, Map<String, String> values)
            throws Exception {
        Config c = s.config();
        for (String n : opts.getOrDefault("names", "").split(",")) {
            if (!n.isBlank() && !c.extraHostNames.contains(n.strip())) {
                c.extraHostNames.add(n.strip());
            }
        }
        s.updateConfig(c);
        if (s.certNeedsRestart()) {
            s.renewServerCert();
        }
        values.put("restartPending", Boolean.toString(s.certNeedsRestart()));
        return 0;
    }

    private static int init(Server s, PrintStream out) throws Exception {
        if (s.directory.userCount() == 0) {
            Main.createAdmin(s.directory, s.dataDir);
        }
        out.println("data folder:    " + s.dataDir);
        out.println("CA fingerprint: " + CertAuthority.fingerprint(s.ca.cert()));
        out.println("server address: " + s.publicHost());
        return 0;
    }
}
