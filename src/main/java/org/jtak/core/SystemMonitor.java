package org.jtak.core;

import org.jtak.util.ContainerMemory;
import org.jtak.util.Hosts;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.Proc;

import java.io.File;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Reads CPU, memory, GPU, network, disk, temperature and process figures for the host. */
public final class SystemMonitor {
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(SystemMonitor.class.getName());
    // Reported for a value this system cannot measure.
    private static final int NVIDIA_WAIT_SECONDS = 2;
    private static final double NOT_AVAILABLE = -1;
    private static final double BYTES_PER_MIB = 1024 * 1024;
    private static final double MIN_RATE_INTERVAL_SECONDS = 0.001;
    // Linux reports temperatures in thousandths of a degree, and anything above 150 degrees is a bad reading.
    private static final double MILLIDEGREES_PER_DEGREE = 1000;
    private static final long MAX_SANE_MILLIDEGREES = 150_000;
    private static final String READ_BYTES = "read_bytes:";
    private static final String WRITE_BYTES = "write_bytes:";
    private static final String MAX_OPEN_FILES = "Max open files";

    private static final long GPU_CACHE_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Path dataDir;
    // The folder that holds proc, sys and etc.
    private final Path root;
    private final String nvidiaTool;
    private final com.sun.management.OperatingSystemMXBean os;
    private final Map<String, long[]> lastNet = new HashMap<>();
    private long lastNetNanos;
    private long[] lastIo;
    private long lastIoNanos;
    private List<Map<String, Object>> gpuCache = List.of();
    private long gpuAt;
    private boolean nvidiaMissing;

    public SystemMonitor(Path dataDir) {
        this(dataDir, Path.of("/"), "nvidia-smi");
    }

    SystemMonitor(Path dataDir, Path root, String nvidiaTool) {
        this.dataDir = dataDir;
        this.root = root;
        this.nvidiaTool = nvidiaTool;
        this.os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    }

    /** Takes a full reading; rates cover the time since the previous call. */
    public synchronized Map<String, Object> snapshot() {
        return Json.map("cpu", cpu(), "memory", memory(), "gpus", gpus(), "network", network(), "disk", disk(),
                "temperatures", temperatures(), "process", process(),
                "os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
                        + System.getProperty("os.arch"),
                "hostname", hostname());
    }

    /** A share of 1 as a percentage, which the system gives as a negative number or none when it does not know it. */
    static double percent(double v) {
        return v < 0 || Double.isNaN(v) ? NOT_AVAILABLE : org.jtak.util.Numbers.round(v * 100, 1);
    }

    private static String read(Path p) {
        try {
            return Files.isReadable(p) ? Files.readString(p, StandardCharsets.UTF_8).strip() : "";
        } catch (IOException | RuntimeException e) {
            // A value the system does not expose is reported as empty.
            return "";
        }
    }

