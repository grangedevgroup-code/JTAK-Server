package org.jtak.pluginhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.jtak.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tak.server.plugins.PluginInfo;
import tak.server.plugins.PluginLifecycle;
import tak.server.plugins.PluginResponse;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/** The loopback HTTP server JTAK forwards plugin data requests and manager actions to. */
public final class HttpApi {
    private static final String OFFICIAL_PREFIX = "/official/";
    private static final String SUBMIT = "/submit";
    private static final String SUBMIT_RESULT = "/submit/result";
    private static final Logger LOG = LoggerFactory.getLogger(HttpApi.class);
    private final Manager manager;
    private HttpServer server;

    public HttpApi(Manager manager) {
        this.manager = manager;
    }

    public void start(String addr) throws IOException {
        int i = addr.lastIndexOf(':');
        server =
                HttpServer.create(
                        new InetSocketAddress(
                                addr.substring(0, i), Integer.parseInt(addr.substring(i + 1))),
                        64);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
        LOG.info("plugin host listening on {}", addr);
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    static Map<String, Object> view(PluginInfo p) {
        return Json.map("id", String.valueOf(p.getId()), "name", p.getName(), "description", p.getDescription(),
                "className", p.getClassName(), "version", p.getVersion(), "tag", p.getTag(), "enabled", p.isEnabled(),
                "started", p.isStarted(), "exceptionMessage", p.getExceptionMessage(), "archiveEnabled", p.isArchiveEnabled(),
                "sender", p.isSender(), "receiver", p.isReceiver(), "interceptor", p.isInterceptor());
    }

    static Map<String, String> query(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String kv : raw.split("&")) {
            int e = kv.indexOf('=');
            String k = URLDecoder.decode(e < 0 ? kv : kv.substring(0, e), StandardCharsets.UTF_8);
            out.putIfAbsent(k, e < 0 ? "" : URLDecoder.decode(kv.substring(e + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getRawPath();
            String method = x.getRequestMethod();
            Map<String, String> q = query(x.getRequestURI().getRawQuery());
            if (path.equals("/") || path.isEmpty()) {
                page(x);
            } else if (path.equals("/official/info") && method.equals("GET")) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Manager.Loaded l : manager.all()) {
                    out.add(view(l.info));
                }
                send(x, 200, "application/json", Json.write(out));
            } else if (path.equals("/official/toggle") && method.equals("POST")) {
                if (!"true".equals(x.getRequestHeaders().getFirst("X-JTAK-Admin"))) {
                    send(x, 403, "text/plain", "administrator access is required");
                    return;
                }
                boolean on = "true".equalsIgnoreCase(q.getOrDefault("status", ""));
                String name = q.getOrDefault("name", "");
                int n = 0;
                for (Manager.Loaded l : manager.all()) {
                    if (name.isEmpty() || l.info.getClassName().equals(name) || l.info.getName().equals(name)) {
                        manager.setEnabled(l, on);
                        n++;
                    }
                }
                send(x, n == 0 ? 404 : 200, "application/json", Json.write(Json.map("changed", n)));
            } else if (path.startsWith(OFFICIAL_PREFIX) && (path.endsWith(SUBMIT) || path.endsWith(SUBMIT_RESULT))) {
                boolean result = path.endsWith(SUBMIT_RESULT);
                String name =
                        URLDecoder.decode(
                                path.substring(
                                        OFFICIAL_PREFIX.length(),
                                        path.length() - (result ? SUBMIT_RESULT : SUBMIT).length()),
                                StandardCharsets.UTF_8);
                submit(x, method, name, result, q);
            } else {
                send(x, 404, "text/plain", "not found");
            }
        } catch (RuntimeException e) {
            LOG.warn("request failed: {}", e.toString());
            send(x, 500, "text/plain", String.valueOf(e.getMessage()));
        } finally {
            x.close();
        }
    }

    private void submit(
            HttpExchange x, String method, String name, boolean result, Map<String, String> q)
            throws IOException {
        Manager.Loaded l = manager.find(name);
        if (l == null) {
            send(x, 404, "application/json", api("no plugin named " + name));
            return;
        }
        if (!l.info.isStarted() || l.plugin == null) {
            send(x, 400, "application/json", api(name + " is not running"));
            return;
        }
        PluginLifecycle p = l.plugin;
        String type = x.getRequestHeaders().getFirst("Content-Type");
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        switch (method) {
            case "PUT" -> {
                if (result) {
                    PluginResponse r = p.onSubmitDataWithResult(q, body, type);
                    if (r == null || r.getData() == null) {
                        send(x, r == null ? 500 : 400, "text/plain", r == null ? "result from plugin was null" : "result data from plugin was null");
                    } else {
                        send(x, 200, r.getContentType() == null ? "text/plain" : r.getContentType(), r.getData());
                    }
                } else {
                    p.onSubmitData(q, body, type);
                    send(x, 200, "application/json", api("data submitted to " + name));
                }
            }
            case "POST" -> {
                p.onUpdateData(q, body, type);
                send(x, 200, "application/json", api("data updated in " + name));
            }
            case "GET" -> {
                PluginResponse r = p.onRequestData(q, x.getRequestHeaders().getFirst("Accept"));
                if (r == null || r.getData() == null) {
                    send(x, 500, "text/plain", "error retrieving data from plugin");
                } else {
                    send(x, 200, r.getContentType() == null ? "text/plain" : r.getContentType(), r.getData());
                }
            }
            case "DELETE" -> {
                p.onDeleteData(q, type);
                send(x, 200, "application/json", api("data deleted from " + name));
            }
            default -> send(x, 405, "text/plain", "method not allowed");
        }
    }

    private static String api(String data) {
        return Json.write(Json.map("version", "3", "type", PluginInfo.class.getName(), "data", data));
    }

    private void page(HttpExchange x) throws IOException {
        StringBuilder b = new StringBuilder("<!DOCTYPE html><meta charset=utf-8><title>TAK Server plugins</title>"
                + "<style>body{font:14px sans-serif;margin:16px}table{border-collapse:collapse}td,th{border-bottom:1px solid #8884;padding:6px 10px;text-align:left}</style>"
                + "<h3>TAK Server plugins</h3><table><tr><th>Plugin<th>Class<th>Version<th>Kind<th>State</tr>");
        for (Manager.Loaded l : manager.all()) {
            PluginInfo p = l.info;
            List<String> kinds = new ArrayList<>();
            if (p.isInterceptor()) {
                kinds.add("interceptor");
            } else if (p.isSender()) {
                kinds.add("sender");
            }
            if (p.isReceiver()) {
                kinds.add("receiver");
            }
            String kind = String.join(", ", kinds);
            b.append("<tr><td>")
                    .append(esc(p.getName()))
                    .append("<td>")
                    .append(esc(p.getClassName()))
                    .append("<td>")
                    .append(esc(p.getVersion()))
                    .append("<td>")
                    .append(esc(kind))
                    .append("<td>")
                    .append(pluginState(p.isStarted(), p.isEnabled()))
                    .append(
                            p.getExceptionMessage() == null
                                    ? ""
                                    : " (" + esc(p.getExceptionMessage()) + ")")
                    .append("</tr>");
        }
        b.append("</table><p>Put plugin jars in the lib folder and settings in conf/plugins/CLASSNAME.yaml, then restart this plugin.</p>");
        send(x, 200, "text/html; charset=utf-8", b.toString());
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static void send(HttpExchange x, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
        if (b.length > 0) {
            try (OutputStream o = x.getResponseBody()) {
                o.write(b);
            }
        }
    }

    // The plugin's state as shown in the status table.
    private static String pluginState(boolean started, boolean enabled) {
        if (started) {
            return "Running";
        }
        if (enabled) {
            return "Stopped";
        }
        return "Disabled";
    }
}
