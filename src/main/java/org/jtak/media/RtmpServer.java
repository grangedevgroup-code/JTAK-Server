package org.jtak.media;

import org.jtak.auth.SignIn;
import org.jtak.net.ConnectionGuard;
import org.jtak.util.Closing;
import org.jtak.util.Failures;
import org.jtak.util.MemoryBudget;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Takes H.264 and AAC streams published over RTMP, as OBS, DJI apps and many encoders send them. */
public final class RtmpServer implements AutoCloseable {
    private static final int HANDSHAKE_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 60_000;

    private static final Logger LOG = Logger.getLogger(RtmpServer.class.getName());
    private static final int CHUNK_OUT_BYTES = 4096;
    private static final int WINDOW_BYTES = 2_500_000;
    private static final int MAX_MESSAGE_BYTES = 16 << 20;
    private static final int MAX_SIGN_IN_BYTES = 64 << 10;
    private static final int READ_AT_ONCE_BYTES = 64 << 10;
    // The buffer of a message is copied while it grows and once more when the message is complete.
    private static final int MESSAGE_COPIES = 3;
    private static final int MAX_PENDING_BYTES = 32 << 20;
    private static final int[] AAC_RATES = {
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
    };
    private static final SecureRandom RANDOM = new SecureRandom();

    // RTMP message types this server reads and sends.
    private static final class MessageType {
        static final int SET_CHUNK_SIZE = 1;
        static final int ACKNOWLEDGEMENT = 3;
        static final int USER_CONTROL = 4;
        static final int WINDOW_ACK_SIZE = 5;
        static final int SET_PEER_BANDWIDTH = 6;
        static final int AUDIO = 8;
        static final int VIDEO = 9;
        static final int AMF3_COMMAND = 17;
        static final int AMF0_COMMAND = 20;
    }

    // Chunk streams for protocol control messages and for commands.
    private static final int CONTROL_CHUNK_STREAM = 2;
    private static final int COMMAND_CHUNK_STREAM = 3;

    // The handshake is a version byte and blocks of 1536 bytes, each a 4-byte time, 4 zero bytes and random bytes.
    private static final int RTMP_VERSION = 3;
    private static final int HANDSHAKE_BLOCK_BYTES = 1536;
    private static final int HANDSHAKE_RANDOM_BYTES = HANDSHAKE_BLOCK_BYTES - 8;
    private static final int FULL_CHUNK_HEADER_BYTES = 11;
    private static final int PEER_BANDWIDTH_DYNAMIC = 2;
    private static final int STREAM_BEGIN_EVENT = 0;

    // Values in the connect and createStream replies that RTMP clients expect.
    private static final double NO_TRANSACTION = 0.0;
    private static final double SERVER_CAPABILITIES = 31.0;
    private static final double AMF0_ENCODING = 0.0;
    private static final double PUBLISH_STREAM_ID = 1.0;

    // FLV media tags mark AAC audio, AVC video, key frames and whether a packet is a config or media data.
    private static final int AAC_SOUND_FORMAT = 10;
    private static final int AVC_KEY_FRAME = 1;
    private static final int AVC_CONFIG = 0;
    private static final int AVC_VERSION_AND_PROFILE_BYTES = 5;
    private static final int MEDIA_DATA = 1;
    private static final int MAX_AAC_FRAME_BYTES = 8191;
    // RTP sends each AAC frame after a 16-bit header length field holding one 16-bit size header.
    private static final int AAC_HEADER_BITS = 16;

    // RTP video runs on a 90 kHz clock and uses dynamic payload types 96 for H.264 and 97 for AAC.
    private static final int VIDEO_CLOCK_PER_MS = 90;
    private static final int H264_PAYLOAD_TYPE = 96;
    private static final int AAC_PAYLOAD_TYPE = 97;
    private static final int RTP_MAX_PACKET_BYTES = 1400;

