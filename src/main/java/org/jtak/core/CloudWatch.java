package org.jtak.core;

import org.jtak.Config;
import org.jtak.util.Aws;
import org.jtak.util.Json;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Sends the server's metrics to Amazon CloudWatch on a schedule. */
public final class CloudWatch {
    private static final int REQUEST_TIMEOUT_SECONDS = 20;
    // CloudWatch takes up to 1000 metrics per request and 30 dimensions per metric.
    private static final int DEFAULT_BATCH = 20;
    private static final int MAX_BATCH = 1000;
    private static final int MAX_DIMENSIONS = 30;
    private static final Logger LOG = Logger.getLogger(CloudWatch.class.getName());

    /** One measurement as the Prometheus page shows it, with label names and values alternating. */
    public record Sample(String name, String kind, double value, List<String> labels) {
    }

    record Datum(String name, String unit, double value, List<String> labels) {
    }

    private final Supplier<Config> config;
    public volatile Supplier<List<Sample>> samples = List::of;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                    .build();
    private final Map<String, Double> last = new HashMap<>();
    private Aws.Provider provider;
    private Aws.Credentials providerFor;
    private String region = "";
    private volatile String lastError = "";
    private volatile Instant lastPush;
    private volatile long sent;
    private volatile Instant nextRun = Instant.EPOCH;

    public CloudWatch(Supplier<Config> config) {
        this.config = config;
    }

    private Map<String, Object> cfg() {
        return config.get().cloudwatch;
    }

    static String unit(String name, String kind) {
        String base = name.endsWith("_total") ? name.substring(0, name.length() - 6) : name;
        if (base.endsWith("_bytes") || base.contains("_bytes_")) {
            return "Bytes";
        }
        if (base.endsWith("_seconds")) {
            return "Seconds";
        }
        return kind.equals("counter") ? "Count" : "None";
    }

    /** Counters become the change since the last send; the first sample of a counter only sets its starting point. */
    synchronized List<Datum> data(List<Sample> in) {
        List<Datum> out = new ArrayList<>();
        for (Sample s : in) {
            if (s.name().endsWith("_info")) {
                continue;
            }
            double v = s.value();
            if (s.kind().equals("counter")) {
                String key = s.name() + "\u0000" + String.join("\u0000", s.labels());
                Double prev = last.put(key, s.value());
                if (prev == null) {
                    continue;
                }
                v = s.value() - prev;
                if (v < 0) {
                    v = s.value();
                }
            }
            out.add(new Datum(s.name(), unit(s.name(), s.kind()), v, s.labels()));
        }
        return out;
    }

    /** Runs from the minute job; sends when the step since the last send has passed. */
    public void job() throws IOException {
        if (!Json.bool(cfg(), "enabled", false)) {
            return;
        }
        long step = Math.max(10, Json.num(cfg(), "stepSeconds", 60));
        Instant now = Instant.now();
        if (now.isBefore(nextRun)) {
            return;
        }
        nextRun = now.plusSeconds(step - 1);
        String prev = lastError;
        try {
            push();
            lastError = "";
            lastPush = Instant.now();
            if (!prev.isEmpty()) {
                LOG.info("CloudWatch metrics are being sent again");
            }
        } catch (IOException e) {
            lastError = e.getMessage();
            if (!lastError.equals(prev)) {
                LOG.warning("CloudWatch metrics could not be sent: " + lastError);
            }
            throw e;
        }
    }

    private synchronized Aws.Credentials credentials() throws IOException {
        Aws.Credentials fixed = new Aws.Credentials(Json.str(cfg(), "accessKeyId", ""), Json.str(cfg(), "secretAccessKey", ""), "", null);
        if (provider == null || !fixed.equals(providerFor)) {
            provider = new Aws.Provider(fixed);
            providerFor = fixed;
            region = "";
        }
        if (!Json.str(cfg(), "region", "").isEmpty()) {
            region = Json.str(cfg(), "region", "");
        } else if (region.isEmpty()) {
            region = provider.region();
        }
        if (region.isEmpty()) {
            throw new IOException("set the AWS region");
        }
        return provider.get();
    }

