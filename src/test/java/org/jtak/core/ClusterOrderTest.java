package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertTrue;
import org.jtak.util.Interruptible;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.jtak.Config;
import org.jtak.Server;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.jtak.util.Outbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Two nodes that change the same record must end up with the same record, whichever change arrives first. */
class ClusterOrderTest {
    private static final String STORE = "db/missions.jsonl";
    private static final int BUSY_ROUNDS = 500;
    private static final long BUSY_NANOS = 100_000;

    @TempDir
    private Path dir;
    private Server server;
    private Cluster cluster;
    private Collection records;

    @BeforeEach
    void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.cluster = Json.map("enabled", true, "secret", "cluster-secret-for-tests", "dial", List.of());
        c.save(dir.resolve("config.json"));
        server = new Server(dir, "test");
        server.start();
        cluster = server.cluster;
        records = Collection.find(server.dataDir.resolve("db"), "missions.jsonl");
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private static Map<String, Object> mission(String description) {
        return Json.map("name", "shared", "guid", "g-1", "groups", List.of("Blue"), "description", description);
    }

    private long version() {
        return Json.num(server.store("cluster-versions.jsonl").get(Cluster.vkey(STORE, "shared")), "t", 0);
    }

    private void arrives(String description, long version) {
        cluster.apply(Json.map("t", "kv", "c", STORE, "k", "shared", "v", mission(description), "ts", version));
    }

    private String description() {
        return Json.str(records.get("shared"), "description", "");
    }

    /** Both nodes see both changes, so the same rule has to choose the same one on each. */
    @Test
    void changesOfTheSameMomentEndTheSameWayOnBothNodes() {
        records.put("shared", mission("apple"));
        arrives("pear", version());
        assertEquals("pear", description());
        records.put("shared", mission("pear"));
        arrives("apple", version());
        assertEquals("pear", description());
        cluster.apply(Json.map("t", "kv", "c", STORE, "k", "shared", "d", true, "ts", version()));
        assertEquals("pear", description(), "a deletion of the same moment won on this node but would lose on the other");
        records.delete("shared");
        arrives("apple", version());
        assertEquals("apple", description());
    }

    /** Makes others wait for a store again and again until a thread ends. */
    private static Thread keepBusy(Collection store, Thread until) {
        return Thread.ofPlatform().start(() -> {
            while (until.isAlive()) {
                synchronized (store) {
                    LockSupport.parkNanos(BUSY_NANOS);
                }
                LockSupport.parkNanos(BUSY_NANOS);
            }
        });
    }

    @Test
    void anOlderChangeNeverReplacesANewerOne() throws Exception {
        CyclicBarrier together = new CyclicBarrier(2);
        records.put("shared", mission("start"));
        AtomicLong older = new AtomicLong();
        Thread other = Thread.ofPlatform().start(() -> {
            try {
                for (int i = 0; i < BUSY_ROUNDS; i++) {
                    together.await();
                    arrives("far " + i, older.get());
                    together.await();
                }
            } catch (InterruptedException | BrokenBarrierException e) {
                Thread.currentThread().interrupt();
            }
        });
        // This lets both changes wait for the record at the same time.
        Thread busy = keepBusy(records, other);
        int lost = 0;
        for (int i = 0; i < BUSY_ROUNDS; i++) {
            older.set(version() + 1);
            together.await();
            records.put("shared", mission("near " + i));
            together.await();
            lost += description().equals("near " + i) ? 0 : 1;
        }
        other.join();
        busy.join();
        assertEquals(0, lost, "changes made here were replaced by older ones from another node");
    }

