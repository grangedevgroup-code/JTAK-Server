package org.jtak.core;

import org.jtak.cot.CotEvent;
import org.jtak.store.Collection;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/** Map objects an admin chose to resend every minute and to every client that connects. */
public final class Repeated implements java.io.Closeable {
    // Repeated objects stay on maps for five minutes after each send unless their record says otherwise.
    private static final int DEFAULT_LIFETIME_SECONDS = 300;
    // An object must outlive the minute until it is sent again.
    private static final int SHORTEST_LIFETIME_SECONDS = 60;
    private static final Logger LOG = Logger.getLogger(Repeated.class.getName());
    private final Collection db;
    private final Broker broker;

    public Repeated(Path dbDir, Broker broker) throws IOException {
        this.db = new Collection(dbDir.resolve("repeated.jsonl"));
        this.broker = broker;
        broker.onIdentified(this::sendTo);
    }

    /** Starts repeating the latest message for an object and returns its record. */
    public Map<String, Object> add(Message m, String creator) {
        CotEvent e = m.event;
        long life = Duration.between(e.start, e.stale).toSeconds();
        if (life < SHORTEST_LIFETIME_SECONDS) {
            life = DEFAULT_LIFETIME_SECONDS;
        }
        Map<String, Object> rec = Json.map("uid", e.uid, "type", e.type, "callsign", e.callsign(), "xml", e.toXmlString(),
                "groups", new ArrayList<>(m.groups), "everyone", m.everyone, "lifetimeSec", life,
                "creator", creator == null ? "" : creator, "created", Instant.now().toString());
        db.put(e.uid, rec);
        LOG.info("message will be repeated uid=" + e.uid + " by " + creator);
        return rec;
    }

    /** Stops repeating an object and tells clients to remove it, returning false when it was not repeated. */
    public boolean remove(String uid) {
        Map<String, Object> rec = db.get(uid);
        if (rec == null) {
            return false;
        }
        db.delete(uid);
        CotEvent del = CotEvent.create(CotEvent.newUid(), "t-x-d-d", CotEvent.CONTROL_STALE_SECONDS);
        del.detail.add("link").attr("uid", uid).attr("relation", "none").attr("type", Json.str(rec, "type", ""));
        del.detail.add("__forcedelete");
        Message m = new Message(del, null, new LinkedHashSet<>(Json.strings(rec, "groups")));
        m.everyone = Json.bool(rec, "everyone", false);
        m.noCache = true;
        broker.route(m);
        LOG.info("message no longer repeated uid=" + uid);
        return true;
    }

    /** Repeated objects, newest first. */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>(db.values());
        out.sort(Comparator.comparing((Map<String, Object> r) -> Json.str(r, "created", "")).reversed());
        return out;
    }

    private Message message(Map<String, Object> rec) {
        CotEvent e;
        try {
            e = CotEvent.parse(Json.str(rec, "xml", ""));
        } catch (RuntimeException ex) {
            return null;
        }
        Instant now = Instant.now();
        e.time = now;
        e.start = now;
        e.stale = now.plusSeconds(Json.num(rec, "lifetimeSec", DEFAULT_LIFETIME_SECONDS));
        Message m = new Message(e, null, new LinkedHashSet<>(Json.strings(rec, "groups")));
        m.everyone = Json.bool(rec, "everyone", false);
        m.noCache = true;
        return m;
    }

    /** Sends every repeated object to the clients allowed to see it. */
    public void repeatAll() {
        for (Map<String, Object> rec : db.values()) {
            Message m = message(rec);
            if (m != null) {
                broker.route(m);
            }
        }
    }

    private void sendTo(Client c) {
        for (Map<String, Object> rec : db.values()) {
            Message m = message(rec);
            if (m != null) {
                broker.sendTo(c, m);
            }
        }
    }

    @Override
    public void close() throws IOException {
        db.close();
    }
}
