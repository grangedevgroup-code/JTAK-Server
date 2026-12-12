package org.jtak.core;

import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.proto.TakProto;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/** A routed CoT event with its sender and lazily built wire encodings. */
public final class Message {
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

    static final String FLOW_TAGS = "_flow-tags_";
    private static final String ROUTING = "marti";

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
        m.everyone = everyone;
        m.noCache = noCache;
        m.feed = feed;
        m.noHistory = noHistory;
        m.hops = hops;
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

    /** True when the event already passed through the server with this flow tag key. */
    public static boolean hasFlowTag(CotEvent e, String key) {
        org.jtak.util.Xml tags = key == null || key.isEmpty() ? null : e.detail.child(FLOW_TAGS);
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
