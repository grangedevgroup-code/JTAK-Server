package org.jtak.mqtt;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import static org.jtak.mqtt.Packets.encode;
import static org.jtak.mqtt.Packets.str;
import static org.jtak.mqtt.Packets.u16;

/** An MQTT 3.1.1 client for mqtt:// and mqtts:// brokers with QoS 0 publishing. */
public final class MqttClient implements AutoCloseable {
    private static final int ACK_TIMEOUT_MS = 15_000;

    private static final Logger LOG = Logger.getLogger(MqttClient.class.getName());
    // Standard MQTT ports without and with TLS.
    private static final int DEFAULT_PORT = 1883;
    private static final int DEFAULT_TLS_PORT = 8883;
    // Reads time out after two keep-alive periods.
    private static final int READ_TIMEOUT_MS_PER_KEEP_ALIVE_SECOND = 2000;
    private static final int MAX_PACKET_ID = 65535;
    private static final int ACK_WAIT_SECONDS = 20;
    private static final int KEEP_ALIVE_SECONDS = 60;
    private static final Map<Integer, String> REFUSED = Map.of(1, "unsupported protocol version", 2, "client id rejected",
            3, "server unavailable", 4, "bad user name or password", 5, "not authorized");

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();
    public final BlockingQueue<Packets.Message> messages = new ArrayBlockingQueue<>(1024);
    private final Map<Integer, CompletableFuture<byte[]>> acks = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger();
    private final CompletableFuture<String> done = new CompletableFuture<>();
    private final int keepAlive;

    private MqttClient(Socket socket, int keepAlive) throws IOException {
        this.socket = socket;
        this.in = new BufferedInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
        this.keepAlive = keepAlive;
    }

    /** Connects and signs in, failing with the broker's reason when it refuses. */
    public static MqttClient connect(String url, String clientId, String user, String pass) throws IOException {
        return connect(url, clientId, user, pass, (SSLSocketFactory) SSLSocketFactory.getDefault(), ACK_TIMEOUT_MS);
    }

    // A socket that also checks that the certificate names the broker it connects to.
    private static SSLSocket verifying(SSLSocketFactory secure) throws IOException {
        SSLSocket s = (SSLSocket) secure.createSocket();
        SSLParameters p = s.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");
        s.setSSLParameters(p);
        return s;
    }

