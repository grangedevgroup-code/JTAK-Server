package org.jtak.core;

import org.jtak.Config;
import org.jtak.cot.CotEvent;
import org.jtak.store.Collection;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.function.Supplier;

/** Holds direct GeoChat for offline recipients and delivers it when they reconnect. */
public final class ChatStore implements java.io.Closeable {
    private static final Duration KEEP = Duration.ofDays(7);
    private static final int MAX_PENDING = 10000;
    private final Collection pending;
    private final Supplier<Config> config;

    public ChatStore(Path dbDir, Broker broker, Supplier<Config> config) throws IOException {
        this.pending = new Collection(dbDir.resolve("pending-chat.jsonl"));
        this.config = config;
        broker.onUndelivered(this::hold);
        broker.onIdentified(this::deliver);
    }

    private void hold(Message m, CotEvent.Dest d) {
        if (!config.get().storeForwardChat || !m.event.type.startsWith("b-t-f") || pending.size() >= MAX_PENDING) {
            return;
        }
        String to = d.uid.isEmpty() ? "cs:" + d.callsign : "uid:" + d.uid;
        pending.put(m.event.uid + "|" + to, Json.map("to", to, "xml", m.event.toXmlString(),
                "groups", new java.util.ArrayList<>(m.groups), "everyone", m.everyone,
                "expires", Instant.now().plus(KEEP).toString()));
    }

    private void deliver(Client c) {
        if (!config.get().storeForwardChat) {
            return;
        }
        Instant now = Instant.now();
        for (String k : pending.keys()) {
            Map<String, Object> rec = pending.get(k);
            if (rec == null) {
                continue;
            }
            if (Instant.parse(Json.str(rec, "expires", now.toString())).isBefore(now)) {
                pending.delete(k);
                continue;
            }
            String to = Json.str(rec, "to", "");
            boolean mine = to.equals("uid:" + c.uid) || !c.callsign.isEmpty() && to.equalsIgnoreCase("cs:" + c.callsign);
            if (!mine) {
                continue;
            }
            Message m = new Message(CotEvent.parse(Json.str(rec, "xml", "")), null,
                    new LinkedHashSet<>(Json.strings(rec, "groups")));
            m.everyone = Json.bool(rec, "everyone", false);
            m.noCache = true;
            if ((m.everyone || m.readableBy(c.identity())) && c.send(m)) {
                pending.delete(k);
            }
        }
    }

    public int size() {
        return pending.size();
    }

    @Override
    public void close() throws IOException {
        pending.close();
    }
}
