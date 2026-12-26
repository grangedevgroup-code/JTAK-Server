package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Commands that root hands to the account that owns the data folder. */
class OwnerAccountTest {
    private static final OwnerAccount.Request LIST = new OwnerAccount.Request("user", List.of("user", "list"), Map.of(), List.of());
    // A folder of the real root, which looks like it belongs to another account in the sandbox.
    private static final Path OF_ANOTHER = Path.of("/usr");

    @TempDir
    Path folder;

    private static List<List<String>> shell(String line) {
        return List.of(List.of("/bin/sh", "-c", line));
    }

    @Test
    void aNewProcessCarriesOutTheRequest() throws Exception {
        Path data = folder.resolve("data's folder");
        OwnerAccount.Request add = new OwnerAccount.Request("user", List.of("user", "add", "pat"), Map.of("password", "Owner-pass-2026", "groups", "Blue"), List.of("admin"));
        List<List<String>> program = List.of(OwnerAccount.program(data));
        AdminCommands.Result added = OwnerAccount.ask(program, add);
        assertEquals("saved user pat\n", added.out().replace("\r", ""));
        assertEquals(0, added.code());
        AdminCommands.Result again = OwnerAccount.ask(program, add);
        assertEquals(1, again.code());
        assertTrue(again.err().contains("already exists"), again.err());
        AdminCommands.Result list = OwnerAccount.ask(program, LIST);
        assertTrue(list.out().contains("pat (admin) in=[Blue] out=[Blue]"), list.out());
        AdminCommands.Result packed = OwnerAccount.ask(program, new OwnerAccount.Request("package", List.of("package", "tcp"), Map.of("host", "tak.example.org", "out", "tcp.zip"), List.of()));
        assertEquals(List.of("tcp.zip"), List.copyOf(packed.files().keySet()));
        assertTrue(packed.files().get("tcp.zip").length > 0);
    }

    /** The new process starts in the root folder, where the path root typed leads nowhere. */
    @Test
    void aProgramStartedByAShortPathIsFoundAgain() throws Exception {
        String full = System.getProperty("java.class.path");
        Path here = Path.of("").toAbsolutePath();
        String relative = Stream.of(full.split(File.pathSeparator)).map(entry -> here.relativize(Path.of(entry).toAbsolutePath()).toString())
                .collect(Collectors.joining(File.pathSeparator));
        System.setProperty("java.class.path", relative);
        System.setProperty("jtak.home", "program folder");
        try {
            List<String> program = OwnerAccount.program(folder);
            assertTrue(program.contains("-Djtak.home=" + here.resolve("program folder")), program.toString());
            assertEquals(0, OwnerAccount.ask(List.of(program), LIST).code());
        } finally {
            System.setProperty("java.class.path", full);
            System.clearProperty("jtak.home");
        }
    }