    // A publisher may send this many messages, or wait this long for audio, before the stream starts.
    private static final int MAX_PENDING_MESSAGES = 200;
    private static final int AUDIO_WAIT_MS = 2000;

    public final Registry registry;
    public volatile RtspServer.Auth auth;
    // Caps connections and closes those that stall before they are ready.
    public volatile ConnectionGuard guard = ConnectionGuard.uncapped();
    private final List<ServerSocket> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Map<Socket, Conn> conns = new ConcurrentHashMap<>();

    public RtmpServer(Registry registry) {
        this.registry = registry;
    }

    public int listen(String host, int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        org.jtak.net.Ports.bind(ss, org.jtak.net.Ports.address(host, port), 0, "RTMP video");
        listeners.add(ss);
        Thread.ofPlatform().daemon().name("rtmp-accept-" + ss.getLocalPort()).start(() -> guard.accept(ss,
                "RTMP port " + ss.getLocalPort(), Thread.ofPlatform().daemon().name("rtmp-conn"), s -> {
                    try {
                        Conn c = new Conn(s);
                        conns.put(s, c);
                        c.run();
                    } catch (EOFException | java.net.SocketException e) {
                        LOG.finest("rtmp connection ended");
                    } catch (IOException | RuntimeException e) {
                        LOG.log(Level.INFO, "rtmp connection from " + org.jtak.util.Hosts.remoteOf(s) + " ended: " + Failures.reason(e));
                    } finally {
                        Closing.quietly(s);
                        conns.remove(s);
                    }
                }));
        return ss.getLocalPort();
    }

    @Override
    public void close() {
        for (ServerSocket l : listeners) {
            Closing.quietly(() -> guard.stop(l));
        }
        conns.keySet().forEach(Closing::quietly);
    }

    /** Ends the connections of a user who signed in before the last change to the account. */
    public void dropOutdated(String user) {
        conns.values().stream().filter(c -> c.signIn.isOutdated(user)).forEach(c -> Closing.quietly(c.socket));
    }

    static int be24(byte[] b, int o) {
        return (b[o] & 0xff) << 16 | (b[o + 1] & 0xff) << 8 | b[o + 2] & 0xff;
    }

    static final class ChunkState {
        long ts;
        long delta;
        int length;
        int type;
        int streamId;
        boolean extended;
        java.io.ByteArrayOutputStream buf;
    }

    record Message(int type, long ts, int streamId, byte[] data) {
    }

    /** The parameter sets from an FLV AVC sequence header. */
    record Avc(byte[] sps, byte[] pps) {
    }

    // Reads a list of parameter sets and returns the first one, or null when the list is empty.
    private static byte[] firstParameterSet(ByteBuffer in, int count) {
        byte[] first = null;
        for (int i = 0; i < count; i++) {
            byte[] set = new byte[Math.min(in.getShort() & 0xffff, in.remaining() + 1)];
            in.get(set);
            first = first == null ? set : first;
        }
        return first;
    }

    static Avc parseAvcConfig(byte[] b, int off) {
        if (b.length - off < 8 || b[off] != 1) {
            throw new IllegalArgumentException("bad AVC configuration");
        }
        ByteBuffer in = ByteBuffer.wrap(b, off + AVC_VERSION_AND_PROFILE_BYTES, b.length - off - AVC_VERSION_AND_PROFILE_BYTES);
        byte[] sps;
        byte[] pps;
        try {
            sps = firstParameterSet(in, in.get() & 0x1f);
            pps = firstParameterSet(in, in.get() & 0xff);
        } catch (java.nio.BufferUnderflowException e) {
            throw new IllegalArgumentException("bad AVC configuration", e);
        }
        if (sps == null || sps.length < 4 || pps == null || pps.length == 0) {
            throw new IllegalArgumentException("AVC configuration has no SPS or PPS");
        }
        return new Avc(sps, pps);
    }

