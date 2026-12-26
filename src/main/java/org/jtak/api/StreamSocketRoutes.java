package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.http.WebSocket;
import org.jtak.proto.TakProto;
import org.jtak.util.Failures;
import org.jtak.util.Json;
import org.jtak.util.Outbox;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.jtak.api.Api.SIGNED_IN;
import static org.jtak.api.Api.USER;

/** CoT over WebSockets: the TAK protocol endpoint and a live message feed for plugins and the dashboard. */
final class StreamSocketRoutes {
    private static final Logger LOG = Logger.getLogger(StreamSocketRoutes.class.getName());
    private static final int MAX_WAITING = 1024;
    private static final Duration LONGEST_WAIT = Duration.ofSeconds(1);

    private final Api api;

    StreamSocketRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/takproto/1", USER, this::takProto);
        r.add("GET", "/api/stream", SIGNED_IN, this::stream);
    }

    /** A TAK client that sends and receives TAK protobuf messages over a WebSocket. */
    private Response takProto(Request q) {
        Identity id = Api.who(q);
        int max = api.config().maxMessageBytes;
        String remote = q.remote;
        String serial = q.clientCert == null ? "" : q.clientCert.getSerialNumber().toString(16);
        return api.sockets.acceptDevice(q, max, ws -> {
            AtomicInteger ending = new AtomicInteger(WebSocket.CLOSE_TRY_AGAIN_LATER);
            Client c = new Client("websocket", remote, id, new Client.Sink() {
                @Override
                public void write(byte[] data, boolean protobuf) throws IOException {
                    ws.sendBinary(data);
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                    ws.close(ending.get());
                }
            }, api.config().queueLength);
            c.certSerial = serial;
            c.switchToProtobuf();
            if (!api.server.broker.register(c)) {
                return;
            }
            ending.set(WebSocket.CLOSE_NORMAL);
            // The account may have changed after its groups were read and before the broker knew the connection.
            if (api.sockets.hasOtherRights(id, serial)) {
                c.close();
                return;
            }
            try {
                WebSocket.Message m;
                while ((m = ws.read()) != null) {
                    if (m.text()) {
                        ws.close(WebSocket.CLOSE_UNSUPPORTED_DATA);
                        break;
                    }
                    for (CotEvent e : decode(m.data(), max)) {
                        api.server.broker.receive(c, e);
                    }
                }
            } finally {
                c.close();
            }
        });
    }

    /** Reads the events in one WebSocket message, which may be a bare TAK message, framed messages or XML. */
    static java.util.List<CotEvent> decode(byte[] data, int max) {
        java.util.List<CotEvent> out = new ArrayList<>();
        if (data.length == 0) {
            return out;
        }
        try {
            if ((data[0] & 0xff) != StreamReader.MAGIC && data[0] != '<') {
                CotEvent e = TakProto.decode(data).event();
                if (e != null) {
                    out.add(e);
                }
                return out;
            }
            StreamReader r = new StreamReader(new ByteArrayInputStream(data), max);
            if ((data[0] & 0xff) == StreamReader.MAGIC) {
                r.useProtobuf();
            }
            StreamReader.Frame f;
            while ((f = r.next()) != null) {
                CotEvent e = f.protobuf() ? TakProto.decode(f.data()).event() : CotEvent.parse(f.data());
                if (e != null) {
                    out.add(e);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.fine("dropped a malformed WebSocket message: " + Failures.reason(e));
        }
        return out;
    }

    /** Sends every routed message the user may see, as JSON or with ?format=xml as CoT XML. */
    private Response stream(Request q) {
        Identity id = Api.who(q);
        String format = q.query("format", "");
        return api.sockets.accept(q, 64 << 10, ws -> {
            Outbox<Message> outbox = new Outbox<>(MAX_WAITING);
            Consumer<Message> tap = m -> {
                if (m.visibleTo(id)) {
                    outbox.offer(m);
                }
            };
            api.server.broker.addListener(tap);
            try {
                ws.converse(ignored -> { }, () -> {
                    Message m = outbox.poll(LONGEST_WAIT);
                    return m == null ? null : written(m, format);
                });
            } finally {
                api.server.broker.removeListener(tap);
                outbox.close();
            }
        });
    }

    private static String written(Message m, String format) {
        return format.equals("xml") ? new String(m.xml(), java.nio.charset.StandardCharsets.UTF_8) : Json.write(view(m, format.equals("full")));
    }

    static Map<String, Object> view(Message m, boolean full) {
        CotEvent e = m.event;
        Map<String, Object> v = Json.map("uid", e.uid, "type", e.type, "how", e.how, "callsign", e.callsign(),
                "lat", e.lat, "lon", e.lon, "hae", e.hae == CotEvent.UNKNOWN ? null : e.hae,
                "time", CotEvent.fmtTime(e.time), "stale", CotEvent.fmtTime(e.stale),
                "groups", new ArrayList<>(m.groups), "from", m.from == null ? "" : m.from.uid);
        if (full) {
            v.put("xml", new String(m.xml(), java.nio.charset.StandardCharsets.UTF_8));
        }
        return v;
    }
}
