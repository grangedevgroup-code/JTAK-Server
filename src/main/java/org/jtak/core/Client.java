package org.jtak.core;

import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.util.Numbers;
import org.jtak.util.Xml;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One connected TAK client with a bounded send queue drained by its own writer thread. */
public final class Client {
    private static final int QUEUE_WAIT_SECONDS = 30;
    private static final Logger LOG = Logger.getLogger(Client.class.getName());
    private static final AtomicLong IDS = new AtomicLong();
    private static final Object SWITCH_TO_PROTO = new Object();

    /** Where a client's bytes go. */
    public interface Sink {
        void write(byte[] data, boolean protobuf) throws IOException;

        /** Writes one routed message, which a federate link encodes its own way. */
        default void write(Message m, boolean protobuf) throws IOException {
            write(protobuf ? m.protoFrame() : m.xml(), protobuf);
        }

        void flush() throws IOException;

        void close();
    }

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
    private final Sink sink;
    private final BlockingQueue<Object> queue;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean writerStarted = new AtomicBoolean();
    private volatile boolean protobuf;
    private final java.util.List<Runnable> onClose = new java.util.concurrent.CopyOnWriteArrayList<>();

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
    /** Other UIDs relayed through this connection, such as devices behind a mesh gateway. */
    public final Map<String, String> relayed = new ConcurrentHashMap<>();

    public Client(String kind, String remote, Identity identity, Sink sink, int queueLength) {
        this.kind = kind;
        this.remote = remote;
        this.identity = identity;
        this.sink = sink;
        this.queue = new ArrayBlockingQueue<>(queueLength);
    }

    public Identity identity() {
        return identity;
    }

    /** The callsign, uid, user, address and connection kind that identify this client in log lines. */
    public String describe() {
        Identity who = identity;
        String user = who == null ? "" : who.name();
        return "callsign=" + callsign + " uid=" + uid + " user=" + user + " remote=" + remote + " kind=" + kind;
    }

    public void identity(Identity id) {
        identity = id;
    }

    public boolean isProtobuf() {
        return protobuf;
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** Adds a callback that runs once when the client closes. */
    public void onClose(Runnable r) {
        onClose.add(r);
    }

    /** Starts the writer thread. */
    public void start() {
        if (writerStarted.compareAndSet(false, true)) {
            Thread.ofVirtual().name("client-writer-" + id).start(this::writeLoop);
        }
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
        if (!queue.offer(m)) {
            dropped.incrementAndGet();
            return false;
        }
        return true;
    }

    /** Queues a switch to TAK protocol framing after everything already queued. */
    public void switchToProtobuf() {
        try {
            if (!queue.offer(SWITCH_TO_PROTO, 5, TimeUnit.SECONDS)) {
                close();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close();
        }
    }

    private void writeLoop() {
        try {
            while (!closed.get()) {
                Object item = queue.poll(QUEUE_WAIT_SECONDS, TimeUnit.SECONDS);
                if (item == null) {
                    continue;
                }
                do {
                    if (item == SWITCH_TO_PROTO) {
                        sink.flush();
                        protobuf = true;
                    } else {
                        Message m = (Message) item;
                        String key = flowKey;
                        sink.write(key == null ? m : m.withFlowTag(key), protobuf);
                        sent.incrementAndGet();
                    }
                    item = queue.poll();
                } while (item != null);
                sink.flush();
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "write to client failed, closing it: " + describe(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            close();
        }
    }

    public void close() {
        if (closed.compareAndSet(false, true)) {
            sink.close();
            queue.clear();
            for (Runnable r : onClose) {
                r.run();
            }
        }
    }

    /** True when the client's geographic filter lets this position through. */
    public boolean wants(Message m) {
        AreaFilter filter = geoFilter;
        return filter == null || filter.wants(m.event);
    }

    public int queued() {
        return queue.size();
    }
}
