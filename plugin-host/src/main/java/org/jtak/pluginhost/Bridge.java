package org.jtak.pluginhost;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tak.server.plugins.Interceptor;
import tak.server.plugins.PluginLifecycle;

import java.io.IOException;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Connects the plugins to JTAK: routed messages in, intercepted messages through, sent messages out. */
public final class Bridge implements Host.Messenger {
    private static final int MAX_RETRY_DELAY_MS = 30_000;

    private static final int CONNECT_TIMEOUT_SECONDS = 15;
    private static final Logger LOG = LoggerFactory.getLogger(Bridge.class);
    public static final String ANON = "__ANON__";

    private final Jtak jtak;
    private final Manager manager;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean closed;
    private volatile WebSocket stream;
    private volatile WebSocket intercept;

    public Bridge(Jtak jtak, Manager manager) {
        this.jtak = jtak;
        this.manager = manager;
    }

    public void start() {
        Thread.ofVirtual().name("stream").start(() -> keep("/api/stream?format=full", this::onStream, ws -> stream = ws, () -> true));
        Thread.ofVirtual().name("intercept").start(() -> keep("/api/plugins/intercept?timeoutMs=2000", this::onIntercept,
                ws -> intercept = ws, () -> manager.anyStarted(Interceptor.class)));
    }

    public void close() {
        closed = true;
        for (WebSocket ws : new WebSocket[] {stream, intercept}) {
            if (ws != null) {
                ws.abort();
            }
        }
        pool.shutdownNow();
    }

    /** Keeps a WebSocket open while it is wanted, reconnecting with a growing delay. */
    private void keep(
            String path,
            Consumer<String> onText,
            Consumer<WebSocket> set,
            java.util.function.BooleanSupplier wanted) {
        long delay = 1000;
        while (!closed) {
            if (!wanted.getAsBoolean()) {
                sleep(1000);
                continue;
            }
            CompletableFuture<Void> done = new CompletableFuture<>();
            try {
                WebSocket ws =
                        jtak.http
                                .newWebSocketBuilder()
                                .header("Authorization", "Bearer " + jtak.token)
                                .buildAsync(jtak.ws(path), new Listener(onText, done))
                                .get(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                set.accept(ws);
                delay = 1000;
                while (!closed && !done.isDone()) {
                    if (!wanted.getAsBoolean()) {
                        ws.sendClose(WebSocket.NORMAL_CLOSURE, "not needed");
                        break;
                    }
                    try {
                        done.get(1, TimeUnit.SECONDS);
                    } catch (java.util.concurrent.TimeoutException e) {
                        continue;
                    } catch (java.util.concurrent.ExecutionException e) {
                        break;
                    }
                }
            } catch (Exception e) {
                LOG.debug("could not open {}: {}", path, e.toString());
            }
            set.accept(null);
            if (!closed) {
                sleep(delay);
                delay = Math.min(delay * 2, MAX_RETRY_DELAY_MS);
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Collects text frames into whole messages. */
    private static final class Listener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();
        private final Consumer<String> onText;
        private final CompletableFuture<Void> done;

        Listener(Consumer<String> onText, CompletableFuture<Void> done) {
            this.onText = onText;
            this.done = done;
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String s = buf.toString();
                buf.setLength(0);
                onText.accept(s);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            done.complete(null);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            done.completeExceptionally(error);
        }
    }

    private void onStream(String text) {
        try {
            Map<String, Object> v = Json.parseObject(text);
            String xml = Json.str(v, "xml", "");
            if (xml.isEmpty()) {
                return;
            }
            Message m = Convert.toMessage(xml, Json.strings(v, "groups"), "", Json.str(v, "from", ""));
            manager.deliver(m);
        } catch (RuntimeException e) {
            LOG.debug("skipped a message the plugins cannot read: {}", e.toString());
        }
    }

    private void onIntercept(String text) {
        pool.execute(() -> {
            Map<String, Object> v;
            try {
                v = Json.parseObject(text);
            } catch (RuntimeException e) {
                return;
            }
            long id = Json.num(v, "id", -1);
            String action = "keep";
            String out = "";
            try {
                String xml = Json.str(v, "xml", "");
                Message in = Convert.toMessage(xml, Json.strings(v, "groups"), "", Json.str(v, "source", ""));
                Message res = manager.intercept(in);
                if (res == null) {
                    action = "drop";
                } else if (!res.equals(in)) {
                    action = "replace";
                    out = Convert.toEvent(res).toXmlString();
                }
            } catch (RuntimeException e) {
                LOG.warn("interceptors failed on a message: {}", e.toString());
            }
            reply(Json.write(Json.map("id", id, "action", action, "xml", out)));
        });
    }

    private synchronized void reply(String text) {
        WebSocket ws = intercept;
        if (ws != null) {
            ws.sendText(text, true).join();
        }
    }

    /** Publishes a message a plugin sends, to its groups or to __ANON__ when it names none. */
    @Override
    public void send(PluginLifecycle plugin, Message message, String feedUuid) {
        List<String> groups = new ArrayList<>(message.getGroupsList());
        if (groups.isEmpty()) {
            groups.add(ANON);
        }
        CotEvent e = Convert.toEvent(message);
        Set<String> g = new LinkedHashSet<>(groups);
        StringBuilder q = new StringBuilder("/api/cot?groups=").append(Jtak.enc(String.join(",", g)));
        if (feedUuid != null && !feedUuid.isEmpty()) {
            q.append("&feed=").append(Jtak.enc(feedUuid));
        }
        try {
            jtak.ok("POST", q.toString(), "application/xml", e.toXmlString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            LOG.warn("{} could not send a message: {}", plugin == null ? "a plugin" : plugin.getClass().getName(), ex.getMessage());
        }
    }
}