    /** One publisher connection. */
    final class Conn {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        int inChunk = 128;
        final Map<Integer, ChunkState> chunks = new HashMap<>();
        long received;
        long acked;
        String app = "";
        Map<String, String> query = Map.of();
        volatile SignIn signIn = SignIn.NOBODY;
        Registry.Stream stream;
        String path = "";
        Avc video;
        long videoSsrc;
        int[] videoSeq = {0};
        byte[] aacConfig;
        int aacRate;
        int aacChannels;
        long audioSsrc;
        int audioSeq;
        boolean hasAudio;
        final List<Message> pending = new ArrayList<>();
        int pendingBytes;
        final MemoryBudget.Holding memory;
        // The bytes of messages that are not complete or not handled yet.
        private long unfinishedBytes;
        private long heldSteps;
        private int lastMessageBytes;
        Instant started;

        Conn(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream(), ConnectionGuard.BUFFER_BYTES);
            this.out = socket.getOutputStream();
            this.memory = MemoryBudget.SERVER.holdingOfStranger(() -> Closing.quietly(socket));
        }

        void run() throws IOException {
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            handshake();
            guard.ready(socket);
            try {
                socket.setSoTimeout(READ_TIMEOUT_MS);
                while (true) {
                    Message m = readMessage();
                    guard.heardFrom(socket);
                    if (!handle(m)) {
                        return;
                    }
                }
            } finally {
                memory.close();
                if (stream != null) {
                    LOG.info("video stream stopped path=" + stream.name);
                    registry.unpublish(stream);
                }
            }
        }

        byte[] read(int n) throws IOException {
            byte[] b = in.readNBytes(n);
            if (b.length < n) {
                throw new EOFException();
            }
            received += n;
            return b;
        }

        void handshake() throws IOException {
            byte[] c1 = read(1 + HANDSHAKE_BLOCK_BYTES);
            if (c1[0] != RTMP_VERSION) {
                throw new IOException("unsupported rtmp version " + c1[0]);
            }
            byte[] s = new byte[1 + HANDSHAKE_BLOCK_BYTES * 2];
            s[0] = RTMP_VERSION;
            ByteBuffer.wrap(s, 1, 4).putInt((int) Instant.now().getEpochSecond());
            byte[] rnd = new byte[HANDSHAKE_RANDOM_BYTES];
            RANDOM.nextBytes(rnd);
            System.arraycopy(rnd, 0, s, 9, rnd.length);
            System.arraycopy(c1, 1, s, 1 + HANDSHAKE_BLOCK_BYTES, HANDSHAKE_BLOCK_BYTES);
            out.write(s);
            out.flush();
            read(HANDSHAKE_BLOCK_BYTES);
        }

