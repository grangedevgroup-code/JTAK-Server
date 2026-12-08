package org.jtak.install;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Installs JTAK as a system service with firewall rules on Linux, macOS, FreeBSD and Windows. */
public final class Installer {
    static final String NAME = "jtak";
    private static final PrintStream OUT = System.out;

    /** Where things go on this machine. */
    public record Layout(Path home, Path launcher, Path data, Path log, String os) {
    }

    private final Layout layout;
    private final boolean dryRun;
    private final List<String> actions = new ArrayList<>();

    public Installer(Layout layout, boolean dryRun) {
        this.layout = layout;
        this.dryRun = dryRun;
    }

    public List<String> actions() {
        return actions;
    }

    public static String os() {
        String n = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (n.contains("win")) {
            return "windows";
        }
        if (n.contains("mac") || n.contains("darwin")) {
            return "macos";
        }
        if (n.contains("freebsd")) {
            return "freebsd";
        }
        return "linux";
    }

    /** The default layout for this operating system, with the program in home. */
    public static Layout defaults(Path home) {
        String os = os();
        boolean win = os.equals("windows");
        Path launcher = home.resolve("bin").resolve(win ? "jtak.cmd" : "jtak");
        Path data = switch (os) {
            case "windows" -> Path.of(env("ProgramData", "C:\\ProgramData"), "JTAK");
            case "macos" -> Path.of("/Library/Application Support/JTAK");
            case "freebsd" -> Path.of("/var/db/jtak");
            default -> Path.of("/var/lib/jtak");
        };
        Path log = win ? data.resolve("jtak.log") : Path.of("/var/log/jtak.log");
        return new Layout(home, launcher, data, log, os);
    }