    @Test
    void theNextWayIsTriedWhenAProgramIsMissing() throws Exception {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "Windows has no accounts of this kind");
        List<String> missing = List.of(folder.resolve("missing-su").toString());
        String answer = Json.write(AdminRequests.toJson(new AdminCommands.Result(0, "done", "", Map.of(), Map.of())));
        List<String> there = shell("cat > /dev/null; echo a line of the log; echo '" + answer + "'").getFirst();
        assertEquals("done", OwnerAccount.ask(List.of(missing, there), LIST).out());
        IOException none = assertThrows(IOException.class, () -> OwnerAccount.ask(List.of(missing, missing), LIST));
        assertTrue(none.getMessage().contains("missing-su"), none.getMessage());
    }

    @Test
    void aProcessThatFailsIsReported() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "Windows has no accounts of this kind");
        IOException failed = assertThrows(IOException.class, () -> OwnerAccount.ask(shell("cat > /dev/null; echo this account is locked; exit 1"), LIST));
        assertTrue(failed.getMessage().contains("this account is locked"), failed.getMessage());
        assertThrows(IOException.class, () -> OwnerAccount.ask(shell("exit 0"), LIST));
    }

    @Test
    void everySystemHasAWayToSwitch() {
        assertEquals(List.of("su", "-s", "/bin/sh", "jtak", "-c", "run it"), OwnerAccount.asOwner("linux", "jtak", "run it").getFirst());
        assertEquals(List.of("su", "-s", "/bin/sh", "jtak", "-c", "run it"), OwnerAccount.asOwner("openbsd", "jtak", "run it").getFirst());
        for (String os : List.of("freebsd", "netbsd", "dragonfly", "macos")) {
            assertEquals(List.of("su", "-m", "jtak", "-c", "run it"), OwnerAccount.asOwner(os, "jtak", "run it").getFirst());
        }
        assertEquals(List.of("chpst", "-u", "jtak", "/bin/sh", "-c", "run it"), OwnerAccount.asOwner("linux", "jtak", "run it").get(1));
        assertEquals(List.of("chroot", "--userspec=jtak", "/", "/bin/sh", "-c", "run it"), OwnerAccount.asOwner("linux", "jtak", "run it").getLast());
        assertEquals(2, OwnerAccount.asOwner("freebsd", "jtak", "run it").size(), "chroot has no such option outside Linux");
    }

    @Test
    void anOrdinaryAccountWorksItself() throws Exception {
        assumeFalse(org.jtak.util.Proc.isAdministrator(), "this account is root");
        assertEquals(Optional.empty(), OwnerAccount.of(OF_ANOTHER));
        OwnerAccount.shareFolder(folder, folder);
    }

    /** What root of the sandbox does with folders of its own and of another account. */
    static final class AsRoot {
        private AsRoot() {
        }

        public static void main(String[] args) throws Exception {
            Path own = Files.createDirectory(Path.of("/var/lib/own"));
            System.out.println("own " + OwnerAccount.of(own));
            System.out.println("missing " + OwnerAccount.of(own.resolve("missing")));
            System.out.println("without a name " + OwnerAccount.of(OF_ANOTHER));
            Files.writeString(Path.of("/etc/passwd"), "root:x:0:0::/root:/bin/sh\nother:x:65534:65534::/:/bin/sh\n");
            System.out.println("named " + OwnerAccount.of(OF_ANOTHER));
            System.out.println("answer " + Main.adminResult(OF_ANOTHER, "user", List.of("user", "list"), Map.of("name", "it's"), List.of()).out());
            OwnerAccount.shareFolder(OF_ANOTHER, OF_ANOTHER.resolve("bin"));
            OwnerAccount.shareFolder(OF_ANOTHER, OF_ANOTHER.resolve("missing"));
            try {
                OwnerAccount.shareFolder(OF_ANOTHER, OF_ANOTHER.resolve("lib"));
            } catch (IOException e) {
                System.out.println("refused " + e.getMessage());
            }
        }
    }

    @Test
    void rootSwitchesToTheOwnerOfTheDataFolder() throws Exception {
        assumeFalse(!System.getProperty("os.name").startsWith("Linux"), "only Linux has this sandbox");
        String answer = Json.write(AdminRequests.toJson(new AdminCommands.Result(0, "listed", "", Map.of(), Map.of())));
        ChildJava root = new ChildJava(folder.resolve("tools")).sandboxed()
                .tool("su", "/bin/cat > '" + folder.resolve("request.json") + "'; echo '" + answer + "'")
                .tool("chown", "case \"$*\" in *lib*) echo read-only disk; exit 1;; esac");
        String printed = root.run(AsRoot.class, Map.of());
        assertTrue(printed.contains("own Optional.empty\nmissing Optional.empty\nwithout a name Optional.empty\nnamed Optional[other]\nanswer listed\n"), printed);
        assertTrue(printed.contains("could not make other the owner of /usr/lib: read-only disk"), printed);
        assertEquals(Json.parseObject("{\"command\":\"user\",\"rest\":[\"user\",\"list\"],\"opts\":{\"name\":\"it's\"},\"flags\":[]}"),
                Json.parseObject(Files.readString(folder.resolve("request.json"))));
        List<String> calls = root.calls();
        assertTrue(calls.getFirst().startsWith("su -s /bin/sh other -c "), calls.toString());
        assertTrue(calls.getFirst().endsWith(" answer --data /usr"), calls.toString());
        assertEquals("chown -hR other /usr/bin", calls.get(1));
    }
}
