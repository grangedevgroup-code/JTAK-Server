package org.jtak.core;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jtak.LockedFolder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SystemMonitorTest {
    private static final String NO_TOOL = "jtak-test-no-such-tool";

    @TempDir
    Path root;

    private void put(String path, String text) throws IOException {
        Path p = root.resolve(path);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> from, String key) {
        return (Map<String, Object>) from.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> from, String key) {
        return (List<Map<String, Object>>) from.get(key);
    }

    @Test
    void aContainerIsNotShownTheFreeMemoryOfTheWholeComputer() throws Exception {
        put("proc/meminfo", "MemTotal: 9000000000000 kB\nMemAvailable: 8000000000000 kB\n");
        put("sys/fs/cgroup/memory.max", "1073741824\n");
        Map<String, Object> memory = map(new SystemMonitor(root, root, NO_TOOL).snapshot(), "memory");
        assertTrue((Long) memory.get("usedBytes") >= 0, "used memory: " + memory.get("usedBytes"));
        assertTrue((Long) memory.get("availableBytes") <= (Long) memory.get("totalBytes"));
    }

    @Test
    void readsWhatLinuxReports() throws Exception {
        put("etc/hostname", "tak-host\n");
        put("proc/cpuinfo", "processor : 0\nmodel name : Test CPU\nmodel name : second\n");
        put("proc/loadavg", "0.50 1.25 2.00 1/200 99\n");
        put("proc/meminfo", "MemTotal: 100 kB\nMemAvailable:   2048 kB\n");
        put("proc/self/status", "Name: java\nVmRSS:   512 kB\n");
        put("proc/self/io", "rchar: 1\nread_bytes: 1000\nwrite_bytes: 2000\n");
        put("proc/self/limits", "Limit  Soft Limit  Hard Limit  Units\nMax open files            1024                 4096                 files\n");
        put("proc/self/fd/0", "");
        put("proc/self/fd/1", "");
        put("proc/net/dev", "Inter-| Receive\n face |bytes\n    lo: 1 0 0 0 0 0 0 0 1 0\n  eth0: 5000 0 0 0 0 0 0 0 7000 0\n  bad0: x 0 0 0 0 0 0 0 1 0\n  cut0: 1 2\n");
        put("sys/class/net/eth0/operstate", "up\n");
        put("sys/class/net/eth0/speed", "1000\n");
        put("sys/class/hwmon/hwmon0/name", "coretemp\n");
        put("sys/class/hwmon/hwmon0/temp1_input", "45500\n");
        put("sys/class/hwmon/hwmon0/temp1_label", "Package\n");
        put("sys/class/hwmon/hwmon0/temp2_input", "999999999\n");
        put("sys/class/hwmon/hwmon0/temp3_input", "41000\n");
        put("sys/class/hwmon/hwmon1/name", "amdgpu\n");
        put("sys/class/hwmon/hwmon1/temp1_input", "50000\n");
        SystemMonitor monitor = new SystemMonitor(root, root, NO_TOOL);
        Map<String, Object> first = monitor.snapshot();
        assertEquals("tak-host", first.get("hostname"));
        assertEquals("Test CPU", map(first, "cpu").get("model"));
        assertEquals(List.of(0.5, 1.25, 2.0), map(first, "cpu").get("load"));
        assertEquals(2048L * 1024, map(first, "memory").get("availableBytes"));
        assertEquals(512L * 1024, map(first, "memory").get("processResidentBytes"));
        assertEquals(2L, map(first, "process").get("openFiles"));
        assertEquals(1024L, map(first, "process").get("maxOpenFiles"));
        assertEquals(-1L, map(first, "disk").get("readBytesPerSecond"));
        assertEquals(1, list(first, "network").size());
        Map<String, Object> eth0 = list(first, "network").getFirst();
        assertEquals("up", eth0.get("state"));
        assertEquals(1000L, eth0.get("speedMbps"));
        assertEquals(-1L, eth0.get("rxBytesPerSecond"));
        assertEquals(List.of("Package 45.5", "temp3 41.0"), list(first, "temperatures").stream().map(t -> t.get("label") + " " + t.get("celsius")).toList());

        put("proc/self/io", "read_bytes: 9000000000\nwrite_bytes: 1000\n");
        put("proc/net/dev", "  eth0: 9000000000 0 0 0 0 0 0 0 10 0\n");
        Map<String, Object> second = monitor.snapshot();
        assertTrue((long) map(second, "disk").get("readBytesPerSecond") > 0);
        assertEquals(0L, map(second, "disk").get("writeBytesPerSecond"), "a counter that went back gave a negative rate");
        assertTrue((long) list(second, "network").getFirst().get("rxBytesPerSecond") > 0);
        assertEquals(0L, list(second, "network").getFirst().get("txBytesPerSecond"));
    }

    @Test
    void unreadableValuesAreLeftOut() throws Exception {
        put("proc/loadavg", "a b c\n");
        put("proc/meminfo", "MemAvailable: lots\n");
        put("proc/self/status", "VmRSS: many\n");
        put("proc/self/io", "read_bytes: x\nwrite_bytes: 5\n");
        put("proc/self/limits", "Max open files  unlimited  unlimited  files\n");
        put("proc/self/fd/0", "");
        Map<String, Object> seen = new SystemMonitor(root, root, NO_TOOL).snapshot();
        assertFalse(((String) seen.get("hostname")).isBlank());
        assertTrue((long) map(seen, "memory").get("availableBytes") > 0);
        assertTrue((long) map(seen, "memory").get("processResidentBytes") < 0);
        assertEquals(-1L, map(seen, "process").get("maxOpenFiles"));
        assertEquals(-1L, map(seen, "disk").get("readBytesPerSecond"));
        assertEquals(List.of(), seen.get("gpus"));
        assertEquals(List.of(), seen.get("temperatures"));
        Map<String, Object> gone = map(new SystemMonitor(root.resolve("missing"), root, NO_TOOL).snapshot(), "disk");
        assertEquals("", gone.get("device"));
        assertEquals(0L, gone.get("totalBytes"));
    }

    @Test
    void graphicsCardsAreListedOnce() throws Exception {
        for (String[] card : new String[][] {{"card0", "0x1002"}, {"card1", "0x10de"}, {"card2", "0x8086"}, {"card3", "0x9999"}, {"card0-DP-1", "0x1002"}}) {
            put("sys/class/drm/" + card[0] + "/device/vendor", card[1] + "\n");
        }
        put("sys/class/drm/card0/device/hwmon/hwmon3/temp1_input", "61000\n");
        put("sys/class/drm/card0/device/gpu_busy_percent", "37\n");
        put("sys/class/drm/card0/device/mem_info_vram_used", "1048576\n");
        List<Map<String, Object>> found = list(new SystemMonitor(root, root, NO_TOOL).snapshot(), "gpus");
        assertEquals(List.of("AMD card0", "Intel card2", "NVIDIA card1"), found.stream().map(g -> (String) g.get("name")).sorted().toList());
        Map<String, Object> amd = found.stream().filter(g -> g.get("vendor").equals("AMD")).findFirst().orElseThrow();
        assertEquals(List.of(37.0, 1048576L, -1L, 61.0), List.of(amd.get("busyPercent"), amd.get("memoryUsedBytes"), amd.get("memoryTotalBytes"), amd.get("temperatureC")));

        SystemMonitor withTool = new SystemMonitor(root, root, tool("echo 'GeForce, 12, 100, 2048, 55, 31.5'\necho 'Old, [N/A], [N/A], 1024, 40'\necho 'cut, 1'\n"));
        List<Map<String, Object>> cards = list(withTool.snapshot(), "gpus");
        assertEquals(4, cards.size(), "the card the tool described was listed twice in " + cards);
        assertEquals(List.of("GeForce", 12.0, 100L << 20, 2048L << 20, 55.0, 31.5), List.of(cards.getFirst().get("name"), cards.getFirst().get("busyPercent"),
                cards.getFirst().get("memoryUsedBytes"), cards.getFirst().get("memoryTotalBytes"), cards.getFirst().get("temperatureC"), cards.getFirst().get("powerWatts")));
        assertEquals(List.of(-1.0, -1L, -1.0), List.of(cards.get(1).get("busyPercent"), cards.get(1).get("memoryUsedBytes"), cards.get(1).get("powerWatts")));
        assertEquals(cards, withTool.snapshot().get("gpus"));
        assertEquals(3, list(new SystemMonitor(root, root, tool("echo failed\nexit 9\n")).snapshot(), "gpus").size());
        assertEquals(3, list(new SystemMonitor(root, root, tool("exec sleep 30\n")).snapshot(), "gpus").size(), "a tool that hangs was waited for");
    }

    private String tool(String script) throws IOException {
        Path p = Files.writeString(Files.createTempFile(root, "tool", ".sh"), "#!/bin/sh\n" + script);
        File file = p.toFile();
        assumeTrue(File.separatorChar == '/' && file.setExecutable(true), "shell scripts cannot run here");
        return p.toString();
    }

    private LockedFolder closed(String path) throws Exception {
        return LockedFolder.closed(Files.createDirectories(root.resolve(path)));
    }

    @Test
    void foldersThatCannotBeOpenedAreLeftOut() throws Exception {
        put("sys/class/hwmon/hwmon0/name", "k10temp\n");
        put("sys/class/hwmon/hwmon0/temp1_input", "50000\n");
        put("sys/class/hwmon/hwmon1/name", "amdgpu\n");
        put("sys/class/drm/card0/device/vendor", "0x1002\n");
        put("sys/class/drm/card0/device/hwmon/hwmon9/temp1_input", "40000\n");
        try (LockedFolder sensor = closed("sys/class/hwmon/hwmon2"); LockedFolder card = closed("sys/class/drm/card0/device/hwmon"); LockedFolder files = closed("proc/self/fd")) {
            Map<String, Object> seen = new SystemMonitor(root, root, NO_TOOL).snapshot();
            assertEquals(-1L, map(seen, "process").get("openFiles"));
            assertEquals(List.of(), seen.get("gpus"));
            assertTrue(list(seen, "temperatures").size() <= 1);
            assertEquals(3, java.util.Set.of(sensor, card, files).size());
        }
        Map<String, Object> open = new SystemMonitor(root, root, NO_TOOL).snapshot();
        assertEquals(1, list(open, "temperatures").size());
    }

    /** Prints the host name in a child program whose host name leads to no address. */
    public static final class NameOfHost {
        private NameOfHost() {
        }

        public static void main(String[] args) {
            Path empty = Path.of(args[0]);
            System.out.println("[" + new SystemMonitor(empty, empty, NO_TOOL).snapshot().get("hostname") + "]");
        }
    }

    @Test
    void aHostWhoseNameLeadsNowhereHasNone() throws Exception {
        org.jtak.ChildJava child = new org.jtak.ChildJava(root.resolve("tools"));
        Path empty = Files.createDirectories(root.resolve("empty"));
        Path noHosts = Files.writeString(root.resolve("hosts"), "");
        String shown = child.run(NameOfHost.class, Map.of("JAVA_TOOL_OPTIONS", "-Djdk.net.hosts.file=" + noHosts), empty.toString());
        assertTrue(shown.contains("[]") || shown.contains("[localhost]"), shown);
    }

    @Test
    void theGraphicsToolIsLookedForOnce() throws Exception {
        Path tool = root.resolve("graphics-tool");
        SystemMonitor monitor = new SystemMonitor(root, root, tool.toString());
        assertEquals(List.of(), monitor.nvidia());
        Files.move(Path.of(tool("echo 'GeForce, 12, 100, 2048, 55, 31.5'\n")), tool);
        assertEquals(List.of(), monitor.nvidia(), "a missing tool was looked for again");
        assertEquals(1, new SystemMonitor(root, root, tool.toString()).nvidia().size());
    }

    @Test
    void theTemperatureOfAGraphicsCardIsShownWithItsCard() throws Exception {
        for (String chip : List.of("amdgpu", "nouveau", "radeon", "k10temp")) {
            put("sys/class/hwmon/" + chip + "/name", chip + "\n");
            put("sys/class/hwmon/" + chip + "/temp1_input", "40000\n");
        }
        List<Map<String, Object>> shown = list(new SystemMonitor(root, root, NO_TOOL).snapshot(), "temperatures");
        assertEquals(1, shown.size(), shown.toString());
        assertTrue(shown.toString().contains("k10temp"), shown.toString());
    }

    @Test
    void valuesTheSystemDoesNotKnowAreMarkedSo() {
        assertEquals(List.of(-1.0, -1.0, 12.3), List.of(SystemMonitor.percent(-1), SystemMonitor.percent(Double.NaN), SystemMonitor.percent(0.1234)));
        assertEquals(List.of(1.5), SystemMonitor.load("", 1.5));
        assertEquals(List.of(), SystemMonitor.load("0.5 0.6", -1));
        assertEquals(List.of(0.5, 0.6, 0.7), SystemMonitor.load("0.5 0.6 0.7 1/2 3", 9));
    }

    @Test
    void sensorsWithoutAReadingAreLeftOutAndTheListIsLimited() throws Exception {
        int listed = 24;
        for (int i = 1; i <= listed + 2; i++) {
            put("sys/class/hwmon/hwmon0/temp" + i + "_input", i == 1 ? "0\n" : "40000\n");
        }
        put("sys/class/drm/card0/device/vendor", "0x1002\n");
        put("sys/class/drm/card0/device/hwmon/hwmon3/temp1_input", "0\n");
        SystemMonitor monitor = new SystemMonitor(root, root, NO_TOOL);
        Map<String, Object> seen = monitor.snapshot();
        assertEquals(listed, list(seen, "temperatures").size());
        assertEquals(-1.0, list(seen, "gpus").getFirst().get("temperatureC"));
        for (String io : List.of("read_bytes: 1\nwrite_bytes: 1\n", "read_bytes: 5\n", "write_bytes: 5\n")) {
            put("proc/self/io", io);
            assertEquals(-1L, map(monitor.snapshot(), "disk").get("readBytesPerSecond"), io);
        }
        put("proc/self/io", "read_bytes: 2\nwrite_bytes: 1\n");
        assertTrue((long) map(monitor.snapshot(), "disk").get("readBytesPerSecond") >= 0);
    }
}