    private static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? def : v;
    }

    static boolean exists(String p) {
        return Files.exists(Path.of(p));
    }

    static boolean have(String cmd) {
        String path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        for (String dir : path.split(java.io.File.pathSeparator)) {
            if (Files.isExecutable(Path.of(dir, cmd)) || Files.isExecutable(Path.of(dir, cmd + ".exe"))) {
                return true;
            }
        }
        return false;
    }

    /** Runs a command and returns its exit code, recording it in dry runs instead. */
    int run(String... cmd) throws IOException, InterruptedException {
        actions.add(String.join(" ", cmd));
        if (dryRun) {
            return 0;
        }
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IOException("timed out: " + String.join(" ", cmd));
        }
        if (p.exitValue() != 0 && !out.isBlank()) {
            OUT.println("  " + out.strip().replace("\n", "\n  "));
        }
        return p.exitValue();
    }

    String output(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(30, TimeUnit.SECONDS);
            return p.exitValue() == 0 ? out : "";
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    void write(Path p, String content, String perms) throws IOException {
        actions.add("write " + p);
        if (dryRun) {
            return;
        }
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
        if (perms != null) {
            try {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms));
            } catch (UnsupportedOperationException e) {
                actions.add("no POSIX permissions for " + p);
            }
        }
    }

    /** The service managers this installer knows. */
    public enum Manager { SYSTEMD, OPENRC, RUNIT, LAUNCHD, RCD, WINDOWS, NONE }

    public Manager detect() {
        switch (layout.os) {
            case "windows":
                return Manager.WINDOWS;
            case "macos":
                return Manager.LAUNCHD;
            case "freebsd":
                return Manager.RCD;
            default:
                break;
        }
        String pid1 = output("cat", "/proc/1/comm").strip();
        if (exists("/run/systemd/system") || pid1.equals("systemd")) {
            return Manager.SYSTEMD;
        }
        if (have("openrc-run") && (exists("/run/openrc") || pid1.equals("init") && exists("/sbin/openrc"))) {
            return Manager.OPENRC;
        }
        if (pid1.equals("runit") || pid1.equals("runsvdir") || exists("/run/runit")) {
            return Manager.RUNIT;
        }
        return Manager.NONE;
    }

    String command() {
        return quote(layout.launcher.toString()) + " run --data " + quote(layout.data.toString());
    }

    static String quote(String s) {
        if (s.matches("[A-Za-z0-9_./:=@-]+")) {
            return s;
        }
        return "'" + s.replace("'", "'\\''") + "'";
    }

    public static String systemdUnit(Layout l) {
        return """
                [Unit]
                Description=JTAK Server
                After=network-online.target
                Wants=network-online.target

                [Service]
                Type=simple
                User=jtak
                Group=jtak
                ExecStart=%s run --data %s
                Restart=on-failure
                SuccessExitStatus=143
                RestartSec=5
                LimitNOFILE=65536
                NoNewPrivileges=true
                ProtectSystem=full
                ProtectHome=true
                PrivateTmp=true
                ReadWritePaths=%s

                [Install]
                WantedBy=multi-user.target
                """.formatted(l.launcher, l.data, l.data);
    }

    public static String openrcScript(Layout l) {
        return """
                #!/sbin/openrc-run
                name="JTAK Server"
                command="%s"
                command_args="run --data %s"
                command_user="jtak:jtak"
                command_background=true
                pidfile="/run/jtak.pid"
                output_log="%s"
                error_log="%s"

                depend() {
                \tneed net
                \tafter firewall
                }
                """.formatted(l.launcher, l.data, l.log, l.log);
    }

    public static String runitScript(Layout l) {
        return """
                #!/bin/sh
                exec 2>&1
                exec chpst -u jtak:jtak %s run --data %s
                """.formatted(l.launcher, l.data);
    }

    public static String rcdScript(Layout l) {
        return """
                #!/bin/sh
                # PROVIDE: jtak
                # REQUIRE: NETWORKING
                # KEYWORD: shutdown
                . /etc/rc.subr
                name=jtak
                rcvar=jtak_enable
                pidfile=/var/run/jtak.pid
                command=/usr/sbin/daemon
                command_args="-u jtak -P ${pidfile} -o %s %s run --data %s"
                load_rc_config $name
                : ${jtak_enable:=NO}
                run_rc_command "$1"
                """.formatted(l.log, l.launcher, l.data);
    }

    public static String launchdPlist(Layout l) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                  <key>Label</key><string>org.jtak.server</string>
                  <key>ProgramArguments</key>
                  <array><string>%s</string><string>run</string><string>--data</string><string>%s</string></array>
                  <key>RunAtLoad</key><true/>
                  <key>KeepAlive</key><true/>
                  <key>StandardOutPath</key><string>%s</string>
                  <key>StandardErrorPath</key><string>%s</string>
                </dict>
                </plist>
                """.formatted(l.launcher, l.data, l.log, l.log);
    }

    private void ensureUser() throws IOException, InterruptedException {
        if (output("id", "jtak").contains("uid=")) {
            return;
        }
        if (layout.os.equals("freebsd")) {
            run("pw", "useradd", "jtak", "-d", layout.data.toString(), "-s", "/usr/sbin/nologin", "-c", "JTAK Server");
            return;
        }
        String nologin = exists("/usr/sbin/nologin") ? "/usr/sbin/nologin" : "/sbin/nologin";
        if (have("useradd")) {
            run("useradd", "--system", "--home-dir", layout.data.toString(), "--no-create-home", "--shell", nologin,
                    "--user-group", "jtak");
        } else if (have("adduser")) {
            run("addgroup", "-S", "jtak");
            run("adduser", "-S", "-D", "-H", "-h", layout.data.toString(), "-s", nologin, "-G", "jtak", "jtak");
        } else {
            throw new IOException("no useradd or adduser command to create the jtak user");
        }
    }

    private void prepareData(boolean ownedByService) throws IOException, InterruptedException {
        actions.add("mkdir " + layout.data);
        if (!dryRun) {
            Files.createDirectories(layout.data);
        }
        if (ownedByService) {
            run("chown", "-R", "jtak:jtak", layout.data.toString());
            run("chmod", "750", layout.data.toString());
            if (!layout.os.equals("windows")) {
                actions.add("touch " + layout.log);
                if (!dryRun && !Files.exists(layout.log)) {
                    Files.createFile(layout.log);
                }
                run("chown", "jtak:jtak", layout.log.toString());
            }
        }
    }

    /** Installs and starts the service and returns the manager used. */
    public Manager install(int[] tcpPorts, int[] udpPorts) throws IOException, InterruptedException {
        Manager m = detect();
        boolean unix = !layout.os.equals("windows");
        boolean ownUser = unix && !layout.os.equals("macos") && m != Manager.NONE;
        if (ownUser) {
            ensureUser();
        }
        prepareData(ownUser);
        switch (m) {
            case SYSTEMD -> {
                write(Path.of("/etc/systemd/system/jtak.service"), systemdUnit(layout), "rw-r--r--");
                run("systemctl", "daemon-reload");
                run("systemctl", "enable", "jtak");
                run("systemctl", "restart", "jtak");
            }
            case OPENRC -> {
                write(Path.of("/etc/init.d/jtak"), openrcScript(layout), "rwxr-xr-x");
                run("rc-update", "add", "jtak", "default");
                run("rc-service", "jtak", "restart");
            }
            case RUNIT -> {
                Path sv = exists("/etc/runit/sv") ? Path.of("/etc/runit/sv/jtak") : Path.of("/etc/sv/jtak");
                write(sv.resolve("run"), runitScript(layout), "rwxr-xr-x");
                Path enabled = exists("/var/service") ? Path.of("/var/service/jtak")
                        : Path.of("/etc/runit/runsvdir/default/jtak");
                if (!Files.exists(enabled)) {
                    run("ln", "-s", sv.toString(), enabled.toString());
                } else {
                    run("sv", "restart", "jtak");
                }
            }
            case RCD -> {
                write(Path.of("/usr/local/etc/rc.d/jtak"), rcdScript(layout), "rwxr-xr-x");
                run("sysrc", "jtak_enable=YES");
                run("service", "jtak", "restart");
            }
            case LAUNCHD -> {
                Path plist = Path.of("/Library/LaunchDaemons/org.jtak.server.plist");
                write(plist, launchdPlist(layout), "rw-r--r--");
                run("launchctl", "bootout", "system/org.jtak.server");
                run("launchctl", "bootstrap", "system", plist.toString());
            }
            case WINDOWS -> {
                run("schtasks", "/End", "/TN", "JTAK Server");
                String tr = "\"" + layout.launcher + "\" run --data \"" + layout.data + "\" --log \"" + layout.log
                        + "\"";
                if (run("schtasks", "/Create", "/F", "/TN", "JTAK Server", "/TR", tr, "/SC", "ONSTART", "/RU",
                        "SYSTEM", "/RL", "HIGHEST") != 0) {
                    throw new IOException("could not create the startup task");
                }
                run("schtasks", "/Run", "/TN", "JTAK Server");
            }
            case NONE -> {
                actions.add("start in background: " + command());
                if (!dryRun) {
                    new ProcessBuilder(layout.launcher.toString(), "run", "--data", layout.data.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(ProcessBuilder.Redirect.appendTo(layout.log.toFile()))
                            .start();
                }
            }
            default -> throw new IllegalStateException();
        }
        Firewall.open(this, layout.os, tcpPorts, udpPorts);
        return m;
    }

    /** Stops and removes the service, keeping the data folder. */
    public void uninstall() throws IOException, InterruptedException {
        switch (detect()) {
            case SYSTEMD -> {
                run("systemctl", "disable", "--now", "jtak");
                actions.add("delete /etc/systemd/system/jtak.service");
                if (!dryRun) {
                    Files.deleteIfExists(Path.of("/etc/systemd/system/jtak.service"));
                }
                run("systemctl", "daemon-reload");
            }
            case OPENRC -> {
                run("rc-service", "jtak", "stop");
                run("rc-update", "del", "jtak", "default");
                if (!dryRun) {
                    Files.deleteIfExists(Path.of("/etc/init.d/jtak"));
                }
            }
            case RUNIT -> {
                run("sv", "stop", "jtak");
                for (String p : List.of("/var/service/jtak", "/etc/runit/runsvdir/default/jtak")) {
                    if (!dryRun) {
                        Files.deleteIfExists(Path.of(p));
                    }
                }
            }
            case RCD -> {
                run("service", "jtak", "stop");
                run("sysrc", "-x", "jtak_enable");
                if (!dryRun) {
                    Files.deleteIfExists(Path.of("/usr/local/etc/rc.d/jtak"));
                }
            }
            case LAUNCHD -> {
                run("launchctl", "bootout", "system/org.jtak.server");
                if (!dryRun) {
                    Files.deleteIfExists(Path.of("/Library/LaunchDaemons/org.jtak.server.plist"));
                }
            }
            case WINDOWS -> {
                run("schtasks", "/End", "/TN", "JTAK Server");
                run("schtasks", "/Delete", "/F", "/TN", "JTAK Server");
            }
            case NONE -> actions.add("no service manager, stop the background process by hand");
            default -> throw new IllegalStateException();
        }
        Firewall.close(this, layout.os);
    }
}
