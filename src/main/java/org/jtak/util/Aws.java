package org.jtak.util;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** AWS Signature Version 4 signing and the standard credential chain, without the AWS SDK. */
public final class Aws {
    // Temporary credentials are fetched again when they have under five minutes left.
    private static final int CREDENTIAL_REFRESH_SECONDS = 300;
    static final String IMDS = "http://169.254.169.254";
    static final String ECS = "http://169.254.170.2";

    private Aws() {
    }

    /** An access key, its secret, an optional session token and when temporary keys expire. */
    public record Credentials(String accessKeyId, String secretAccessKey, String sessionToken, Instant expires) {
        public boolean valid() {
            return accessKeyId != null
                    && !accessKeyId.isEmpty()
                    && secretAccessKey != null
                    && !secretAccessKey.isEmpty()
                    && (expires == null || expires.isAfter(Instant.now().plusSeconds(CREDENTIAL_REFRESH_SECONDS)));
        }
    }

    static byte[] hmac(byte[] key, String data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256Hex(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] signingKey(String secret, String date, String region, String service) {
        byte[] k = hmac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), date);
        k = hmac(k, region);
        k = hmac(k, service);
        return hmac(k, "aws4_request");
    }

    // Characters SigV4 leaves unencoded.
    private static final String UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.~";

    static String uriEncode(String s, boolean path) {
        StringBuilder b = new StringBuilder();
        for (byte by : s.getBytes(StandardCharsets.UTF_8)) {
            int c = by & 0xff;
            if (UNRESERVED.indexOf(c) >= 0 || path && c == '/') {
                b.append((char) c);
            } else {
                b.append('%').append(String.format("%02X", c));
            }
        }
        return b.toString();
    }

    static String canonicalQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (String kv : rawQuery.split("&")) {
            String[] p = kv.split("=", 2);
            String k = java.net.URLDecoder.decode(p[0], StandardCharsets.UTF_8);
            String v = p.length > 1 ? java.net.URLDecoder.decode(p[1], StandardCharsets.UTF_8) : "";
            parts.add(uriEncode(k, false) + "=" + uriEncode(v, false));
        }
        parts.sort(null);
        return String.join("&", parts);
    }

    /** The canonical request string for these headers, which must be lower case and sorted. */
    public static String canonicalRequest(String method, URI uri, Map<String, String> headers, String payloadHash) {
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        StringBuilder h = new StringBuilder();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            h.append(e.getKey()).append(':').append(e.getValue().strip().replaceAll("\\s+", " ")).append('\n');
        }
        return method
                + "\n"
                + path
                + "\n"
                + canonicalQuery(uri.getRawQuery())
                + "\n"
                + h
                + "\n"
                + String.join(";", headers.keySet())
                + "\n"
                + payloadHash;
    }

    /** The date, session token and Authorization headers that make AWS accept a request. */
    public static Map<String, String> sign(
            String method,
            URI uri,
            Map<String, String> headers,
            byte[] body,
            Credentials c,
            String region,
            String service,
            Instant now) {
        String amzDate = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(now);
        String date = amzDate.substring(0, 8);
        TreeMap<String, String> signed = new TreeMap<>();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            signed.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        signed.put("host", uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost());
        signed.put("x-amz-date", amzDate);
        if (c.sessionToken() != null && !c.sessionToken().isEmpty()) {
            signed.put("x-amz-security-token", c.sessionToken());
        }
        String scope = date + "/" + region + "/" + service + "/aws4_request";
        String sts = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest(method, uri, signed, sha256Hex(body)).getBytes(StandardCharsets.UTF_8));
        String sig = HexFormat.of().formatHex(hmac(signingKey(c.secretAccessKey(), date, region, service), sts));
        Map<String, String> out = new TreeMap<>();
        out.put("X-Amz-Date", amzDate);
        if (signed.containsKey("x-amz-security-token")) {
            out.put("X-Amz-Security-Token", c.sessionToken());
        }
        out.put("Authorization", "AWS4-HMAC-SHA256 Credential=" + c.accessKeyId() + "/" + scope + ", SignedHeaders="
                + String.join(";", signed.keySet()) + ", Signature=" + sig);
        return out;
    }

    /** Finds credentials in settings, the environment, the credentials file, or a container or instance role. */
    public static final class Provider {
        private final Credentials fixed;
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        private final Map<String, String> environment;
        private final String instanceMetadata;
        private Credentials current;

        public Provider(Credentials fixed) {
            this(fixed, System.getenv(), IMDS);
        }

        Provider(Credentials fixed, Map<String, String> environment, String instanceMetadata) {
            this.fixed = fixed;
            this.environment = environment;
            this.instanceMetadata = instanceMetadata;
        }

        public synchronized Credentials get() throws IOException {
            if (fixed != null && fixed.valid()) {
                return fixed;
            }
            if (current != null && current.valid()) {
                return current;
            }
            List<String> why = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                try {
                    Credentials c = switch (i) {
                        case 0 -> fromEnv();
                        case 1 -> fromSharedFile();
                        case 2 -> fromContainer();
                        default -> fromInstance();
                    };
                    if (c != null && c.valid()) {
                        current = c;
                        return c;
                    }
                } catch (IOException | RuntimeException e) {
                    why.add(e.getMessage());
                }
            }
            throw new IOException("no AWS credentials: set AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY, a shared credentials file, "
                    + "or run with an instance or task role" + (why.isEmpty() ? "" : " (" + String.join("; ", why) + ")"));
        }

        String env(String... keys) {
            for (String k : keys) {
                String v = environment.get(k);
                if (v != null && !v.isBlank()) {
                    return v.strip();
                }
            }
            return "";
        }

        Credentials fromEnv() {
            String id = env("AWS_ACCESS_KEY_ID", "AWS_ACCESS_KEY");
            String secret = env("AWS_SECRET_ACCESS_KEY", "AWS_SECRET_KEY");
            return id.isEmpty() || secret.isEmpty() ? null : new Credentials(id, secret, env("AWS_SESSION_TOKEN"), null);
        }

        Credentials fromSharedFile() throws IOException {
            String f = env("AWS_SHARED_CREDENTIALS_FILE");
            Path p = f.isEmpty() ? Path.of(System.getProperty("user.home"), ".aws", "credentials") : Path.of(f);
            if (!Files.isRegularFile(p)) {
                return null;
            }
            String profile = env("AWS_PROFILE", "AWS_DEFAULT_PROFILE");
            return parseShared(Files.readString(p), profile.isEmpty() ? "default" : profile);
        }

        /** The keys of one profile in an AWS shared credentials file, or null when it has none. */
        public static Credentials parseShared(String text, String profile) {
            String section = "";
            String id = "";
            String secret = "";
            String token = "";
            for (String raw : text.split("\n")) {
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) {
                    continue;
                }
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length() - 1).strip().replaceFirst("^profile\\s+", "");
                    continue;
                }
                int eq = line.indexOf('=');
                if (!section.equals(profile) || eq < 0) {
                    continue;
                }
                String v = line.substring(eq + 1).strip();
                switch (line.substring(0, eq).strip().toLowerCase(Locale.ROOT)) {
                    case "aws_access_key_id" -> id = v;
                    case "aws_secret_access_key" -> secret = v;
                    case "aws_session_token" -> token = v;
                    default -> {
                    }
                }
            }
            return id.isEmpty() || secret.isEmpty() ? null : new Credentials(id, secret, token, null);
        }

        static boolean containerHostAllowed(String raw) {
            try {
                URI u = URI.create(raw);
                if (u.getHost() == null) {
                    return false;
                }
                if ("https".equals(u.getScheme())) {
                    return true;
                }
                if (!"http".equals(u.getScheme())) {
                    return false;
                }
                String host = u.getHost().replaceAll("^\\[|\\]$", "");
                if (host.equalsIgnoreCase("localhost")) {
                    return true;
                }
                if (!host.matches("[0-9.]+|[0-9a-fA-F:]+")) {
                    return false;
                }
                InetAddress ip = InetAddress.getByName(host);
                return ip.isLoopbackAddress() || List.of("169.254.170.2", "169.254.170.23", "fd00:ec2:0:0:0:0:0:23")
                        .contains(ip.getHostAddress());
            } catch (IOException | IllegalArgumentException e) {
                return false;
            }
        }

        private String get(String url, Map<String, String> headers) throws IOException {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET();
            headers.forEach(b::header);
            return send(b.build());
        }

        private String send(HttpRequest r) throws IOException {
            try {
                HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    throw new IOException("HTTP " + resp.statusCode());
                }
                return resp.body();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        }

        static Credentials role(String json) {
            Map<String, Object> m = Json.parseObject(json);
            String exp = Json.str(m, "Expiration", "");
            return new Credentials(Json.str(m, "AccessKeyId", ""), Json.str(m, "SecretAccessKey", ""), Json.str(m, "Token", ""),
                    exp.isEmpty() ? null : Instant.parse(exp));
        }

        Credentials fromContainer() throws IOException {
            String rel = env("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI");
            String full = env("AWS_CONTAINER_CREDENTIALS_FULL_URI");
            if (!rel.isEmpty()) {
                return role(get(ECS + rel, Map.of()));
            }
            if (full.isEmpty()) {
                return null;
            }
            if (!containerHostAllowed(full)) {
                throw new IOException("AWS_CONTAINER_CREDENTIALS_FULL_URI must use https, a loopback address or the ECS or EKS address");
            }
            String tok = env("AWS_CONTAINER_AUTHORIZATION_TOKEN");
            return role(get(full, tok.isEmpty() ? Map.of() : Map.of("Authorization", tok)));
        }

        private String imdsToken() throws IOException {
            return send(HttpRequest.newBuilder(URI.create(instanceMetadata + "/latest/api/token")).timeout(Duration.ofSeconds(3))
                    .header("X-aws-ec2-metadata-token-ttl-seconds", "21600").PUT(HttpRequest.BodyPublishers.noBody()).build()).strip();
        }

        Credentials fromInstance() throws IOException {
            if (env("AWS_EC2_METADATA_DISABLED").equalsIgnoreCase("true")) {
                return null;
            }
            String tok = imdsToken();
            String roles = get(instanceMetadata + "/latest/meta-data/iam/security-credentials/", Map.of("X-aws-ec2-metadata-token", tok));
            String role = roles.strip().split("\n", 2)[0].strip();
            if (role.isEmpty()) {
                return null;
            }
            return role(get(instanceMetadata + "/latest/meta-data/iam/security-credentials/" + URLEncoder.encode(role, StandardCharsets.UTF_8),
                    Map.of("X-aws-ec2-metadata-token", tok)));
        }

        /** The region from the environment or the instance, or empty. */
        public String region() {
            String r = env("AWS_REGION", "AWS_DEFAULT_REGION");
            if (!r.isEmpty() || env("AWS_EC2_METADATA_DISABLED").equalsIgnoreCase("true")) {
                return r;
            }
            try {
                return get(instanceMetadata + "/latest/meta-data/placement/region", Map.of("X-aws-ec2-metadata-token", imdsToken())).strip();
            } catch (IOException | RuntimeException e) {
                // Outside AWS there is no instance region to read.
                return "";
            }
        }
    }
}
