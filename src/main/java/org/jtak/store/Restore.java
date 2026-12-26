package org.jtak.store;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.jtak.AdminRequests;
import org.jtak.util.PrivateFiles;

/** Puts a backup back when the server starts, so that every file belongs to the account that runs the server. */
public final class Restore {
    private static final Logger LOG = Logger.getLogger(Restore.class.getName());
    private static final String OWN_PREFIX = "restore-";
    private static final String REPLACED_PREFIX = "replaced-";
    static final String WAITING = "restore.zip";
    static final String FAILED = OWN_PREFIX + "failed.zip";
    private static final String UNPACKING = OWN_PREFIX + "unpacking";
    // The whole backup, while the old content of the data folder is moved away.
    static final String READY = OWN_PREFIX + "ready";
    // What is left of the backup, while it is moved into the emptied data folder.
    static final String MOVING = OWN_PREFIX + "moving";
    // What the data folder held before, until the restore is complete and this gets its lasting name.
    static final String REPLACED = OWN_PREFIX + "replaced";
    private static final List<String> NEEDED = List.of("config.json", "db/users.jsonl");
    private static final String DATA_PACKAGES = "files/blobs";
    // The data packages that are kept, until all of them have arrived beside the backup.
    static final String ARRIVING_PACKAGES = DATA_PACKAGES + ".arriving";
    // The logs of a Windows installation, which are open while this runs.
    private static final List<String> LOG_FILES = List.of("jtak.log", "jtak-agent.log");
    private static final String PROGRAM = "program";

    private Restore() {
    }

    /** Whether a path inside the data folder stays out of backups and restores, because the running server, a restore or the log uses it. */
    public static boolean isLeftOut(String path) {
        String top = path.split("/", 2)[0];
        boolean usedByServer = top.equals(DataFolderLock.FILE_NAME) || top.equals(AdminRequests.FOLDER) || LOG_FILES.stream().anyMatch(top::startsWith);
        return usedByServer || top.equals(WAITING) || top.startsWith(OWN_PREFIX) || top.startsWith(REPLACED_PREFIX);
    }