    static MqttClient connect(String url, String clientId, String user, String pass, SSLSocketFactory secure, int answerTimeoutMs)
            throws IOException {
        URI u;
        try {
            u = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IOException("mqtt: invalid broker URL");
        }
        if (u.getHost() == null) {
            throw new IOException("mqtt: invalid broker URL");
        }
        if (u.getRawUserInfo() != null) {
            String[] ui = u.getRawUserInfo().split(":", 2);
            if (user == null || user.isEmpty()) {
                user = URLDecoder.decode(ui[0], StandardCharsets.UTF_8);
            }
            if ((pass == null || pass.isEmpty()) && ui.length > 1) {
                pass = URLDecoder.decode(ui[1], StandardCharsets.UTF_8);
            }
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme();
        boolean tls = switch (scheme) {
            case "mqtt", "tcp" -> false;
            case "mqtts", "ssl", "tls" -> true;
            default -> throw new IOException("mqtt: unsupported scheme " + scheme + " (use mqtt:// or mqtts://)");
        };
        int port = u.getPort();
        if (port <= 0) {
            port = tls ? DEFAULT_TLS_PORT : DEFAULT_PORT;
        }
        Socket s = tls ? verifying(secure) : new Socket();
        MqttClient c;
        try {
            s.connect(new InetSocketAddress(u.getHost(), port), org.jtak.net.Ports.CONNECT_TIMEOUT_MS);
            s.setSoTimeout(answerTimeoutMs);
            if (s instanceof SSLSocket ss) {
                ss.startHandshake();
            }
            c = new MqttClient(s, KEEP_ALIVE_SECONDS);
            int flags = 0x02;
            java.io.ByteArrayOutputStream payload = new java.io.ByteArrayOutputStream();
            payload.writeBytes(str(clientId));
            if (user != null && !user.isEmpty()) {
                flags |= 0x80;
                payload.writeBytes(str(user));
                if (pass != null && !pass.isEmpty()) {
                    flags |= 0x40;
                    payload.writeBytes(str(pass));
                }
            }
            c.write(
                    encode(
                            Packets.CONNECT,
                            0,
                            str("MQTT"),
                            new byte[] {4, (byte) flags},
                            u16(c.keepAlive),
                            payload.toByteArray()));
            Packets.Packet p = Packets.read(c.in, 1024);
            if (p.kind() != Packets.CONNACK || p.body().length < 2) {
                throw new IOException("mqtt: malformed packet");
            }
            int code = p.body()[1] & 0xff;
            if (code != 0) {
                throw new IOException("mqtt: connection refused: " + REFUSED.getOrDefault(code, "code " + code));
            }
            s.setSoTimeout(c.keepAlive * READ_TIMEOUT_MS_PER_KEEP_ALIVE_SECOND);
        } catch (IOException e) {
            s.close();
            throw e;
        }
        Thread.ofPlatform().daemon().name("mqtt-client").start(c::readLoop);
        Thread.ofPlatform().daemon().name("mqtt-ping").start(c::pingLoop);
        return c;
    }

    private void write(byte[] p) throws IOException {
        synchronized (writeLock) {
            out.write(p);
            out.flush();
        }
    }

    private void fail(String why) {
        done.complete(why);
        acks.values().forEach(ack -> ack.completeExceptionally(new IOException(why)));
        try {
            socket.close();
        } catch (IOException e) {
            LOG.log(Level.FINEST, "mqtt close failed", e);
        }
    }

    public boolean isClosed() {
        return done.isDone();
    }

    /** Why the connection ended, once it has. */
    public String error() {
        return done.getNow("");
    }

    public void subscribe(String... filters) throws IOException {
        int id = nextId.updateAndGet(v -> v >= MAX_PACKET_ID ? 1 : v + 1);
        CompletableFuture<byte[]> ack = new CompletableFuture<>();
        acks.put(id, ack);
        try {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            b.writeBytes(u16(id));
            for (String f : filters) {
                b.writeBytes(str(f));
                b.write(0);
            }
            write(encode(Packets.SUBSCRIBE, 2, b.toByteArray()));
            byte[] codes = ack.get(ACK_WAIT_SECONDS, TimeUnit.SECONDS);
            for (int i = 0; i < codes.length; i++) {
                if ((codes[i] & 0xff) == 0x80) {
                    throw new IOException("mqtt: subscription to " + filters[Math.min(i, filters.length - 1)] + " refused");
                }
            }
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("mqtt: the connection ended before the broker answered: " + error());
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IOException("mqtt: no acknowledgement from the broker");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        } finally {
            acks.remove(id);
        }
    }

    public void publish(String topic, byte[] payload) throws IOException {
        if (!Packets.validTopic(topic)) {
            throw new IOException("mqtt: invalid topic " + topic);
        }
        write(Packets.publish(topic, payload));
    }

    private void pingLoop() {
        try {
            while (!isClosed()) {
                Thread.sleep(keepAlive * 500L);
                write(encode(Packets.PINGREQ, 0));
            }
        } catch (IOException e) {
            fail(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void readLoop() {
        try {
            while (!isClosed()) {
                Packets.Packet p = Packets.read(in, 1 << 20);
                switch (p.kind()) {
                    case Packets.PUBLISH -> {
                        int qos = p.flags() >> 1 & 3;
                        Packets.Reader r = new Packets.Reader(p.body());
                        String topic = r.string();
                        int id = qos > 0 ? r.u16() : 0;
                        if (qos == 1) {
                            write(encode(Packets.PUBACK, 0, u16(id)));
                        } else if (qos == 2) {
                            write(encode(Packets.PUBREC, 0, u16(id)));
                        }
                        messages.offer(new Packets.Message(topic, r.rest(), ""));
                    }
                    case Packets.PUBREL -> write(encode(Packets.PUBCOMP, 0, u16(new Packets.Reader(p.body()).u16())));
                    case Packets.SUBACK, Packets.UNSUBACK, Packets.PUBACK -> {
                        Packets.Reader r = new Packets.Reader(p.body());
                        CompletableFuture<byte[]> a = acks.get(r.u16());
                        if (a != null) {
                            a.complete(r.rest());
                        }
                    }
                    default -> {
                    }
                }
            }
        } catch (IOException e) {
            fail(e.getMessage() == null ? "the broker closed the connection" : e.getMessage());
        }
    }

    @Override
    public void close() {
        try {
            write(encode(Packets.DISCONNECT, 0));
        } catch (IOException e) {
            fail("closed");
        }
        fail("closed");
    }
}
