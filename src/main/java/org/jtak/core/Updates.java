package org.jtak.core;

import org.jtak.Config;
import org.jtak.agent.Agent;
import org.jtak.agent.AgentFiles;
import org.jtak.agent.ReleaseSignature;
import org.jtak.util.Json;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Checks for newer releases and hands a verified release program to server control to install. */
public final class Updates {
    private static final int CONNECT_TIMEOUT_SECONDS = 15;
    private static final Logger LOG = Logger.getLogger(Updates.class.getName());
    private static final String REPO = System.getProperty("jtak.repo",
            System.getenv().getOrDefault("JTAK_REPO", "grangedevgroup-code/JTAK-Server"));
    private static final long MAX_JAR_BYTES = 512L << 20;
    // Automatic updates are on unless the settings turn them off.
    public static final boolean AUTO_BY_DEFAULT = true;
    // An install hour of -1 installs at the next hourly check instead of waiting for one hour of the day.
    public static final int ANY_HOUR = -1;

    private final Supplier<Config> config;
    private final AgentFiles agent;
    private final String version;
    private final PublicKey releaseKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private volatile Release latest;
    private volatile Instant checked;
    private volatile String error = "";
    private volatile boolean busy;

    /** A published release and the download addresses of its program, checksums and signature. */
    public record Release(String version, String url, String published, String jarUrl, String sumsUrl, String signatureUrl) {
    }

    public Updates(Supplier<Config> config, AgentFiles agent, String version) {
        this(config, agent, version, ReleaseSignature.releaseKey());
    }

    /** Accepts releases signed with the given key. */
    public Updates(Supplier<Config> config, AgentFiles agent, String version, PublicKey releaseKey) {
        this.releaseKey = releaseKey;
        this.config = config;
        this.agent = agent;
        this.version = version;
    }

    private Map<String, Object> cfg() {
        return config.get().updates;
    }

