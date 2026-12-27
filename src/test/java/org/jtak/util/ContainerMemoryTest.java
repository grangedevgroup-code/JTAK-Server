package org.jtak.util;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContainerMemoryTest {
    @TempDir
    Path root;

    private void put(String path, String text) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    @Test
    void aComputerWithoutControlGroupsHasNoLimit() {
        assertFalse(ContainerMemory.isLimited(root));
    }

    @Test
    void theLimitOfAContainerIsFoundInBothForms() throws Exception {
        put("sys/fs/cgroup/memory/memory.limit_in_bytes", "9223372036854771712\n");
        assertFalse(ContainerMemory.isLimited(root), "no limit in the older form counts as one");
        put("sys/fs/cgroup/memory/memory.limit_in_bytes", "1073741824\n");
        assertTrue(ContainerMemory.isLimited(root));
        put("sys/fs/cgroup/memory/memory.limit_in_bytes", "9223372036854771712\n");
        put("sys/fs/cgroup/memory.max", "1073741824\n");
        assertTrue(ContainerMemory.isLimited(root));
    }

    @Test
    void aLimitAroundTheServiceCounts() throws Exception {
        put("proc/self/cgroup", "4:cpu:/other\n0::/system.slice/jtak.service\n");
        put("sys/fs/cgroup/system.slice/jtak.service/memory.max", "max\n");
        put("sys/fs/cgroup/system.slice/memory.max", "max\n");
        assertFalse(ContainerMemory.isLimited(root));
        put("sys/fs/cgroup/system.slice/memory.max", "2147483648\n");
        assertTrue(ContainerMemory.isLimited(root));
    }

    @Test
    void aGroupOutsideOfTheContainerIsLeftOut() throws Exception {
        put("proc/self/cgroup", "0::/../../other\n");
        put("sys/memory.max", "1000\n");
        assertFalse(ContainerMemory.isLimited(root));
    }

    @Test
    void aFileThatCannotBeReadIsNoLimit() throws Exception {
        Files.createDirectories(root.resolve("sys/fs/cgroup/memory.max"));
        assertFalse(ContainerMemory.isLimited(root));
    }
}
