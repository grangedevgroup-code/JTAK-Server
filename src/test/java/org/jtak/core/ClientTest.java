package org.jtak.core;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.util.Interruptible;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One connection as the rest of the server sees it. */
class ClientTest {
    private static final int LARGE_CHARS = 4 << 20;

    private static Client client(String kind, Client.Sink sink) {
        return new Client(kind, "test", Identity.anonymous("Blue"), sink, 10);
    }

    private static CotEvent at(String type, double lat, double lon) {
        CotEvent e = CotEvent.create("P", type, 60);
        e.lat = lat;
        e.lon = lon;
        return e;
    }

    @Test
    void anAreaLetsInWhatLiesInsideIt() {
        Client.AreaFilter area = new Client.AreaFilter(List.of(new Client.Box(10, 20, 11, 21)), false);
        assertTrue(area.wants(at("a-f-G", 10.5, 20.5)) && area.wants(at("a-f-G", 10, 21)));
        for (double[] outside : new double[][] {{9, 20.5}, {12, 20.5}, {10.5, 19}, {10.5, 22}}) {
            assertFalse(area.wants(at("a-f-G", outside[0], outside[1])), outside[0] + "," + outside[1]);
        }
        assertTrue(area.wants(at("b-t-f", 0, 0)), "only positions have an area");
        Client.AreaFilter everyDevice = new Client.AreaFilter(List.of(), true);
        CotEvent device = at("a-f-G-U-C", 0, 0);
        device.detail.add("contact").attr("callsign", "Ann").attr("endpoint", "*:-1:stcp");
        assertTrue(everyDevice.wants(device));
        assertFalse(everyDevice.wants(at("a-f-G", 0, 0)));
    }

    @Test
    void onlyConnectionsToOtherServersLinkServers() {
        assertTrue(client("federate", Client.NOWHERE).linksServers() && client("cluster", Client.NOWHERE).linksServers());
        Client relay = client("tls", Client.NOWHERE);
        assertFalse(relay.linksServers());
        relay.relay = true;
        assertTrue(relay.linksServers());
    }

    @Test
    void whoeverWaitsForTheEndIsToldOnce() {
        Client c = client("tcp", Client.NOWHERE);
        AtomicInteger told = new AtomicInteger();
        c.onClose(told::incrementAndGet);
        c.close();
        c.close();
        assertEquals(1, told.get());
        c.onClose(told::incrementAndGet);
        assertEquals(2, told.get(), "a callback added after the end was not run");
    }

    /** The same message is sent again and again, so that the test itself needs little memory. */
    @Test
    void largeMessagesForADeviceThatNeverReadsDoNotUseUpTheMemory() {
        Client stuck = new Client("tls", "test", Identity.anonymous("Blue"), Client.NOWHERE, 2048);
        CotEvent event = CotEvent.create("LARGE", "b-m-p", 60);
        event.detail.add("remarks").text = "x".repeat(LARGE_CHARS);
        Message large = Message.server(event);
        long queued = 0;
        while (stuck.send(large)) {
            queued += LARGE_CHARS;
        }
        assertTrue(queued > 0 && queued < Runtime.getRuntime().maxMemory() / 2, queued + " characters wait for one device");
        assertEquals(1, stuck.dropped.get());
        stuck.close();
        assertFalse(stuck.send(large));
    }

    /** Two writers would mix the messages up. */
    @Test
    void startingTwiceKeepsOneWriter() throws Exception {
        CountDownLatch firstArrived = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        List<String> written = new CopyOnWriteArrayList<>();
        Client c = client("tcp", new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) {
                written.add(CotEvent.parse(data).uid);
                firstArrived.countDown();
                Interruptible.finished(goOn::await);
            }

            @Override
            public void flush() {
                // Nothing is buffered.
            }

            @Override
            public void close() {
                // Nothing is open.
            }
        });
        c.start();
        c.start();
        c.send(Message.server(CotEvent.create("ONE", "b-t-f", 60)));
        c.send(Message.server(CotEvent.create("TWO", "b-t-f", 60)));
        firstArrived.await();
        Thread.sleep(200);
        assertEquals(1, written.size(), "a second writer took the next message: " + written);
        goOn.countDown();
        DeliveryTest.await(() -> written.equals(List.of("ONE", "TWO")), "the messages did not arrive in order");
        c.close();
    }
}