    void push() throws IOException {
        Map<String, Double> before;
        List<Datum> data;
        synchronized (this) {
            before = new java.util.HashMap<>(last);
            data = data(samples.get());
        }
        if (data.isEmpty()) {
            return;
        }
        try {
            send(data);
        } catch (IOException e) {
            // The next send covers this period too.
            synchronized (this) {
                last.putAll(before);
            }
            throw e;
        }
    }

    private void send(List<Datum> data) throws IOException {
        Aws.Credentials creds = credentials();
        String endpoint = Json.str(cfg(), "endpoint", "");
        if (endpoint.isEmpty()) {
            endpoint = "https://monitoring." + region + ".amazonaws.com/";
        }
        int batch = (int) Math.min(MAX_BATCH, Math.max(1, Json.num(cfg(), "batchSize", DEFAULT_BATCH)));
        String namespace = Json.str(cfg(), "namespace", "").isEmpty() ? "takserver" : Json.str(cfg(), "namespace", "");
        String name = Json.str(cfg(), "name", "");
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        for (int i = 0; i < data.size(); i += batch) {
            Map<String, String> form = new LinkedHashMap<>();
            form.put("Action", "PutMetricData");
            form.put("Version", "2010-08-01");
            form.put("Namespace", namespace);
            List<Datum> part = data.subList(i, Math.min(i + batch, data.size()));
            for (int j = 0; j < part.size(); j++) {
                Datum d = part.get(j);
                String pre = "MetricData.member." + (j + 1) + ".";
                form.put(pre + "MetricName", d.name());
                form.put(
                        pre + "Value",
                        d.value() == Math.rint(d.value()) && Math.abs(d.value()) < 1e15
                                ? Long.toString((long) d.value())
                                : Double.toString(d.value()));
                form.put(pre + "Unit", d.unit());
                form.put(pre + "Timestamp", now.toString());
                int n = 0;
                if (!name.isEmpty()) {
                    n++;
                    form.put(pre + "Dimensions.member." + n + ".Name", "Name");
                    form.put(pre + "Dimensions.member." + n + ".Value", name);
                }
                for (int k = 0; k + 1 < d.labels().size() && n < MAX_DIMENSIONS; k += 2) {
                    n++;
                    form.put(pre + "Dimensions.member." + n + ".Name", d.labels().get(k));
                    form.put(pre + "Dimensions.member." + n + ".Value", d.labels().get(k + 1).isEmpty() ? "-" : d.labels().get(k + 1));
                }
            }
            StringBuilder b = new StringBuilder();
            for (Map.Entry<String, String> e : form.entrySet()) {
                if (b.length() > 0) {
                    b.append('&');
                }
                b.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            byte[] body = b.toString().getBytes(StandardCharsets.UTF_8);
            URI uri = URI.create(endpoint);
            String ct = "application/x-www-form-urlencoded; charset=utf-8";
            HttpRequest.Builder rb =
                    HttpRequest.newBuilder(uri)
                            .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                            .header("Content-Type", ct)
                            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            Aws.sign("POST", uri, Map.of("content-type", ct), body, creds, region, "monitoring", now).forEach(rb::header);
            HttpResponse<String> r;
            try {
                r = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
            if (r.statusCode() != 200) {
                String msg = r.body().strip();
                throw new IOException("CloudWatch answered " + r.statusCode() + ": " + msg.substring(0, Math.min(300, msg.length())));
            }
        }
        sent += data.size();
    }

    public Map<String, Object> status() {
        Instant lp = lastPush;
        return Json.map("enabled", Json.bool(cfg(), "enabled", false),
                "namespace", Json.str(cfg(), "namespace", "").isEmpty() ? "takserver" : Json.str(cfg(), "namespace", ""),
                "region", Json.str(cfg(), "region", "").isEmpty() ? region : Json.str(cfg(), "region", ""), "lastError", lastError,
                "metricsSent", sent, "lastPush", lp == null ? "" : lp.toString());
    }
}