        Message readMessage() throws IOException {
            changeUnfinished(-lastMessageBytes);
            lastMessageBytes = 0;
            while (true) {
                int h = read(1)[0] & 0xff;
                int format = h >> 6;
                int csid = h & 0x3f;
                if (csid == 0) {
                    csid = 64 + (read(1)[0] & 0xff);
                } else if (csid == 1) {
                    byte[] b = read(2);
                    csid = 64 + (b[0] & 0xff) + (b[1] & 0xff) * 256;
                }
                ChunkState st = chunks.get(csid);
                if (st == null) {
                    if (format != 0) {
                        throw new IOException("rtmp chunk stream started without a full header");
                    }
                    if (chunks.size() > 64) {
                        throw new IOException("too many rtmp chunk streams");
                    }
                    st = new ChunkState();
                    chunks.put(csid, st);
                }
                long tsField = 0;
                if (format == 0) {
                    byte[] b = read(FULL_CHUNK_HEADER_BYTES);
                    tsField = be24(b, 0);
                    st.length = be24(b, 3);
                    st.type = b[6] & 0xff;
                    st.streamId = (b[7] & 0xff) | (b[8] & 0xff) << 8 | (b[9] & 0xff) << 16 | (b[10] & 0xff) << 24;
                } else if (format == 1) {
                    byte[] b = read(7);
                    tsField = be24(b, 0);
                    st.length = be24(b, 3);
                    st.type = b[6] & 0xff;
                } else if (format == 2) {
                    tsField = be24(read(3), 0);
                }
                if (format < 3) {
                    st.extended = tsField == 0xffffff;
                }
                if (st.extended) {
                    byte[] b = read(4);
                    if (format < 3) {
                        tsField = ByteBuffer.wrap(b).getInt() & 0xffffffffL;
                    }
                }
                if (st.buf == null || st.buf.size() == 0) {
                    switch (format) {
                        case 0 -> st.ts = tsField;
                        case 1, 2 -> {
                            st.delta = tsField;
                            st.ts += tsField;
                        }
                        default -> st.ts += st.delta;
                    }
                }
                if (st.length > (path.isEmpty() ? MAX_SIGN_IN_BYTES : MAX_MESSAGE_BYTES)) {
                    throw new IOException("rtmp message too large");
                }
                if (st.buf == null) {
                    st.buf = new java.io.ByteArrayOutputStream();
                }
                int left = Math.min(st.length - st.buf.size(), inChunk);
                while (left > 0) {
                    int n = Math.min(left, READ_AT_ONCE_BYTES);
                    changeUnfinished(n);
                    st.buf.writeBytes(read(n));
                    left -= n;
                }
                if (received - acked >= WINDOW_BYTES) {
                    acked = received;
                    send(
                            CONTROL_CHUNK_STREAM,
                            MessageType.ACKNOWLEDGEMENT,
                            0,
                            0,
                            ByteBuffer.allocate(4).putInt((int) received).array());
                }
                if (st.buf.size() >= st.length) {
                    byte[] msg = st.buf.toByteArray();
                    lastMessageBytes = msg.length;
                    st.buf = null;
                    return new Message(st.type, st.ts & 0xffffffffL, st.streamId, msg);
                }
            }
        }

        // Asks for memory in steps, because a message arrives in many small pieces.
        private void changeUnfinished(int bytes) throws IOException {
            unfinishedBytes += bytes;
            long steps = unfinishedBytes / MemoryBudget.SMALL_BYTES;
            if (steps != heldSteps) {
                memory.resize(steps * MemoryBudget.SMALL_BYTES * MESSAGE_COPIES);
                heldSteps = steps;
            }
        }

        void send(int csid, int type, long ts, int sid, byte[] payload) throws IOException {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(payload.length + 32);
            b.write(csid);
            b.write((int) (ts >> 16));
            b.write((int) (ts >> 8));
            b.write((int) ts);
            b.write(payload.length >> 16);
            b.write(payload.length >> 8);
            b.write(payload.length);
            b.write(type);
            b.write(sid);
            b.write(sid >> 8);
            b.write(sid >> 16);
            b.write(sid >> 24);
            int off = 0;
            boolean first = true;
            while (first || off < payload.length) {
                if (!first) {
                    b.write(0xc0 | csid);
                }
                int n = Math.min(payload.length - off, CHUNK_OUT_BYTES);
                b.write(payload, off, n);
                off += n;
                first = false;
            }
            out.write(b.toByteArray());
            out.flush();
        }

        void command(int sid, Object... vals) throws IOException {
            send(COMMAND_CHUNK_STREAM, MessageType.AMF0_COMMAND, 0, sid, Amf.encode(vals));
        }

        void status(int sid, String level, String code, String desc) throws IOException {
            command(sid, "onStatus", NO_TRANSACTION, null, Map.of("level", level, "code", code, "description", desc));
        }

