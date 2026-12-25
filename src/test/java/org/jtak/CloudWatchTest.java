package org.jtak;

import com.sun.net.httpserver.HttpServer;
import org.jtak.core.CloudWatch;
import org.jtak.util.Aws;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AWS request signing against AWS's published examples, and metric sends to a fake CloudWatch. */
class CloudWatchTest {
    static final String SECRET = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY";

    @Test
    void signingMatchesAwsExamples() {
        assertEquals("f4780e2d9f65fa895f9c67b32ce1baf0b0d8a43505a000a1a9e090d414db404d",
                HexFormat.of().formatHex(Aws.signingKey(SECRET, "20120215", "us-east-1", "iam")));
        Map<String, String> h = Aws.sign("GET", URI.create("https://iam.amazonaws.com/?Action=ListUsers&Version=2010-05-08"),
                Map.of("Content-Type", "application/x-www-form-urlencoded; charset=utf-8"), new byte[0],
                new Aws.Credentials("AKIDEXAMPLE", SECRET, "", null), "us-east-1", "iam", Instant.parse("2015-08-30T12:36:00Z"));
        assertEquals("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/iam/aws4_request, SignedHeaders=content-type;host;x-amz-date, "
                + "Signature=5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7", h.get("Authorization"));
        Map<String, String> t = Aws.sign("POST", URI.create("https://monitoring.eu-west-1.amazonaws.com/"), Map.of(), new byte[] {1},
                new Aws.Credentials("AK", "SK", "TOKEN", null), "eu-west-1", "monitoring", Instant.now());
        assertEquals("TOKEN", t.get("X-Amz-Security-Token"));
        assertTrue(t.get("Authorization").contains("SignedHeaders=host;x-amz-date;x-amz-security-token"));
        Aws.Credentials shared = Aws.Provider.parseShared("[default]\naws_access_key_id=A1\naws_secret_access_key=S1\n[profile ops]\n"
                + "aws_access_key_id = A2\naws_secret_access_key = S2\naws_session_token = T2\n", "ops");
        assertEquals("A2", shared.accessKeyId());
        assertEquals("T2", shared.sessionToken());
        assertNull(Aws.Provider.parseShared("[default]\naws_access_key_id=A1\n", "default"));
    }

    @Test
    void aFailedSendIsReportedAndItsCountsAreSentLater() throws Exception {
        LinkedBlockingQueue<String> got = new LinkedBlockingQueue<>();
        int[] answer = {500};
        HttpServer cw = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cw.createContext("/", x -> {
            got.add(URLDecoder.decode(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), StandardCharsets.UTF_8));
            byte[] out = "<Error>out of order</Error>".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(answer[0], out.length);
            x.getResponseBody().write(out);
            x.close();
        });
        cw.start();
        try {
            Config c = new Config();
            c.cloudwatch = new HashMap<>(Json.map("enabled", true, "region", "us-test-1", "accessKeyId", "AKID", "secretAccessKey", "SKEY",
                    "endpoint", "http://127.0.0.1:" + cw.getAddress().getPort() + "/"));
            CloudWatch w = new CloudWatch(() -> c);
            java.lang.reflect.Field next = CloudWatch.class.getDeclaredField("nextRun");
            next.setAccessible(true);
            double[] sent = {5};
            w.samples = () -> List.of(new CloudWatch.Sample("uptime_seconds", "gauge", 1.5, List.of("node", "")),
                    new CloudWatch.Sample("sent_total", "counter", sent[0], List.of()));
            String said = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, w::job).getMessage();
            assertEquals("CloudWatch answered 500: <Error>out of order</Error>", said);
            assertEquals(said, w.status().get("lastError"));
            assertTrue(got.take().contains("Value=1.5&MetricData.member.1.Unit=Seconds"));
            w.job();
            assertTrue(got.isEmpty(), "metrics were sent again before the next step");

