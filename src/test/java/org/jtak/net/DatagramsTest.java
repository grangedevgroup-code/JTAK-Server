package org.jtak.net;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reading a UDP port through failures until it is closed. */
@Timeout(20)
class DatagramsTest {
    private static final int FAILS_AFTER_MS = 20;
    private static final int READING_MS = 1000;

    @Test
    void aFailureIsReportedAndTheNextPacketStillArrives() throws Exception {
        DatagramPacket packet = new DatagramPacket(new byte[10], 10);
        try (KeptLog log = new KeptLog(Datagrams.class); DatagramSocket port = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            port.setSoTimeout(FAILS_AFTER_MS);
            Thread sender = Thread.ofVirtual().start(() -> {
                try (DatagramSocket out = new DatagramSocket()) {
                    TimeUnit.MILLISECONDS.sleep(READING_MS);
                    out.send(new DatagramPacket(new byte[] {7}, 1, port.getLocalSocketAddress()));
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(Datagrams.receive(port, packet, "the test port"));
            sender.join();
            assertEquals(7, packet.getData()[0]);
            long failures = log.count("the test port could not receive and tries again");
            assertTrue(failures > 0 && failures <= READING_MS / 100 + 2, "tried " + failures + " times in a second");
        }
    }

    @Test
    void aPacketThatCannotBeHandledCostsOnlyItself() throws Exception {
        BlockingQueue<Integer> handled = new LinkedBlockingQueue<>();
        try (KeptLog log = new KeptLog(Datagrams.class);
                DatagramSocket port = new DatagramSocket(0, InetAddress.getLoopbackAddress());
                DatagramSocket out = new DatagramSocket()) {
            Thread reader = Thread.ofVirtual().start(() -> Datagrams.serve(port, 10, "the test port", p -> {
                handled.add(p.getLength());
                if (p.getLength() == 1) {
                    throw new IllegalStateException("a bad packet");
                }
                if (p.getLength() == 2) {
                    throw new OutOfMemoryError("no room for now");
                }
            }));
            for (int length : new int[] {1, 2, 3}) {
                out.send(new DatagramPacket(new byte[length], length, port.getLocalSocketAddress()));
            }
            for (int length : new int[] {1, 2, 3}) {
                assertEquals(length, handled.poll(5, TimeUnit.SECONDS));
            }
            assertTrue(log.has("the test port dropped a packet and goes on"), log.lines.toString());
            Datagrams.stop(port, reader);
            assertFalse(reader.isAlive());
        }
    }

    @Test
    void closingThePortEndsTheReading() throws Exception {
        try (KeptLog log = new KeptLog(Datagrams.class)) {
            DatagramSocket port = new DatagramSocket(0, InetAddress.getLoopbackAddress());
            Thread closer = Thread.ofVirtual().start(() -> {
                org.jtak.util.Interruptible.pause(READING_MS / 10);
                port.close();
            });
            assertFalse(Datagrams.receive(port, new DatagramPacket(new byte[10], 10), "the test port"));
            closer.join();
            assertFalse(log.has("could not receive"), "closing the port was reported as a failure");
        }
    }

    @Test
    void aStoppedPortIsFreeAtOnce() throws Exception {
        java.net.InetSocketAddress at = new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), org.jtak.TestPorts.free());
        for (int i = 0; i < 50; i++) {
            DatagramSocket port = new DatagramSocket(at);
            Datagrams.stop(port, Thread.ofVirtual().start(() -> Datagrams.receive(port, new DatagramPacket(new byte[10], 10), "the test port")));
        }
        Datagrams.stop(new DatagramSocket(at), null);
        new DatagramSocket(at).close();
    }

    @Test
    void aReaderThatDoesNotEndIsReported() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try (KeptLog log = new KeptLog(Datagrams.class)) {
            Thread stuck = Thread.ofVirtual().start(() -> org.jtak.util.Interruptible.succeeded(() -> release.await(1, TimeUnit.MINUTES)));
            Datagrams.stop(new DatagramSocket(0, InetAddress.getLoopbackAddress()), stuck);
            assertTrue(log.has("is still closing"));
            release.countDown();
            stuck.join();
        }
    }
}
