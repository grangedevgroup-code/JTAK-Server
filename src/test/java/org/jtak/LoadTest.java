package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.proto.TakProto;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Many TLS clients report positions to each other at once, measuring delivery, latency and server resources.
@Tag("load")
class LoadTest {
    private static final int CLIENTS = Integer.getInteger("jtak.load.clients", 300);
    private static final int SECONDS = Integer.getInteger("jtak.load.seconds", 30);
    private static final int OBSERVERS = 5;
    private static final long NANOS_PER_MILLI = 1_000_000;
    private static final long NANOS_PER_SECOND = 1_000_000_000;
    private static final double MIN_DELIVERED = 0.999;
    private static final long MAX_P99_MILLIS = 2000;
    // Seconds at the end when sending stops and in-flight reports are still counted.
    private static final int DRAIN_SECONDS = 5;

    private record Device(SSLSocket socket, OutputStream out, AtomicLong frames, List<Long> latencies) {
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void everyClientSeesEveryOtherClientsPositions(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.tlsPort = ServerTest.freePort();
        c.maxClients = CLIENTS + 10;
        c.video.put("enabled", false);
        c.voice.put("enabled", false);
        c.save(dir.resolve("config.json"));
        try (Server s = new Server(dir, "load")) {
            s.directory.putUser("loader", "Load-test-2026", false, List.of("Blue"), List.of("Blue"));
            s.start();
            CertAuthority.Issued is = s.ca.issueClient("loader", Duration.ofDays(1));
            SSLContext ctx = Tls.context(is.key(), new X509Certificate[] {is.cert()}, List.of(s.ca.cert()));
            List<Device> devices = new ArrayList<>();
            AtomicBoolean done = new AtomicBoolean();
            for (int i = 0; i < CLIENTS; i++) {
                SSLSocket sock = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", c.tlsPort);
                sock.startHandshake();
                Device d = new Device(sock, sock.getOutputStream(), new AtomicLong(),
                        i < OBSERVERS ? Collections.synchronizedList(new ArrayList<>()) : null);
                devices.add(d);
                Thread.ofVirtual().start(() -> read(d, done));
            }
            long connectEnd = System.nanoTime() + 30 * NANOS_PER_SECOND;
            while (s.broker.clients().size() < CLIENTS && System.nanoTime() < connectEnd) {
                Thread.sleep(50);
            }
            assertEquals(CLIENTS, s.broker.clients().size(), "not every client connected");
            long cpuBefore = processCpuNanos();
            long start = System.nanoTime();
            List<Thread> senders = new ArrayList<>();
            for (int i = 0; i < CLIENTS; i++) {
                Device d = devices.get(i);
                String uid = "LOAD-" + i;
                long offset = start + i * NANOS_PER_SECOND / CLIENTS;
                senders.add(Thread.ofVirtual().start(() -> send(d, uid, offset)));
            }
            for (Thread t : senders) {
                t.join();
            }
            Thread.sleep(DRAIN_SECONDS * 1000L);
            long cpuUsed = processCpuNanos() - cpuBefore;
            double wallSeconds = (System.nanoTime() - start) / (double) NANOS_PER_SECOND;
            System.gc();
            long heapMb = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >> 20;
            int connected = s.broker.clients().size();
            long dropped = s.broker.clients().stream().mapToLong(cl -> cl.dropped.get()).sum();
            done.set(true);
            long expected = (long) CLIENTS * (CLIENTS - 1) * SECONDS;
            long frames = devices.stream().mapToLong(d -> d.frames().get()).sum();
            List<Long> lat = new ArrayList<>();
            for (Device d : devices.subList(0, OBSERVERS)) {
                lat.addAll(d.latencies());
            }
            Collections.sort(lat);
            long p50 = percentile(lat, 50);
            long p99 = percentile(lat, 99);
            long max = lat.isEmpty() ? -1 : lat.getLast();
            System.out.printf("load: %d clients, %d s, %d reports expected, %d delivered (%.4f),"
                    + " %d dropped by the server, latency p50 %d ms p99 %d ms max %d ms,"
                    + " cpu %.1f cores, heap %d MB, %d still connected%n",
                    CLIENTS, SECONDS, expected, frames, frames / (double) expected, dropped, p50, p99, max,
                    cpuUsed / (double) NANOS_PER_SECOND / wallSeconds, heapMb, connected);
            for (Device d : devices) {
                d.socket().close();
            }
            assertEquals(CLIENTS, connected, "clients were disconnected under load");
            assertTrue(frames >= expected * MIN_DELIVERED, "too few reports were delivered");
            assertTrue(p99 <= MAX_P99_MILLIS, "p99 latency " + p99 + " ms is over " + MAX_P99_MILLIS + " ms");
        }
    }

    private static void send(Device d, String uid, long firstAt) {
        try {
            for (int n = 0; n < SECONDS; n++) {
                long at = firstAt + n * NANOS_PER_SECOND;
                long wait = at - System.nanoTime();
                if (wait > 0) {
                    Thread.sleep(wait / NANOS_PER_MILLI, (int) (wait % NANOS_PER_MILLI));
                }
                CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 60);
                e.lat = 35 + n * 1e-4;
                e.lon = -120;
                e.detail.add("contact").attr("callsign", uid).attr("endpoint", "*:-1:stcp");
                e.detail.add("remarks").text = Long.toString(System.nanoTime());
                synchronized (d.out()) {
                    d.out().write(e.toXmlString().getBytes(StandardCharsets.UTF_8));
                    d.out().flush();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            System.out.println("load: a client stopped sending: " + e);
        }
    }

    private static void read(Device d, AtomicBoolean done) {
        try {
            StreamReader r = new StreamReader(d.socket().getInputStream(), 1 << 20);
            StreamReader.Frame f;
            while (!done.get() && (f = r.next()) != null) {
                if (d.latencies() == null) {
                    String head = new String(f.data(), 0, Math.min(f.data().length, 300), StandardCharsets.UTF_8);
                    if (head.contains("LOAD-")) {
                        d.frames().incrementAndGet();
                    }
                    continue;
                }
                CotEvent e = f.protobuf() ? TakProto.decode(f.data()).event() : CotEvent.parse(f.data());
                if (e == null || !e.uid.startsWith("LOAD-")) {
                    continue;
                }
                d.frames().incrementAndGet();
                String sent = e.detail.child("remarks") == null ? "" : e.detail.child("remarks").text;
                if (sent != null && !sent.isEmpty()) {
                    d.latencies().add((System.nanoTime() - Long.parseLong(sent.strip())) / NANOS_PER_MILLI);
                }
            }
        } catch (IOException | RuntimeException e) {
            if (!done.get()) {
                System.out.println("load: a client stopped reading: " + e);
            }
        }
    }

    private static long percentile(List<Long> sorted, int p) {
        if (sorted.isEmpty()) {
            return -1;
        }
        int i = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.clamp(i, 0, sorted.size() - 1));
    }

    private static long processCpuNanos() {
        return ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os
                ? os.getProcessCpuTime() : 0;
    }
}