    /** An old value sent with the number of its replacement would stay on the other node for good. */
    @Test
    void aNewNodeGetsEveryRecordWithItsOwnVersion() throws Exception {
        records.put("shared", mission("start"));
        Map<Long, String> written = new ConcurrentHashMap<>(Map.of(version(), "start"));
        Thread writer = Thread.ofPlatform().start(() -> {
            for (int i = 0; i < BUSY_ROUNDS; i++) {
                records.put("shared", mission("change " + i));
                written.put(version(), "change " + i);
            }
        });
        // This lets a change slip in between reading a record and reading its version.
        Thread busy = keepBusy(server.store("cluster-versions.jsonl"), writer);
        List<Map<String, Object>> sent = new ArrayList<>();
        while (writer.isAlive()) {
            Cluster.Link link = new Cluster.Link("two", "two", "");
            cluster.snapshot(link);
            ClusterLinkTest.messages(link).stream().map(Json::parseObject).filter(m -> "shared".equals(m.get("k"))).forEach(sent::add);
        }
        writer.join();
        busy.join();
        long wrong = sent.stream().filter(m -> !Json.str(Json.obj(m, "v"), "description", "").equals(written.get(Json.num(m, "ts", 0)))).count();
        assertEquals(0, wrong, "of " + sent.size() + " records, some had the version of another value");
    }

    @Test
    void aSnapshotStopsWithItsLink() {
        records.put("shared", mission("start"));
        records.put("gone", mission("gone"));
        records.delete("gone");
        Cluster.Link ended = new Cluster.Link("two", "two", "");
        ended.done.set(true);
        cluster.snapshot(ended);
        assertEquals(0, ended.out.size(), "records were queued for a link that ended");
    }

    @Test
    void recordsForAStoreThatIsClosedAreIgnored() throws Exception {
        records.close();
        arrives("late", Long.MAX_VALUE / 2);
        cluster.apply(Json.map("t", "kv", "c", "db/unknown.jsonl", "k", "x", "v", Map.of(), "ts", 1L));
        assertEquals(List.of(), server.store("cluster-versions.jsonl").keys(), "a change that was not applied was noted");
    }

    @Test
    void aRecordDeletedDuringACopyIsNotSentAsIfItWereThere() throws Exception {
        records.put("first", mission("first"));
        records.put("second", mission("second"));
        server.store("cluster-versions.jsonl").delete(Cluster.vkey(STORE, "first"));
        Cluster.Link link = new Cluster.Link("two", "two", "");
        int before = 0;
        for (Cluster.Store s : Cluster.STORES.subList(0, Cluster.STORES.indexOf(new Cluster.Store("db", "missions.jsonl", false)))) {
            Collection opened = Collection.find(server.dataDir.resolve(s.dir()), s.name());
            before += opened == null ? 0 : opened.size();
        }
        ClusterLinkTest.fill(link, ClusterLinkTest.QUEUE - before);
        Thread copy = Thread.ofPlatform().start(() -> cluster.snapshot(link));
        Interruptible.pauseUntil(Duration.ofSeconds(10), () -> link.out.size() == ClusterLinkTest.QUEUE);
        Interruptible.pauseUntil(Duration.ofSeconds(10), () -> copy.getState() == Thread.State.TIMED_WAITING);
        records.delete("second");
        List<Map<String, Object>> sent = new ArrayList<>();
        while (copy.isAlive() || link.out.size() > 0) {
            Outbox.Sized<String> message = link.out.poll(Duration.ofMillis(100));
            if (message != null) {
                sent.add(Json.parseObject(message.value));
            }
        }
        assertEquals(List.of(0L), sent.stream().filter(m -> "first".equals(m.get("k"))).map(m -> Json.num(m, "ts", -1)).toList(), "a record without a version must lose against any other");
        assertEquals(List.of(), sent.stream().filter(m -> "second".equals(m.get("k"))).toList());
        assertEquals("synced", sent.getLast().get("t"));
    }

    @Test
    void onlyDevicesAreAnnounced() throws Exception {
        List<Client> clients = new ArrayList<>();
        for (String uid : List.of("", "OTHER-SERVER", "PHONE")) {
            Client c = new Client("test", "test", new org.jtak.auth.Identity("test", false, java.util.Set.of(), java.util.Set.of(), "test"), Client.NOWHERE, 10);
            c.uid = uid;
            c.relay = uid.equals("OTHER-SERVER");
            assertTrue(server.broker.register(c));
            clients.add(c);
        }
        Cluster.Link link = new Cluster.Link("two", "two", "");
        cluster.snapshot(link);
        assertEquals(List.of("PHONE"), ClusterLinkTest.messages(link).stream().map(Json::parseObject).filter(m -> "here".equals(m.get("t"))).map(m -> m.get("uid")).toList());
        clients.forEach(Client::close);
    }
}