        /** Handles one message and returns false when the publisher is done. */
        boolean handle(Message m) throws IOException {
            switch (m.type()) {
                case MessageType.SET_CHUNK_SIZE -> {
                    if (m.data().length >= 4) {
                        int size = ByteBuffer.wrap(m.data()).getInt() & 0x7fffffff;
                        if (size < 1 || size > MAX_MESSAGE_BYTES) {
                            throw new IOException("bad rtmp chunk size");
                        }
                        inChunk = size;
                    }
                }
                case MessageType.AMF0_COMMAND, MessageType.AMF3_COMMAND -> {
                    byte[] d =
                            m.type() == MessageType.AMF3_COMMAND && m.data().length > 0
                                    ? java.util.Arrays.copyOfRange(m.data(), 1, m.data().length)
                                    : m.data();
                    return command(m.streamId(), Amf.decode(d));
                }
                case MessageType.AUDIO, MessageType.VIDEO -> media(m);
                default -> {
                }
            }
            return true;
        }

        Map<String, String> parseQuery(String q) {
            Map<String, String> out = new HashMap<>();
            for (String kv : q.split("&")) {
                String[] p = kv.split("=", 2);
                if (!p[0].isEmpty()) {
                    out.put(
                            URLDecoder.decode(p[0], StandardCharsets.UTF_8),
                            p.length > 1 ? URLDecoder.decode(p[1], StandardCharsets.UTF_8) : "");
                }
            }
            return out;
        }

        boolean command(int sid, List<Object> vals) throws IOException {
            String name = vals.isEmpty() || !(vals.get(0) instanceof String s) ? "" : s;
            double tx = vals.size() > 1 && vals.get(1) instanceof Double d ? d : 0;
            switch (name) {
                case "connect" -> {
                    if (vals.size() > 2 && vals.get(2) instanceof Map<?, ?> obj) {
                        app = obj.get("app") instanceof String a ? a : "";
                        if (obj.get("tcUrl") instanceof String tc) {
                            try {
                                String raw = URI.create(tc).getRawQuery();
                                if (raw != null) {
                                    query = parseQuery(raw);
                                }
                            } catch (IllegalArgumentException e) {
                                LOG.finest("bad rtmp tcUrl");
                            }
                        }
                    }
                    int q = app.indexOf('?');
                    if (q >= 0) {
                        query = parseQuery(app.substring(q + 1));
                        app = app.substring(0, q);
                    }
                    app = Registry.trimSlashes(app);
                    send(
                            CONTROL_CHUNK_STREAM,
                            MessageType.WINDOW_ACK_SIZE,
                            0,
                            0,
                            ByteBuffer.allocate(4).putInt(WINDOW_BYTES).array());
                    send(CONTROL_CHUNK_STREAM, MessageType.SET_PEER_BANDWIDTH, 0, 0,
                            ByteBuffer.allocate(5).putInt(WINDOW_BYTES).put((byte) PEER_BANDWIDTH_DYNAMIC).array());
                    send(
                            CONTROL_CHUNK_STREAM,
                            MessageType.SET_CHUNK_SIZE,
                            0,
                            0,
                            ByteBuffer.allocate(4).putInt(CHUNK_OUT_BYTES).array());
                    command(0, "_result", tx, Map.of("fmsVer", "FMS/3,0,1,123", "capabilities", SERVER_CAPABILITIES),
                            Map.of("level", "status", "code", "NetConnection.Connect.Success", "description", "Connection succeeded.",
                                    "objectEncoding", AMF0_ENCODING));
                }
                case "releaseStream", "FCPublish", "_checkbw" -> command(0, "_result", tx, null, Amf.UNDEFINED);
                case "createStream" -> command(0, "_result", tx, null, PUBLISH_STREAM_ID);
                case "publish" -> {
                    String key = vals.size() > 3 && vals.get(3) instanceof String k ? k : "";
                    Map<String, String> q = query;
                    int i = key.indexOf('?');
                    if (i >= 0) {
                        q = parseQuery(key.substring(i + 1));
                        key = key.substring(0, i);
                    }
                    String p = Registry.cleanPath(Registry.trimSlashes(app + "/" + key));
                    if (p == null) {
                        status(sid, "error", "NetStream.Publish.BadName", "stream paths use letters, numbers, dashes, dots, underscores and slashes");
                        return false;
                    }
                    RtspServer.Auth a = auth;
                    if (a != null) {
                        try {
                            signIn = a.check(q.getOrDefault("user", ""), q.getOrDefault("pass", q.getOrDefault("password", "")), true, p,
                                    org.jtak.util.Hosts.remoteOf(socket));
                            guard.signedIn(socket);
                            memory.signedIn();
                        } catch (RtspServer.Unauthorized | RtspServer.Forbidden e) {
                            status(sid, "error", "NetStream.Publish.Unauthorized", "sign in with ?user=NAME&pass=PASSWORD on the stream URL");
                            return false;
                        }
                    }
                    if (registry.get(p) != null) {
                        status(sid, "error", "NetStream.Publish.BadName", "another stream is using this path");
                        return false;
                    }
                    path = p;
                    started = Instant.now();
                    send(CONTROL_CHUNK_STREAM, MessageType.USER_CONTROL, 0, 0,
                            ByteBuffer.allocate(6).putShort((short) STREAM_BEGIN_EVENT).putInt(sid).array());
                    status(sid, "status", "NetStream.Publish.Start", "Publishing " + p);
                }
                case "FCUnpublish", "deleteStream", "closeStream" -> {
                    return false;
                }
                case "play" -> {
                    status(sid, "error", "NetStream.Play.Failed", "play streams over RTSP or HLS");
                    return false;
                }
                default -> {
                }
            }
            return true;
        }

