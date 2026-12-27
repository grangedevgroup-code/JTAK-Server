package org.jtak.core;

import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.fed.FedProto;
import org.jtak.proto.TakProto;
import org.jtak.util.Outbox;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** A routed CoT event with its sender and lazily built wire encodings. */
public final class Message extends Outbox.Item {
    public final CotEvent event;
    /** The client that sent it, or null for messages the server made. */
    public final Client from;
    /** Groups the message was written into. */
    public final Set<String> groups;
    /** Sent to every client regardless of groups, used for server notices. */
    public boolean everyone;
    /** Kept out of the latest-position cache and history. */
    public boolean noCache;
    /** The uuid of the data feed it arrived on, or empty. */
    public String feed = "";
    /** Kept out of history while still cached and routed, for feeds that do not archive. */
    public boolean noHistory;
    /** Set once the message has gone through publish, so route hooks skip it. */
    public volatile boolean viaPublish;
    /** Federation hops the message has already made, zero for local messages. */
    public long hops;
    /** The servers a federated message went through before this one, first one first. */
    public List<FedProto.Provenance> passed = List.of();

    /** The account that sent it through the web, or null. */
    public Identity author;
    /** Who a message sent to named people is for, by account and device, or null when its groups decide. */
    private Set<String> readers;

    /** Who sent it over a connection or through the web, or null when the server made it. */
    public Identity sender() {
        return from == null ? author : from.identity();
    }

    /** True when it reaches a group that another message reached. */
    boolean sharesGroups(Message other) {
        return everyone || other.everyone || !java.util.Collections.disjoint(groups, other.groups);
    }

    /** True when it takes the place of an earlier message with its uid, which people in other groups cannot do. */
    boolean replaces(Message earlier) {
        return sharesGroups(earlier) || isFromSameUser(earlier);
    }

    // The account of a link to another server says nothing about who sent a message there.
    private boolean isFromSameUser(Message earlier) {
        Identity user = sender();
        Identity earlierUser = earlier.sender();
        boolean isKnown = user != null && earlierUser != null && !user.anonymous() && (from == null || !from.linksServers());
        return isKnown && user.name().equals(earlierUser.name());
    }

    static final String FLOW_TAGS = "_flow-tags_";
    private static final String ROUTING = "marti";
    private static final int EVENT_BYTES = 1 << 10;

    private volatile long memory;
    private volatile byte[] xml;
    private volatile byte[] proto;

    public Message(CotEvent event, Client from, Set<String> groups) {
        this.event = event;
        this.from = from;
        this.groups = groups;
    }

    public static Message server(CotEvent event) {
        Message m = new Message(event, null, Set.of());
        m.everyone = true;
        m.noCache = true;
        return m;
    }

    public byte[] xml() {
        byte[] b = xml;
        if (b == null) {
            b = event.toXmlString().getBytes(StandardCharsets.UTF_8);
            xml = b;
        }
        return b;
    }

    @Override
    protected long memory() {
        if (memory == 0) {
            memory = EVENT_BYTES + event.detail.memory();
        }
        return memory;
    }

    public byte[] protoFrame() {
        byte[] b = proto;
        if (b == null) {
            b = TakProto.streamFrame(TakProto.encodeEvent(event));
            proto = b;
        }
        return b;
    }

    /** A copy whose event carries this server's flow tag, so the event is dropped if it ever loops back. */
    public Message withFlowTag(String key) {
        CotEvent copy = CotEvent.parse(xml());
        org.jtak.util.Xml tags = copy.detail.child(FLOW_TAGS);
        if (tags == null) {
            tags = copy.detail.add(FLOW_TAGS);
        }
        tags.attr(key, java.time.Instant.now().toString());
        return copyWith(copy);
    }

    private Message copyWith(CotEvent copy) {
        Message m = new Message(copy, from, groups);
        m.author = author;
        m.readers = readers;
        m.everyone = everyone;
        m.noCache = noCache;
        m.feed = feed;
        m.noHistory = noHistory;
        m.hops = hops;
        m.passed = passed;
        m.viaPublish = viaPublish;
        return m;
    }

    // A copy without the marti routing element, which clients receive once the server has used it.
    public Message withoutRouting() {
        CotEvent copy = CotEvent.parse(xml());
        copy.detail.remove(ROUTING);
        return copyWith(copy);
    }

    // True when the event still carries a marti routing element.
    public boolean hasRouting() {
        return event.detail.child(ROUTING) != null;
    }

    /** Limits who may look the message up when it is addressed to people, given the clients it goes to. */
    void addressTo(List<Client> recipients) {
        if (!isDirect(event)) {
            return;
        }
        Set<String> to = new LinkedHashSet<>();
        for (CotEvent.Dest d : event.destinations()) {
            to.add(Readers.device(d.uid));
        }
        for (Client c : recipients) {
            to.add(Readers.account(c.identity()));
        }
        to.add(Readers.account(author));
        to.add(from == null ? "" : Readers.account(from.identity()));
        to.remove("");
        readers = to;
    }

    /** Lets the people who could look a direct message up before a restart do so again. */
    void addReaders(List<String> earlier) {
        if (readers != null) {
            readers.addAll(earlier);
        }
    }

    /** True when the event names people to receive it. */
    public static boolean isDirect(CotEvent e) {
        return e.destinations().stream().anyMatch(d -> !d.uid.isEmpty() || !d.callsign.isEmpty());
    }

    /** Who a direct message is for, or null when its groups decide. */
    public Set<String> readers() {
        return readers;
    }

    /** True when this person may look the message up after it was sent. */
    public boolean visibleTo(Identity viewer) {
        if (viewer.admin()) {
            return true;
        }
        return readers == null ? readableBy(viewer) : Readers.include(readers, viewer);
    }

    /** True when the event already passed through the server with this flow tag key. */
    public static boolean hasFlowTag(CotEvent e, String key) {
        org.jtak.util.Xml tags = e.detail.child(FLOW_TAGS);
        return tags != null && !tags.attr(key).isEmpty();
    }

    public boolean readableBy(Identity reader) {
        if (everyone) {
            return true;
        }
        for (String g : groups) {
            if (reader.outGroups().contains(g)) {
                return true;
            }
        }
        return false;
    }
}
