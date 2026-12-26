package org.jtak;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.fed.FedProto;
import org.jtak.fed.FigProto;
import org.jtak.http.HttpException;
import org.jtak.http2.Hpack;
import org.jtak.media.Amf;
import org.jtak.media.H264;
import org.jtak.media.Rtp;
import org.jtak.media.Sdp;
import org.jtak.mesh.Meshtastic;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.CertificateRequests;
import org.jtak.pki.Der;
import org.jtak.pki.Pem;
import org.jtak.proto.TakProto;
import org.jtak.proto.Wire;
import org.jtak.util.Apk;
import org.jtak.util.ApkTest;
import org.jtak.util.Cron;
import org.jtak.util.Csv;
import org.jtak.util.Json;
import org.jtak.util.MemoryBudget;
import org.jtak.util.Mgrs;
import org.jtak.util.PositionText;
import org.jtak.util.Xml;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Damaged and random input may be refused, but only with the error each parser promises and never slowly. */
class BrokenInputTest {
    private static final int TRIES = 6000;
    private static final int NOISE_BYTES = 400;
    private static final int LONG_INPUT = 200_000;
    private static final long SLOWEST_MS = 2000;
    private static final long NANOS_PER_MS = 1_000_000;
    private static final int LIMIT = 1 << 20;
    private static final int HEADER_TABLE_BYTES = 4096;
    private static final int KEY_BITS = 2048;
    private static final long SEED = 20261225;
    private static final byte[] EDGES = {0, 1, 0x7f, (byte) 0x80, (byte) 0xff, '<', '"', '{', '[', '\\', '\n', ';', ':', '%'};

    private static final List<Class<? extends Throwable>> NEVER = List.of();
    private static final List<Class<? extends Throwable>> BAD_EVENT = List.of(IllegalArgumentException.class, Xml.XmlException.class);
    private static final List<Class<? extends Throwable>> BAD_STREAM = List.of(IOException.class);
    private static final List<Class<? extends Throwable>> BAD_XML = List.of(Xml.XmlException.class);
    private static final List<Class<? extends Throwable>> BAD_JSON = List.of(Json.ParseException.class);
    private static final List<Class<? extends Throwable>> BAD_VALUE = List.of(IllegalArgumentException.class);
    private static final List<Class<? extends Throwable>> BAD_REQUEST = List.of(HttpException.class);
    private static final List<Class<? extends Throwable>> BAD_PROGRAM = List.of(IllegalArgumentException.class, Json.ParseException.class);
    private static final List<Class<? extends Throwable>> BAD_HEADERS = List.of(Hpack.HpackException.class);
    private static final List<Class<? extends Throwable>> BAD_KEY = List.of(GeneralSecurityException.class, IllegalArgumentException.class);
    private static final List<Class<? extends Throwable>> BAD_CERTIFICATE = List.of(GeneralSecurityException.class);
    private static final List<Class<? extends Throwable>> BAD_WIRE = List.of(Wire.WireException.class, IllegalArgumentException.class, Xml.XmlException.class);
    private static final List<Class<? extends Throwable>> BAD_DER = List.of(Der.DerException.class);

    @TempDir
    private Path dir;

    /** Reads one input and drops the result. */
    private interface Reader {
        void read(byte[] input) throws Throwable;
    }

    private record Parser(String name, Reader reader, List<byte[]> samples, List<Class<? extends Throwable>> refusals) {
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static List<byte[]> texts(String... samples) {
        return Arrays.stream(samples).map(BrokenInputTest::ascii).toList();
    }

    private static List<byte[]> hex(String sample) {
        return List.of(HexFormat.of().parseHex(sample));
    }

    private static String text(byte[] input) {
        return new String(input, StandardCharsets.UTF_8);
    }

    private static Class<?> parameterType(Object value) {
        if (value instanceof Integer) {
            return int.class;
        }
        return value instanceof MemoryBudget.Room ? MemoryBudget.Room.class : value.getClass();
    }

