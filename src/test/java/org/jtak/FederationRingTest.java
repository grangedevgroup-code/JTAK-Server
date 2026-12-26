package org.jtak;

import org.jtak.FederationTest.Tak;
import org.jtak.cot.CotEvent;
import org.jtak.fed.FedConfig;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Three servers that each link to the next. With the last linked to the first, whatever is passed on can come back around. */
class FederationRingTest {
    private static final int SERVERS = 3;
    private static final long QUIET_MS = 1500;
    /** Enough to show that a package never stops without waiting for the flood. */
    private static final int TOO_OFTEN = 5;
    private final List<Server> ring = new ArrayList<>();

    @AfterEach
    void stop() {
        ring.forEach(Server::close);
    }

    private void link(boolean closed) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        List<String> authorities = new ArrayList<>();
        List<Integer> ports = new ArrayList<>();
        for (int i = 0; i < SERVERS; i++) {
            Server s = FederationTest.server("Ring" + i, FederationTest.freePort());
            Config c = s.config();
            c.httpPort = FederationTest.freePort();
            ring.add(s);
            s.start();
            authorities.add(Pem.certificate(s.ca.cert()));
            ports.add(FederationTest.freePort());
        }
        for (int i = 0; i < SERVERS; i++) {
            int own = ports.get(i);
            int next = (i + 1) % SERVERS;
            boolean links = closed || next != 0;
            ring.get(i).federation.config.update(x -> {
                x.put("enabled", true);
                x.put("v1Port", 0);
                x.put("v2Port", own);
                FedConfig.list(x, "trustedCAs").addAll(authorities);
                FedConfig.list(x, "outgoing").add(Json.map("name", "Ring" + next, "address", "127.0.0.1", "port", ports.get(next),
                        "protocolVersion", 2, "enabled", links, "reconnectInterval", 1));
            });
            ring.get(i).federation.apply();
        }
        int ends = 2 * (closed ? SERVERS : SERVERS - 1);
        FederationTest.await(() -> ring.stream().mapToInt(s -> s.federation.connectedCount()).sum() == ends, 20_000);
    }

    /** Sends a package from the first server and returns the announcements that a device on each server gets. */
    private List<List<CotEvent>> announcements(byte[] data) throws Exception {
        String hash = FederationRolTest.sha256(data);
        URI upload = URI.create(address(ring.getFirst()) + "/Marti/sync/missionupload?hash=" + hash + "&filename=ring.zip");
        HttpResponse<String> up = HttpClient.newHttpClient().send(HttpRequest.newBuilder(upload).header("Content-Type", "application/zip")
                .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, up.statusCode(), up.body());
        CotEvent share = CotEvent.create("ring-share", "b-f-t-r", 300);
        share.detail.add("fileshare").attr("filename", "ring.zip").attr("name", "ring.zip").attr("sha256", hash);
        List<Tak> devices = new ArrayList<>();
        for (Server s : ring) {
            devices.add(new Tak(s.config().tcpPort));
        }
        try (Tak sender = new Tak(ring.getFirst().config().tcpPort)) {
            FederationTest.await(() -> ring.stream().allMatch(s -> s.broker.clients().stream().anyMatch(c -> c.kind.equals("tcp"))), 5000);
            sender.out.write(share.toXmlString().getBytes(StandardCharsets.UTF_8));
            sender.out.flush();
            List<List<CotEvent>> told = new ArrayList<>();
            for (Tak device : devices) {
                told.add(shares(device));
            }
            return told;
        } finally {
            for (Tak device : devices) {
                device.close();
            }
        }
    }

    private static String address(Server s) {
        return "http://127.0.0.1:" + s.config().httpPort;
    }

    private static List<CotEvent> shares(Tak device) throws InterruptedException {
        List<CotEvent> told = new ArrayList<>();
        CotEvent e;
        while (told.size() < TOO_OFTEN && (e = device.events.poll(QUIET_MS, TimeUnit.MILLISECONDS)) != null) {
            if (e.type.equals("b-f-t-r")) {
                told.add(e);
            }
        }
        return told;
    }

    /** Every server passes a package on under a new event id, so only the package's own trail can end the circle. */
    @Test
    void aPackageGoesAroundOnlyOnce() throws Exception {
        link(true);
        List<Integer> told = announcements("passed around".getBytes(StandardCharsets.UTF_8)).stream().map(List::size).toList();
        assertEquals(List.of(1, 2, 2), told, "the far servers hear of it from both sides and the first only from the sender");
    }

    @Test
    void aPackageReachesTheThirdServerWithItsFile() throws Exception {
        link(false);
        byte[] data = "passed along".getBytes(StandardCharsets.UTF_8);
        List<List<CotEvent>> told = announcements(data);
        assertEquals(List.of(1, 1, 1), told.stream().map(List::size).toList());
        Server last = ring.getLast();
        String link = told.getLast().getFirst().detail.child("fileshare").attr("senderUrl");
        assertTrue(link.startsWith(address(last) + "/"), "a device on the third server was sent to " + link);
        assertTrue(last.files.exists(FederationRolTest.sha256(data)), "the third server did not get the file");
    }
}