        void media(Message m) throws IOException {
            byte[] msg = m.data();
            if (path.isEmpty() || msg.length == 0) {
                return;
            }
            if (m.type() == MessageType.VIDEO) {
                boolean config = msg.length >= 5 && msg[1] == AVC_CONFIG;
                if (video == null) {
                    if ((msg[0] & 0x0f) != 7) {
                        throw new IOException("only H.264 video is supported over RTMP");
                    }
                    if (config) {
                        video = parseAvcConfig(msg, 5);
                        videoSsrc = RANDOM.nextInt() & 0xffffffffL;
                    }
                } else if (config) {
                    try {
                        video = parseAvcConfig(msg, 5);
                    } catch (IllegalArgumentException e) {
                        LOG.finest("ignored a bad AVC configuration update");
                    }
                    return;
                }
            } else if (!hasAudio && (msg[0] & 0xff) >> 4 == 10 && msg.length >= 4 && msg[1] == 0) {
                int idx = (msg[2] & 0x07) << 1 | (msg[3] & 0xff) >> 7;
                if (idx < AAC_RATES.length) {
                    aacConfig = java.util.Arrays.copyOfRange(msg, 2, msg.length);
                    aacRate = AAC_RATES[idx];
                    aacChannels = (msg[3] >> 3) & 0x0f;
                    if (aacChannels == 0) {
                        aacChannels = 2;
                    }
                    audioSsrc = RANDOM.nextInt() & 0xffffffffL;
                    hasAudio = true;
                }
                return;
            }
            if (stream == null) {
                if (video == null) {
                    if (pending.size() < MAX_PENDING_MESSAGES) {
                        hold(m);
                        return;
                    }
                    throw new IOException("the RTMP stream sent no H.264 configuration");
                }
                if (!hasAudio
                        && Duration.between(started, Instant.now()).toMillis() < AUDIO_WAIT_MS
                        && pending.size() < MAX_PENDING_MESSAGES) {
                    hold(m);
                    return;
                }
                startStream();
                for (Message p : pending) {
                    forward(p);
                }
                pending.clear();
                changeUnfinished(-pendingBytes);
                pendingBytes = 0;
            }
            forward(m);
        }

        // Keeps a frame until the stream can start.
        void hold(Message m) throws IOException {
            pendingBytes += m.data().length;
            if (pendingBytes > MAX_PENDING_BYTES) {
                throw new IOException("the RTMP stream sent too much before its H.264 configuration");
            }
            pending.add(m);
            changeUnfinished(m.data().length);
        }

