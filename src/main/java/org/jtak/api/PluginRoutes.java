package org.jtak.api;

import java.net.URLEncoder;
import org.jtak.auth.Identity;
import org.jtak.core.Broker;
import org.jtak.core.Client;
import org.jtak.core.ServerPlugins;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.http.WebSocket;
import org.jtak.store.Collection;
import org.jtak.util.Apk;
import org.jtak.util.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.PUBLIC;
import static org.jtak.api.Api.SIGNED_IN;
import static org.jtak.api.Api.USER;

/** Server plugin management, plugin web pages, message interceptors and the ATAK plugin update repository. */
final class PluginRoutes {
    private static final int REQUEST_TIMEOUT_SECONDS = 30;
    private static final int UPLOAD_TIMEOUT_SECONDS = 120;
    // Interceptors answer within 250 ms unless the request asks for another wait, from 1 ms to 5 s.
    private static final long DEFAULT_INTERCEPT_MS = 250;
    private static final long MAX_INTERCEPT_MS = 5000;
    private static final int COPY_BUFFER_BYTES = 65536;
    private static final Logger LOG = Logger.getLogger(PluginRoutes.class.getName());
    private static final String LOCAL_ONLY = "server plugins can only be added, changed or removed on the server itself, "
            + "with the jtak plugin command or by editing plugins.json in the data folder";
    private static final Set<String> HOP = Set.of("connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length", "expect");

    private final Api api;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Interceptors interceptors = new Interceptors();
    private Collection repo;

    PluginRoutes(Api api) {
        this.api = api;
    }

    private ServerPlugins plugins() {
        return api.server.plugins;
    }

    private synchronized Collection repo() throws IOException {
        if (repo == null) {
            repo = api.server.store("atak-plugins.jsonl");
        }
        return repo;
    }

    private Path repoDir() {
        return api.server.dataDir.resolve("atak-plugins");
    }

    void register(Router r) {
        r.add("GET", "/api/server-plugins", ADMIN, q -> Response.json(plugins().status()));
        r.add("GET", "/api/server-plugins/{name}/logs", ADMIN, q -> {
            List<String> lines = plugins().logs(q.param("name"));
            return lines == null ? Response.json(404, Json.map("error", "no server plugin named " + q.param("name")))
                    : Response.json(lines);
        });
        r.add("POST", "/api/server-plugins/{name}/{action}", ADMIN, this::action);
        r.add("PUT", "/api/server-plugins/{name}/settings", ADMIN, this::settings);
        r.add("PUT", "/api/server-plugins/{name}", ADMIN, q -> Response.json(403, Json.map("error", LOCAL_ONLY)));
        r.add("DELETE", "/api/server-plugins/{name}", ADMIN, q -> Response.json(403, Json.map("error", LOCAL_ONLY)));
        r.add("GET", "/api/plugin-pages", SIGNED_IN, q -> Response.json(plugins().pages(Api.who(q).admin())));
        r.add("*", "/plugins/{name}", PUBLIC, q -> q.target.split("\\?", 2)[0].endsWith("/")
                ? proxy(q, q.param("name"), "") : Response.redirect("/plugins/" + q.param("name") + "/"));
        r.add("*", "/plugins/{name}/{rest*}", PUBLIC, q -> proxy(q, q.param("name"), rawRest(q)));

        for (String p : List.of("all", "all/started", "started", "enabled")) {
            r.add("GET", "/Marti/api/plugins/info/" + p, SIGNED_IN, this::martiInfo);
        }
        for (String p : List.of("all/started", "started", "enabled")) {
            r.add("POST", "/Marti/api/plugins/info/" + p, ADMIN, this::martiToggle);
        }
        r.add("POST", "/Marti/api/plugins/info/archive", ADMIN, q -> Response.apiResult("java.lang.Boolean", false));
        for (String m : List.of("GET", "POST", "PUT", "DELETE")) {
            r.add(m, "/Marti/api/plugins/{name}/submit", PUBLIC, q -> submit(q, q.param("name"), "submit"));
        }
        r.add("PUT", "/Marti/api/plugins/{name}/submit/result", PUBLIC, q -> submit(q, q.param("name"), "submit/result"));

        r.add("GET", "/api/plugins/intercept", SIGNED_IN, this::intercept);

        r.add("GET", "/api/plugins", ADMIN, q -> Response.json(repoList()));
        r.add("POST", "/api/plugins", ADMIN, this::upload);
        r.add("DELETE", "/api/plugins/{id}", ADMIN, this::deleteApk);
        r.add("GET", "/api/packages", USER, q -> Response.json(repoList()));
        r.add("GET", "/api/packages/product.infz", USER, q -> productInfz(""));
        r.add("GET", "/api/packages/product.inf", USER, q -> productInf(""));
        r.add("GET", "/api/packages/repositories.inf", USER, q -> repositories());
        r.add("GET", "/api/packages/{atak}/product.infz", USER, q -> productInfz(q.param("atak")));
        r.add("GET", "/api/packages/{atak}/product.inf", USER, q -> productInf(q.param("atak")));
        r.add("GET", "/api/packages/{atak}/{file}", USER, q -> repoFile(q.param("atak"), q.param("file")));
    }

