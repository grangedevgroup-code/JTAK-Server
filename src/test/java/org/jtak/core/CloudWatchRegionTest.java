package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jtak.ChildJava;
import org.jtak.Config;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The AWS region metrics go to, from the settings or from the computer. */
class CloudWatchRegionTest {
    @TempDir
    Path dir;

    /** Tries to send metrics from a computer without a network and prints where they would have gone. */
    public static final class Program {
        private Program() {
        }

        private static void send(CloudWatch metrics) {
            try {
                metrics.push();
                System.out.println("nothing sent");
            } catch (IOException e) {
                System.out.println(e.getMessage());
            }
        }

        public static void main(String[] args) {
            Config config = new Config();
            config.cloudwatch = new ConcurrentHashMap<>(Json.map("enabled", true, "accessKeyId", "AKID", "secretAccessKey", "SKEY"));
            CloudWatch metrics = new CloudWatch(() -> config);
            send(metrics);
            metrics.samples = () -> List.of(new CloudWatch.Sample("uptime_seconds", "gauge", 1, List.of()));
            send(metrics);
            config.cloudwatch.put("region", "us-set-1");
            send(metrics);
            config.cloudwatch.put("region", "");
            send(metrics);
        }
    }

    @Test
    void theComputersOwnRegionIsUsedWhenTheSettingsNameNone() throws Exception {
        String[] sent = new ChildJava(dir.resolve("tools")).offline().run(Program.class, Map.of("AWS_REGION", "us-env-1")).split("\n");
        assertTrue(sent[0].contains("nothing sent"), sent[0]);
        assertTrue(sent[1].contains("monitoring.us-env-1.amazonaws.com"), sent[1]);
        assertTrue(sent[2].contains("monitoring.us-set-1.amazonaws.com"), sent[2]);
        assertTrue(sent[3].contains("monitoring.us-env-1.amazonaws.com"), "the region that was removed from the settings is still used: " + sent[3]);
        String none = new ChildJava(dir.resolve("tools")).offline().run(Program.class, Map.of());
        assertTrue(none.contains("set the AWS region"), none);
    }

    @Test
    void unitsFollowTheNameOfAMetric() {
        java.util.Map<String, String> units = java.util.Map.of("heap_bytes", "Bytes", "sent_bytes_total", "Bytes", "jvm_bytes_used", "Bytes", "uptime_seconds", "Seconds");
        units.forEach((name, unit) -> assertEquals(unit, CloudWatch.unit(name, "gauge"), name));
    }

    /** CloudWatch takes at most thirty dimensions for one metric. */
    @Test
    void metricsCarryTheirNamespaceAndNoMoreLabelsThanAllowed() throws Exception {
        java.util.concurrent.BlockingQueue<String> got = new java.util.concurrent.LinkedBlockingQueue<>();
        com.sun.net.httpserver.HttpServer cloud = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/", x -> {
            got.add(new String(x.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        cloud.start();
        try {
            Config config = new Config();
            config.cloudwatch = new ConcurrentHashMap<>(Json.map("enabled", true, "accessKeyId", "AKID", "secretAccessKey", "SKEY", "region", "us-test-1", "namespace", "ridge",
                    "endpoint", "http://127.0.0.1:" + cloud.getAddress().getPort() + "/"));
            CloudWatch metrics = new CloudWatch(() -> config);
            List<String> labels = java.util.stream.IntStream.range(0, 80).mapToObj(i -> "l" + i).toList();
            metrics.samples = () -> List.of(new CloudWatch.Sample("busy", "gauge", 1, labels));
            metrics.push();
            metrics.push();
            String sent = got.take();
            assertTrue(sent.contains("Namespace=ridge&"), sent);
            assertTrue(sent.contains("Dimensions.member.30.Name=") && !sent.contains("Dimensions.member.31.Name="), sent);
            assertEquals("ridge", metrics.status().get("namespace"));
            assertEquals(2L, metrics.status().get("metricsSent"));
        } finally {
            cloud.stop(0);
        }
    }
}