        void startStream() {
            StringBuilder sdp = new StringBuilder("v=0\r\ns=RTMP\r\nt=0 0\r\n");
            sdp.append("m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=fmtp:96 packetization-mode=1;profile-level-id=")
                    .append(HexFormat.of().formatHex(video.sps(), 1, 4)).append(";sprop-parameter-sets=")
                    .append(Base64.getEncoder().encodeToString(video.sps())).append(',')
                    .append(Base64.getEncoder().encodeToString(video.pps())).append("\r\na=control:trackID=0\r\n");
            if (hasAudio) {
                sdp.append("m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/").append(aacRate).append('/').append(aacChannels)
                        .append("\r\na=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=")
                        .append(HexFormat.of().formatHex(aacConfig)).append("\r\na=control:trackID=1\r\n");
            }
            Sdp.Description desc = Sdp.parse(sdp.toString().getBytes(StandardCharsets.UTF_8));
            stream = registry.publish(path, desc, signIn.user().isEmpty() ? "anonymous" : signIn.user(), "rtmp " + org.jtak.util.Hosts.remoteOf(socket));
            stream.setMeta("kick", (Runnable) () -> Closing.quietly(socket));
            // The account may have been shut out while the camera waited to start.
            if (!signIn.isCurrent()) {
                Closing.quietly(socket);
            }
            LOG.info("video stream started path=" + stream.name + " user=" + stream.publisher + " protocol=rtmp");
        }

        void forward(Message m) {
            byte[] msg = m.data();
            if (m.type() == MessageType.VIDEO && msg.length >= 5 && msg[1] == MEDIA_DATA) {
                int cts = be24(msg, 2) << 8 >> 8;
                boolean key = (msg[0] & 0xff) >> 4 == AVC_KEY_FRAME;
                List<byte[]> nalus = new ArrayList<>();
                int p = 5;
                while (p + 4 <= msg.length) {
                    int n = ByteBuffer.wrap(msg, p, 4).getInt();
                    p += 4;
                    if (n <= 0 || n > msg.length - p) {
                        break;
                    }
                    nalus.add(java.util.Arrays.copyOfRange(msg, p, p + n));
                    p += n;
                }
                if (key && !org.jtak.media.Live.hasType(nalus, H264.SPS)) {
                    List<byte[]> all = new ArrayList<>(List.of(video.sps(), video.pps()));
                    all.addAll(nalus);
                    nalus = all;
                }
                long ts = (m.ts() * VIDEO_CLOCK_PER_MS + (long) cts * VIDEO_CLOCK_PER_MS) & 0xffffffffL;
                for (byte[] pkt :
                        H264.packetize(
                                new H264.AccessUnit(ts, nalus, key),
                                H264_PAYLOAD_TYPE,
                                videoSsrc,
                                videoSeq,
                                RTP_MAX_PACKET_BYTES)) {
                    stream.write(new Packet(0, false, pkt));
                }
                return;
            }
            if (m.type() == MessageType.AUDIO && hasAudio && msg.length > 2 && (msg[0] & 0xff) >> 4 == AAC_SOUND_FORMAT
                    && msg[1] == MEDIA_DATA) {
                int len = msg.length - 2;
                if (len > MAX_AAC_FRAME_BYTES) {
                    return;
                }
                byte[] payload = new byte[4 + len];
                payload[1] = AAC_HEADER_BITS;
                payload[2] = (byte) (len >> 5);
                payload[3] = (byte) ((len << 3) & 0xf8);
                System.arraycopy(msg, 2, payload, 4, len);
                byte[] pkt =
                        Rtp.marshal(
                                new Rtp.Header(
                                        true,
                                        AAC_PAYLOAD_TYPE,
                                        audioSeq,
                                        (m.ts() * aacRate / 1000) & 0xffffffffL,
                                        audioSsrc),
                                payload);
                audioSeq = (audioSeq + 1) & 0xffff;
                stream.write(new Packet(1, false, pkt));
            }
        }
    }
}
