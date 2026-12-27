package org.jtak.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Tells whether a container or service has less memory than the computer, which Linux keeps in files of a newer and an older form. */
public final class ContainerMemory {
    private static final String NEWER_GROUP = "0::/";
    private static final String NEWER_LIMIT = "memory.max";
    private static final String OLDER_LIMIT = "memory/memory.limit_in_bytes";
    // The older form writes a number near the largest one when there is no limit.
    private static final long NO_LIMIT = Long.MAX_VALUE / 2;

    private ContainerMemory() {
    }

    public static boolean isLimited() {
        return isLimited(Path.of("/"));
    }

    /** Reads the files below this folder, and counts a limit for anything around the server too. */
    public static boolean isLimited(Path root) {
        Path groups = root.resolve("sys/fs/cgroup");
        if (hasLimit(groups.resolve(OLDER_LIMIT)) || hasLimit(groups.resolve(NEWER_LIMIT))) {
            return true;
        }
        for (String line : read(root.resolve("proc/self/cgroup")).split("\n")) {
            if (!line.startsWith(NEWER_GROUP)) {
                continue;
            }
            Path own = groups.resolve(line.substring(NEWER_GROUP.length())).normalize();
            for (Path group = own; group.startsWith(groups); group = group.getParent()) {
                if (hasLimit(group.resolve(NEWER_LIMIT))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasLimit(Path file) {
        try {
            return Long.parseLong(read(file)) < NO_LIMIT;
        } catch (NumberFormatException e) {
            // The file is missing or says "max".
            return false;
        }
    }

    private static String read(Path file) {
        try {
            return Files.exists(file) ? Files.readString(file).strip() : "";
        } catch (IOException e) {
            // Without the right to read it, the server goes on as if there were no limit.
            return "";
        }
    }
}
