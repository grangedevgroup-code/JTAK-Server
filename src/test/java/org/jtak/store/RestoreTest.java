package org.jtak.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jtak.AdminRequests;
import org.jtak.LockedFolder;
import org.jtak.util.KeptLog;
import org.jtak.util.Proc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Putting a backup back at the start of the server, also when that was interrupted or cannot work. */
class RestoreTest {
    private static final Map<String, String> SAVED = Map.of("config.json", "saved settings", "db/users.jsonl", "saved accounts", "certs/ca.p12", "saved key", "files/index.jsonl", "saved list");

    @TempDir
    Path folder;

    private Path data() throws IOException {
        return Files.createDirectories(folder.resolve("data"));
    }

    private Path backup(Map<String, String> content) throws IOException {
        Path file = folder.resolve("backup.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, String> each : content.entrySet()) {
                zip.putNextEntry(new ZipEntry(each.getKey()));
                zip.write(each.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        return file;
    }

    private static void write(Path root, String name, String text) throws IOException {
        Files.createDirectories(root.resolve(name).getParent());
        Files.writeString(root.resolve(name), text);
    }

    // Every file below a folder with its text, without what a restore replaced.
    private static Map<String, String> content(Path root) throws IOException {
        Map<String, String> found = new TreeMap<>();
        try (Stream<Path> all = Files.walk(root)) {
            for (Path file : all.filter(Files::isRegularFile).toList()) {
                String name = root.relativize(file).toString().replace('\\', '/');
                if (!name.startsWith("replaced-")) {
                    found.put(name, Files.readString(file));
                }
            }
        }
        return found;
    }

    private static List<Path> replaced(Path data) throws IOException {
        try (Stream<Path> all = Files.list(data)) {
            return all.filter(each -> each.getFileName().toString().startsWith("replaced-")).toList();
        }
    }

    private void fillWithOtherData(Path data) throws IOException {
        write(data, "config.json", "newer settings");
        write(data, "db/users.jsonl", "newer accounts");
        write(data, "db/tokens.jsonl", "newer tokens");
        write(data, "plugins.json", "newer plugins");
    }

    @Test
    void theBackupReplacesEverythingAndTheOldDataIsKept() throws Exception {
        Path data = data();
        fillWithOtherData(data);
        Restore.prepare(backup(SAVED), data);
        assertEquals("newer settings", Files.readString(data.resolve("config.json")), "the backup took effect while a server may be running");
        Restore.finish(data);
        assertEquals(new TreeMap<>(SAVED), content(data));
        assertEquals(1, replaced(data).size());
        assertEquals(Map.of("config.json", "newer settings", "db/users.jsonl", "newer accounts", "db/tokens.jsonl", "newer tokens", "plugins.json", "newer plugins"),
                content(replaced(data).getFirst()));
        Restore.finish(data);
        assertEquals(new TreeMap<>(SAVED), content(data), "a start without a waiting backup changed the data");
        assertEquals(1, replaced(data).size());
    }

    @Test
    void whatTheServerIsUsingStaysInPlace() throws Exception {
        Path data = data();
        write(data, "jtak.log", "the open log");
        write(data, "jtak-agent.log", "the open log of the control service");
        write(data, AdminRequests.FOLDER + "/requests/one.json", "a command that waits for the server");
        DataFolderLock lock = DataFolderLock.acquire(data);
        try (lock) {
            Restore.prepare(backup(SAVED), data);
            Restore.finish(data);
            assertFalse(DataFolderLock.isFree(data), "the restore let go of the data folder");
        }
        assertEquals("the open log", Files.readString(data.resolve("jtak.log")));
        assertEquals("the open log of the control service", Files.readString(data.resolve("jtak-agent.log")));
        assertEquals("a command that waits for the server", content(data).get(AdminRequests.FOLDER + "/requests/one.json"));
        assertTrue(Files.exists(data.resolve(DataFolderLock.FILE_NAME)));
    }

    /** Windows does not rename a folder while a file in it is open. */
    @Test
    void aFileThatAnotherProgramHasOpenHoldsNothingUp() throws Exception {
        Path data = data();
        fillWithOtherData(data);
        Path open = data.resolve("plugins/watcher/output.log");
        write(data, "plugins/watcher/output.log", "first line, ");
        Restore.prepare(backup(SAVED), data);
        try (OutputStream program = Files.newOutputStream(open, StandardOpenOption.APPEND)) {
            Restore.finish(data);
            program.write("second line".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(new TreeMap<>(SAVED), content(data));
        assertEquals(1, replaced(data).size());
        assertEquals("first line, second line", content(replaced(data).getFirst()).get("plugins/watcher/output.log"));
        assertFalse(Files.exists(data.resolve(Restore.REPLACED)), "the next start would take the restore for an interrupted one");
    }

    @Test
    void dataPackagesStayWhenTheBackupHasNone() throws Exception {
        Path data = data();
        write(data, "files/blobs/ab/abc", "a data package");
        write(data, "files/index.jsonl", "newer list");
        Restore.prepare(backup(SAVED), data);
        Restore.finish(data);
        assertEquals("a data package", content(data).get("files/blobs/ab/abc"));
        assertEquals("saved list", content(data).get("files/index.jsonl"));
        Map<String, String> withPackages = new TreeMap<>(SAVED);
        withPackages.put("files/blobs/cd/cde", "a saved data package");
        Restore.prepare(backup(withPackages), data);
        Restore.finish(data);
        assertEquals(withPackages, content(data));
        String today = "replaced-" + java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        assertEquals(java.util.Set.of(today + "-1", today + "-2"), new java.util.HashSet<>(replaced(data).stream().map(each -> each.getFileName().toString()).toList()));
    }

    @Test
    void dataPackagesThatWereOnTheirWayAreNotLost() throws Exception {
        Path data = data();
        write(data, "files/blobs/ab/second", "still here");
        for (Map.Entry<String, String> each : SAVED.entrySet()) {
            write(data.resolve(Restore.READY), each.getKey(), each.getValue());
        }
        write(data.resolve(Restore.READY), Restore.ARRIVING_PACKAGES + "/ab/first", "already moved");
        Restore.finish(data);
        assertEquals("already moved", content(data).get("files/blobs/ab/first"));
        assertEquals("still here", content(data).get("files/blobs/ab/second"));
        write(data.resolve(Restore.READY), "config.json", "newest settings");
        write(data.resolve(Restore.READY), Restore.ARRIVING_PACKAGES + "/ab/first", "already moved");
        write(data.resolve(Restore.REPLACED), "files/index.jsonl", "saved list");
        Files.delete(data.resolve("files/blobs/ab/first"));
        Files.delete(data.resolve("files/blobs/ab/second"));
        Files.delete(data.resolve("files/blobs/ab"));
        Files.delete(data.resolve("files/blobs"));
        Restore.finish(data);
        assertEquals("already moved", content(data).get("files/blobs/ab/first"));
    }

    @Test
    void anInterruptedRestoreIsFinishedAtTheNextStart() throws Exception {
        Path data = data();
        fillWithOtherData(data);
        for (Map.Entry<String, String> each : SAVED.entrySet()) {
            write(data.resolve(Restore.READY), each.getKey(), each.getValue());
        }
        Files.createDirectory(data.resolve(Restore.REPLACED));
        Files.move(data.resolve("db"), data.resolve(Restore.REPLACED).resolve("db"));
        assertThrows(IOException.class, () -> Restore.refuseUnfinished(data));
        Restore.finish(data);
        assertEquals(new TreeMap<>(SAVED), content(data));
        assertEquals(Map.of("config.json", "newer settings", "db/users.jsonl", "newer accounts", "db/tokens.jsonl", "newer tokens", "plugins.json", "newer plugins"),
                content(replaced(data).getFirst()), "the old data is not in one folder");
        Restore.refuseUnfinished(data);

        Files.createDirectory(data.resolve(Restore.MOVING));
        for (String half : List.of("certs", "db")) {
            Files.move(data.resolve(half), data.resolve(Restore.MOVING).resolve(half));
        }
        assertThrows(IOException.class, () -> Restore.refuseUnfinished(data));
        Restore.finish(data);
        assertEquals(new TreeMap<>(SAVED), content(data));
        assertEquals(1, replaced(data).size(), "the second part of a restore moved the restored data away");
    }

    @Test
    void whatIsNotABackupIsRefusedBeforeAnythingChanges() throws Exception {
        Path data = data();
        fillWithOtherData(data);
        Map<String, String> before = content(data);
        assertThrows(IllegalArgumentException.class, () -> Restore.prepare(folder.resolve("missing.zip"), data));
        assertThrows(IllegalArgumentException.class, () -> Restore.prepare(folder, data));
        Path text = Files.writeString(folder.resolve("text.zip"), "not a zip file");
        assertThrows(IllegalArgumentException.class, () -> Restore.prepare(text, data));
        IllegalArgumentException other = assertThrows(IllegalArgumentException.class, () -> Restore.prepare(backup(Map.of("config.json", "{}")), data));
        assertTrue(other.getMessage().contains("db/users.jsonl"), other.getMessage());
        Map<String, String> outside = new TreeMap<>(SAVED);
        outside.put("../outside.txt", "written outside");
        assertThrows(IllegalArgumentException.class, () -> Restore.prepare(backup(outside), data));
        assertEquals(before, content(data));
    }

    // Changes one byte of an entry that is stored as it is, so that only its checksum can tell.
    private Path damaged() throws IOException {
        Path file = folder.resolve("damaged.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, String> each : SAVED.entrySet()) {
                byte[] text = each.getValue().getBytes(StandardCharsets.UTF_8);
                ZipEntry entry = new ZipEntry(each.getKey());
                java.util.zip.CRC32 sum = new java.util.zip.CRC32();
                sum.update(text);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(text.length);
                entry.setCrc(sum.getValue());
                zip.putNextEntry(entry);
                zip.write(text);
            }
        }
        String bytes = Files.readString(file, StandardCharsets.ISO_8859_1);
        return Files.writeString(file, bytes.replace("saved accounts", "saved accountz"), StandardCharsets.ISO_8859_1);
    }

    @Test
    void aDamagedBackupNeverReplacesTheData() throws Exception {
        Path data = data();
        fillWithOtherData(data);
        Map<String, String> before = content(data);
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> Restore.prepare(damaged(), data));
        assertTrue(refused.getMessage().contains("checksum"), refused.getMessage());
        assertEquals(before, content(data));

        Files.copy(damaged(), data.resolve(Restore.WAITING));
        try (KeptLog log = new KeptLog(Restore.class)) {
            Restore.finish(data);
            assertTrue(log.has("the backup was not restored"), log.lines.toString());
        }
        assertTrue(Files.exists(data.resolve(Restore.FAILED)));
        Files.delete(data.resolve(Restore.FAILED));
        assertEquals(before, content(data));
        assertEquals(List.of(), replaced(data));
    }

    @Test
    void programsStayProgramsAndEverythingElseIsPrivate() throws Exception {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "Windows has no such permissions");
        Path program = Files.writeString(folder.resolve("plugin.sh"), "a program");
        Files.setPosixFilePermissions(program, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path file = folder.resolve("backup.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (String name : SAVED.keySet()) {
                zip.putNextEntry(Restore.entry(Files.writeString(folder.resolve("plain"), name), name));
                zip.write(name.getBytes(StandardCharsets.UTF_8));
            }
            zip.putNextEntry(Restore.entry(program, "plugins/plugin.sh"));
            zip.write(Files.readAllBytes(program));
        }
        Path data = data();
        Restore.prepare(file, data);
        Restore.finish(data);
        assertTrue(Files.isExecutable(data.resolve("plugins/plugin.sh")));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(data.resolve("certs/ca.p12"))));
    }

    @Test
    void aFolderOfAnotherAccountStaysUnlessTheBackupHoldsIt() throws Exception {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "Windows moves a folder that may not be opened");
        assumeFalse(Proc.isAdministrator(), "root can move every folder");
        Path data = data();
        write(data, "lost+found/part", "kept by the system");
        LockedFolder keptBySystem = LockedFolder.closed(data.resolve("lost+found"));
        try (keptBySystem) {
            Restore.prepare(backup(SAVED), data);
            Restore.finish(data);
            assertTrue(Files.exists(data.resolve("lost+found")), "the folder of the system was moved");
        }
        assertEquals("saved settings", Files.readString(data.resolve("config.json")));
        LockedFolder certificates = LockedFolder.closed(data.resolve("certs"));
        try (certificates) {
            Restore.prepare(backup(SAVED), data);
            assertThrows(java.nio.file.AccessDeniedException.class, () -> Restore.finish(data), "went on without the certificates");
        }
        Restore.finish(data);
        assertEquals("saved key", Files.readString(data.resolve("certs/ca.p12")));
    }

    @Test
    void aFolderOnAnotherDiskIsMovedPieceByPiece() throws Exception {
        Path memory = Path.of("/dev/shm");
        assumeTrue(Files.isWritable(memory) && !Files.getFileStore(memory).equals(Files.getFileStore(folder)), "this computer has no second disk to test with");
        Path other = Files.createTempDirectory(memory, "jtak-restore");
        try {
            write(folder, "from/a/b.txt", "deep");
            write(folder, "from/c.txt", "flat");
            Restore.move(folder.resolve("from"), other.resolve("to"));
            assertEquals(Map.of("a/b.txt", "deep", "c.txt", "flat"), content(other.resolve("to")));
            assertFalse(Files.exists(folder.resolve("from")));
        } finally {
            Restore.move(other, folder.resolve("back"));
        }
        assertFalse(Files.exists(other));
    }
}
