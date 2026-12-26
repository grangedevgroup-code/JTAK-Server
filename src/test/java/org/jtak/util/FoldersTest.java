package org.jtak.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Listing a folder that holds parts of other accounts. */
class FoldersTest {
    @TempDir
    private Path root;

    private static void allow(Path folder, boolean open) {
        // An administrator, and Windows, open such a folder anyway.
        assertTrue(folder.toFile().setReadable(open) || Files.isReadable(folder));
    }

    @Test
    void aPartThatCannotBeOpenedIsNamedAndTheRestIsFound() throws Exception {
        Path deep = Files.createDirectories(root.resolve("a/b"));
        Path file = Files.writeString(deep.resolve("one.txt"), "1");
        assertEquals(new Folders.Found(List.of(file), List.of(root.resolve("a"), deep), List.of()), Folders.below(root));
        Path closed = Files.createDirectory(root.resolve("lost+found"));
        allow(closed, false);
        try {
            Folders.Found found = Folders.below(root);
            assertEquals(List.of(file), found.files());
            assertEquals(Files.isReadable(closed) ? List.of() : List.of(closed), found.closed());
        } finally {
            allow(closed, true);
        }
    }

    @Test
    void aFolderThatIsMissingItselfIsAnError() {
        assertThrows(NoSuchFileException.class, () -> Folders.below(root.resolve("none")));
        assertThrows(IOException.class, () -> Folders.below(root.resolve("none/deeper")));
    }

    @Test
    void aFileThatGoesAwayDuringTheWalkIsNotAProblem() throws Exception {
        Path root = Path.of("root");
        Folders.Found found = new Folders.Found(new java.util.ArrayList<>(), new java.util.ArrayList<>(), new java.util.ArrayList<>());
        Folders.Visitor visitor = new Folders.Visitor(root, found);
        visitor.visitFileFailed(root.resolve("gone"), new NoSuchFileException("gone"));
        visitor.visitFileFailed(root.resolve("closed"), new java.nio.file.AccessDeniedException("closed"));
        assertEquals(List.of(root.resolve("closed")), found.closed());
    }
}
