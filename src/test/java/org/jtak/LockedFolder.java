package org.jtak;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jtak.util.Interruptible;
import org.jtak.util.Proc;

/** A folder this account may not open, or may only read, until it is closed. */
public final class LockedFolder implements AutoCloseable {
    private static final int TOOL_SECONDS = 20;
    private static final String ACCOUNT = System.getProperty("user.name");
    private static final boolean HAS_ACCESS_LISTS = System.getProperty("os.name").startsWith("Windows");

    private final Path folder;
    private Set<PosixFilePermission> before;

    private LockedFolder(Path folder) {
        this.folder = folder;
    }

    /** A folder whose files can be neither listed, read nor changed. */
    public static LockedFolder closed(Path folder) throws IOException {
        LockedFolder locked = new LockedFolder(folder);
        if (HAS_ACCESS_LISTS) {
            locked.accessList("/deny", ACCOUNT + ":(OI)(CI)(RD,X,WD,AD,DC)");
        } else {
            locked.permissions("---------");
        }
        return locked;
    }

    /** A folder in which no file can be made, replaced or deleted, while the files in it can still be written to. */
    public static LockedFolder readOnly(Path folder) throws IOException {
        LockedFolder locked = new LockedFolder(folder);
        if (HAS_ACCESS_LISTS) {
            locked.accessList("/deny", ACCOUNT + ":(WD,AD,DC)");
            locked.accessList("/deny", ACCOUNT + ":(OI)(CI)(IO)(DE)");
        } else {
            locked.permissions("r-xr-xr-x");
        }
        return locked;
    }

    private void permissions(String allowed) throws IOException {
        assumeFalse(Proc.isAdministrator(), "root can open and change every folder");
        before = Files.getPosixFilePermissions(folder);
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(allowed));
    }

    private void accessList(String... change) throws IOException {
        List<String> command = new ArrayList<>(List.of(Proc.windowsTool("icacls"), folder.toString()));
        command.addAll(List.of(change));
        Proc.Result result = Interruptible.call(() -> Proc.run(TOOL_SECONDS, command));
        assertTrue(result.ok(), result.output());
    }

    @Override
    public void close() throws IOException {
        if (HAS_ACCESS_LISTS) {
            accessList("/remove:d", ACCOUNT);
        } else {
            Files.setPosixFilePermissions(folder, before);
        }
    }
}
