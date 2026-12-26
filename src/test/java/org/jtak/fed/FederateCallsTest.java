package org.jtak.fed;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.jtak.Server;
import org.jtak.http2.Grpc;
import org.jtak.http2.Hpack;
import org.jtak.http2.Http2;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The calls of a federate whose connection broke before the server noticed. */
class FederateCallsTest {
    private static final int MAX_MESSAGE_BYTES = 1000;
    private static final byte[] MESSAGE = {1};
    private static final int MOST_WAITING = 1000;

    // A call whose connection has ended.
    private static Grpc.ServerCall cutCall() throws Exception {
        CompletableFuture<Grpc.ServerCall> call = new CompletableFuture<>();
        try (ServerSocket door = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread server = Thread.ofVirtual().start(() -> {
                try (Socket s = door.accept()) {
                    Http2.serve(s, stream -> {
                        call.complete(new Grpc.ServerCall(stream, MAX_MESSAGE_BYTES));
                        stream.input().readAllBytes();
                    });
                } catch (IOException e) {
                    call.completeExceptionally(e);
                }
            });
            try (Http2 client = Http2.client(new Socket(door.getInetAddress(), door.getLocalPort()))) {
                client.open(List.of(new Hpack.Field(":method", "POST"), new Hpack.Field(":path", "/x"), new Hpack.Field(":scheme", "http"), new Hpack.Field(":authority", "x")), false);
                call.get(10, TimeUnit.SECONDS);
            }
            server.join();
        }
        return call.get();
    }

    @Test
    @Timeout(30)
    void aStreamThatBrokeIsForgottenAndTheOtherGoesOn(@TempDir Path dir) throws Exception {
        try (Server server = new Server(dir, "test"); KeptLog log = new KeptLog(FedV2.class)) {
            FedV2.Inbound federate = new FedV2(server.federation, server, null).new Inbound("partner");
            federate.rolStream(cutCall());
            federate.rol(MESSAGE);
            federate.rol(MESSAGE);
            assertEquals(1, log.count("ROL stream to federate partner ended"), "the second message went to the stream that broke");
            federate.events(cutCall());
            federate.event(MESSAGE);
            assertEquals(1, log.count("event stream to federate partner ended"));
            federate.close();
            federate.event(MESSAGE);
            assertEquals(1, log.count("no event stream open to federate partner"));
            Grpc.ServerCall late = cutCall();
            federate.began(late);
            assertNull(late.recv(), "a call that began after the end still waits for messages");
        }
    }

