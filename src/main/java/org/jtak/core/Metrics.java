package org.jtak.core;

import org.jtak.util.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

/** Samples server load every ten seconds and keeps the last hour. */
public final class Metrics {
    private static final double MIN_RATE_INTERVAL_SECONDS = 0.001;
    private static final int KEEP = 360;
    private final Broker broker;
    private final Path dataDir;
    private final Deque<Map<String, Object>> samples = new ArrayDeque<>();
    private long lastRouted;
    private long lastNanos = System.nanoTime();

    public Metrics(Broker broker, Path dataDir) {
        this.broker = broker;
        this.dataDir = dataDir;
        this.lastRouted = broker.routedCount();
    }

    public synchronized void sample() {
        long now = System.nanoTime();
        long routed = broker.routedCount();
        double secs = Math.max(MIN_RATE_INTERVAL_SECONDS, (now - lastNanos) / 1e9);
        double rate = (routed - lastRouted) / secs;
        lastRouted = routed;
        lastNanos = now;
        Runtime rt = Runtime.getRuntime();
        int clients = 0;
        long dropped = 0;
        for (Client c : broker.clients()) {
            if (!c.uid.isEmpty()) {
                clients++;
            }
            dropped += c.dropped.get();
        }
        samples.addLast(Json.map("time", Instant.now().toString(), "clients", clients,
                "connections", broker.clients().size(), "messagesPerSecond", org.jtak.util.Numbers.round(rate, 1),
                "heapMB", (rt.totalMemory() - rt.freeMemory()) >> 20, "load", loadAverage(), "dropped", dropped));
        while (samples.size() > KEEP) {
            samples.removeFirst();
        }
    }

    public synchronized List<Map<String, Object>> series() {
        return new ArrayList<>(samples);
    }

    public Map<String, Object> now() {
        Runtime rt = Runtime.getRuntime();
        java.io.File d = dataDir.toFile();
        return Json.map("processors", rt.availableProcessors(), "heapUsedMB", (rt.totalMemory() - rt.freeMemory()) >> 20,
                "heapMaxMB", rt.maxMemory() >> 20, "load", loadAverage(),
                "diskFreeMB", d.getUsableSpace() >> 20, "diskTotalMB", d.getTotalSpace() >> 20,
                "java", Runtime.version().toString(), "os", System.getProperty("os.name") + " "
                        + System.getProperty("os.version") + " " + System.getProperty("os.arch"));
    }

    private static double loadAverage() {
        try {
            Path p = Path.of("/proc/loadavg");
            if (Files.isReadable(p)) {
                return Double.parseDouble(Files.readString(p).split("\\s+")[0]);
            }
        } catch (IOException | RuntimeException e) {
            // A value the system does not expose is reported as unavailable.
            return -1;
        }
        return -1;
    }
}