    static int[] parse(String v) {
        String s = v == null ? "" : v.strip().replaceFirst("^v", "");
        if (!s.matches("\\d{1,6}\\.\\d{1,6}\\.\\d{1,6}")) {
            return null;
        }
        String[] p = s.split("\\.");
        return new int[] {Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])};
    }

    /** True when the candidate is a release version above the current one. */
    public static boolean newer(String candidate, String current) {
        int[] a = parse(candidate);
        int[] b = parse(current);
        if (a == null || b == null) {
            return false;
        }
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) {
                return a[i] > b[i];
            }
        }
        return false;
    }

    /** Why this server cannot update itself, or empty when it can. */
    public String blocked() {
        if (parse(version) == null) {
            return "this is a development build, so it does not update itself";
        }
        if (Files.exists(Path.of("/.dockerenv")) || Files.exists(Path.of("/run/.containerenv"))) {
            return "running in a container: pull the new image and recreate the container instead";
        }
        if (agent.agentStatus() == null) {
            return "server control is not running; reinstall with the install command to set it up";
        }
        return "";
    }

    private String releasesUrl() {
        String u = Json.str(cfg(), "url", "").strip();
        return u.isEmpty() ? "https://api.github.com/repos/" + REPO + "/releases?per_page=20" : u;
    }

    private HttpResponse<InputStream> get(String url, String accept) throws IOException {
        try {
            HttpResponse<InputStream> r =
                    http.send(
                            HttpRequest.newBuilder(URI.create(url))
                                    .timeout(Duration.ofMinutes(10))
                                    .header("Accept", accept)
                                    .header("User-Agent", "JTAK-Server/" + version)
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            if (r.statusCode() != 200) {
                r.body().close();
                String where = url.startsWith("https://api.github.com/repos/" + REPO + "/") ? "github.com/" + REPO + "/releases" : url;
                throw new IOException(r.statusCode() == 404 ? "no published releases were found at " + where
                        : "the release server answered " + r.statusCode());
            }
            return r;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }

    /** Asks the release server for the newest stable release that has a program file. */
    public Release check() {
        try {
            Object parsed;
            try (InputStream in = get(releasesUrl(), "application/vnd.github+json").body()) {
                parsed = Json.parse(new String(in.readNBytes(4 << 20), java.nio.charset.StandardCharsets.UTF_8));
            }
            if (!(parsed instanceof List<?> list)) {
                throw new IOException("the release server sent something other than a release list");
            }
            Release best = null;
            for (Object o : list) {
                if (!(o instanceof Map<?, ?>)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> rel = (Map<String, Object>) o;
                String tag = Json.str(rel, "tag_name", "");
                if (Json.bool(rel, "draft", false) || Json.bool(rel, "prerelease", false) || parse(tag) == null) {
                    continue;
                }
                String v = tag.replaceFirst("^v", "");
                String jar = "";
                String sums = "";
                String signature = "";
                String program = ReleaseSignature.programName(v);
                for (Map<String, Object> a : Json.objects(rel, "assets")) {
                    String n = Json.str(a, "name", "");
                    if (n.equals(program)) {
                        jar = Json.str(a, "browser_download_url", "");
                    } else if (n.equals("SHA256SUMS")) {
                        sums = Json.str(a, "browser_download_url", "");
                    } else if (n.equals(program + ReleaseSignature.FILE_SUFFIX)) {
                        signature = Json.str(a, "browser_download_url", "");
                    }
                }
                if (!jar.isEmpty() && !sums.isEmpty() && (best == null || newer(v, best.version()))) {
                    best = new Release(v, Json.str(rel, "html_url", ""), Json.str(rel, "published_at", ""), jar, sums, signature);
                }
            }
            if (best == null) {
                throw new IOException("no release with a program file was found");
            }
            latest = best;
            error = "";
            return best;
        } catch (IOException | RuntimeException e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return latest;
        } finally {
            checked = Instant.now();
        }
    }

    /** Downloads the newest release, checks its checksum and version, and asks server control to install it. */
    public synchronized String install(String by) throws IOException {
        String why = blocked();
        if (!why.isEmpty()) {
            throw new IOException(why);
        }
        if (busy) {
            throw new IOException("an update is already being installed");
        }
        busy = true;
        try {
            Release r = check();
            if (r == null) {
                throw new IOException(error.isEmpty() ? "no release was found" : error);
            }
            if (!newer(r.version(), version)) {
                throw new IOException("already up to date");
            }
            String want = "";
            try (InputStream in = get(r.sumsUrl(), "application/octet-stream").body()) {
                for (String line :
                        new String(in.readNBytes(1 << 20), java.nio.charset.StandardCharsets.UTF_8)
                                .split("\n")) {
                    String[] p = line.strip().split("\\s+");
                    if (p.length == 2 && p[1].replaceFirst("^\\*", "").equals(ReleaseSignature.programName(r.version()))) {
                        want = p[0].toLowerCase(java.util.Locale.ROOT);
                    }
                }
            }
            if (!want.matches("[0-9a-f]{64}")) {
                throw new IOException("the release has no checksum for its program file");
            }
            if (r.signatureUrl().isEmpty()) {
                throw new IOException("release " + r.version() + " is not signed, so it was not installed");
            }
            String signature;
            try (InputStream in = get(r.signatureUrl(), "application/octet-stream").body()) {
                signature = new String(in.readNBytes(ReleaseSignature.MAX_FILE_BYTES), java.nio.charset.StandardCharsets.UTF_8).strip();
            }
            if (!ReleaseSignature.valid(releaseKey, r.version(), want, signature)) {
                throw new IOException("the signature of release " + r.version() + " is not from the JTAK release key, so it was not installed");
            }
            Files.createDirectories(agent.staged());
            Path tmp = Files.createTempFile(agent.staged(), ".download-", ".jar");
            String name;
            try {
                try (InputStream in = get(r.jarUrl(), "application/octet-stream").body();
                     var out = Files.newOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024];
                    long total = 0;
                    for (int n; (n = in.read(buf)) > 0; ) {
                        total += n;
                        if (total > MAX_JAR_BYTES) {
                            throw new IOException("the release program is larger than the limit");
                        }
                        out.write(buf, 0, n);
                    }
                }
                if (!Agent.sha256(tmp).equals(want)) {
                    throw new IOException("the downloaded program does not match the release checksum");
                }
                String got = Agent.jarVersion(tmp);
                if (!got.equals(r.version())) {
                    throw new IOException("the downloaded program reports version " + (got.isEmpty() ? "none" : got) + ", not " + r.version());
                }
                try (InputStream in = Files.newInputStream(tmp)) {
                    name = agent.stage(in, MAX_JAR_BYTES);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            agent.request("update", Json.map("file", name, "sha256", want, "version", r.version(), "signature", signature), by);
            LOG.info("update to " + r.version() + " downloaded, checked and handed to server control by " + by);
            return r.version();
        } catch (IOException e) {
            error = e.getMessage();
            throw e;
        } finally {
            busy = false;
        }
    }

    private boolean auto() {
        return Json.bool(cfg(), "auto", AUTO_BY_DEFAULT);
    }

    private int hour() {
        return (int) Json.num(cfg(), "hour", ANY_HOUR);
    }

    /** Checks for a newer release and, when automatic updates are on, installs it in the allowed hour. */
    public void job() throws IOException {
        Release r = check();
        if (r == null || !auto() || !newer(r.version(), version) || !blocked().isEmpty()) {
            return;
        }
        if (hour() == ANY_HOUR || LocalTime.now().getHour() == hour()) {
            install("automatic update");
        }
    }

    public Map<String, Object> status() {
        Release r = latest;
        Instant c = checked;
        return Json.map("current", version, "latest", r == null ? "" : r.version(), "url", r == null ? "" : r.url(),
                "published", r == null ? "" : r.published(), "checked", c == null ? "" : c.toString(), "error", error,
                "available", r != null && newer(r.version(), version), "blocked", blocked(), "busy", busy,
                "settings", Json.map("auto", auto(), "hour", hour()));
    }
}
