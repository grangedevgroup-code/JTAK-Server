package org.jtak.install;

import org.jtak.Config;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Parts of the installer that need no system to install on. */
class InstallerPartsTest {
    @TempDir
    private Path dir;

    private Installer installer() {
        return new Installer(new Installer.Layout(dir, dir.resolve("bin/jtak"), dir.resolve("data"), dir.resolve("jtak.log"), "linux"), false);
    }

    /** A program that never ends by itself. */
    public static final class Waiting {
        private Waiting() {
        }

        public static void main(String[] args) throws Exception {
            Thread.sleep(Long.MAX_VALUE);
        }
    }

    @Test
    void aCommandThatNeverEndsStopsTheInstallation() {
        Installer installer = installer();
        installer.commandTimeoutSeconds = 1;
        String[] command = {Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"), Waiting.class.getName()};
        assertTrue(assertThrows(IOException.class, () -> installer.run(command)).getMessage().startsWith("timed out: "));
        assertTrue(assertThrows(IOException.class, () -> installer.quiet(command)).getMessage().endsWith(Waiting.class.getName()));
    }

    /** The server may write to its data folder, so a process number kept there could make root stop any program. */
    @Test
    void initScriptsKeepProcessNumbersWhereOnlyRootWrites() {
        Path home = Path.of("/opt/jtak");
        Installer.Layout layout = new Installer.Layout(home, home.resolve("bin/jtak"), Path.of("/var/lib/jtak"), Path.of("/var/log/jtak.log"), "linux");
        for (String command : new String[] {"run", "agent"}) {
            for (String script : new String[] {Installer.sysvinitScript(layout, command), Installer.netbsdRcScript(layout, command)}) {
                List<String> places = script.lines().filter(line -> line.contains("RUN_DIR=") || line.startsWith("PIDFILE=")).toList();
                assertEquals(List.of("if [ -d /run ]; then RUN_DIR=/run; else RUN_DIR=/var/run; fi", "PIDFILE=$RUN_DIR/" + (command.equals("run") ? "jtak.pid" : "jtak-agent.pid")), places);
            }
        }
    }

    @Test
    void namesWithSpacesAndQuotesAreQuotedForTheShell() {
        assertEquals("/opt/jtak", Installer.quote("/opt/jtak"));
        assertEquals("'/opt/my jtak'", Installer.quote("/opt/my jtak"));
        assertEquals("'it'\\''s'", Installer.quote("it's"));
    }

    @Test
    void theFirewallOpensForMeshtasticAndSkipsUnreadableFederationSettings() throws Exception {
        Config config = new Config();
        Files.writeString(dir.resolve("federation.json"), "not settings");
        assertEquals(List.of(), Installer.federationPorts(dir));
        int[] before = Installer.ports(config, dir)[0];
        config.meshtastic.putAll(Json.map("enabled", true, "brokerPort", 70_000));
        assertArrayEquals(before, Installer.ports(config, dir)[0]);
        config.meshtastic.remove("brokerPort");
        assertTrue(Arrays.stream(Installer.ports(config, dir)[0]).anyMatch(port -> port == Config.DEFAULT_MQTT_PORT));
    }

    @Test
    void aSystemFileKeepsEveryByteThatIsNotChanged() throws Exception {
        Path file = dir.resolve("rc.conf");
        byte[] old = "# caf\u00e9\nsshd=YES".getBytes(StandardCharsets.ISO_8859_1);
        Files.write(file, old);
        if (!dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertThrows(UnsupportedOperationException.class, () -> SystemFile.append(file, "jtak=YES"));
            return;
        }
        SystemFile.append(file, "jtak=YES", "path=/srv/t\u00e4k");
        byte[] added = "\njtak=YES\npath=/srv/t\u00e4k\n".getBytes(StandardCharsets.UTF_8);
        byte[] now = Files.readAllBytes(file);
        assertArrayEquals(old, Arrays.copyOf(now, old.length));
        assertArrayEquals(added, Arrays.copyOfRange(now, old.length, now.length));
        SystemFile.removeLines(file, line -> line.startsWith("jtak=") || line.startsWith("path="));
        assertEquals(new String(old, StandardCharsets.ISO_8859_1) + "\n", Files.readString(file, StandardCharsets.ISO_8859_1));
        Files.write(file, new byte[0]);
        SystemFile.append(file, "first");
        assertEquals("first\n", Files.readString(file));
        assertEquals(List.of(), SystemFile.lines(dir.resolve("missing")));
    }

    private static Set<Integer> numbers(String text) {
        Set<Integer> found = new TreeSet<>();
        Matcher ports = Pattern.compile("(\\d{4,5})(?:-(\\d{4,5}))?").matcher(text);
        while (ports.find()) {
            int first = Integer.parseInt(ports.group(1));
            int last = ports.group(2) == null ? first : Integer.parseInt(ports.group(2));
            for (int port = first; port <= last; port++) {
                found.add(port);
            }
        }
        return found;
    }

    /** The README, the container files and the firewall have to name the same ports. */
    @Test
    void everyPortIsDocumentedAndPublished(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("federation.json"), "{\"enabled\":true,\"tokenAuth\":{\"enabled\":true}}");
        Set<Integer> opened = new TreeSet<>();
        for (int[] kind : Installer.ports(new Config(), dir)) {
            Arrays.stream(kind).forEach(opened::add);
        }
        String compose = Files.readString(Path.of("compose.yaml"));
        assertEquals(opened, numbers(compose.substring(compose.indexOf("ports:"))));
        String image = Files.readAllLines(Path.of("Dockerfile")).stream().filter(line -> line.startsWith("EXPOSE")).findFirst().orElseThrow();
        assertEquals(opened, numbers(image));
        StringBuilder table = new StringBuilder();
        for (String line : Files.readAllLines(Path.of("README.md"))) {
            if (line.matches("\\| \\d{4,5}\\D.*")) {
                table.append(line.split("\\|")[1]).append('\n');
            }
        }
        assertEquals(opened, numbers(table.toString()));
    }
}
