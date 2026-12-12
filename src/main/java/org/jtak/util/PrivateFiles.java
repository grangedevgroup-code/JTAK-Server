package org.jtak.util;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = createRestricted(dir, file.getFileName().toString());
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer b = ByteBuffer.wrap(data);
                while (b.hasRemaining()) {
                    ch.write(b);
                }
                ch.force(true);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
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
