package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A server that runs as root, on a computer without a network, or with its address in the environment. */
class ServerSurroundingsTest {
    private static final long WAIT_MILLIS = 20_000;
    private static final String AGENT = "jtak-agent";

    @TempDir
    Path dir;

    /** Runs one kind of server and prints what became of it. */
    public static final class Program {
        private Program() {
        }

        public static void main(String[] args) throws Exception {
            Path data = Files.createDirectories(Path.of(args[1]));
            switch (args[0]) {
                case "root" -> asRoot(data);
                case "offline" -> {
                    try (Server s = new Server(data, "test")) {
                        System.out.println("reached at " + s.publicHost());
                    }
                }
                default -> System.out.println("address " + Config.load(data.resolve("none.json")).address);
            }
        }

        private static boolean controls() {
            return Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().equals(AGENT));
        }

        private static void asRoot(Path data) throws Exception {
            if (!Files.exists(ChildJava.SANDBOX_MARK)) {
                throw new IllegalStateException("refusing to control a real system");
            }
            Config c = new Config();
            c.bind = "127.0.0.1";
            c.address = "127.0.0.1";
            c.tcpPort = 0;
            c.udpPort = 0;
            c.tlsPort = 0;
            c.httpPort = TestPorts.free();
            c.httpsPort = 0;
            c.enrollPort = 0;
            c.multicastEnabled = false;
            c.save(data.resolve("config.json"));
            try (Server s = new Server(data, "test")) {
                s.start();
                System.out.println("control " + ServerTest.waitFor(() -> String.valueOf(s.agentFiles.agentStatus() != null), "true", WAIT_MILLIS));
                System.out.println("services " + Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals(AGENT)).count());
            }
            System.out.println("left " + ServerTest.waitFor(() -> String.valueOf(controls()), "false", WAIT_MILLIS));
        }
    }

    private String program(ChildJava child, Map<String, String> environment, String kind) throws Exception {
        return child.run(Program.class, environment, kind, dir.resolve("data").toString());
    }

    @Test
    void aServerWithRootRightsControlsItsComputerItself() throws Exception {
        ChildJava child = new ChildJava(dir.resolve("tools")).sandboxed().tool("cat", "echo init");
        String printed = program(child, Map.of(), "root");
        assertTrue(printed.contains("control true\nservices 1\nleft false"), printed);
        String off = program(child, Map.of("JTAK_LOCAL_AGENT", "false", "JAVA_TOOL_OPTIONS", "-Djtak.test=1"), "offline");
        assertTrue(off.contains("reached at "), off);
    }

    @Test
    void aComputerWithoutANetworkIsReachedAsItself() throws Exception {
        String printed = program(new ChildJava(dir.resolve("tools")).offline(), Map.of(), "offline");
        assertTrue(printed.contains("reached at localhost"), printed);
    }

    @Test
    void theAddressCanComeFromTheEnvironment() throws Exception {
        ChildJava child = new ChildJava(dir.resolve("tools"));
        assertEquals("address tak.example.org", program(child, Map.of("JTAK_ADDRESS", " tak.example.org "), "address").strip());
        assertEquals("address", program(child, Map.of("JTAK_ADDRESS", " "), "address").strip());
    }

    @Test
    void onlyAnAdministratorsServerControlsTheComputer() {
        assertTrue(Server.controlsComputer(true, null, null) && Server.controlsComputer(true, "true", "true"));
        assertTrue(!Server.controlsComputer(false, null, null) && !Server.controlsComputer(true, "false", null) && !Server.controlsComputer(true, null, "false"));
    }

    @Test
    void theShownAddressIsOneThatOthersCanReach() {
        assertEquals("192.0.2.7", Server.reachable(java.util.List.of("host", "2001:db8::1", "127.0.0.1", "192.0.2.7", "192.0.2.8")));
        assertEquals("localhost", Server.reachable(java.util.List.of("host", "127.0.0.1", "2001:db8::1")));
    }
}