    /** The path after /plugins/name/, as the client sent it, with its trailing slash kept. */
    private static String rawRest(Request q) {
        String target = q.target;
        int qm = target.indexOf('?');
        String path = qm < 0 ? target : target.substring(0, qm);
        String prefix = "/plugins/" + q.param("name") + "/";
        return path.startsWith(prefix) ? path.substring(prefix.length()) : q.param("rest");
    }

    private Response action(Request q) {
        String name = q.param("name");
        if (!plugins().exists(name)) {
            return Response.json(404, Json.map("error", "no server plugin named " + name));
        }
        boolean ok = switch (q.param("action")) {
            case "enable" -> plugins().setEnabled(name, true);
            case "disable" -> plugins().setEnabled(name, false);
            case "restart" -> plugins().restart(name);
            default -> throw new HttpException(404, "unknown action " + q.param("action"));
        };
        LOG.info("server plugin " + q.param("action") + " " + name + " by " + Api.who(q).name());
        return Response.json(Json.map("ok", ok));
    }

    private Response settings(Request q) throws IOException {
        String err = plugins().saveSettings(q.param("name"), Json.parseObject(q.bodyText()));
        if (err != null) {
            return Response.json(err.startsWith("no server plugin") ? 404 : 400, Json.map("error", err));
        }
        LOG.info("server plugin settings changed for " + q.param("name") + " by " + Api.who(q).name());
        return Response.json(Json.map("ok", true));
    }

