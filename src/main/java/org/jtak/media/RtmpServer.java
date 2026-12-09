package org.jtak.media;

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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Takes H.264 and AAC streams published over RTMP, as OBS, DJI apps and many encoders send them. */
public final class RtmpServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(RtmpServer.class.getName());
    private static final int CHUNK_OUT = 4096;
    private static final int WINDOW = 2_500_000;
    private static final int MAX_MESSAGE = 16 << 20;
    private static final int[] AAC_RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
    private static final SecureRandom RANDOM = new SecureRandom();

    public final Registry registry;
    public volatile RtspServer.Auth auth;
    private final List<ServerSocket> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Set<Socket> conns = ConcurrentHashMap.newKeySet();

    public RtmpServer(Registry registry) {
        this.registry = registry;
    }

    public int listen(String host, int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(host == null || host.isEmpty() ? null : InetAddress.getByName(host), port));
        listeners.add(ss);
        Thread.ofPlatform().daemon().name("rtmp-accept-" + ss.getLocalPort()).start(() -> {
            while (!ss.isClosed()) {
                try {
                    Socket s = ss.accept();
                    conns.add(s);
                    Thread.ofPlatform().daemon().name("rtmp-conn").start(() -> {
                        try {
                            new Conn(s).run();
                        } catch (EOFException | java.net.SocketException e) {
                            LOG.finest("rtmp connection ended");
                        } catch (IOException | RuntimeException e) {
                            LOG.log(Level.INFO, "rtmp connection from " + s.getRemoteSocketAddress() + " ended: " + e.getMessage());
                        } finally {
                            RtspServer.closeQuietly(s);
                            conns.remove(s);
                        }
                    });
                } catch (IOException e) {
                    if (ss.isClosed()) {
                        return;
                    }
                }
            }
        });
        return ss.getLocalPort();
    }

    @Override
    public void close() {
        for (ServerSocket l : listeners) {
            RtspServer.closeQuietly(l);
        }
        for (Socket s : conns) {
            RtspServer.closeQuietly(s);
        }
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

    static Avc parseAvcConfig(byte[] b, int off) {
        if (b.length - off < 8 || b[off] != 1) {
            throw new IllegalArgumentException("bad AVC configuration");
        }
        int pos = off + 5;
        int nsps = b[pos++] & 0x1f;
        byte[] sps = null;
        byte[] pps = null;
        for (int i = 0; i < nsps; i++) {
            int n = (b[pos] & 0xff) << 8 | b[pos + 1] & 0xff;
            pos += 2;
            if (pos + n > b.length) {
                throw new IllegalArgumentException("bad AVC configuration");
            }
            if (sps == null) {
                sps = java.util.Arrays.copyOfRange(b, pos, pos + n);
            }
            pos += n;
        }
        if (pos >= b.length) {
            throw new IllegalArgumentException("bad AVC configuration");
        }
        int npps = b[pos++] & 0xff;
        for (int i = 0; i < npps; i++) {
            int n = (b[pos] & 0xff) << 8 | b[pos + 1] & 0xff;
            pos += 2;
            if (pos + n > b.length) {
                throw new IllegalArgumentException("bad AVC configuration");
            }
            if (pps == null) {
                pps = java.util.Arrays.copyOfRange(b, pos, pos + n);
            }
            pos += n;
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
        String user = "";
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
        Instant started;

        Conn(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream(), 64 << 10);
            this.out = socket.getOutputStream();
        }

        void run() throws IOException {
            socket.setSoTimeout(15_000);
            handshake();
            try {
                socket.setSoTimeout(60_000);
                while (true) {
                    Message m = readMessage();
                    if (!handle(m)) {
                        return;
                    }
                }
            } finally {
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
            byte[] c1 = read(1537);
            if (c1[0] != 3) {
                throw new IOException("unsupported rtmp version " + c1[0]);
            }
            byte[] s = new byte[1 + 1536 + 1536];
            s[0] = 3;
            ByteBuffer.wrap(s, 1, 4).putInt((int) Instant.now().getEpochSecond());
            byte[] rnd = new byte[1528];
            RANDOM.nextBytes(rnd);
            System.arraycopy(rnd, 0, s, 9, rnd.length);
            System.arraycopy(c1, 1, s, 1537, 1536);
            out.write(s);
            out.flush();
            read(1536);
        }

        Message readMessage() throws IOException {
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
                    byte[] b = read(11);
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
                if (st.length > MAX_MESSAGE || st.length < 0) {
                    throw new IOException("rtmp message too large");
                }
                if (st.buf == null) {
                    st.buf = new java.io.ByteArrayOutputStream();
                }
                int n = Math.min(st.length - st.buf.size(), inChunk);
                st.buf.writeBytes(read(n));
                if (received - acked >= WINDOW) {
                    acked = received;
                    send(2, 3, 0, 0, ByteBuffer.allocate(4).putInt((int) received).array());
                }
                if (st.buf.size() >= st.length) {
                    byte[] msg = st.buf.toByteArray();
                    st.buf.reset();
                    return new Message(st.type, st.ts & 0xffffffffL, st.streamId, msg);
                }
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
                int n = Math.min(payload.length - off, CHUNK_OUT);
                b.write(payload, off, n);
                off += n;
                first = false;
            }
            out.write(b.toByteArray());
            out.flush();
        }

        void command(int sid, Object... vals) throws IOException {
            send(3, 20, 0, sid, Amf.encode(vals));
        }

        void status(int sid, String level, String code, String desc) throws IOException {
            command(sid, "onStatus", 0.0, null, Map.of("level", level, "code", code, "description", desc));
        }

        /** Handles one message and returns false when the publisher is done. */
        boolean handle(Message m) throws IOException {
            switch (m.type()) {
                case 1 -> {
                    if (m.data().length >= 4) {
                        int size = ByteBuffer.wrap(m.data()).getInt() & 0x7fffffff;
                        if (size < 1 || size > MAX_MESSAGE) {
                            throw new IOException("bad rtmp chunk size");
                        }
                        inChunk = size;
                    }
                }
                case 20, 17 -> {
                    byte[] d = m.type() == 17 && m.data().length > 0 ? java.util.Arrays.copyOfRange(m.data(), 1, m.data().length) : m.data();
                    return command(m.streamId(), Amf.decode(d));
                }
                case 8, 9 -> media(m);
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
                    out.put(URLDecoder.decode(p[0], StandardCharsets.UTF_8), p.length > 1 ? URLDecoder.decode(p[1], StandardCharsets.UTF_8) : "");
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
                    app = app.replaceAll("^/+|/+$", "");
                    send(2, 5, 0, 0, ByteBuffer.allocate(4).putInt(WINDOW).array());
                    send(2, 6, 0, 0, ByteBuffer.allocate(5).putInt(WINDOW).put((byte) 2).array());
                    send(2, 1, 0, 0, ByteBuffer.allocate(4).putInt(CHUNK_OUT).array());
                    command(0, "_result", tx, Map.of("fmsVer", "FMS/3,0,1,123", "capabilities", 31.0),
                            Map.of("level", "status", "code", "NetConnection.Connect.Success", "description", "Connection succeeded.",
                                    "objectEncoding", 0.0));
                }
                case "releaseStream", "FCPublish", "_checkbw" -> command(0, "_result", tx, null, Amf.UNDEFINED);
                case "createStream" -> command(0, "_result", tx, null, 1.0);
                case "publish" -> {
                    String key = vals.size() > 3 && vals.get(3) instanceof String k ? k : "";
                    Map<String, String> q = query;
                    int i = key.indexOf('?');
                    if (i >= 0) {
                        q = parseQuery(key.substring(i + 1));
                        key = key.substring(0, i);
                    }
                    String p = Registry.cleanPath((app + "/" + key).replaceAll("^/+|/+$", ""));
                    if (p == null) {
                        status(sid, "error", "NetStream.Publish.BadName", "stream paths use letters, numbers, dashes, dots, underscores and slashes");
                        return false;
                    }
                    RtspServer.Auth a = auth;
                    if (a != null) {
                        try {
                            String name2 = a.check(q.getOrDefault("user", ""), q.getOrDefault("pass", q.getOrDefault("password", "")), true, p,
                                    socket.getRemoteSocketAddress().toString());
                            user = name2 == null ? "" : name2;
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
                    send(2, 4, 0, 0, new byte[] {0, 0, 0, 0, 0, (byte) sid});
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
            if (m.type() == 9) {
                boolean config = msg.length >= 5 && msg[1] == 0;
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
                    if (pending.size() < 200) {
                        pending.add(m);
                        return;
                    }
                    throw new IOException("the RTMP stream sent no H.264 configuration");
                }
                if (!hasAudio && Duration.between(started, Instant.now()).toMillis() < 2000 && pending.size() < 200) {
                    pending.add(m);
                    return;
                }
                startStream();
                for (Message p : pending) {
                    forward(p);
                }
                pending.clear();
            }
            forward(m);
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
            stream = registry.publish(path, desc, user.isEmpty() ? "anonymous" : user, "rtmp " + socket.getRemoteSocketAddress());
            stream.setMeta("kick", (Runnable) () -> RtspServer.closeQuietly(socket));
            LOG.info("video stream started path=" + stream.name + " user=" + stream.publisher + " protocol=rtmp");
        }

        void forward(Message m) {
            byte[] msg = m.data();
            if (m.type() == 9 && video != null && msg.length >= 5 && msg[1] == 1) {
                int cts = be24(msg, 2) << 8 >> 8;
                boolean key = (msg[0] & 0xff) >> 4 == 1;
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
                long ts = (m.ts() * 90 + (long) cts * 90) & 0xffffffffL;
                for (byte[] pkt : H264.packetize(new H264.AccessUnit(ts, nalus, key), 96, videoSsrc, videoSeq, 1400)) {
                    stream.write(new Packet(0, false, pkt));
                }
                return;
            }
            if (m.type() == 8 && hasAudio && msg.length > 2 && (msg[0] & 0xff) >> 4 == 10 && msg[1] == 1) {
                int len = msg.length - 2;
                if (len > 8191) {
                    return;
                }
                byte[] payload = new byte[4 + len];
                payload[1] = 16;
                payload[2] = (byte) (len >> 5);
                payload[3] = (byte) ((len << 3) & 0xf8);
                System.arraycopy(msg, 2, payload, 4, len);
                byte[] pkt = Rtp.marshal(new Rtp.Header(true, 97, audioSeq, (m.ts() * aacRate / 1000) & 0xffffffffL, audioSsrc), payload);
                audioSeq = (audioSeq + 1) & 0xffff;
                stream.write(new Packet(1, false, pkt));
            }
        }
    }
}
