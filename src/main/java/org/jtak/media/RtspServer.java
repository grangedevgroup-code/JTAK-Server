package org.jtak.media;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jtak.auth.SignIn;
import org.jtak.net.ConnectionGuard;
import org.jtak.util.Closing;
import org.jtak.util.Interruptible;
import org.jtak.util.MemoryBudget;

/** An RTSP (RFC 2326) server that takes published streams with ANNOUNCE and RECORD and plays them to readers. */
public final class RtspServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(RtspServer.class.getName());
    private static final int MAX_HEADER_BYTES = 64 << 10;
    private static final int MAX_BODY_BYTES = 256 << 10;
    private static final int MAX_HEADERS = 100;
    private static final String METHODS = "OPTIONS, DESCRIBE, ANNOUNCE, SETUP, PLAY, RECORD, PAUSE, GET_PARAMETER, SET_PARAMETER, TEARDOWN";
    private static final SecureRandom RANDOM = new SecureRandom();
    // RTSP status codes, which follow HTTP's and add a few for sessions and transports.
    private static final int OK = 200;
    private static final int BAD_REQUEST = 400;
    private static final int UNAUTHORIZED = 401;
    private static final int FORBIDDEN = 403;
    private static final int NOT_FOUND = 404;
    private static final int METHOD_NOT_ALLOWED = 405;
    private static final int NOT_ENOUGH_BANDWIDTH = 453;
    private static final int SESSION_NOT_FOUND = 454;
    private static final int NOT_VALID_IN_STATE = 455;
    private static final int UNSUPPORTED_TRANSPORT = 461;
    private static final int SERVER_ERROR = 500;
    private static final int UNAVAILABLE = 503;
    private static final Map<Integer, String> REASONS = Map.ofEntries(
            Map.entry(OK, "OK"),
            Map.entry(BAD_REQUEST, "Bad Request"),
            Map.entry(UNAUTHORIZED, "Unauthorized"),
            Map.entry(FORBIDDEN, "Forbidden"),
            Map.entry(NOT_FOUND, "Not Found"),
            Map.entry(METHOD_NOT_ALLOWED, "Method Not Allowed"),
            Map.entry(NOT_ENOUGH_BANDWIDTH, "Not Enough Bandwidth"),
            Map.entry(SESSION_NOT_FOUND, "Session Not Found"),
            Map.entry(NOT_VALID_IN_STATE, "Method Not Valid in This State"),
            Map.entry(UNSUPPORTED_TRANSPORT, "Unsupported Transport"),
            Map.entry(SERVER_ERROR, "Internal Server Error"),
            Map.entry(UNAVAILABLE, "Service Unavailable"));
    private static final int UDP_PACKET_BYTES = 65536;
    // An interleaved packet names its channel in one byte.
    private static final int MAX_CHANNEL = 255;
    private static final Duration LONGEST_QUIET = Duration.ofSeconds(1);
    // A player needs one session for each stream it shows.
    private static final int MAX_SESSIONS_PER_CONNECTION = 32;
    private static final int LINE_START_BYTES = 128;

    /** Thrown by an authorizer when the client must sign in. */
    public static final class Unauthorized extends Exception {
        public Unauthorized() {
            super("sign in required");
        }
    }

    /** Thrown by an authorizer when the signed-in user may not do this. */
    public static final class Forbidden extends Exception {
        public Forbidden() {
            super("forbidden");
        }
    }

    /** Decides who may publish or read a path. */
    public interface Auth {
        SignIn check(String user, String pass, boolean publish, String path, String remote)
                throws Unauthorized, Forbidden;
    }

    public final Registry registry;
    public volatile Auth auth;
    public volatile int idleSeconds = 120;
    public volatile int maxConns = 500;
    // Caps connections and closes those that stall before they are ready.
    public volatile ConnectionGuard guard = ConnectionGuard.uncapped();

    private final Set<Conn> conns = ConcurrentHashMap.newKeySet();
    private final Map<SocketAddress, Route> udpPubs = new ConcurrentHashMap<>();
    private final AtomicInteger active = new AtomicInteger();
    private final List<ServerSocket> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private DatagramSocket udpRtp;
    private DatagramSocket udpRtcp;
    private Thread rtpReader;
    private Thread rtcpReader;
    private int rtpPort;
    private volatile boolean closed;

    record Route(Session sess, int track, boolean rtcp) {
    }

    static final class SessTrack {
        boolean tcp;
        int[] channels = {-1, -1};
        InetSocketAddress clientRtp;
        InetSocketAddress clientRtcp;
    }

    static final class Session {
        final String id;
        final Conn conn;
        String path = "";
        boolean publish;
        Sdp.Description desc;
        final Map<Integer, SessTrack> tracks = new LinkedHashMap<>();
        volatile Registry.Stream stream;
        volatile Registry.Subscriber sub;
        String user = "";
        volatile boolean playing;

        Session(String id, Conn conn) {
            this.id = id;
            this.conn = conn;
        }
    }

    record Request(String method, String url, Map<String, String> header, byte[] body) {
        String get(String k) {
            return header.getOrDefault(k.toLowerCase(Locale.ROOT), "");
        }
    }

    public RtspServer(Registry registry) {
        this.registry = registry;
    }

    /** Opens the RTP and RTCP UDP ports for clients that do not interleave over TCP. */
    public void listenUdp(String host, int port) throws IOException {
        if (port <= 0) {
            return;
        }
        if (port % 2 != 0) {
            throw new IOException("the RTP port must be even, not " + port);
        }
        DatagramSocket rtp = new DatagramSocket(org.jtak.net.Ports.address(host, port));
        try {
            rtp.setReceiveBufferSize(4 << 20);
            udpRtcp = new DatagramSocket(org.jtak.net.Ports.address(host, port + 1));
        } catch (IOException e) {
            rtp.close();
            throw e;
        }
        udpRtp = rtp;
        rtpPort = port;
        rtpReader = Thread.ofPlatform().daemon().name("rtsp-udp-rtp").start(() -> readUdp(udpRtp, false));
        rtcpReader = Thread.ofPlatform().daemon().name("rtsp-udp-rtcp").start(() -> readUdp(udpRtcp, true));
    }

    private void readUdp(DatagramSocket s, boolean rtcp) {
        org.jtak.net.Datagrams.serve(s, UDP_PACKET_BYTES, "the video port", p -> {
            Route r = udpPubs.get(p.getSocketAddress());
            if (r != null) {
                r.sess.stream.write(new Packet(r.track, rtcp, java.util.Arrays.copyOf(p.getData(), p.getLength())));
            }
        });
    }

    /** Accepts RTSP connections on this address until closed. */
    public int listen(String host, int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        org.jtak.net.Ports.bind(ss, org.jtak.net.Ports.address(host, port), 0, "RTSP video");
        listeners.add(ss);
        Thread.ofPlatform().daemon().name("rtsp-accept-" + ss.getLocalPort()).start(() -> accept(ss));
        return ss.getLocalPort();
    }

    private void accept(ServerSocket ss) {
        guard.accept(ss, "RTSP port " + ss.getLocalPort(), Thread.ofPlatform().daemon().name("rtsp-conn"), s -> {
            Conn c = new Conn(s);
            // Listed before the check, so that a server that closes meanwhile still finds it.
            conns.add(c);
            if (active.incrementAndGet() > maxConns || closed) {
                conns.remove(c);
                active.decrementAndGet();
                Closing.quietly(s);
                return;
            }
            c.serve();
        });
    }

    /** Ends the connections of signed-in viewers whom the test, given a user name and a stream path, no longer lets watch. */
    public void dropViewers(java.util.function.BiPredicate<String, String> mayWatch) {
        for (Conn c : conns) {
            for (Session s : c.sessions.values()) {
                if (!s.publish && !s.user.isEmpty() && !mayWatch.test(s.user, s.path)) {
                    Closing.quietly(c.socket);
                    break;
                }
            }
        }
    }

    /** Ends the connections of a user who signed in before the last change to the account. */
    public void dropOutdated(String user) {
        conns.stream().filter(c -> c.signIn.isOutdated(user)).forEach(c -> Closing.quietly(c.socket));
    }

    @Override
    public void close() {
        closed = true;
        for (ServerSocket l : listeners) {
            Closing.quietly(() -> guard.stop(l));
        }
        for (Conn c : conns) {
            Closing.quietly(c.socket);
        }
        if (udpRtp != null) {
            org.jtak.net.Datagrams.stop(udpRtp, rtpReader);
            org.jtak.net.Datagrams.stop(udpRtcp, rtcpReader);
        }
    }

    static String newId() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    static String readLine(InputStream in, int[] total) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(LINE_START_BYTES);
        while (true) {
            int c = in.read();
            if (c < 0) {
                throw new EOFException();
            }
            if (++total[0] > MAX_HEADER_BYTES) {
                throw new IOException("rtsp header too large");
            }
            if (c == '\n') {
                String s = b.toString(StandardCharsets.UTF_8);
                return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
            }
            b.write(c);
        }
    }

    static Request readRequest(InputStream in, MemoryBudget.Room memory) throws IOException {
        int[] total = {0};
        String first = "";
        while (first.isEmpty()) {
            first = readLine(in, total);
        }
        Map<String, String> h = new HashMap<>();
        for (String line; !(line = readLine(in, total)).isEmpty(); ) {
            if (h.size() == MAX_HEADERS) {
                throw new IOException("too many rtsp headers");
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                h.put(line.substring(0, colon).strip().toLowerCase(Locale.ROOT), line.substring(colon + 1).strip());
            }
        }
        String[] f = first.trim().split("\\s+");
        if (f.length != 3 || !f[2].startsWith("RTSP/")) {
            throw new IOException("bad rtsp request line");
        }
        byte[] body = new byte[0];
        String cl = h.get("content-length");
        if (cl != null) {
            int n;
            try {
                n = Integer.parseInt(cl.strip());
            } catch (NumberFormatException e) {
                throw new IOException("bad rtsp content length");
            }
            if (n < 0 || n > MAX_BODY_BYTES) {
                throw new IOException("bad rtsp content length");
            }
            body = memory.read(in, n);
            if (body.length != n) {
                throw new EOFException();
            }
        }
        return new Request(f[0].toUpperCase(Locale.ROOT), f[1], h, body);
    }

    /** A port or channel pair such as 5000-5001, or -1 -1 when either number is outside 0 to 65535. */
    static int[] parseRange(String v) {
        String[] p = v.split("-", 2);
        try {
            int a = Integer.parseInt(p[0].strip());
            int b = a + 1;
            if (p.length > 1) {
                try {
                    b = Integer.parseInt(p[1].strip());
                } catch (NumberFormatException e) {
                    b = a + 1;
                }
            }
            return a > org.jtak.net.Ports.MAX_PORT
                            || b < 0
                            || b > org.jtak.net.Ports.MAX_PORT
                    ? new int[] {-1, -1}
                    : new int[] {a, b};
        } catch (NumberFormatException e) {
            return new int[] {-1, -1};
        }
    }

    /** The first unicast RTP transport a client offers, as tcp flag, channels, client ports and record mode. */
    static Object[] parseTransport(String v) {
        for (String opt : v.split(",")) {
            String[] parts = opt.strip().split(";", -1);
            String proto = parts[0].toUpperCase(Locale.ROOT);
            if (!proto.startsWith("RTP/AVP")) {
                continue;
            }
            boolean tcp = proto.endsWith("/TCP");
            int[] ch = {-1, -1};
            int[] ports = {0, 0};
            boolean multicast = false;
            for (int i = 1; i < parts.length; i++) {
                String[] kv = parts[i].split("=", 2);
                String val = kv.length > 1 ? kv[1] : "";
                switch (kv[0].strip().toLowerCase(Locale.ROOT)) {
                    case "interleaved" -> ch = parseRange(val);
                    case "client_port" -> ports = parseRange(val);
                    case "multicast" -> multicast = true;
                    default -> {
                    }
                }
            }
            if (!multicast) {
                return new Object[] {tcp, ch, ports};
            }
        }
        return null;
    }

    static String urlPath(String raw) {
        try {
            URI u = URI.create(raw);
            return Registry.trimSlashes(u.isOpaque() ? u.getRawSchemeSpecificPart() : u.getRawPath());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String[] splitControl(String p) {
        int i = p.lastIndexOf('/');
        if (i >= 0) {
            String last = p.substring(i + 1);
            if (last.startsWith("track") || last.startsWith("streamid=") || last.startsWith("stream=")) {
                return new String[] {p.substring(0, i), last};
            }
        }
        return new String[] {p, ""};
    }

    static byte[] interleaved(int ch, byte[] data) {
        byte[] out = new byte[4 + data.length];
        out[0] = '$';
        out[1] = (byte) ch;
        out[2] = (byte) (data.length >> 8);
        out[3] = (byte) data.length;
        System.arraycopy(data, 0, out, 4, data.length);
        return out;
    }

    /** One client connection with its RTSP sessions. */
    final class Conn {
        final Socket socket;
        final Object writeLock = new Object();
        OutputStream out;
        volatile SignIn signIn = SignIn.NOBODY;
        Sdp.Description announce;
        String annPath = "";
        final Map<String, Session> sessions = new ConcurrentHashMap<>();
        final Map<Integer, Route> channels = new ConcurrentHashMap<>();

        private final MemoryBudget.Holding memory;

        Conn(Socket socket) {
            this.socket = socket;
            this.memory = MemoryBudget.SERVER.holdingOfStranger(() -> Closing.quietly(socket));
        }

        void serve() {
            try (memory) {
                socket.setSoTimeout(idleSeconds * 1000);
                socket.setTcpNoDelay(true);
                BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), ConnectionGuard.BUFFER_BYTES);
                out = new BufferedOutputStream(socket.getOutputStream(), ConnectionGuard.BUFFER_BYTES);
                while (!socket.isClosed()) {
                    in.mark(1);
                    int b = in.read();
                    if (b < 0) {
                        return;
                    }
                    guard.heardFrom(socket);
                    if (b == '$') {
                        int ch = in.read();
                        int hi = in.read();
                        int lo = in.read();
                        if (lo < 0) {
                            return;
                        }
                        byte[] data = in.readNBytes(hi << 8 | lo);
                        Route r = channels.get(ch);
                        if (r != null) {
                            r.sess.stream.write(new Packet(r.track, r.rtcp, data));
                        }
                        continue;
                    }
                    in.reset();
                    Request req = readRequest(in, memory);
                    guard.ready(socket);
                    handle(req);
                    memory.holdOne(0);
                }
            } catch (SocketException | EOFException e) {
                LOG.finest("rtsp connection ended");
            } catch (IOException | RuntimeException e) {
                LOG.log(Level.FINE, "rtsp connection failed", e);
            } finally {
                for (Session s : sessions.values()) {
                    closeSession(s);
                }
                Closing.quietly(socket);
                conns.remove(this);
                active.decrementAndGet();
            }
        }

        void write(byte[] b, boolean flush) throws IOException {
            synchronized (writeLock) {
                out.write(b);
                if (flush) {
                    out.flush();
                }
            }
        }

        void respond(Request req, int status, Map<String, String> h, byte[] body) throws IOException {
            StringBuilder b = new StringBuilder("RTSP/1.0 ").append(status).append(' ')
                    .append(REASONS.getOrDefault(status, "Error")).append("\r\nCSeq: ").append(req.get("cseq"))
                    .append("\r\nServer: JTAK Server\r\nDate: ")
                    .append(DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC))).append("\r\n");
            if (h != null) {
                for (Map.Entry<String, String> e : h.entrySet()) {
                    b.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            if (body != null) {
                b.append("Content-Length: ").append(body.length).append("\r\n");
            }
            b.append("\r\n");
            synchronized (writeLock) {
                out.write(b.toString().getBytes(StandardCharsets.UTF_8));
                if (body != null) {
                    out.write(body);
                }
                out.flush();
            }
        }

        /** Checks the client's sign-in for a path, answering 401 or 403 and returning false when it may not go on. */
        boolean authorize(Request req, boolean publish, String path) throws IOException {
            Auth a = auth;
            if (a == null) {
                return true;
            }
            String user = "";
            String pass = "";
            String h = req.get("authorization");
            if (h.regionMatches(true, 0, "basic ", 0, 6)) {
                try {
                    String dec = new String(Base64.getDecoder().decode(h.substring(6).strip()), StandardCharsets.UTF_8);
                    int c = dec.indexOf(':');
                    if (c >= 0) {
                        user = dec.substring(0, c);
                        pass = dec.substring(c + 1);
                    }
                } catch (IllegalArgumentException e) {
                    LOG.finest("bad rtsp basic auth");
                }
            }
            try {
                SignIn who = a.check(user, pass, publish, path, org.jtak.util.Hosts.remoteOf(socket));
                if (!who.user().isEmpty()) {
                    signIn = who;
                    guard.signedIn(socket);
                    memory.signedIn();
                }
                return true;
            } catch (Unauthorized e) {
                respond(req, UNAUTHORIZED, Map.of("WWW-Authenticate", "Basic realm=\"JTAK Server\""), null);
            } catch (Forbidden e) {
                respond(req, FORBIDDEN, null, null);
            }
            return false;
        }

        Session sessionFor(Request req) {
            String id = req.get("session").split(";", 2)[0].strip();
            return sessions.get(id);
        }

        Map<String, String> sessionHeader(Session s) {
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Session", s.id + ";timeout=" + idleSeconds / 2);
            return h;
        }

        void handle(Request req) throws IOException {
            switch (req.method()) {
                case "OPTIONS" -> respond(req, OK, Map.of("Public", METHODS), null);
                case "GET_PARAMETER", "SET_PARAMETER" -> {
                    Session s = sessionFor(req);
                    respond(req, OK, s == null ? Map.of() : sessionHeader(s), null);
                }
                case "DESCRIBE" -> describe(req);
                case "ANNOUNCE" -> announce(req);
                case "SETUP" -> setup(req);
                case "PLAY" -> play(req);
                case "RECORD" -> record(req);
                case "PAUSE" -> {
                    Session s = sessionFor(req);
                    if (s == null) {
                        respond(req, SESSION_NOT_FOUND, null, null);
                        return;
                    }
                    if (s.sub != null) {
                        s.stream.unsubscribe(s.sub);
                        s.sub = null;
                        s.playing = false;
                    }
                    respond(req, OK, sessionHeader(s), null);
                }
                case "TEARDOWN" -> {
                    Session s = sessionFor(req);
                    if (s != null) {
                        closeSession(s);
                        sessions.remove(s.id);
                    }
                    respond(req, OK, null, null);
                }
                default -> respond(req, METHOD_NOT_ALLOWED, Map.of("Allow", METHODS), null);
            }
        }

        void describe(Request req) throws IOException {
            String p = urlPath(req.url());
            if (p == null) {
                respond(req, BAD_REQUEST, null, null);
                return;
            }
            p = splitControl(p)[0];
            if (!authorize(req, false, p)) {
                return;
            }
            Registry.Stream st = registry.get(p);
            if (st == null) {
                respond(req, NOT_FOUND, null, null);
                return;
            }
            String base = req.url().endsWith("/") ? req.url() : req.url() + "/";
            respond(req, OK, Map.of("Content-Type", "application/sdp", "Content-Base", base), st.desc.marshal(st.name));
        }

        void announce(Request req) throws IOException {
            String raw = urlPath(req.url());
            String p = raw == null ? null : Registry.cleanPath(raw);
            if (p == null) {
                respond(req, BAD_REQUEST, null, null);
                return;
            }
            if (!authorize(req, true, p)) {
                return;
            }
            Sdp.Description d;
            try {
                d = Sdp.parse(req.body());
            } catch (IllegalArgumentException e) {
                respond(req, BAD_REQUEST, null, null);
                return;
            }
            if (registry.get(p) != null) {
                respond(req, NOT_ENOUGH_BANDWIDTH, null, null);
                return;
            }
            announce = d;
            annPath = p;
            respond(req, OK, null, null);
        }

        int trackFor(Session s, String control) {
            int count = s.desc.tracks.size();
            if (s.publish) {
                for (int i = 0; i < count; i++) {
                    String c = s.desc.tracks.get(i).control;
                    if (!control.isEmpty() && (c.equals(control) || c.endsWith("/" + control))) {
                        return i;
                    }
                }
            } else if (control.startsWith("trackID=")) {
                try {
                    int n = Integer.parseInt(control.substring(8));
                    if (n >= 0 && n < count) {
                        return n;
                    }
                } catch (NumberFormatException e) {
                    LOG.finest("bad track id");
                }
            }
            for (int i = 0; i < count; i++) {
                if (!s.tracks.containsKey(i)) {
                    return i;
                }
            }
            return -1;
        }

        void setup(Request req) throws IOException {
            String full = urlPath(req.url());
            Object[] tr = parseTransport(req.get("transport"));
            if (full == null) {
                respond(req, BAD_REQUEST, null, null);
                return;
            }
            if (tr == null || !(boolean) tr[0] && udpRtp == null) {
                respond(req, UNSUPPORTED_TRANSPORT, null, null);
                return;
            }
            Session s = sessionFor(req);
            if (s == null) {
                if (!req.get("session").isEmpty()) {
                    respond(req, SESSION_NOT_FOUND, null, null);
                    return;
                }
                if (sessions.size() >= MAX_SESSIONS_PER_CONNECTION) {
                    respond(req, NOT_ENOUGH_BANDWIDTH, null, null);
                    return;
                }
                s = new Session(newId(), this);
                if (announce != null && (full.startsWith(annPath + "/") || full.equals(annPath))) {
                    s.publish = true;
                    s.desc = announce;
                    s.path = annPath;
                } else {
                    String p = splitControl(full)[0];
                    if (!authorize(req, false, p)) {
                        return;
                    }
                    Registry.Stream st = registry.get(p);
                    if (st == null) {
                        respond(req, NOT_FOUND, null, null);
                        return;
                    }
                    s.path = st.name;
                    s.desc = st.desc;
                    s.stream = st;
                }
                s.user = signIn.user();
            }
            if (s.playing || s.publish && s.stream != null) {
                respond(req, NOT_VALID_IN_STATE, null, null);
                return;
            }
            String control = full.startsWith(s.path) ? full.substring(s.path.length()).replaceAll("^/+", "") : "";
            int idx = trackFor(s, control);
            if (idx < 0) {
                respond(req, NOT_FOUND, null, null);
                return;
            }
            SessTrack t = new SessTrack();
            t.tcp = (boolean) tr[0];
            String reply;
            if (t.tcp) {
                int[] ch = (int[]) tr[1];
                if (ch[0] < 0 || ch[0] > MAX_CHANNEL || ch[1] > MAX_CHANNEL) {
                    ch = new int[] {idx * 2, idx * 2 + 1};
                }
                t.channels = ch;
                reply = "RTP/AVP/TCP;unicast;interleaved=" + ch[0] + "-" + ch[1];
            } else {
                int[] ports = (int[]) tr[2];
                if (ports[0] <= 0) {
                    respond(req, UNSUPPORTED_TRANSPORT, null, null);
                    return;
                }
                InetAddress ip = socket.getInetAddress();
                t.clientRtp = new InetSocketAddress(ip, ports[0]);
                t.clientRtcp = new InetSocketAddress(ip, ports[1]);
                reply = "RTP/AVP;unicast;client_port=" + ports[0] + "-" + ports[1] + ";server_port=" + rtpPort + "-" + (rtpPort + 1);
            }
            s.tracks.put(idx, t);
            sessions.put(s.id, s);
            if (!signIn.isCurrent()) {
                Closing.quietly(socket);
                return;
            }
            Map<String, String> h = sessionHeader(s);
            h.put("Transport", reply);
            respond(req, OK, h, null);
        }

        void record(Request req) throws IOException {
            Session s = sessionFor(req);
            if (s == null || !s.publish) {
                respond(req, SESSION_NOT_FOUND, null, null);
                return;
            }
            Registry.Stream st;
            try {
                st = registry.publish(s.path, s.desc, s.user.isEmpty() ? "anonymous" : s.user,
                        "rtsp " + org.jtak.util.Hosts.remoteOf(socket));
            } catch (IllegalArgumentException | IllegalStateException e) {
                respond(req, NOT_ENOUGH_BANDWIDTH, null, null);
                return;
            }
            s.stream = st;
            st.setMeta("kick", (Runnable) () -> Closing.quietly(socket));
            // The account may have been shut out while the camera waited to start.
            if (!signIn.isCurrent()) {
                Closing.quietly(socket);
                return;
            }
            for (Map.Entry<Integer, SessTrack> e : s.tracks.entrySet()) {
                SessTrack t = e.getValue();
                if (t.tcp) {
                    channels.put(t.channels[0], new Route(s, e.getKey(), false));
                    channels.put(t.channels[1], new Route(s, e.getKey(), true));
                } else {
                    udpPubs.put(t.clientRtp, new Route(s, e.getKey(), false));
                    udpPubs.put(t.clientRtcp, new Route(s, e.getKey(), true));
                }
            }
            LOG.info("video stream started path=" + st.name + " user=" + st.publisher + " remote=" + org.jtak.util.Hosts.remoteOf(socket));
            respond(req, OK, sessionHeader(s), null);
        }

        void play(Request req) throws IOException {
            Session s = sessionFor(req);
            if (s == null || s.publish) {
                respond(req, SESSION_NOT_FOUND, null, null);
                return;
            }
            if (s.playing) {
                respond(req, OK, sessionHeader(s), null);
                return;
            }
            Registry.Subscriber sub = s.stream.subscribe(1024);
            if (sub == null) {
                respond(req, NOT_FOUND, null, null);
                return;
            }
            s.sub = sub;
            s.playing = true;
            Map<String, String> h = sessionHeader(s);
            h.put("Range", "npt=0.000-");
            respond(req, OK, h, null);
            Session play = s;
            Thread.ofVirtual().name("rtsp-play").start(Interruptible.loop(() -> forward(play, sub)));
        }

        void forward(Session s, Registry.Subscriber sub) throws InterruptedException {
            try {
                while (!sub.isDone()) {
                    Packet p = sub.next(LONGEST_QUIET);
                    if (p == null) {
                        continue;
                    }
                    SessTrack t = s.tracks.get(p.track());
                    if (t == null) {
                        continue;
                    }
                    if (t.tcp) {
                        write(interleaved(p.rtcp() ? t.channels[1] : t.channels[0], p.data()), sub.waiting() == 0);
                    } else {
                        DatagramSocket ds = p.rtcp() ? udpRtcp : udpRtp;
                        ds.send(new DatagramPacket(p.data(), p.data().length, p.rtcp() ? t.clientRtcp : t.clientRtp));
                    }
                }
                if (s.stream.isClosed()) {
                    Closing.quietly(socket);
                }
            } catch (IOException e) {
                Closing.quietly(socket);
            }
        }
    }

    void closeSession(Session s) {
        if (s.publish) {
            udpPubs.values().removeIf(r -> r.sess == s);
            if (s.stream != null) {
                LOG.info("video stream stopped path=" + s.stream.name);
                registry.unpublish(s.stream);
            }
            return;
        }
        if (s.sub != null) {
            s.stream.unsubscribe(s.sub);
        }
    }
}
