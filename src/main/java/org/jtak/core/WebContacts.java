package org.jtak.core;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.store.Collection;
import org.jtak.util.Json;

/** Announces people who wrote from the web page to devices that come back, because ATAK drops answers to anyone it was not told about. */
public final class WebContacts implements Closeable {
    private static final Duration KEEP = Duration.ofDays(7);
    private static final Duration SHOWN_FOR = Duration.ofDays(1);
    static final int MAX_CONTACTS = 10_000;
    private final Collection contacts;
    private final Broker broker;

    public WebContacts(Path dbDir, Broker broker) throws IOException {
        this.contacts = new Collection(dbDir.resolve("web-contacts.jsonl"));
        this.broker = broker;
        broker.addListener(this::remember);
        broker.onIdentified(this::announceTo);
    }

    private void remember(Message m) {
        boolean isFromAServer = m.from == null || m.from.linksServers();
        if (!isFromAServer || !m.event.uid.startsWith(Identity.WEB_UID_PREFIX) || !m.event.type.startsWith("a-")) {
            return;
        }
        List<CotEvent.Dest> only = m.event.destinations();
        String device = only.isEmpty() ? "" : only.getFirst().callsign;
        String id = m.event.uid + "|" + device;
        if (contacts.size() >= MAX_CONTACTS && !contacts.has(id)) {
            contacts.delete(contacts.keys().getFirst());
        }
        contacts.put(id, Json.map("device", device, "xml", m.event.toXmlString(),
                "groups", new ArrayList<>(m.groups), "everyone", m.everyone, "expires", Instant.now().plus(KEEP).toString()));
    }

    private void announceTo(Client c) {
        contacts.entries().forEach((id, contact) -> {
            if (!CotEvent.time(Json.str(contact, "expires", "")).isAfter(Instant.now())) {
                contacts.delete(id);
                return;
            }
            String device = Json.str(contact, "device", "");
            if (device.isEmpty() || device.equalsIgnoreCase(c.callsign)) {
                broker.sendTo(c, announcement(contact));
            }
        });
    }

    private static Message announcement(Map<String, Object> contact) {
        CotEvent person = CotEvent.parse(Json.str(contact, "xml", ""));
        person.time = Instant.now();
        person.start = person.time;
        person.stale = person.time.plus(SHOWN_FOR);
        Message m = new Message(person, null, new LinkedHashSet<>(Json.strings(contact, "groups")));
        m.everyone = Json.bool(contact, "everyone", false);
        m.noCache = true;
        return m;
    }

    @Override
    public void close() throws IOException {
        contacts.close();
    }
}
