package org.jtak;

import org.jtak.http2.Hpack;
import org.jtak.http2.Http2;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Http2Test {
    private static List<Hpack.Field> decode(Hpack.Decoder d, String hex) throws Exception {
        return d.decode(HexFormat.of().parseHex(hex));
    }

    private static List<Hpack.Field> f(String... kv) {
        return Http2.fields(kv);
    }

    @Test
    void decodesTheRfcRequestExamplesWithHuffman() throws Exception {
        Hpack.Decoder d = new Hpack.Decoder(4096, 1 << 20);
        assertEquals(f(":method", "GET", ":scheme", "http", ":path", "/", ":authority", "www.example.com"),
                decode(d, "828684418cf1e3c2e5f23a6ba0ab90f4ff"));
        assertEquals(f(":method", "GET", ":scheme", "http", ":path", "/", ":authority", "www.example.com", "cache-control", "no-cache"),
                decode(d, "828684be5886a8eb10649cbf"));
        assertEquals(f(":method", "GET", ":scheme", "https", ":path", "/index.html", ":authority", "www.example.com", "custom-key", "custom-value"),
                decode(d, "828785bf408825a849e95ba97d7f8925a849e95bb8e8b4bf"));
    }

    @Test
    void decodesTheRfcResponseExamplesWithEviction() throws Exception {
        Hpack.Decoder d = new Hpack.Decoder(256, 1 << 20);
        assertEquals(f(":status", "302", "cache-control", "private", "date", "Mon, 21 Oct 2013 20:13:21 GMT", "location", "https://www.example.com"),
                decode(d, "488264025885aec3771a4b6196d07abe941054d444a8200595040b8166e082a62d1bff6e919d29ad171863c78f0b97c8e9ae82ae43d3"));
        assertEquals(f(":status", "307", "cache-control", "private", "date", "Mon, 21 Oct 2013 20:13:21 GMT", "location", "https://www.example.com"),
                decode(d, "4883640effc1c0bf"));
        assertEquals(f(":status", "200", "cache-control", "private", "date", "Mon, 21 Oct 2013 20:13:22 GMT", "location", "https://www.example.com",
                "content-encoding", "gzip", "set-cookie", "foo=ASDJKHQKBZXOQWEOPIUAXQWEOIU; max-age=3600; version=1"),
                decode(d, "88c16196d07abe941054d444a8200595040b8166e084a62d1bffc05a839bd9ab77ad94e7821dd7f2e6c7b335dfdfcd5b3960d5af27087f3672c1ab270fb5291f9587316065c003ed4ee5b1063d5007"));
    }

    @Test
    void encodedHeadersDecodeAndBadBlocksAreRefused() throws Exception {
        List<Hpack.Field> h = f(":method", "POST", ":path", "/com.atakmap.FederatedChannel/HealthCheck", "content-type", "application/grpc", "te", "trailers");
        assertEquals(h, new Hpack.Decoder(4096, 1 << 20).decode(Hpack.encode(h)));
        assertThrows(Hpack.HpackException.class, () -> decode(new Hpack.Decoder(4096, 1 << 20), "be"));
        assertThrows(Hpack.HpackException.class, () -> decode(new Hpack.Decoder(4096, 1 << 20), "418cf1e3c2e5f23a6ba0ab90f4"));
        assertThrows(Hpack.HpackException.class, () -> decode(new Hpack.Decoder(4096, 40), "400a637573746f6d2d6b65790c637573746f6d2d76616c7565"));
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    void echoesLargeBodiesBothWaysWithFlowControlAndTrailers() throws Exception {
        echo(0, 40 << 20);
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    void echoesWithSmallSocketBuffersWithoutDeadlock() throws Exception {
        echo(8192, 8 << 20);
    }

    private static void echo(int socketBuffer, int size) throws Exception {
        Thread dog = watchdog("echo " + socketBuffer, 40);
        try (ServerSocket ss = new ServerSocket()) {
            if (socketBuffer > 0) {
                ss.setReceiveBufferSize(socketBuffer);
            }
            ss.bind(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8);
            Thread.ofVirtual().start(() -> {
                try (Socket s = ss.accept()) {
                    if (socketBuffer > 0) {
                        s.setSendBufferSize(socketBuffer);
                    }
                    Http2.serve(s, st -> {
                        String path = Http2.header(st.requestHeaders(), ":path");
                        st.sendHeaders(f(":status", "200", "x-path", path), false);
                        byte[] buf = new byte[100_000];
                        InputStream in = st.input();
                        for (int n; (n = in.read(buf)) > 0; ) {
                            st.sendData(buf, 0, n, false);
                        }
                        st.sendHeaders(f("grpc-status", "0"), true);
                    });
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Socket s = new Socket();
            if (socketBuffer > 0) {
                s.setReceiveBufferSize(socketBuffer);
                s.setSendBufferSize(socketBuffer);
            }
            s.connect(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), ss.getLocalPort()));
            try (Http2 c = Http2.client(s)) {
                byte[] body = new byte[size];
                new Random(7).nextBytes(body);
                for (int round = 0; round < 2; round++) {
                    Http2.Stream st = c.open(f(":method", "POST", ":scheme", "http", ":path", "/echo/" + round, ":authority", "x"), false);
                    Thread w = Thread.ofVirtual().start(() -> {
                        try {
                            st.sendData(body, 0, body.length, true);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                    assertEquals("/echo/" + round, Http2.header(st.responseHeaders(), "x-path"));
                    ByteArrayOutputStream got = new ByteArrayOutputStream();
                    st.input().transferTo(got);
                    w.join();
                    assertArrayEquals(body, got.toByteArray());
                    assertEquals("0", Http2.header(st.trailers(), "grpc-status"));
                }
            }
        }
        dog.interrupt();
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    void manyStreamsUnderTheStreamCreditThresholdDoNotStallTheConnection() throws Exception {
        Thread dog = watchdog("many streams", 40);
        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (Socket s = ss.accept()) {
                    Http2.serve(s, st -> {
                        long n = st.input().transferTo(java.io.OutputStream.nullOutputStream());
                        st.sendHeaders(f(":status", "200", "x-bytes", Long.toString(n)), true);
                    });
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            try (Http2 c = Http2.client(new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort()))) {
                byte[] body = new byte[3_500_000];
                List<Thread> senders = new java.util.ArrayList<>();
                List<Http2.Stream> streams = new java.util.ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    Http2.Stream st = c.open(f(":method", "POST", ":scheme", "http", ":path", "/s" + i, ":authority", "x"), false);
                    streams.add(st);
                    senders.add(Thread.ofVirtual().start(() -> {
                        try {
                            st.sendData(body, 0, body.length, true);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }));
                }
                for (Thread t : senders) {
                    t.join();
                }
                for (Http2.Stream st : streams) {
                    assertEquals(Integer.toString(body.length), Http2.header(st.responseHeaders(), "x-bytes"));
                }
            }
        }
        dog.interrupt();
    }

    /** Prints every thread, virtual ones included, if a test is still running after the given seconds. */
    private static Thread watchdog(String name, int seconds) {
        Thread caller = Thread.currentThread();
        return Thread.ofPlatform()
                .daemon()
                .start(() -> {
                    try {
                        Thread.sleep(seconds * 1000L);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!caller.isAlive()) {
                        return;
                    }
                    try {
                        java.nio.file.Path f =
                                java.nio.file.Files.createTempFile("http2-dump", ".txt");
                        java.nio.file.Files.delete(f);
                        java.lang.management.ManagementFactory.getPlatformMXBean(
                                        com.sun.management.HotSpotDiagnosticMXBean.class)
                                .dumpThreads(
                                        f.toString(),
                                        com.sun.management.HotSpotDiagnosticMXBean.ThreadDumpFormat
                                                .TEXT_PLAIN);
                        StringBuilder b = new StringBuilder("THREAD DUMP " + name + "\n");
                        for (String block : java.nio.file.Files.readString(f).split("\\R\\R")) {
                            if (block.contains("org.jtak")) {
                                b.append(block).append("\n\n");
                            }
                        }
                        System.err.println(b);
                    } catch (Exception e) {
                        System.err.println("thread dump failed " + e);
                    }
                });
    }
}