    private Response martiInfo(Request q) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> st : plugins().status()) {
            out.add(Json.map("name", st.get("name"), "description", Json.str(st, "description", ""),
                    "className", st.get("name"), "version", Json.str(st, "version", ""), "tag", "",
                    "enabled", st.get("enabled"), "started", "running".equals(st.get("state")),
                    "exceptionMessage", st.get("lastExit"), "archiveEnabled", false));
        }
        for (Map<String, Object> p : hostedPlugins()) {
            out.add(p);
        }
        return Response.apiResult("PluginInfo", out);
    }

    /** Running JTAK plugins that host official TAK Server plugins. */
    private List<ServerPlugins.Def> pluginHosts() {
        List<ServerPlugins.Def> out = new ArrayList<>();
        for (String n : plugins().names()) {
            ServerPlugins.Def d = plugins().def(n);
            if (d != null && plugins().enabled(d) && Json.bool(plugins().manifest(d), "takPluginHost", false)
                    && !plugins().httpAddr(n).isEmpty()) {
                out.add(d);
            }
        }
        return out;
    }

    /** Calls a plugin host's own loopback API. */
    private HttpResponse<String> hostCall(
            ServerPlugins.Def d, String method, String path, boolean admin) throws IOException {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://" + plugins().httpAddr(d.name()) + path))
                        .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                        .method(method, HttpRequest.BodyPublishers.noBody());
        if (admin) {
            b.header("X-JTAK-Admin", "true");
        }
        try {
            return HOST_HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    private static final HttpClient HOST_HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** The official plugins each plugin host reports, in the plugin manager's format. */
    private List<Map<String, Object>> hostedPlugins() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ServerPlugins.Def d : pluginHosts()) {
            try {
                HttpResponse<String> r = hostCall(d, "GET", "/official/info", false);
                if (r.statusCode() == 200 && Json.parse(r.body()) instanceof List<?> l) {
                    for (Object o : l) {
                        if (o instanceof Map<?, ?>) {
                            out.add(Json.parseObject(Json.write(o)));
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                LOG.finest("plugin host " + d.name() + " did not answer");
            }
        }
        return out;
    }

    /** Sends a data request to the JTAK plugin of that name, or else to the host running that official plugin. */
    private Response submit(Request q, String name, String rest) throws Exception {
        if (plugins().def(name) != null) {
            return proxy(q, name, rest);
        }
        for (ServerPlugins.Def d : pluginHosts()) {
            for (Map<String, Object> p : hostedPlugins()) {
                if (name.equals(Json.str(p, "className", "")) || name.equals(Json.str(p, "name", ""))) {
                    return proxy(
                            q,
                            d.name(),
                            "official/"
                                    + URLEncoder.encode(
                                            Json.str(p, "className", name), StandardCharsets.UTF_8)
                                    + "/"
                                    + rest);
                }
            }
        }
        return Response.json(404, Json.map("error", "no such plugin"));
    }

    private Response martiToggle(Request q) {
        boolean on = "true".equalsIgnoreCase(q.query("status", ""));
        String name = q.query("name", "");
        boolean found = false;
        for (String n : plugins().names()) {
            if (name.isEmpty() || n.equalsIgnoreCase(name)) {
                plugins().setEnabled(n, on);
                found = true;
            }
        }
        for (ServerPlugins.Def d : pluginHosts()) {
            if (found && !name.isEmpty()) {
                break;
            }
            try {
                HttpResponse<String> r = hostCall(d, "POST", "/official/toggle?status=" + on + "&name="
                        + URLEncoder.encode(name, StandardCharsets.UTF_8), true);
                found |= r.statusCode() == 200;
            } catch (IOException e) {
                LOG.finest("plugin host " + d.name() + " did not answer");
            }
        }
        if (!found && !name.isEmpty()) {
            return Response.json(404, Json.map("version", "3", "type", "java.lang.Boolean", "data", false));
        }
        return Response.apiResult("java.lang.Boolean", true);
    }

    // True when a path has a dot folder, also when its dots or slashes are percent encoded any number of times.
    static boolean leavesFolder(String path) {
        String p = path;
        for (int i = 0; i <= path.length() && p.contains("%"); i++) {
            String next = p.replaceAll("(?i)%25", "%").replaceAll("(?i)%2e", ".").replaceAll("(?i)%2f", "/").replaceAll("(?i)%5c", "/");
            if (next.equals(p)) {
                break;
            }
            p = next;
        }
        return List.of(p.replace('\\', '/').split("/")).stream().anyMatch(s -> s.equals(".") || s.equals(".."));
    }

    /** Passes a request to a plugin's own web server with the caller's identity in headers. */
    private Response proxy(Request q, String name, String rest) throws Exception {
        ServerPlugins.Def def = plugins().def(name);
        if (def == null || !plugins().enabled(def)) {
            return Response.json(404, Json.map("error", "no such plugin"));
        }
        Map<String, Object> man = plugins().manifest(def);
        if (!Json.bool(man, "http", false)) {
            return Response.json(404, Json.map("error", "the plugin has no web interface"));
        }
        if (leavesFolder(rest)) {
            return Response.json(400, Json.map("error", "the address may not contain . or .. as a folder"));
        }
        boolean open = Json.bool(man, "public", false) && (rest.equals("public") || rest.startsWith("public/"));
        if (!open) {
            Response denied = api.guard(q, Json.bool(man, "adminOnly", false) ? ADMIN : SIGNED_IN);
            if (denied != null) {
                return denied;
            }
        }
        String addr = plugins().httpAddr(def.name());
        if (addr.isEmpty()) {
            return Response.json(503, Json.map("error", "the plugin is not running"));
        }
        String uri = "http://" + addr + "/" + rest + (q.rawQuery == null || q.rawQuery.isEmpty() ? "" : "?" + q.rawQuery);
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create(uri))
                        .timeout(Duration.ofSeconds(UPLOAD_TIMEOUT_SECONDS));
        for (Map.Entry<String, String> h : q.headers().entrySet()) {
            String k = h.getKey();
            if (HOP.contains(k) || k.equals("cookie") || k.equals("authorization") || k.equals("x-csrf-token")
                    || k.startsWith("x-jtak-") || k.startsWith("x-golangtakserver-") || k.startsWith("sec-websocket")) {
                continue;
            }
            try {
                b.header(k, h.getValue());
            } catch (IllegalArgumentException e) {
                LOG.finest("header not forwarded: " + k);
            }
        }
        String base = "/plugins/" + def.name() + "/";
        b.header("X-JTAK-Base", base).header("X-GolangTAKServer-Base", base);
        b.header("X-Forwarded-For", q.remote).header("X-Forwarded-Proto", q.secure ? "https" : "http");
        Identity id = Api.who(q);
        if (id != null && !id.anonymous()) {
            String groups = String.join(",", id.inGroups());
            for (String p : List.of("X-JTAK-", "X-GolangTAKServer-")) {
                b.header(p + "User", id.name()).header(p + "Admin", String.valueOf(id.admin())).header(p + "Groups", groups);
            }
        }
        boolean hasBody = !q.method.equals("GET") && !q.method.equals("HEAD") && !q.method.equals("DELETE");
        b.method(
                q.method,
                hasBody
                        ? HttpRequest.BodyPublishers.ofInputStream(q::bodyStream)
                        : HttpRequest.BodyPublishers.noBody());
        HttpResponse<InputStream> resp;
        try {
            resp = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            return Response.json(502, Json.map("error", "the plugin did not answer"));
        }
        Response out = new Response(resp.statusCode());
        resp.headers().map().forEach((k, v) -> {
            String lk = k.toLowerCase(Locale.ROOT);
            if (!HOP.contains(lk) && !lk.equals("set-cookie") && !lk.equals(":status") && !v.isEmpty()) {
                out.header(k, String.join(", ", v));
            }
        });
        if (resp.headers().firstValue("x-frame-options").isEmpty()) {
            out.header("X-Frame-Options", "SAMEORIGIN");
        }
        InputStream body = resp.body();
        out.writer = os -> {
            try (body) {
                body.transferTo(os);
            }
        };
        return out;
    }

    private Response intercept(Request q) {
        Identity id = Api.who(q);
        boolean plugin = id.name().startsWith("plugin-") && plugins().exists(id.name().substring(7))
                && id.name().equalsIgnoreCase(ServerPlugins.user(id.name().substring(7)))
                && "token".equals(id.via());
        if (!id.admin() && !plugin) {
            return Response.json(403, Json.map("error", "only server plugins and administrators can intercept messages"));
        }
        long timeout =
                Math.clamp(
                        org.jtak.api.MartiRoutes.parseLong(
                                q.query("timeoutMs", ""), DEFAULT_INTERCEPT_MS),
                        1,
                        MAX_INTERCEPT_MS);
        List<String> types = new ArrayList<>();
        for (String t : q.query("types", "").split(",")) {
            if (!t.isBlank()) {
                types.add(t.strip());
            }
        }
        return WebSocket.accept(q, null, 8 << 20, ws -> {
            Interceptor i = new Interceptor(id.name(), types, timeout, ws);
            interceptors.add(i);
            LOG.info("message interceptor attached for " + id.name());
            try {
                WebSocket.Message m;
                while ((m = ws.read()) != null) {
                    if (!m.text()) {
                        continue;
                    }
                    Map<String, Object> v;
                    try {
                        v = Json.parseObject(m.asText());
                    } catch (RuntimeException e) {
                        continue;
                    }
                    CompletableFuture<Map<String, Object>> f = i.pending.get(Json.num(v, "id", -1));
                    if (f != null) {
                        f.complete(v);
                    }
                }
            } finally {
                interceptors.remove(i);
                LOG.info("message interceptor detached for " + id.name());
            }
        });
    }

    /** One attached interceptor connection. */
    static final class Interceptor {
        final String name;
        final List<String> types;
        final long timeout;
        final WebSocket ws;
        final Map<Long, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
        final AtomicLong next = new AtomicLong();

        Interceptor(String name, List<String> types, long timeout, WebSocket ws) {
            this.name = name;
            this.types = types;
            this.timeout = timeout;
            this.ws = ws;
        }

        boolean wants(String type) {
            if (types.isEmpty()) {
                return true;
            }
            for (String t : types) {
                if (t.endsWith("*")
                        ? type.startsWith(t.substring(0, t.length() - 1))
                        : type.equals(t) || type.startsWith(t + "-")) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Asks each attached interceptor in turn to keep, drop or replace an event. */
    final class Interceptors implements Broker.Interceptor {
        private final List<Interceptor> list = new CopyOnWriteArrayList<>();

        void add(Interceptor i) {
            list.add(i);
            api.server.broker.setInterceptor(this);
        }

        void remove(Interceptor i) {
            list.remove(i);
            if (list.isEmpty()) {
                api.server.broker.setInterceptor(null);
            }
        }

        @Override
        public CotEvent filter(Client from, CotEvent e) {
            CotEvent cur = e;
            for (Interceptor i : list) {
                if (i.ws.isClosed() || !i.wants(cur.type)) {
                    continue;
                }
                long id = i.next.incrementAndGet();
                CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
                i.pending.put(id, f);
                try {
                    List<String> groups =
                            from == null || from.identity() == null
                                    ? List.of()
                                    : new ArrayList<>(from.identity().inGroups());
                    i.ws.sendText(Json.write(Json.map("id", id, "xml", cur.toXmlString(), "type", cur.type,
                            "uid", cur.uid, "source", from == null || from.uid == null ? "" : from.uid, "groups", groups)));
                    Map<String, Object> v = f.get(i.timeout, TimeUnit.MILLISECONDS);
                    String action = Json.str(v, "action", "").toLowerCase(Locale.ROOT);
                    if (action.equals("drop")) {
                        return null;
                    }
                    if (action.equals("replace")) {
                        try {
                            cur = CotEvent.parse(Json.str(v, "xml", "").getBytes(StandardCharsets.UTF_8));
                        } catch (RuntimeException ex) {
                            LOG.warning("interceptor " + i.name + " returned invalid CoT; keeping the original");
                        }
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return cur;
                } catch (Exception ex) {
                    LOG.finest("interceptor " + i.name + " did not answer in time");
                } finally {
                    i.pending.remove(id);
                }
            }
            return cur;
        }
    }

    private List<Map<String, Object>> repoList() throws IOException {
        List<Map<String, Object>> out = new ArrayList<>(repo().values());
        out.sort((a, b) -> Json.str(a, "name", "").compareToIgnoreCase(Json.str(b, "name", "")));
        return out;
    }

    /** Publishes an APK to the update repository that ATAK reads, replacing an older copy of the same package. */
    private Response upload(Request q) throws Exception {
        SyncRoutes.Upload up = SyncRoutes.openUpload(q);
        Files.createDirectories(repoDir());
        Path tmp = Files.createTempFile(repoDir(), "upload", ".apk");
        try {
            Received apk = receive(up.in(), tmp);
            String hash = apk.sha256();
            Apk.Info meta = Apk.read(tmp);
            String pkg = first(q.query("package", ""), meta.packageName());
            if (pkg.isEmpty() || !pkg.matches("[A-Za-z0-9_.]{1,200}")) {
                throw new HttpException(400, "could not read the package name from the APK; pass ?package=");
            }
            String file = apkName(first(q.query("file", ""), up.filename()), pkg);
            String atak = q.query("atakVersion", "");
            if (!atak.isEmpty() && !atak.matches("[A-Za-z0-9._-]{1,64}")) {
                throw new HttpException(400, "bad atakVersion");
            }
            Files.move(tmp, repoDir().resolve(hash + ".apk"), StandardCopyOption.REPLACE_EXISTING);
            if (meta.icon() != null && meta.icon().length > 8) {
                Files.write(repoDir().resolve(hash + ".png"), meta.icon());
            }
            String id = UUID.randomUUID().toString();
            Map<String, Object> old = null;
            for (Map<String, Object> m : repo().values()) {
                if (Json.str(m, "package", "").equals(pkg) && Json.str(m, "atakVersion", "").equals(atak)) {
                    id = Json.str(m, "id", id);
                    old = m;
                }
            }
            Map<String, Object> rec = describe(q, meta);
            rec.putAll(Json.map("id", id, "package", pkg, "file", file, "hash", hash, "size", apk.size(), "atakVersion", atak));
            if (Json.str(rec, "name", "").isEmpty()) {
                rec.put("name", file.substring(0, file.length() - ".apk".length()));
            }
            repo().put(id, rec);
            if (old != null && !Json.str(old, "hash", "").equals(hash)) {
                dropBlob(Json.str(old, "hash", ""));
            }
            LOG.info("plugin " + pkg + " " + rec.get("version") + " published to the update repository");
            return Response.json(rec);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** An uploaded file's SHA-256 and size in bytes. */
    private record Received(String sha256, long size) {
    }

    private Received receive(InputStream source, Path target) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long total = 0;
        long limit = (long) api.config().maxUploadMB << 20;
        try (InputStream in = new DigestInputStream(source, md); OutputStream os = Files.newOutputStream(target)) {
            byte[] buf = new byte[COPY_BUFFER_BYTES];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > limit) {
                    throw new HttpException(413, "the APK is larger than the upload limit");
                }
                os.write(buf, 0, n);
            }
        }
        return new Received(HexFormat.of().formatHex(md.digest()), total);
    }

    private static String apkName(String wanted, String packageName) {
        String file = first(SyncRoutes.safeName(wanted), packageName + ".apk").replaceAll("[,\\s]+", "_");
        return file.toLowerCase(Locale.ROOT).endsWith(".apk") ? file : file + ".apk";
    }

    /** The listing fields that come from the request, or from the APK where the request leaves them out. */
    private static Map<String, Object> describe(Request q, Apk.Info meta) {
        boolean isPlugin = meta.packageName().isEmpty() || !meta.pluginApi().isEmpty();
        return Json.map(
                "id", "",
                "platform", first(q.query("platform", ""), "Android"),
                "type", first(q.query("type", ""), isPlugin ? "plugin" : "app"),
                "package", "",
                "name", first(q.query("name", ""), meta.label()),
                "version", first(q.query("version", ""), meta.versionName(), "1.0"),
                "revision", first(q.query("revision", ""), meta.versionCode(), "1"),
                "file", "",
                "hash", "",
                "size", 0L,
                "description", q.query("description", ""),
                "osRequired", first(q.query("osRequired", ""), meta.minSdk()),
                "takPrereq", first(q.query("takPrereq", ""), meta.pluginApi()),
                "atakVersion", "",
                "enrollment", "true".equals(q.query("enrollment", "")),
                "connection", "true".equals(q.query("connection", "")),
                "updated", Instant.now().toString());
    }

    private static String first(String... v) {
        for (String s : v) {
            if (s != null && !s.isBlank()) {
                return s.strip();
            }
        }
        return "";
    }

    private Response deleteApk(Request q) throws IOException {
        Map<String, Object> rec = repo().get(q.param("id"));
        if (rec == null) {
            return Response.json(404, Json.map("error", "no such plugin"));
        }
        repo().delete(q.param("id"));
        dropBlob(Json.str(rec, "hash", ""));
        return Response.json(Json.map("ok", true));
    }

    private void dropBlob(String hash) throws IOException {
        if (!hash.matches("[0-9a-f]{64}")) {
            return;
        }
        for (Map<String, Object> m : repo().values()) {
            if (hash.equals(Json.str(m, "hash", ""))) {
                return;
            }
        }
        Files.deleteIfExists(repoDir().resolve(hash + ".apk"));
        Files.deleteIfExists(repoDir().resolve(hash + ".png"));
    }

    /** The icon path inside product.infz for a published APK, or empty when it has none. */
    private String iconPath(Map<String, Object> m) {
        String hash = Json.str(m, "hash", "");
        return hash.matches("[0-9a-f]{64}") && Files.exists(repoDir().resolve(hash + ".png")) ? "icons/" + hash + ".png" : "";
    }

    /** The plugins for one ATAK version, or all when the version is empty. */
    private List<Map<String, Object>> forAtak(String atak) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : repoList()) {
            String v = Json.str(m, "atakVersion", "");
            if (atak.isEmpty() || v.isEmpty() || v.equals(atak)) {
                out.add(m);
            }
        }
        return out;
    }

    /** ATAK's product.inf listing, one comma separated line per APK. */
    byte[] productInfBytes(String atak) throws IOException {
        StringBuilder b = new StringBuilder();
        for (Map<String, Object> m : forAtak(atak)) {
            List<String> cols = List.of(first(Json.str(m, "platform", ""), "Android"), first(Json.str(m, "type", ""), "plugin"),
                    Json.str(m, "package", ""), Json.str(m, "name", ""), Json.str(m, "version", ""),
                    first(Json.str(m, "revision", ""), "1"), Json.str(m, "file", ""), iconPath(m),
                    first(Json.str(m, "description", ""), Json.str(m, "name", "")),
                    Json.str(m, "hash", ""), Json.str(m, "osRequired", ""), Json.str(m, "takPrereq", ""),
                    String.valueOf(Json.num(m, "size", 0)));
            List<String> clean = new ArrayList<>();
            for (String c : cols) {
                clean.add(c.replaceAll("[\\r\\n]+", " ").replace(',', ';').strip());
            }
            b.append(String.join(",", clean)).append('\n');
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    private Response productInf(String atak) throws IOException {
        return Response.bytes(200, "text/plain; charset=utf-8", productInfBytes(atak));
    }

    private Response productInfz(String atak) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(buf)) {
            z.putNextEntry(new ZipEntry("product.inf"));
            z.write(productInfBytes(atak));
            z.closeEntry();
            Set<String> done = new java.util.HashSet<>();
            for (Map<String, Object> m : forAtak(atak)) {
                String icon = iconPath(m);
                if (!icon.isEmpty() && done.add(icon)) {
                    z.putNextEntry(new ZipEntry(icon));
                    z.write(Files.readAllBytes(repoDir().resolve(icon.substring(6))));
                    z.closeEntry();
                }
            }
        }
        return Response.bytes(200, "application/zip", buf.toByteArray());
    }

    private Response repositories() throws IOException {
        Set<String> versions = new LinkedHashSet<>();
        for (Map<String, Object> m : repoList()) {
            String v = Json.str(m, "atakVersion", "");
            if (!v.isEmpty()) {
                versions.add(v);
            }
        }
        if (versions.isEmpty()) {
            return Response.empty(404);
        }
        return Response.text(200, String.join("\n", versions) + "\n");
    }

    /** Serves an APK by its file name, or null when the repository has no such file. */
    Response repoFile(String atak, String name) throws IOException {
        for (Map<String, Object> m : forAtak(atak)) {
            if (Json.str(m, "file", "").equals(name)) {
                Path p = repoDir().resolve(Json.str(m, "hash", "") + ".apk");
                if (Files.exists(p)) {
                    return Response.file(p, "application/vnd.android.package-archive").attachment(name);
                }
            }
        }
        return Response.text(404, "no package with that name in the repository");
    }

    /** APKs marked for enrollment or connection profiles that changed after the cutoff, as package entries. */
    List<Packages.Entry> profileApks(boolean enrollment, Instant cutoff) throws IOException {
        List<Packages.Entry> out = new ArrayList<>();
        for (Map<String, Object> m : repoList()) {
            if (!Json.bool(m, enrollment ? "enrollment" : "connection", false)) {
                continue;
            }
            if (cutoff != null) {
                try {
                    if (!Instant.parse(Json.str(m, "updated", "")).isAfter(cutoff)) {
                        continue;
                    }
                } catch (java.time.format.DateTimeParseException e) {
                    LOG.finest("plugin record without a time");
                }
            }
            Path p = repoDir().resolve(Json.str(m, "hash", "") + ".apk");
            if (Files.exists(p)) {
                out.add(new Packages.Entry("apks/" + Json.str(m, "file", "plugin.apk"), Files.readAllBytes(p)));
            }
        }
        return out;
    }
}
