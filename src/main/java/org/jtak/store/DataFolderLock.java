package org.jtak.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.time.Instant;
import java.util.logging.Level;
import java.util.logging.Logger;

// Holds an operating system lock on a data folder so only one process opens its stores at a time.
public final class DataFolderLock implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(DataFolderLock.class.getName());
    // The lock file inside the data folder, which belongs to the running process and is never copied.
    public static final String FILE_NAME = ".lock";
    private static final Duration RETRY_INTERVAL = Duration.ofMillis(100);

    private final FileChannel channel;
    private final FileLock lock;

    // Thrown when another process, or another server in this process, already holds the folder.
    public static final class InUseException extends IOException {
        private static final long serialVersionUID = 1L;

        InUseException(Path dataDir) {
            super("another JTAK Server process is using the data folder " + dataDir);
        }
    }

    private DataFolderLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    // Takes the lock, or throws InUseException when someone else has it.
    public static DataFolderLock acquire(Path dataDir) throws IOException {
        Files.createDirectories(dataDir);
        Path file = dataDir.resolve(FILE_NAME);
        boolean created = !Files.exists(file);
        FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        if (created) {
            shareWithFolderOwner(dataDir, file);
        }
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null;
        } catch (IOException e) {
            channel.close();
            throw e;
        }
        if (lock == null) {
            channel.close();
            throw new InUseException(dataDir);
        }
        return new DataFolderLock(channel, lock);
    }

    // Takes the lock, waiting up to the given time for another process to let go of it.
    public static DataFolderLock acquire(Path dataDir, Duration wait) throws IOException, InterruptedException {
        Instant deadline = Instant.now().plus(wait);
        while (true) {
            try {
                return acquire(dataDir);
            } catch (InUseException e) {
                if (!Instant.now().isBefore(deadline)) {
                    throw e;
                }
                Thread.sleep(RETRY_INTERVAL);
            }
        }
    }

    // True when no process holds the folder at this moment.
    public static boolean isFree(Path dataDir) {
        try (DataFolderLock probe = acquire(dataDir)) {
            return probe.lock.isValid();
        } catch (IOException e) {
            return false;
        }
    }

    // Gives the lock file to the folder's owner so the service account can still lock it after root created it.
    private static void shareWithFolderOwner(Path dataDir, Path file) {
        try {
            UserPrincipal owner = Files.getOwner(dataDir);
            if (!owner.equals(Files.getOwner(file))) {
                Files.setOwner(file, owner);
            }
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw----"));
        } catch (UnsupportedOperationException | IOException e) {
            LOG.log(Level.FINE, "could not hand the lock file " + file + " to the data folder owner", e);
        }
    }

    @Override
    public void close() throws IOException {
        if (lock.isValid()) {
            lock.release();
        }
        channel.close();
    }
}