    private static long readLong(Path p) {
        try {
            return Long.parseLong(read(p));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private String hostname() {
        String h = read(root.resolve("etc/hostname"));
        if (!h.isEmpty()) {
            return h;
        }
        return Hosts.ownName();
    }

    private Map<String, Object> cpu() {
        String model = "";
        for (String line : read(root.resolve("proc/cpuinfo")).split("\n")) {
            if (line.startsWith("model name")) {
                model = line.substring(line.indexOf(':') + 1).strip();
                break;
            }
        }
        return Json.map("model", model, "cores", os.getAvailableProcessors(), "systemPercent", percent(os.getCpuLoad()),
                "processPercent", percent(os.getProcessCpuLoad()), "load", load(read(root.resolve("proc/loadavg")), os.getSystemLoadAverage()));
    }

    /** The load of the last 1, 5 and 15 minutes, or only the average Java knows, which is negative when it knows none. */
    static List<Double> load(String text, double average) {
        List<Double> load = new ArrayList<>();
        String[] la = text.split("\\s+");
        if (la.length >= 3) {
            for (int i = 0; i < 3; i++) {
                try {
                    load.add(Double.parseDouble(la[i]));
                } catch (NumberFormatException e) {
                    load.clear();
                    break;
                }
            }
        }
        if (load.isEmpty() && average >= 0) {
            load.add(org.jtak.util.Numbers.round(average, 2));
        }
        return load;
    }

    private Map<String, Object> memory() {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        long total = os.getTotalMemorySize();
        long available = os.getFreeMemorySize();
        long memAvail = meminfoKb(read(root.resolve("proc/meminfo")), "MemAvailable");
        // The file tells about the whole computer, also inside a container that may use only a part of its memory.
        if (memAvail >= 0 && !ContainerMemory.isLimited(root)) {
            available = memAvail * 1024;
        }
        long rss = -1;
        for (String line : read(root.resolve("proc/self/status")).split("\n")) {
            if (line.startsWith("VmRSS:")) {
                rss = parseKb(line) * 1024;
            }
        }
        return Json.map("totalBytes", total, "usedBytes", total - available, "availableBytes", available,
                "swapTotalBytes", os.getTotalSwapSpaceSize(),
                "swapUsedBytes", os.getTotalSwapSpaceSize() - os.getFreeSwapSpaceSize(),
                "heapUsedBytes", heap.getUsed(), "heapCommittedBytes", heap.getCommitted(), "heapMaxBytes", heap.getMax(),
                "nonHeapUsedBytes", nonHeap.getUsed(), "processResidentBytes", rss);
    }

    private static long meminfoKb(String meminfo, String key) {
        for (String line : meminfo.split("\n")) {
            if (line.startsWith(key + ":")) {
                return parseKb(line);
            }
        }
        return -1;
    }

    private static long parseKb(String line) {
        String[] f = line.substring(line.indexOf(':') + 1).strip().split("\\s+");
        try {
            return Long.parseLong(f[0]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private List<Map<String, Object>> gpus() {
        long now = System.nanoTime();
        if (gpuAt != 0 && now - gpuAt < GPU_CACHE_NANOS) {
            return gpuCache;
        }
        List<Map<String, Object>> out = new ArrayList<>(nvidia());
        out.addAll(drmGpus(!out.isEmpty()));
        gpuCache = out;
        gpuAt = now;
        return out;
    }

    List<Map<String, Object>> nvidia() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (nvidiaMissing) {
            return out;
        }
        try {
            Proc.Result r = Interruptible.call(() -> Proc.run(NVIDIA_WAIT_SECONDS, nvidiaTool,
                    "--query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu,power.draw", "--format=csv,noheader,nounits"));
            if (!r.ok()) {
                return out;
            }
            for (String line : r.output().split("\n")) {
                String[] f = line.split(",");
                if (f.length < 5) {
                    continue;
                }
                out.add(Json.map("name", f[0].strip(), "vendor", "NVIDIA", "busyPercent", num(f[1]),
                        "memoryUsedBytes", mib(f[2]), "memoryTotalBytes", mib(f[3]),
                        "temperatureC", num(f[4]), "powerWatts", f.length > 5 ? num(f[5]) : NOT_AVAILABLE));
            }
        } catch (IOException e) {
            nvidiaMissing = true;
        }
        return out;
    }

    private static double num(String s) {
        try {
            return Double.parseDouble(s.strip());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long mib(String s) {
        double v = num(s);
        return v < 0 ? -1 : (long) (v * BYTES_PER_MIB);
    }

    private List<Map<String, Object>> drmGpus(boolean skipNvidia) {
        List<Map<String, Object>> out = new ArrayList<>();
        Path drm = root.resolve("sys/class/drm");
        if (!Files.isDirectory(drm)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(drm, "card[0-9]*")) {
            for (Path card : ds) {
                if (card.getFileName().toString().contains("-")) {
                    continue;
                }
                Path dev = card.resolve("device");
                String vendor = switch (read(dev.resolve("vendor")).toLowerCase(Locale.ROOT)) {
                    case "0x1002" -> "AMD";
                    case "0x8086" -> "Intel";
                    case "0x10de" -> "NVIDIA";
                    default -> "";
                };
                if (vendor.isEmpty() || skipNvidia && vendor.equals("NVIDIA")) {
                    continue;
                }
                double temp = -1;
                Path hwmon = dev.resolve("hwmon");
                if (Files.isDirectory(hwmon)) {
                    try (DirectoryStream<Path> hw = Files.newDirectoryStream(hwmon)) {
                        for (Path h : hw) {
                            long t = readLong(h.resolve("temp1_input"));
                            if (t > 0) {
                                temp = t / MILLIDEGREES_PER_DEGREE;
                            }
                        }
                    }
                }
                out.add(Json.map("name", vendor + " " + card.getFileName(), "vendor", vendor,
                        "busyPercent", (double) readLong(dev.resolve("gpu_busy_percent")),
                        "memoryUsedBytes", readLong(dev.resolve("mem_info_vram_used")),
                        "memoryTotalBytes", readLong(dev.resolve("mem_info_vram_total")),
                        "temperatureC", temp, "powerWatts", NOT_AVAILABLE));
            }
        } catch (IOException e) {
            // Graphics details are optional, so the list keeps what was read.
            return out;
        }
        return out;
    }

    private List<Map<String, Object>> network() {
        List<Map<String, Object>> out = new ArrayList<>();
        long now = System.nanoTime();
        double secs = Math.max(MIN_RATE_INTERVAL_SECONDS, (now - lastNetNanos) / 1e9);
        Map<String, long[]> seen = new HashMap<>();
        for (String line : read(root.resolve("proc/net/dev")).split("\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String name = line.substring(0, colon).strip();
            String[] f = line.substring(colon + 1).strip().split("\\s+");
            if (name.equals("lo") || f.length < 9) {
                continue;
            }
            long rx;
            long tx;
            try {
                rx = Long.parseLong(f[0]);
                tx = Long.parseLong(f[8]);
            } catch (NumberFormatException e) {
                continue;
            }
            long[] prev = lastNet.get(name);
            long rxRate = prev == null ? -1 : Math.round(Math.max(0, rx - prev[0]) / secs);
            long txRate = prev == null ? -1 : Math.round(Math.max(0, tx - prev[1]) / secs);
            seen.put(name, new long[] {rx, tx});
            out.add(Json.map("name", name, "state", read(root.resolve("sys/class/net").resolve(name).resolve("operstate")),
                    "speedMbps", readLong(root.resolve("sys/class/net").resolve(name).resolve("speed")), "rxBytes", rx, "txBytes", tx,
                    "rxBytesPerSecond", rxRate, "txBytesPerSecond", txRate));
        }
        lastNet.clear();
        lastNet.putAll(seen);
        lastNetNanos = now;
        return out;
    }

    private Map<String, Object> disk() {
        long total;
        long free;
        String device = "";
        try {
            FileStore fs = Files.getFileStore(dataDir);
            total = fs.getTotalSpace();
            free = fs.getUsableSpace();
            device = fs.name();
        } catch (IOException e) {
            File d = dataDir.toFile();
            total = d.getTotalSpace();
            free = d.getUsableSpace();
        }
        long read = -1;
        long written = -1;
        for (String line : read(root.resolve("proc/self/io")).split("\n")) {
            try {
                if (line.startsWith(READ_BYTES)) {
                    read = Long.parseLong(line.substring(READ_BYTES.length()).strip());
                } else if (line.startsWith(WRITE_BYTES)) {
                    written = Long.parseLong(line.substring(WRITE_BYTES.length()).strip());
                }
            } catch (NumberFormatException e) {
                read = -1;
            }
        }
        long now = System.nanoTime();
        long readRate = -1;
        long writeRate = -1;
        boolean isKnown = read >= 0 && written >= 0;
        if (isKnown && lastIo != null) {
            double secs = Math.max(MIN_RATE_INTERVAL_SECONDS, (now - lastIoNanos) / 1e9);
            readRate = Math.round(Math.max(0, read - lastIo[0]) / secs);
            writeRate = Math.round(Math.max(0, written - lastIo[1]) / secs);
        }
        if (isKnown) {
            lastIo = new long[] {read, written};
            lastIoNanos = now;
        }
        return Json.map("path", dataDir.toAbsolutePath().toString(), "device", device, "totalBytes", total,
                "usedBytes", total - free, "freeBytes", free, "readBytesPerSecond", readRate,
                "writeBytesPerSecond", writeRate);
    }

    private List<Map<String, Object>> temperatures() {
        List<Map<String, Object>> out = new ArrayList<>();
        Path hwmon = root.resolve("sys/class/hwmon");
        if (!Files.isDirectory(hwmon)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(hwmon)) {
            for (Path h : ds) {
                String chip = read(h.resolve("name"));
                if (chip.equals("amdgpu") || chip.equals("nouveau") || chip.equals("radeon")) {
                    continue;
                }
                try (DirectoryStream<Path> ts = Files.newDirectoryStream(h, "temp*_input")) {
                    for (Path t : ts) {
                        long milli = readLong(t);
                        if (milli <= 0 || milli > MAX_SANE_MILLIDEGREES) {
                            continue;
                        }
                        String base = t.getFileName().toString().replace("_input", "");
                        String label = read(h.resolve(base + "_label"));
                        out.add(Json.map("sensor", chip, "label", label.isEmpty() ? base : label,
                                "celsius", org.jtak.util.Numbers.round(milli / MILLIDEGREES_PER_DEGREE, 1)));
                    }
                }
            }
        } catch (IOException e) {
            LOG.log(java.util.logging.Level.FINE, "some temperatures could not be read", e);
        }
        out.sort((a, b) -> (Json.str(a, "sensor", "") + " " + Json.str(a, "label", ""))
                .compareTo(Json.str(b, "sensor", "") + " " + Json.str(b, "label", "")));
        return out.size() > 24 ? new ArrayList<>(out.subList(0, 24)) : out;
    }

    private Map<String, Object> process() {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        long gcCount = 0;
        long gcMillis = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            gcCount += Math.max(0, gc.getCollectionCount());
            gcMillis += Math.max(0, gc.getCollectionTime());
        }
        long fds = -1;
        long maxFds = -1;
        Path fdDir = root.resolve("proc/self/fd");
        if (Files.isDirectory(fdDir)) {
            try (var s = Files.list(fdDir)) {
                fds = s.count();
            } catch (IOException e) {
                fds = -1;
            }
            for (String line : read(root.resolve("proc/self/limits")).split("\n")) {
                if (line.startsWith(MAX_OPEN_FILES)) {
                    try {
                        maxFds = Long.parseLong(line.substring(MAX_OPEN_FILES.length()).strip().split("\\s+")[0]);
                    } catch (NumberFormatException e) {
                        maxFds = -1;
                    }
                }
            }
        }
        return Json.map("pid", ProcessHandle.current().pid(), "threads", threads.getThreadCount(),
                "peakThreads", threads.getPeakThreadCount(), "openFiles", fds, "maxOpenFiles", maxFds,
                "gcCount", gcCount, "gcMillis", gcMillis,
                "uptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
    }
}
