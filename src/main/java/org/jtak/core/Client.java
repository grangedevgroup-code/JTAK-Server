package org.jtak.core;

import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.util.Interruptible;
import org.jtak.util.Numbers;
import org.jtak.util.Outbox;
import org.jtak.util.Xml;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One connected TAK client with a bounded send queue drained by its own writer thread. */
public final class Client {
    private static final Duration QUEUE_WAIT = Duration.ofSeconds(30);
    private static final Duration SWITCH_WAIT = Duration.ofSeconds(5);
    private static final Logger LOG = Logger.getLogger(Client.class.getName());
    private static final AtomicLong IDS = new AtomicLong();
    private static final Message SWITCH_TO_PROTO = Message.server(new CotEvent());

    /** Where a client's messages go. */
    public interface MessageSink {
        void write(Message m, boolean protobuf) throws IOException;

        void flush() throws IOException;

        void close();
    }

    /** Where a client's messages go as the bytes that TAK devices read. */
    public interface Sink extends MessageSink {
        void write(byte[] data, boolean protobuf) throws IOException;

        @Override
        default void write(Message m, boolean protobuf) throws IOException {
            write(protobuf ? m.protoFrame() : m.xml(), protobuf);
        }
    }

    /** For a client that only stands for where events come from. */
    public static final Sink NOWHERE = new Sink() {
        @Override
        public void write(byte[] data, boolean protobuf) {
            // Nothing is listening.
        }

        @Override
        public void flush() {
            // Nothing was written.
        }

        @Override
        public void close() {
            // Nothing is open.
        }
    };

    /** A geographic subscription filter sent by the client. */
    public record Box(double minLat, double minLon, double maxLat, double maxLon) {
        boolean contains(double lat, double lon) {
            return lat >= minLat && lat <= maxLat && lon >= minLon && lon <= maxLon;
        }
    }

    /** The areas a device wants events from, and whether it still wants the positions of all other devices. */
    public record AreaFilter(List<Box> boxes, boolean allDevices) {
        /** Reads a geospatialFilter element, which has no areas when it is missing. */
        public static AreaFilter read(Xml filter) {
            List<Box> boxes = new ArrayList<>();
            if (filter == null) {
                return new AreaFilter(boxes, false);
            }
            for (Xml b : filter.all("boundingBox")) {
                boxes.add(new Box(Numbers.decimal(b.attr("minLatitude")), Numbers.decimal(b.attr("minLongitude")),
                        Numbers.decimal(b.attr("maxLatitude")), Numbers.decimal(b.attr("maxLongitude"))));
            }
            return new AreaFilter(boxes, filter.attr("filterTAKClients").equalsIgnoreCase("false"));
        }

        boolean wants(CotEvent e) {
            return !e.type.startsWith("a-") || allDevices && Broker.isSa(e) || boxes.stream().anyMatch(b -> b.contains(e.lat, e.lon));
        }
    }

    public final String id = Long.toString(IDS.incrementAndGet());
    public final String kind;
    public final String remote;
    public final Instant connected = Instant.now();
    private volatile Identity identity;
    private final MessageSink sink;
    private final Outbox<Message> outbox;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean writerStarted = new AtomicBoolean();
    private volatile boolean protobuf;
    private final List<Runnable> onClose = new ArrayList<>();

    /** Serial of the client certificate, in hex, for connections that presented one. */
    public volatile String certSerial = "";
    public volatile String uid = "";
    public volatile String callsign = "";
    public volatile String type = "";
    public volatile String team = "";
    public volatile String role = "";
    public volatile String takv = "";
    public volatile String battery = "";
    public volatile Instant lastSeen = Instant.now();
    public volatile boolean incognito;
    /** Set for connections from another server, whose events count as relayed contacts. */
    public volatile boolean relay;
    /** The flow tag added to everything sent on this connection, or null for ordinary clients. */
    public volatile String flowKey;
    public volatile AreaFilter geoFilter;
    public final AtomicLong received = new AtomicLong();
    public final AtomicLong sent = new AtomicLong();
    public final AtomicLong dropped = new AtomicLong();
    /** The direct messages that this device may not have. */
    final Unconfirmed unconfirmed = new Unconfirmed();
    /** Other UIDs relayed through this connection, such as devices behind a mesh gateway. */
    public final Map<String, String> relayed = new ConcurrentHashMap<>();

