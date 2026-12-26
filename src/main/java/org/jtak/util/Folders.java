package org.jtak.util;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Lists everything below a folder, going on when a part of it cannot be opened. */
public final class Folders {
    private static final Logger LOG = Logger.getLogger(Folders.class.getName());

    private Folders() {
    }

    /** What was found below a folder and which parts of it could not be opened. */
    public record Found(List<Path> files, List<Path> folders, List<Path> closed) {
    }

    /** Looks through a folder and what its links lead to, which may hold parts of other accounts, such as the lost+found folder of a disk. */
    public static Found below(Path root) throws IOException {
        Found found = new Found(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        Files.walkFileTree(root, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, new Visitor(root, found));
        return found;
    }

    /** Writes down what a walk through a folder comes across. */
    static final class Visitor extends SimpleFileVisitor<Path> {
        private final Path root;
        private final Found found;

        Visitor(Path root, Found found) {
            this.root = root;
            this.found = found;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path folder, BasicFileAttributes attributes) {
            if (!folder.equals(root)) {
                found.folders().add(folder);
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            found.files().add(file);
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path path, IOException reason) throws IOException {
            if (path.equals(root)) {
                throw reason;
            }
            if (!(reason instanceof NoSuchFileException || reason instanceof FileSystemLoopException)) {
                LOG.log(Level.FINE, "could not open " + path, reason);
                found.closed().add(path);
            }
            return FileVisitResult.CONTINUE;
        }
    }
}