    // Runs a parser that only its own package may call, where a number is the input's length and further values are fixed.
    private static Reader hidden(String type, String method, Class<?> inputType, Object... more) throws ReflectiveOperationException {
        Class<?>[] parameters = new Class<?>[1 + more.length];
        parameters[0] = inputType;
        for (int i = 0; i < more.length; i++) {
            parameters[i + 1] = parameterType(more[i]);
        }
        Method m = Class.forName("org.jtak." + type).getDeclaredMethod(method, parameters);
        m.setAccessible(true);
        return input -> {
            Object[] arguments = new Object[parameters.length];
            arguments[0] = converted(inputType, input);
            System.arraycopy(more, 0, arguments, 1, more.length);
            try {
                m.invoke(null, arguments);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
    }

    private static Object converted(Class<?> type, byte[] input) {
        if (type == byte[].class) {
            return input;
        }
        return type == String.class ? text(input) : new ByteArrayInputStream(input);
    }

    private static CotEvent event() {
        return CotEvent.parse("<event version='2.0' uid='A-1' type='a-f-G' how='m-g' time='2026-01-01T00:00:00Z' start='2026-01-01T00:00:00Z' stale='2026-01-01T00:10:00Z'>"
                + "<point lat='1.5' lon='2.5' hae='3' ce='4' le='5'/><detail><contact callsign='ALPHA' endpoint='*:-1:stcp'/><__group name='Cyan' role='Medic'/>"
                + "<status battery='80'/><takv device='x' platform='y' os='1' version='2'/><track course='90' speed='2'/><precisionlocation geopointsrc='GPS' altsrc='GPS'/>"
                + "<remarks>note &amp; more</remarks></detail></event>");
    }

    private static void readTwice(byte[] input) {
        CotEvent read = TakProto.decode(input).event();
        if (read != null) {
            TakProto.encodeEvent(read);
        }
    }

    private static void readStream(byte[] input) throws IOException {
        StreamReader in = new StreamReader(new ByteArrayInputStream(input), LIMIT);
        StreamReader.Frame read = in.next();
        while (read != null) {
            read = in.next();
        }
    }

    private static List<Parser> formats() throws Exception {
        List<Parser> out = new ArrayList<>();
        byte[] xml = ascii(event().toXmlString());
        byte[] binary = TakProto.encodeEvent(event());
        out.add(new Parser("events as XML", b -> CotEvent.parse(b).toXmlString(), List.of(xml), BAD_EVENT));
        out.add(new Parser("events as protobuf", BrokenInputTest::readTwice, List.of(binary, TakProto.encodeControl(1, 2)), BAD_WIRE));
        out.add(new Parser("a stream of events", BrokenInputTest::readStream, List.of(xml, TakProto.streamFrame(binary)), BAD_STREAM));
        out.add(new Parser("events over a web socket", hidden("api.StreamSocketRoutes", "decode", byte[].class, LIMIT), List.of(xml, binary), BAD_EVENT));
        out.add(new Parser("XML", b -> Xml.parse(b).toString(), List.of(xml, ascii("<?xml version='1.0'?><!-- c --><a b='&#65;'><![CDATA[x]]><c/></a>")), BAD_XML));
        out.add(new Parser("JSON", b -> Json.write(Json.parse(text(b))), texts("{\"a\":[1,-2.5e3,true,null,\"x\\u0041\\n\"],\"b\":{\"c\":\"\"}}"), BAD_JSON));
        out.add(new Parser("a CSV checklist", hidden("api.ExCheckRoutes", "parseCsvTemplate", String.class), texts("Name,\"Two, words\"\nText,Text\n1,\"a \"\"b\"\"\"\n"), BAD_VALUE));
        out.add(new Parser("CSV", b -> Csv.parse(text(b)), texts("a,\"b,c\"\r\n\"d\"\"e\",f\n"), NEVER));
        out.add(new Parser("schedules", b -> Cron.parse(text(b)), texts("0 30 2 * * *", "0 0/5 1-3 1,15 JAN MON-FRI"), BAD_VALUE));
        out.add(new Parser("MGRS places", b -> Mgrs.parse(text(b)), texts("33UXP0400012000", "10T FK 12345 67890"), BAD_VALUE));
        out.add(new Parser("typed places", b -> PositionText.parse(text(b)), texts("47.5, -122.5", "47\u00b030'15\"N 122\u00b030'W", "33UXP0400012000"), BAD_VALUE));
        out.add(new Parser("request addresses", hidden("http.Request", "parseQuery", String.class), texts("a=1&b=%20x&=&d"), BAD_REQUEST));
        out.add(new Parser("report places", hidden("api.CiTrapRoutes", "parseWktPoint", String.class), texts("POINT(-122.5 47.5)"), NEVER));
        out.add(new Parser("areas", hidden("api.InputRoutes", "parsePolygon", String.class), texts("0 0,1 0,1 1,0 1"), NEVER));
        out.add(new Parser("an Android manifest", Apk::parse, List.of(ApkTest.sampleManifest()), NEVER));
        out.add(new Parser("an Android resource table", hidden("util.Apk$Resources", "parse", byte[].class), List.of(ApkTest.sampleResources()), NEVER));
        return out;
    }

    private static List<Parser> federationAndMesh() throws Exception {
        List<Parser> out = new ArrayList<>();
        FigProto.Identity hq = new FigProto.Identity("HQ", "HQ-1", "main", 1, "server-1");
        FedProto.Event federated = new FedProto.Event();
        federated.event = event();
        federated.contact = new FedProto.Contact(1, "A-1", "ALPHA");
        federated.groups.add("Blue");
        federated.provenance.add(new FedProto.Provenance("server-1", "HQ"));
        FigProto.Rol program = new FigProto.Rol("create mission \"m\"\n{\"a\":1};", List.of(new FigProto.Blob(1, new byte[] {1, 2}, "a.bin")), List.of("Blue"),
                List.of(new FedProto.Provenance("server-1", "HQ")), 3, 1);
        out.add(new Parser("federated events", FedProto::decode, List.of(FedProto.encode(federated)), BAD_WIRE));
        out.add(new Parser("federation identities", FigProto::decodeIdentity, List.of(FigProto.encodeIdentity(hq)), BAD_WIRE));
        out.add(new Parser("federation subscriptions", FigProto::decodeSubscription, List.of(FigProto.encodeSubscription(hq, "1")), BAD_WIRE));
        out.add(new Parser("federation health", FigProto::decodeHealth, List.of(FigProto.encodeHealth(1)), BAD_WIRE));
        out.add(new Parser("federation groups", FigProto::decodeGroups, List.of(FigProto.encodeGroups(List.of("Blue", "Red"))), BAD_WIRE));
        out.add(new Parser("federation files", FigProto::decodeBlob, List.of(FigProto.encodeBlob(program.payload().getFirst())), BAD_WIRE));
        out.add(new Parser("federation programs", FigProto::decodeRol, List.of(FigProto.encodeRol(program)), BAD_WIRE));
        out.add(new Parser("federation tokens", FigProto::decodeToken, List.of(FigProto.encodeToken("sample")), BAD_WIRE));
        out.add(new Parser("federation program text", hidden("fed.Rol", "parse", String.class), texts("create mission \"m\"\n{\"a\":1};", "assign data_feed;"), BAD_PROGRAM));
        byte[] user = new Wire.Writer().str(1, "!abcd").str(2, "Long name").str(3, "LN").toByteArray();
        byte[] data = new Wire.Writer().uint(1, 4).bytes(2, user).toByteArray();
        byte[] packet = new Wire.Writer().uint(1, 7).uint(2, 8).bytes(4, data).uint(6, 9).toByteArray();
        byte[] envelope = new Wire.Writer().bytes(1, packet).str(2, "LongFast").str(3, "!gate").toByteArray();
        byte[] tak = new Wire.Writer().uint(1, 0).bytes(2, user).bytes(6, user).toByteArray();
        out.add(new Parser("mesh envelopes", Meshtastic.Envelope::parse, List.of(envelope), BAD_VALUE));
        out.add(new Parser("mesh packets", Meshtastic.Packet::parse, List.of(packet), BAD_VALUE));
        out.add(new Parser("mesh data", Meshtastic.Data::parse, List.of(data), BAD_VALUE));
        out.add(new Parser("mesh positions", Meshtastic.Position::parse, List.of(data), BAD_VALUE));
        out.add(new Parser("mesh users", Meshtastic.User::parse, List.of(user), BAD_VALUE));
        out.add(new Parser("mesh TAK packets", Meshtastic.TakPacket::parse, List.of(tak), BAD_VALUE));
        out.add(new Parser("mesh keys", b -> Meshtastic.parseKey(text(b)), texts("AQ==", "0x01", "default"), BAD_VALUE));
        return out;
    }

    private static List<Parser> connections() throws Exception {
        List<Parser> out = new ArrayList<>();
        out.add(new Parser("MQTT packets", hidden("mqtt.Packets", "read", InputStream.class, LIMIT, MemoryBudget.UNLIMITED),
                List.of(new byte[] {0x10, 4, 0, 2, 'M', 'Q'}, new byte[] {0x30, 5, 0, 1, 'a', 'h', 'i'}), BAD_STREAM));
        out.add(new Parser("TURN messages", hidden("net.Turn", "parse", byte[].class), hex("000100082112a442000102030405060708090a0b0006000361626300"), NEVER));
        out.add(new Parser("voice messages", hidden("voice.Pb", "parse", byte[].class), List.of(new Wire.Writer().str(1, "ann").uint(2, 5).bytes(3, new byte[] {1, 2, 3}).toByteArray()),
                NEVER));
        out.add(new Parser("header blocks", b -> new Hpack.Decoder(HEADER_TABLE_BYTES, LIMIT).decode(b),
                List.of(Hpack.encode(List.of(new Hpack.Field(":path", "/a"), new Hpack.Field("x-long-name", "value")))), BAD_HEADERS));
        out.add(new Parser("gRPC messages", hidden("http2.Grpc", "read", InputStream.class, LIMIT, "gzip", MemoryBudget.UNLIMITED),
                List.of(new byte[] {0, 0, 0, 0, 3, 1, 2, 3}), BAD_STREAM));
        out.add(new Parser("video requests", hidden("media.RtspServer", "readRequest", InputStream.class, MemoryBudget.UNLIMITED),
                texts("ANNOUNCE rtsp://h/live/a RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 4\r\n\r\nv=0\n"), BAD_STREAM));
        out.add(new Parser("video transports", hidden("media.RtspServer", "parseTransport", String.class),
                texts("RTP/AVP/TCP;unicast;interleaved=0-1;mode=record,RTP/AVP;client_port=5000-5001"), NEVER));
        out.add(new Parser("video descriptions", b -> Sdp.parse(b).marshal("x"),
                texts("v=0\r\ns=cam\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=fmtp:96 packetization-mode=1;sprop-parameter-sets=Z0LAHtkA2D3m,aMuMsg==\r\n"), BAD_VALUE));
        out.add(new Parser("video packets", Rtp::parse, List.of(Rtp.marshal(new Rtp.Header(true, 96, 7, 9, 5), new byte[] {1, 2, 3})), NEVER));
        out.add(new Parser("video sizes", H264::parseSps, hex("6764001facd9405005bb0110000003001000000303c0f1831960"), BAD_VALUE));
        out.add(new Parser("video commands", Amf::decode, List.of(Amf.encode("connect", 1.0, Map.of("app", "live", "flag", true), null)), NEVER));
        out.add(new Parser("video settings", hidden("media.RtmpServer", "parseAvcConfig", byte[].class, 0), hex("0164001fffe100046764001f01000268ee"), BAD_VALUE));
        return out;
    }

    private List<Parser> certificates() throws Exception {
        List<Parser> out = new ArrayList<>();
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(256);
        KeyPair key = ec.generateKeyPair();
        byte[] request = CertificateRequests.request("CN=ann", key, "SHA256withECDSA", "1.2.840.10045.4.3.2");
        byte[] certificate = CertAuthority.loadOrCreate(dir, "Org", "Unit", KEY_BITS).cert().getEncoded();
        out.add(new Parser("certificate requests", CertAuthority::parseCsr, List.of(request), BAD_KEY));
        out.add(new Parser("DER", Der::read, List.of(request, certificate), BAD_DER));
        out.add(new Parser("private keys", b -> Pem.readPrivateKey(text(b)), texts(Pem.privateKey(key.getPrivate())), BAD_KEY));
        out.add(new Parser("certificates", b -> Pem.readCertificates(text(b)), texts(Pem.certificate(CertAuthority.parse(certificate))), BAD_KEY));
        out.add(new Parser("binary certificates", CertAuthority::parse, List.of(certificate), BAD_CERTIFICATE));
        return out;
    }

    static byte[] damaged(byte[] sample, byte[] other, Random random) {
        byte[] b = sample.clone();
        for (int changes = 1 + random.nextInt(4); changes > 0; changes--) {
            int at = b.length == 0 ? 0 : random.nextInt(b.length);
            int to = at + random.nextInt(b.length - at + 1);
            b = switch (random.nextInt(7)) {
                case 0 -> Arrays.copyOf(b, at);
                case 1 -> joined(Arrays.copyOf(b, at), Arrays.copyOfRange(b, to, b.length));
                case 2 -> joined(Arrays.copyOf(b, to), Arrays.copyOfRange(b, at, b.length));
                case 3 -> joined(Arrays.copyOf(b, at), new byte[] {EDGES[random.nextInt(EDGES.length)]}, Arrays.copyOfRange(b, at, b.length));
                case 4 -> joined(Arrays.copyOf(b, at), other);
                default -> changed(b, at, random);
            };
        }
        return b;
    }

    private static byte[] changed(byte[] b, int at, Random random) {
        if (b.length > 0) {
            b[at] = random.nextBoolean() ? EDGES[random.nextInt(EDGES.length)] : (byte) (b[at] ^ 1 << random.nextInt(8));
        }
        return b;
    }

    private static byte[] joined(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static byte[] noise(Random random) {
        byte[] b = new byte[random.nextInt(NOISE_BYTES)];
        random.nextBytes(b);
        return b;
    }

    private static byte[] repeated(byte[] piece) {
        byte[] out = new byte[LONG_INPUT];
        for (int i = 0; i < out.length; i++) {
            out[i] = piece[i % piece.length];
        }
        return out;
    }

    private static void tryOne(Parser p, byte[] input) {
        long from = System.nanoTime();
        try {
            p.reader().read(input);
        } catch (Throwable t) {
            if (p.refusals().stream().noneMatch(c -> c.isInstance(t))) {
                String shown = HexFormat.of().formatHex(input, 0, Math.min(input.length, NOISE_BYTES));
                throw new AssertionError(p.name() + " broke with " + t + " on " + input.length + " bytes " + shown, t);
            }
        }
        long ms = (System.nanoTime() - from) / NANOS_PER_MS;
        assertTrue(ms < SLOWEST_MS, p.name() + " took " + ms + " ms for " + input.length + " bytes");
    }

    private static void tryAll(Parser p) throws Throwable {
        for (byte[] sample : p.samples()) {
            p.reader().read(sample);
            for (int end = 0; end < sample.length; end++) {
                tryOne(p, Arrays.copyOf(sample, end));
            }
        }
        Random random = new Random(SEED);
        for (int i = 0; i < TRIES; i++) {
            byte[] sample = p.samples().get(random.nextInt(p.samples().size()));
            byte[] other = p.samples().get(random.nextInt(p.samples().size()));
            tryOne(p, i % 8 == 0 ? noise(random) : damaged(sample, other, random));
        }
        for (byte edge : EDGES) {
            tryOne(p, repeated(new byte[] {edge}));
        }
        for (String piece : List.of("<a>", "{\"a\":", "[[", "a,", "\"\"", "&amp;", "<a b='", "-", "1 ", "\u0000\u0001")) {
            tryOne(p, repeated(ascii(piece)));
        }
        for (byte[] sample : p.samples()) {
            tryOne(p, repeated(sample));
        }
    }

    @TestFactory
    Stream<DynamicTest> everyParserRefusesBrokenInputAsItPromises() throws Exception {
        List<Parser> all = new ArrayList<>(formats());
        all.addAll(federationAndMesh());
        all.addAll(connections());
        all.addAll(certificates());
        return all.stream().map(p -> DynamicTest.dynamicTest(p.name(), () -> tryAll(p)));
    }
}