    public Client(String kind, String remote, Identity identity, MessageSink sink, int queueLength) {
        this.kind = kind;
        this.remote = remote;
        this.identity = Objects.requireNonNull(identity, "identity");
        this.sink = sink;
        this.outbox = new Outbox<>(queueLength);
    }

    public Identity identity() {
        return identity;
    }

    /** The callsign, uid, user, address and connection kind that identify this client in log lines. */
    public String describe() {
        return "callsign=" + callsign + " uid=" + uid + " user=" + identity.name() + " remote=" + remote + " kind=" + kind;
    }

    public void identity(Identity id) {
        identity = Objects.requireNonNull(id, "identity");
    }

    public boolean isProtobuf() {
        return protobuf;
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** Adds a callback that runs once when the client closes. */
    public void onClose(Runnable r) {
        synchronized (onClose) {
            if (!closed.get()) {
                onClose.add(r);
                return;
            }
        }
        r.run();
    }

    /** Starts the writer thread. */
    public void start() {
        if (writerStarted.compareAndSet(false, true)) {
            Thread.ofVirtual().name("client-writer-" + id).start(Interruptible.loop(this::writeLoop));
        }
    }

    /** False for a source of events that has no way back, such as a UDP port. */
    boolean canReceive() {
        return sink != NOWHERE;
    }

    // Whether a message to this recipient is for this device itself, and not for one behind it.
    boolean isNamedBy(CotEvent.Dest to) {
        return to.uid.isEmpty() ? to.callsign.equals(callsign) : to.uid.equals(uid);
    }

    // True for connections to other servers, which need an event's routing to deliver it on their side.
    public boolean linksServers() {
        return relay || kind.equals("federate") || kind.equals("cluster");
    }

    /** Queues a message and returns false when it had to be dropped. */
    public boolean send(Message m) {
        if (closed.get()) {
            return false;
        }
        if (!outbox.offer(m)) {
            dropped.incrementAndGet();
            return false;
        }
        return true;
    }

    /** Queues a switch to TAK protocol framing after everything already queued. */
    public void switchToProtobuf() {
        if (!Interruptible.succeeded(() -> outbox.offer(SWITCH_TO_PROTO, SWITCH_WAIT))) {
            close();
        }
    }

    private void writeLoop() throws InterruptedException {
        try {
            while (!closed.get()) {
                Message m = outbox.poll(QUEUE_WAIT);
                if (m == null) {
                    continue;
                }
                do {
                    if (m == SWITCH_TO_PROTO) {
                        sink.flush();
                        protobuf = true;
                    } else {
                        String key = flowKey;
                        sink.write(key == null ? m : m.withFlowTag(key), protobuf);
                        unconfirmed.written(m.event.uid, Instant.now());
                        sent.incrementAndGet();
                    }
                    m = outbox.poll();
                } while (m != null);
                sink.flush();
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "write to client failed, closing it: " + describe(), e);
        } finally {
            close();
        }
    }

    public void close() {
        if (closed.compareAndSet(false, true)) {
            sink.close();
            outbox.close();
            List<Runnable> callbacks;
            synchronized (onClose) {
                callbacks = List.copyOf(onClose);
                onClose.clear();
            }
            callbacks.forEach(Runnable::run);
        }
    }

    /** True when the client's geographic filter lets this position through. */
    public boolean wants(Message m) {
        AreaFilter filter = geoFilter;
        return filter == null || filter.wants(m.event);
    }
}