    /** A mission change that arrives before the creation of its mission would be lost. */
    @Test
    @Timeout(60)
    void newMissionMessagesNeverOvertakeWaitingOnes(@TempDir Path dir) throws Exception {
        CompletableFuture<Grpc.ServerCall> opened = new CompletableFuture<>();
        CompletableFuture<Void> isOver = new CompletableFuture<>();
        try (Server server = new Server(dir, "test"); ServerSocket door = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (Socket s = door.accept()) {
                    Http2.serve(s, stream -> {
                        opened.complete(new Grpc.ServerCall(stream, MAX_MESSAGE_BYTES));
                        isOver.join();
                    });
                } catch (IOException e) {
                    opened.completeExceptionally(e);
                }
            });
            FedV2.Inbound federate = new FedV2(server.federation, server, null).new Inbound("partner");
            try (Http2 client = Http2.client(new Socket(door.getInetAddress(), door.getLocalPort()));
                    Grpc.ClientCall partner = Grpc.ClientCall.open(client, "x", "/x", List.of(), MAX_MESSAGE_BYTES)) {
                Grpc.ServerCall call = opened.get(10, TimeUnit.SECONDS);
                for (int i = 0; i < MOST_WAITING; i++) {
                    federate.rol(numbered(i));
                }
                Thread stream = Thread.ofPlatform().start(() -> federate.rolStream(call));
                List<Integer> seen = new java.util.ArrayList<>(List.of(java.nio.ByteBuffer.wrap(partner.recv()).getInt()));
                for (int i = 0; i < MOST_WAITING; i++) {
                    federate.rol(numbered(MOST_WAITING + i));
                }
                stream.join();
                while (seen.size() < 2 * MOST_WAITING) {
                    seen.add(java.nio.ByteBuffer.wrap(partner.recv()).getInt());
                }
                assertEquals(java.util.stream.IntStream.range(0, 2 * MOST_WAITING).boxed().toList(), seen);
            } finally {
                isOver.complete(null);
            }
        }
    }

    private static byte[] numbered(int number) {
        return java.nio.ByteBuffer.allocate(Integer.BYTES).putInt(number).array();
    }

    @Test
    @Timeout(30)
    void onlyTheStreamThatEndsIsForgotten(@TempDir Path dir) throws Exception {
        try (Server server = new Server(dir, "test"); KeptLog log = new KeptLog(FedV2.class)) {
            FedV2.Inbound federate = new FedV2(server.federation, server, null).new Inbound("partner");
            Grpc.ServerCall older = cutCall();
            federate.rolStream(older);
            federate.events(older);
            federate.rolStream(cutCall());
            federate.events(cutCall());
            federate.dropRol(older);
            federate.dropEvents(older);
            federate.rol(MESSAGE);
            federate.event(MESSAGE);
            assertEquals(1, log.count("ROL stream to federate partner ended"), "the newer stream was forgotten");
            assertEquals(1, log.count("event stream to federate partner ended"), "the newer stream was forgotten");
        }
    }

    @Test
    @Timeout(30)
    void anEventWaitsForItsStreamUntilThePartnerLeaves(@TempDir Path dir) throws Exception {
        try (Server server = new Server(dir, "test"); KeptLog log = new KeptLog(FedV2.class)) {
            FedV2.Inbound federate = new FedV2(server.federation, server, null).new Inbound("partner");
            Thread waits = Thread.ofPlatform().start(() -> {
                try {
                    federate.event(MESSAGE);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            org.jtak.util.Interruptible.pauseUntil(java.time.Duration.ofSeconds(10), () -> waits.getState() == Thread.State.TIMED_WAITING);
            federate.close();
            waits.join();
            assertEquals(1, log.count("no event stream open to federate partner"));
            FedV2.Inbound slow = new FedV2(server.federation, server, null).new Inbound("slow partner");
            slow.eventWaitMillis = 0;
            slow.event(MESSAGE);
            assertEquals(1, log.count("no event stream open to federate slow partner"));
        }
    }

    @Test
    void theHealthChecksEndWithTheirThread() {
        CompletableFuture<String> failed = new CompletableFuture<>();
        Thread.currentThread().interrupt();
        FedV2.healthLoop(null, "", List.of(), failed);
        org.junit.jupiter.api.Assertions.assertTrue(Thread.interrupted());
        org.junit.jupiter.api.Assertions.assertFalse(failed.isDone());
    }

    @Test
    @Timeout(30)
    void nothingIsTakenAfterThePartnerLostItsAccess(@TempDir Path dir) throws Exception {
        CompletableFuture<Integer> taken = new CompletableFuture<>();
        try (Server server = new Server(dir, "test"); ServerSocket door = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            FedV2.Inbound federate = new FedV2(server.federation, server, null).new Inbound("partner");
            Thread.ofVirtual().start(() -> {
                try (Socket s = door.accept()) {
                    Http2.serve(s, stream -> {
                        int[] count = new int[1];
                        FedV2.takeAll(new Grpc.ServerCall(stream, MAX_MESSAGE_BYTES), federate, m -> {
                            count[0]++;
                            federate.close();
                        }, MESSAGE);
                        taken.complete(count[0]);
                    });
                } catch (IOException e) {
                    taken.completeExceptionally(e);
                }
            });
            try (Http2 client = Http2.client(new Socket(door.getInetAddress(), door.getLocalPort()));
                    Grpc.ClientCall partner = Grpc.ClientCall.open(client, "x", "/x", List.of(), MAX_MESSAGE_BYTES)) {
                partner.send(MESSAGE);
                partner.send(MESSAGE);
                assertEquals(1, taken.get(10, TimeUnit.SECONDS));
                assertEquals(Grpc.UNAVAILABLE, org.junit.jupiter.api.Assertions.assertThrows(Grpc.Status.class, partner::recv).code);
            }
        }
    }

    @Test
    void aPartnerIsNamedAfterItsCertificateAndAuthority(@TempDir Path dir) throws Exception {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Path store = dir.resolve("s.p12");
        for (String[] each : new String[][] {{"CN=north, O=Org", "north (north)"}, {"O=Org", ""}}) {
            java.nio.file.Files.deleteIfExists(store);
            assertEquals(0, new ProcessBuilder(keytool, "-genkeypair", "-alias", "c", "-keyalg", "RSA", "-dname", each[0], "-keystore", store.toString(), "-storepass", "changeit")
                    .redirectErrorStream(true).redirectOutput(dir.resolve("out.txt").toFile()).start().waitFor());
            java.security.KeyStore made = java.security.KeyStore.getInstance(store.toFile(), "changeit".toCharArray());
            assertEquals(each[1], Federation.nameOf((java.security.cert.X509Certificate) made.getCertificate("c")));
        }
    }
}
