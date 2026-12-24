package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
}