    /** The entry a file gets in a backup, which says whether it is a program, such as one of a server plugin. */
    public static ZipEntry entry(Path file, String name) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        if (isProgram(file)) {
            entry.setComment(PROGRAM);
        }
        return entry;
    }

    private static boolean isProgram(Path file) throws IOException {
        try {
            return Files.getPosixFilePermissions(file).contains(PosixFilePermission.OWNER_EXECUTE);
        } catch (UnsupportedOperationException e) {
            LOG.log(Level.FINEST, "this file system does not mark programs", e);
            return false;
        }
    }

    /** Checks a backup and leaves a copy in the data folder for the next start of the server. */
    public static void prepare(Path backup, Path data) throws IOException {
        if (!Files.isRegularFile(backup) || !Files.isReadable(backup)) {
            throw new IllegalArgumentException("there is no file " + backup + " that this account may read");
        }
        try (ZipFile zip = new ZipFile(backup.toFile())) {
            for (String name : NEEDED) {
                if (zip.getEntry(name) == null) {
                    throw new IllegalArgumentException(backup + " is not a backup of JTAK Server, because it has no " + name);
                }
            }
            for (ZipEntry entry : Collections.list(zip.entries())) {
                inside(data, entry);
                try (CheckedInputStream content = open(zip, entry)) {
                    content.transferTo(OutputStream.nullOutputStream());
                    checkSum(content, entry);
                }
            }
        } catch (ZipException e) {
            throw new IllegalArgumentException(backup + " is damaged or not a backup: " + e.getMessage(), e);
        }
        Path waiting = data.resolve(WAITING);
        try (InputStream content = Files.newInputStream(backup)) {
            PrivateFiles.write(waiting, content);
        }
        PrivateFiles.shareWithOwner(data, waiting, "rw-------");
    }

    /** Replaces the content of the data folder with a waiting backup, or finishes a restore that was interrupted. */
    public static void finish(Path data) throws IOException {
        replaceContent(data);
        Path waiting = data.resolve(WAITING);
        if (Files.exists(waiting) && unpack(waiting, data)) {
            Files.delete(waiting);
            replaceContent(data);
        }
    }

    /** Keeps other commands out of a data folder that holds only a part of a backup, until the server has finished the restore. */
    public static void refuseUnfinished(Path data) throws IOException {
        if (Files.exists(data.resolve(READY)) || Files.exists(data.resolve(MOVING)) || Files.exists(data.resolve(REPLACED))) {
            throw new IOException("the restore of a backup was interrupted. Start JTAK Server to finish it, then try again.");
        }
    }

    // Unpacks beside the old content and gives the result its final name last, so a half unpacked backup is never used.
    private static boolean unpack(Path waiting, Path data) throws IOException {
        Path folder = data.resolve(UNPACKING);
        deleteAll(folder);
        try (ZipFile zip = new ZipFile(waiting.toFile())) {
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (!entry.isDirectory() && !isLeftOut(entry.getName())) {
                    unpack(zip, entry, inside(folder, entry));
                }
            }
            Files.move(folder, data.resolve(READY));
            return true;
        } catch (IOException e) {
            LOG.log(Level.SEVERE, "the backup was not restored, and the server starts with the data it had. The backup is now " + data.resolve(FAILED), e);
            deleteAll(folder);
            Files.move(waiting, data.resolve(FAILED), StandardCopyOption.REPLACE_EXISTING);
            return false;
        }
    }

    private static void unpack(ZipFile zip, ZipEntry entry, Path file) throws IOException {
        try (CheckedInputStream content = open(zip, entry)) {
            PrivateFiles.write(file, content);
            checkSum(content, entry);
        }
        if (PROGRAM.equals(entry.getComment()) && !file.toFile().setExecutable(true)) {
            LOG.warning("could not mark " + file + " as a program");
        }
    }

    private static CheckedInputStream open(ZipFile zip, ZipEntry entry) throws IOException {
        return new CheckedInputStream(zip.getInputStream(entry), new CRC32());
    }

    private static void checkSum(CheckedInputStream content, ZipEntry entry) throws ZipException {
        if (content.getChecksum().getValue() != entry.getCrc()) {
            throw new ZipException(entry.getName() + " does not match its checksum");
        }
    }

    private static Path inside(Path folder, ZipEntry entry) throws ZipException {
        Path file = folder.resolve(entry.getName()).normalize();
        if (!file.startsWith(folder)) {
            throw new ZipException(entry.getName() + " leads out of the data folder");
        }
        return file;
    }

    // Each step can be repeated, because the server may be stopped at any point and goes on at its next start.
    private static void replaceContent(Path data) throws IOException {
        Path ready = data.resolve(READY);
        Path moving = data.resolve(MOVING);
        Path replaced = data.resolve(REPLACED);
        if (Files.exists(ready)) {
            Files.createDirectories(replaced);
            keepDataPackages(data, ready);
            moveAway(data, ready, replaced);
            Files.move(ready, moving);
        }
        if (Files.exists(moving)) {
            for (Path restored : content(moving)) {
                move(restored, data.resolve(restored.getFileName()));
            }
            Files.delete(moving);
        }
        if (Files.exists(replaced)) {
            Path kept = unusedName(data, REPLACED_PREFIX + LocalDate.now(ZoneOffset.UTC));
            move(replaced, kept);
            LOG.warning("a backup was restored. What the data folder held before is now in " + kept + ", which can be deleted once it is not needed");
        }
    }

    private static Path unusedName(Path data, String start) {
        int number = 1;
        while (Files.exists(data.resolve(start + "-" + number))) {
            number++;
        }
        return data.resolve(start + "-" + number);
    }

    // A backup made without data packages goes with those that are still here.
    private static void keepDataPackages(Path data, Path ready) throws IOException {
        Path packages = data.resolve(DATA_PACKAGES);
        Path restored = ready.resolve(DATA_PACKAGES);
        Path arriving = ready.resolve(ARRIVING_PACKAGES);
        if (Files.exists(restored) || !Files.exists(packages) && !Files.exists(arriving)) {
            return;
        }
        if (Files.exists(packages)) {
            Files.createDirectories(arriving.getParent());
            move(packages, arriving);
        }
        Files.move(arriving, restored);
    }

    private static void moveAway(Path data, Path ready, Path replaced) throws IOException {
        for (Path old : content(data)) {
            Path name = old.getFileName();
            if (isLeftOut(name.toString())) {
                continue;
            }
            try {
                move(old, replaced.resolve(name));
            } catch (AccessDeniedException e) {
                if (Files.exists(ready.resolve(name))) {
                    throw e;
                }
                LOG.log(Level.FINE, old + " belongs to another account and stays where it is", e);
            }
        }
    }

    // Moves a folder piece by piece when it cannot be renamed, because it is on a disk of its own or Windows sees an open file in it.
    static void move(Path from, Path to) throws IOException {
        if (!Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        if (!Files.exists(to) && isRenamed(from, to)) {
            return;
        }
        List<Path> parts = content(from);
        Files.createDirectories(to);
        for (Path part : parts) {
            move(part, to.resolve(part.getFileName()));
        }
        try {
            Files.delete(from);
        } catch (FileSystemException e) {
            LOG.log(Level.FINE, from + " is on a disk of its own and stays as an empty folder", e);
        }
    }

    // The system may answer that access is denied for a folder on a disk of its own, because the folder below that disk belongs to root.
    private static boolean isRenamed(Path from, Path to) throws IOException {
        try {
            Files.move(from, to);
            return true;
        } catch (FileSystemException e) {
            LOG.log(Level.FINE, from + " cannot be renamed and is moved piece by piece", e);
            return false;
        }
    }

    private static List<Path> content(Path folder) throws IOException {
        try (Stream<Path> content = Files.list(folder)) {
            return content.toList();
        }
    }

    private static void deleteAll(Path folder) throws IOException {
        if (!Files.exists(folder)) {
            return;
        }
        try (Stream<Path> all = Files.walk(folder)) {
            for (Path path : all.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
