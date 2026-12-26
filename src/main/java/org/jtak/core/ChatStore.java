package org.jtak.core;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.jtak.Config;
import org.jtak.cot.CotEvent;
import org.jtak.store.Collection;
import org.jtak.util.Digests;
import org.jtak.util.Json;
import org.jtak.util.MemoryShare;

/** Keeps direct chat until its recipient has it, and sends it again when the recipient's device comes back. */
public final class ChatStore implements Broker.DirectMessages, java.io.Closeable {
    private static final Duration KEEP = Duration.ofDays(7);
    // How long a message to a connected device is kept when the settings say not to keep any for absent people.
    private static final Duration KEEP_SENT = Duration.ofMinutes(30);
    private static final int MAX_PENDING = 10000;
    private static final Logger LOG = Logger.getLogger(ChatStore.class.getName());
    private final long mostBytes;
    private final Collection pending;
    private final Map<String, Map<String, Object>> justSent = new ConcurrentHashMap<>();
    private final Supplier<Config> config;
    private final BiPredicate<Message, CotEvent.Dest> isHandledElsewhere;

    /** Keeps messages in this folder, except those another server of the cluster takes care of. */
    public ChatStore(Path dbDir, Broker broker, Supplier<Config> config, BiPredicate<Message, CotEvent.Dest> isHandledElsewhere) throws IOException {
        this(dbDir, broker, config, isHandledElsewhere, MemoryShare.bytes(MemoryShare.WAITING_CHATS_PERCENT));
    }

    ChatStore(Path dbDir, Broker broker, Supplier<Config> config, BiPredicate<Message, CotEvent.Dest> isHandledElsewhere, long mostBytes) throws IOException {
        this.isHandledElsewhere = isHandledElsewhere;
        this.pending = new Collection(dbDir.resolve("pending-chat.jsonl"), new Collection.Limit(mostBytes, message -> false));
        this.mostBytes = mostBytes;
        this.config = config;
        broker.directMessages(this);
        broker.onIdentified(this::deliver);
    }

    @Override
    public void recipientIsAway(Message m, CotEvent.Dest to) {
        if (config.get().storeForwardChat && isChat(m) && !isHandledElsewhere.test(m, to)) {
            keep(m, to, "");
        }
    }

    @Override
    public String sending(Message m, CotEvent.Dest to, Client device) {
        String user = device.identity().anonymous() ? "" : device.identity().name();
        return isChat(m) ? keep(m, to, user) : null;
    }

    @Override
    public void arrived(List<String> ids) {
        ids.forEach(this::forget);
    }

    private static boolean isChat(Message m) {
        return m.event.type.startsWith("b-t-f");
    }

    // Keeps a message for one user, or for whoever has the device when the user is empty, and returns its id, or null when too many are waiting already.
    private String keep(Message m, CotEvent.Dest to, String user) {
        boolean isSaved = config.get().storeForwardChat;
        Instant now = Instant.now();
        justSent.values().removeIf(message -> isExpired(message, now));
        String recipient = to.uid.isEmpty() ? "cs:" + to.callsign : "uid:" + to.uid;
        String xml = m.event.toXmlString();
        long used = isSaved ? pending.memory() : justSent.values().stream().mapToLong(message -> Json.str(message, "xml", "").length()).sum();
        if ((isSaved ? pending.size() : justSent.size()) >= MAX_PENDING || used + xml.length() > mostBytes) {
            LOG.warning("a chat message is only sent once because too many are waiting: " + m.event.uid);
            return null;
        }
        String id = m.event.uid + "|" + recipient;
        Map<String, Object> earlier = isSaved ? pending.get(id) : justSent.get(id);
        if (earlier != null && !xml.equals(earlier.get("xml"))) {
            // Simple senders use one uid for all their messages.
            id += "|" + Digests.sha256Hex(xml);
        }
        Map<String, Object> message = Json.map("to", recipient, "user", user, "xml", xml, "groups", new ArrayList<>(m.groups), "everyone", m.everyone,
                "expires", now.plus(isSaved ? KEEP : KEEP_SENT).toString());
        if (isSaved) {
            pending.put(id, message);
        } else {
            justSent.put(id, message);
        }
        return id;
    }

    private void forget(String id) {
        if (justSent.remove(id) == null) {
            pending.delete(id);
        }
    }

    private static boolean isExpired(Map<String, Object> message, Instant now) {
        return !CotEvent.time(Json.str(message, "expires", "")).isAfter(now);
    }

    void deliver(Client c) {
        if (config.get().storeForwardChat) {
            pending.entries().forEach((id, message) -> deliver(c, id, message));
        }
        justSent.forEach((id, message) -> deliver(c, id, message));
    }

    private void deliver(Client c, String id, Map<String, Object> message) {
        Instant now = Instant.now();
        if (isExpired(message, now)) {
            forget(id);
            return;
        }
        String to = Json.str(message, "to", "");
        String user = Json.str(message, "user", "");
        boolean isTheirDevice = to.equals("uid:" + c.uid) || !c.callsign.isEmpty() && to.equalsIgnoreCase("cs:" + c.callsign);
        boolean isTheirAccount = user.isEmpty() || user.equalsIgnoreCase(c.identity().name());
        if (!isTheirDevice || !isTheirAccount) {
            return;
        }
        Message m = new Message(CotEvent.parse(Json.str(message, "xml", "")), null, new LinkedHashSet<>(Json.strings(message, "groups")));
        m.everyone = Json.bool(message, "everyone", false);
        m.noCache = true;
        if ((m.everyone || m.readableBy(c.identity())) && c.unconfirmed.add(id, m.event.uid) && !c.send(m)) {
            c.unconfirmed.remove(id);
        }
    }

    @Override
    public void close() throws IOException {
        pending.close();
    }
}
