package org.jtak.api;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Icon files stay inside the icon folder. */
class IconPathTest {
    @Test
    void anIconOutsideTheFolderIsRefusedTwice(@TempDir Path folder) {
        IconRoutes.IconPath inside = new IconRoutes.IconPath("set", "group", "a.png");
        assertEquals(folder.resolve("set").resolve("group").resolve("a.png"), IconRoutes.fileOf(folder, inside));
        IconRoutes.IconPath outside = new IconRoutes.IconPath("..", "..", "a.png");
        assertFalse(outside.isSafe());
        assertThrows(IllegalArgumentException.class, () -> IconRoutes.fileOf(folder, outside));
    }
}
