package org.jtak.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

// Writes files that hold secrets so only the account running the server and administrators can read them.
public final class PrivateFiles {
    private static final Logger LOG = Logger.getLogger(PrivateFiles.class.getName());
    private static final String OWNER_ONLY = "rw-------";
    // Windows accounts that keep access besides the owner, since the service runs as SYSTEM and admins run the CLI.
    private static final List<String> WINDOWS_KEEPERS = List.of("NT AUTHORITY\\SYSTEM", "BUILTIN\\Administrators");

    private PrivateFiles() {
    }

    // Replaces the file with this text in UTF-8.
    public static void write(Path file, String text) throws IOException {
        write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    // Replaces the file with these bytes through a temporary file that is restricted before any byte is written.
    public static void write(Path file, byte[] data) throws IOException {
        replace(new Content(file, data, true));
    }

    /** Replaces the file with everything a stream holds, without keeping it in memory. */
    public static void write(Path file, InputStream content) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = createRestricted(dir, file.getFileName().toString());
        try {
            try (FileChannel ch = openUnfinished(tmp)) {
                content.transferTo(Channels.newOutputStream(ch));
                ch.force(true);
            }
            moveOver(tmp, file);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // The new content of a file, and whether only its owner and administrators may read it.
    public record Content(Path file, byte[] data, boolean isPrivate) {
    }

    // Replaces files that belong together, such as a key and its certificate, or leaves all of them as they were.
    public static void replace(Content... files) throws IOException {
        Map<Path, Path> ready = new LinkedHashMap<>();
        List<Content> old = new ArrayList<>();
        for (int i = 0; i < files.length - 1; i++) {
            old.add(new Content(files[i].file(), Files.exists(files[i].file()) ? Files.readAllBytes(files[i].file()) : null, files[i].isPrivate()));
        }
        int replaced = 0;
        try {
            for (Content c : files) {
                Path dir = c.file().toAbsolutePath().getParent();
                Files.createDirectories(dir);
                Path tmp = c.isPrivate() ? createRestricted(dir, c.file().getFileName().toString()) : createReadable(c.file());
                ready.put(tmp, c.file());
                fill(tmp, c.data());
            }
            for (Map.Entry<Path, Path> e : ready.entrySet()) {
                moveOver(e.getKey(), e.getValue());
                replaced++;
            }
        } catch (IOException e) {
            putBack(old.subList(0, replaced), e);
            throw e;
        } finally {
            for (Path tmp : ready.keySet()) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    // Restores files that were replaced before a later one failed, and removes those that did not exist.
    private static void putBack(List<Content> files, IOException reason) {
        for (Content c : files) {
            try {
                if (c.data() == null) {
                    Files.deleteIfExists(c.file());
                } else {
                    replace(c);
                }
            } catch (IOException e) {
                reason.addSuppressed(e);
            }
        }
    }

    // Replaces the content of a system file, keeping its owner, its permissions and any link that leads to it.
    public static void update(Path file, byte[] data) throws IOException {
        Path real = file.toRealPath();
        PosixFileAttributes old = Files.readAttributes(real, PosixFileAttributes.class);
        Path tmp = createRestricted(real.getParent(), real.getFileName().toString());
        try {
            fill(tmp, data);
            PosixFileAttributeView view = Files.getFileAttributeView(tmp, PosixFileAttributeView.class);
            view.setOwner(old.owner());
            view.setGroup(old.group());
            view.setPermissions(old.permissions());
            moveOver(tmp, real);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Gives a file the owner of the folder it belongs to and these permissions, so that commands run as root leave nothing the server cannot open. */
    public static void shareWithOwner(Path folder, Path file, String permissions) {
        PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            return;
        }
        try {
            if (view.readAttributes().isSymbolicLink()) {
                LOG.warning(file + " is a link, so what it leads to keeps its owner and permissions");
                return;
            }
            UserPrincipal owner = Files.getOwner(folder);
            if (!owner.equals(view.getOwner())) {
                view.setOwner(owner);
            }
            view.setPermissions(PosixFilePermissions.fromString(permissions));
        } catch (IOException e) {
            LOG.log(Level.FINE, "could not set the owner and permissions of " + file, e);
        }
    }

    /** Deletes a file that is no longer needed, where a failure only leaves it behind. */
    public static void discard(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            LOG.log(Level.FINE, "could not delete " + file, e);
        }
    }

    // Refuses a link, which another program with rights in this folder may have put in place of the new file.
    private static FileChannel openUnfinished(Path file) throws IOException {
        return FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
    }

    private static void fill(Path file, byte[] data) throws IOException {
        try (FileChannel ch = openUnfinished(file)) {
            ByteBuffer b = ByteBuffer.wrap(data);
            while (b.hasRemaining()) {
                ch.write(b);
            }
            ch.force(true);
        }
    }

    private static void moveOver(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // Creates an empty file next to its final place with the permissions other new files get.
    private static Path createReadable(Path file) throws IOException {
        Path tmp = file.toAbsolutePath().resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, new byte[0]);
        return tmp;
    }

    private static Path createRestricted(Path dir, String name) throws IOException {
        try {
            return Files.createTempFile(dir, name + ".", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(OWNER_ONLY)));
        } catch (UnsupportedOperationException e) {
            Path tmp = Files.createTempFile(dir, name + ".", ".tmp");
            restrictAcl(tmp);
            return tmp;
        }
    }

    // Replaces the file's inherited access list with one that lets only the owner, SYSTEM and administrators in.
    private static void restrictAcl(Path p) throws IOException {
        restrictAcl(p, WINDOWS_KEEPERS);
    }

    static void restrictAcl(Path p, List<String> keepers) throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(p, AclFileAttributeView.class);
        if (view == null) {
            LOG.warning("the file system holding " + p + " cannot restrict who reads it");
            return;
        }
        UserPrincipalLookupService lookup = p.getFileSystem().getUserPrincipalLookupService();
        Set<UserPrincipal> keep = new LinkedHashSet<>();
        keep.add(view.getOwner());
        for (String name : keepers) {
            try {
                keep.add(lookup.lookupPrincipalByName(name));
            } catch (IOException e) {
                LOG.warning("kept the folder's access list on " + p + " because Windows has no account named " + name
                        + "; restrict it by hand so only SYSTEM and Administrators can read it");
                return;
            }
        }
        List<AclEntry> acl = new ArrayList<>();
        for (UserPrincipal who : keep) {
            acl.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(who)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
        }
        view.setAcl(acl);
    }
}