            sent[0] = 7;
            next.set(w, Instant.EPOCH);
            org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, w::job);
            assertTrue(got.take().contains("MetricData.member.2.Value=2&"));
            answer[0] = 200;
            sent[0] = 10;
            next.set(w, Instant.EPOCH);
            w.job();
            assertTrue(got.take().contains("MetricData.member.2.Value=5&"), "the counts of the failed send were lost");
            assertEquals("", w.status().get("lastError"));

            sent[0] = 3;
            next.set(w, Instant.EPOCH);
            w.job();
            assertTrue(got.take().contains("MetricData.member.2.Value=3&"), "a counter that started over was sent as a negative number");
        } finally {
            cw.stop(0);
        }
    }

    @Test
    void metricsAreSignedBatchedAndCountersSendDeltas() throws Exception {
        LinkedBlockingQueue<Map<String, Object>> got = new LinkedBlockingQueue<>();
        HttpServer cw = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cw.createContext(
                "/",
                x -> {
                    byte[] body = x.getRequestBody().readAllBytes();
                    Map<String, String> form = new HashMap<>();
                    for (String kv : new String(body, StandardCharsets.UTF_8).split("&")) {
                        String[] p = kv.split("=", 2);
                        form.put(
                                URLDecoder.decode(p[0], StandardCharsets.UTF_8),
                                URLDecoder.decode(p[1], StandardCharsets.UTF_8));
                    }
                    String date = x.getRequestHeaders().getFirst("X-Amz-Date");
                    URI uri = URI.create("http://127.0.0.1:" + cw.getAddress().getPort() + "/");
                    Map<String, String> want =
                            Aws.sign(
                                    "POST",
                                    uri,
                                    Map.of(
                                            "content-type",
                                            x.getRequestHeaders().getFirst("Content-Type")),
                                    body,
                                    new Aws.Credentials("AKID", "SKEY", "", null),
                                    "us-test-1",
                                    "monitoring",
                                    java.time.LocalDateTime.parse(
                                                    date,
                                                    java.time.format.DateTimeFormatter.ofPattern(
                                                            "yyyyMMdd'T'HHmmss'Z'"))
                                            .toInstant(java.time.ZoneOffset.UTC));
                    boolean ok =
                            want.get("Authorization")
                                    .equals(x.getRequestHeaders().getFirst("Authorization"));
                    got.add(Json.map("ok", ok, "form", form));
                    byte[] out = "<PutMetricDataResponse/>".getBytes(StandardCharsets.UTF_8);
                    x.sendResponseHeaders(ok ? 200 : 403, out.length);
                    x.getResponseBody().write(out);
                    x.close();
                });
        cw.start();
        try {
            Config c = new Config();
            c.cloudwatch = new java.util.LinkedHashMap<>(Json.map("enabled", true, "region", "us-test-1", "accessKeyId", "AKID",
                    "secretAccessKey", "SKEY", "endpoint", "http://127.0.0.1:" + cw.getAddress().getPort() + "/", "name", "node1",
                    "batchSize", 2, "stepSeconds", 10));
            CloudWatch w = new CloudWatch(() -> c);
            double[] counter = {100};
            w.samples = () -> List.of(new CloudWatch.Sample("jtak_info", "gauge", 1, List.of("version", "x")),
                    new CloudWatch.Sample("jtak_clients", "gauge", 7, List.of("kind", "tcp")),
                    new CloudWatch.Sample("jtak_messages_routed_total", "counter", counter[0], List.of()),
                    new CloudWatch.Sample("jtak_heap_bytes", "gauge", 2048, List.of()));
            w.job();
            Map<String, Object> first = got.poll(5, TimeUnit.SECONDS);
            assertNotNull(first);
            assertEquals(true, first.get("ok"), "the fake CloudWatch did not accept the signature");
            @SuppressWarnings("unchecked")
            Map<String, String> f = (Map<String, String>) first.get("form");
            assertEquals("PutMetricData", f.get("Action"));
            assertEquals("jtak_clients", f.get("MetricData.member.1.MetricName"));
            assertEquals("7", f.get("MetricData.member.1.Value"));
            assertEquals("Name", f.get("MetricData.member.1.Dimensions.member.1.Name"));
            assertEquals("tcp", f.get("MetricData.member.1.Dimensions.member.2.Value"));
            assertEquals("Bytes", f.get("MetricData.member.2.Unit"));
            assertNull(f.get("MetricData.member.3.MetricName"), "the batch size was not respected or a first counter was sent");
            assertNull(got.poll(300, TimeUnit.MILLISECONDS), "a first counter sample was sent");
            counter[0] = 130;
            java.lang.reflect.Field next = CloudWatch.class.getDeclaredField("nextRun");
            next.setAccessible(true);
            next.set(w, Instant.EPOCH);
            w.job();
            boolean delta = false;
            for (Map<String, Object> m; (m = got.poll(2, TimeUnit.SECONDS)) != null; ) {
                @SuppressWarnings("unchecked")
                Map<String, String> g = (Map<String, String>) m.get("form");
                for (int i = 1; i <= 2; i++) {
                    if ("jtak_messages_routed_total".equals(g.get("MetricData.member." + i + ".MetricName"))) {
                        assertEquals("30", g.get("MetricData.member." + i + ".Value"));
                        assertEquals("Count", g.get("MetricData.member." + i + ".Unit"));
                        delta = true;
                    }
                }
            }
            assertTrue(delta, "the counter change was not sent");
            assertEquals(5L, Json.num(w.status(), "metricsSent", 0));
            assertTrue(!Json.write(c.publicJson()).contains("SKEY"), "the secret key showed in public settings");
        } finally {
            cw.stop(0);
        }
    }
}
