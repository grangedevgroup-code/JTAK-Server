package org.jtak.core;

import org.jtak.Config;
import org.jtak.cot.CotEvent;
import org.jtak.util.Xml;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Routes CoT between connected clients by group, destination and subscription. */
public final class Broker {
    private static final Logger LOG = Logger.getLogger(Broker.class.getName());
    private static final Set<String> CONSUMED = Set.of("t-b", "t-b-a", "t-b-c", "t-b-q", "t-x-c-t-r", "t-x-takp-v",
            "t-x-takp-r");

    private final Supplier<Config> config;
    private final Map<String, Client> clients = new ConcurrentHashMap<>();
    private final Map<String, Client> byUid = new ConcurrentHashMap<>();
    private final Map<String, Client> byCallsign = new ConcurrentHashMap<>();
    private final Map<String, Message> latest = new ConcurrentHashMap<>();
    private final Map<String, Message> repeating = new ConcurrentHashMap<>();
    private final List<Consumer<Message>> listeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<Message>> routeOnly = new CopyOnWriteArrayList<>();
    private final List<Consumer<Client>> leaveListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<Client>> connectListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("broker-timer").daemon().factory());
    private volatile int repeaterSeconds = 10;
    private volatile Qos qos;
    private volatile java.util.function.Predicate<String> relayUsers = n -> false;
    private volatile String flowKey = "";
    private final List<Consumer<CotEvent>> preprocessors = new CopyOnWriteArrayList<>();
    private volatile Interceptor interceptor;

    /** Lets a plugin drop or replace an event a client sent before it is routed. */
    public interface Interceptor {
        /** Returns the event to route, a replacement, or null to drop it. */
        CotEvent filter(Client from, CotEvent e);
    }

    public void setInterceptor(Interceptor i) {
        interceptor = i;
    }
    private volatile long lastRepeat = System.nanoTime();
    private final java.util.concurrent.atomic.AtomicLong routed = new java.util.concurrent.atomic.AtomicLong();

    public Broker(Supplier<Config> config) {
        this.config = config;
        timer.scheduleAtFixedRate(Jobs.repeatable("closing idle connections", this::sweep), 5, 5, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(Jobs.repeatable("repeating alerts", this::repeat), 1, 1, TimeUnit.SECONDS);
    }

    private final List<java.util.function.BiConsumer<Message, CotEvent.Dest>> undelivered =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<Consumer<Client>> identified = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Adds a hook for direct messages whose recipient is not connected. */
    public void onUndelivered(java.util.function.BiConsumer<Message, CotEvent.Dest> l) {
        undelivered.add(l);
    }

    /** Adds a listener for messages delivered with route alone, without going through publish. */
    public void onRouteOnly(Consumer<Message> l) {
        routeOnly.add(l);
    }

    /** Adds a listener told when a registered client disconnects. */
    public void onLeave(Consumer<Client> l) {
        leaveListeners.add(l);
    }

    /** Adds a hook that runs when a client first reports its uid. */
    public void onIdentified(Consumer<Client> l) {
        identified.add(l);
    }

    /** Adds a hook that sees every published message. */
    public void addListener(Consumer<Message> l) {
        listeners.add(l);
    }

    public void removeListener(Consumer<Message> l) {
        listeners.remove(l);
    }

    public void onConnect(Consumer<Client> l) {
        connectListeners.add(l);
    }

    public Collection<Client> clients() {
        return clients.values();
    }

    public Client byUid(String uid) {
        return uid == null ? null : byUid.get(uid);
    }

    public Client byCallsign(String callsign) {
        return callsign == null ? null : byCallsign.get(callsign);
    }

    public Client byId(String id) {
        return clients.get(id);
    }

    public long routedCount() {
        return routed.get();
    }

    public List<Message> latest() {
        return new ArrayList<>(latest.values());
    }

    public Message latest(String uid) {
        return latest.get(uid);
    }

    public Collection<Message> repeating() {
        return repeating.values();
    }

    public boolean cancelRepeat(String uid) {
        return repeating.remove(uid) != null;
    }

    /** Stops repeating an alert when the reader is an administrator or can see it. */
    public boolean cancelRepeat(String uid, org.jtak.auth.Identity reader) {
        Message alert = repeating.get(uid);
        return alert != null && (alert.visibleTo(reader)) && repeating.remove(uid, alert);
    }

    private void cancelRepeat(String uid, Message cancel) {
        Message alert = repeating.get(uid);
        if (alert != null && mayCancel(cancel, alert)) {
            repeating.remove(uid, alert);
        }
    }

    private static boolean mayCancel(Message cancel, Message alert) {
        boolean sameSender = cancel.from != null && alert.from != null
                && cancel.from.identity().name().equals(alert.from.identity().name());
        return sameSender || cancel.everyone || alert.everyone || !Collections.disjoint(cancel.groups, alert.groups)
                || cancel.from != null && cancel.from.identity().admin();
    }

    public void setRepeaterSeconds(int s) {
        repeaterSeconds = Math.max(1, Math.min(3600, s));
    }

    public int repeaterSeconds() {
        return repeaterSeconds;
    }

    /** Sets which signed-in users are other servers and the flow tag key this server stamps on relayed events. */
    public void setRelays(java.util.function.Predicate<String> users, String key) {
        relayUsers = users;
        flowKey = key;
    }

    public String flowKey() {
        return flowKey;
    }

    /** Registers a connected client, starts its writer and replays the latest positions it may see. */
    public boolean register(Client c) {
        if (c.identity() != null && !c.relay && relayUsers.test(c.identity().name())) {
            c.relay = true;
            c.flowKey = flowKey;
        }
        if (clients.size() >= config.get().maxClients) {
            LOG.warning("refused client because the server has its maximum of " + config.get().maxClients
                    + " clients; raise maxClients in settings to allow more: " + c.describe());
            c.close();
            return false;
        }
        clients.put(c.id, c);
        c.onClose(() -> unregister(c));
        c.start();
        if (config.get().sendLatestSa) {
            Instant now = Instant.now();
            for (Message m : latest.values()) {
                if (!m.event.isStale(now) && m.readableBy(c.identity()) && m.from != c) {
                    c.send(m);
                }
            }
        }
        for (Consumer<Client> l : connectListeners) {
            l.accept(c);
        }
        LOG.info("client connected: " + c.describe());
        return true;
    }

    private void unregister(Client c) {
        Qos q0 = qos;
        if (q0 != null) {
            q0.forget(c);
        }
        if (clients.remove(c.id) == null) {
            return;
        }
        for (Consumer<Client> l : leaveListeners) {
            try {
                l.accept(c);
            } catch (RuntimeException ex) {
                LOG.log(java.util.logging.Level.WARNING, "leave listener failed", ex);
            }
        }
        List<String> gone = new ArrayList<>(c.relayed.keySet());
        if (!c.uid.isEmpty()) {
            gone.add(c.uid);
        }
        for (String uid : gone) {
            byUid.remove(uid, c);
            Message last = latest.get(uid);
            if (last != null && last.from == c && latest.remove(uid, last)) {
                String cs = last.event.callsign();
                if (!cs.isEmpty()) {
                    byCallsign.remove(cs, c);
                }
                disconnectNotice(last);
            }
        }
        if (!c.callsign.isEmpty()) {
            byCallsign.remove(c.callsign, c);
        }
        LOG.info("client disconnected: " + c.describe());
    }

    private void disconnectNotice(Message last) {
        CotEvent e = CotEvent.create(CotEvent.newUid(), "t-x-d-d", CotEvent.CONTROL_STALE_SECONDS);
        Xml link = e.detail.add("link").attr("uid", last.event.uid).attr("relation", "p-p");
        if (!last.event.type.isEmpty()) {
            link.attr("type", last.event.type);
        }
        Message m = new Message(e, last.from, last.groups);
        m.noCache = true;
        route(m);
    }

    /** Handles one event received from a client. */
    public void receive(Client c, CotEvent e) {
        c.lastSeen = Instant.now();
        c.received.incrementAndGet();
        switch (e.type) {
            case "t-x-c-t" -> {
                CotEvent pong = CotEvent.create("takPong", "t-x-c-t-r", CotEvent.CONTROL_STALE_SECONDS);
                pong.hae = 0;
                c.send(Message.server(pong));
                return;
            }
            case "t-x-c-f" -> {
                limitArea(c, e);
                return;
            }
            case "t-x-c-m" -> {
                Xml stats = e.detail.child("stats");
                if (stats != null && !stats.attr("battery").isEmpty()) {
                    c.battery = stats.attr("battery");
                }
                return;
            }
            case "t-x-c-i-e" -> {
                c.incognito = true;
                return;
            }
            case "t-x-c-i-d" -> {
                c.incognito = false;
                return;
            }
            default -> {
            }
        }
        if (CONSUMED.contains(e.type) || e.type.startsWith("t-x-takp")) {
            return;
        }
        if (c.relay) {
            receiveFederated(c, e, c.identity().inGroups(), 1, false);
            return;
        }
        if (c.incognito && !e.type.startsWith("t-x-") && e.destinations().isEmpty()) {
            return;
        }
        Qos q = qos;
        if (q != null && !q.allowRead(c, e, clients.size())) {
            c.dropped.incrementAndGet();
            return;
        }
        for (Consumer<CotEvent> p : preprocessors) {
            p.accept(e);
        }
        Interceptor ic = interceptor;
        if (ic != null && !e.type.startsWith("t-x-")) {
            e = ic.filter(c, e);
            if (e == null) {
                c.dropped.incrementAndGet();
                return;
            }
        }
        Message m = new Message(e, c, c.identity().inGroups());
        identify(c, e);
        publish(m);
    }

    /** Routes an event that arrived from a federated server, keeping its uid as a contact of that link. */
    public void receiveFederated(Client c, CotEvent e, Set<String> groups, long hops, boolean noHistory) {
        c.lastSeen = Instant.now();
        c.received.incrementAndGet();
        if (CONSUMED.contains(e.type) || e.type.startsWith("t-x-c") || e.type.startsWith("t-x-takp")
                || Message.hasFlowTag(e, flowKey)) {
            return;
        }
        for (Consumer<CotEvent> p : preprocessors) {
            p.accept(e);
        }
        Message m = new Message(e, c, groups);
        m.hops = hops;
        m.noHistory = noHistory;
        if (isSa(e)) {
            addRemote(c, e.uid, e.callsign());
        }
        publish(m);
    }

    /** Records a uid reachable through a relay or federate connection. */
    public void addRemote(Client c, String uid, String callsign) {
        if (uid.isEmpty()) {
            return;
        }
        Client local = byUid.get(uid);
        if (local != null && local != c && uid.equals(local.uid)) {
            return;
        }
        c.relayed.put(uid, callsign == null ? "" : callsign);
        byUid.put(uid, c);
        if (callsign != null && !callsign.isEmpty()) {
            Client named = byCallsign.get(callsign);
            if (named == null || named == c || !callsign.equals(named.callsign) || named.kind.equals("federate")) {
                byCallsign.put(callsign, c);
            }
        }
    }

    /** Forgets a uid that a relay or federate connection said has left, and tells local clients. */
    public void removeRemote(Client c, String uid, Set<String> groups) {
        String cs = c.relayed.remove(uid);
        Message last = latest.get(uid);
        boolean fromHere = last != null && last.from == c;
        if (last != null && !fromHere || last == null && cs == null) {
            return;
        }
        byUid.remove(uid, c);
        if (cs != null && !cs.isEmpty()) {
            byCallsign.remove(cs, c);
        }
        if (fromHere) {
            latest.remove(uid, last);
            disconnectNotice(last);
        } else {
            CotEvent e = CotEvent.create(CotEvent.newUid(), "t-x-d-d", CotEvent.CONTROL_STALE_SECONDS);
            e.detail.add("link").attr("uid", uid).attr("relation", "p-p");
            Message m = new Message(e, c, groups);
            m.noCache = true;
            route(m);
        }
    }

    /** Adds a step that may change each client event before it is routed. */
    public void addPreprocessor(Consumer<CotEvent> p) {
        preprocessors.add(p);
    }

    public void qos(Qos q) {
        this.qos = q;
    }

    // Sets or clears the areas a device wants events from, keeping the old ones when the request cannot be read.
    private static void limitArea(Client c, CotEvent request) {
        Xml subscription = request.detail.child("subscription");
        try {
            Client.AreaFilter filter = Client.AreaFilter.read(subscription == null ? null : subscription.child("geospatialFilter"));
            c.geoFilter = filter.boxes().isEmpty() ? null : filter;
        } catch (IllegalArgumentException e) {
            LOG.warning("ignored an area filter from " + c.describe() + " because " + e.getMessage());
        }
    }

    private void identify(Client c, CotEvent e) {
        if (!isSa(e)) {
            return;
        }
        String cs = e.callsign();
        boolean first = false;
        if (c.uid.isEmpty() || c.uid.equals(e.uid)) {
            first = c.uid.isEmpty();
            c.uid = e.uid;
            if (!cs.isEmpty() && !cs.equals(c.callsign)) {
                if (!c.callsign.isEmpty()) {
                    byCallsign.remove(c.callsign, c);
                }
                c.callsign = cs;
            }
            c.type = e.type;
            c.team = e.groupName();
            c.role = e.groupRole();
            Xml takv = e.detail.child("takv");
            if (takv != null) {
                c.takv = (takv.attr("platform") + " " + takv.attr("version")).trim();
            }
            Xml status = e.detail.child("status");
            if (status != null && !status.attr("battery").isEmpty()) {
                c.battery = status.attr("battery");
            }
        } else {
            c.relayed.put(e.uid, cs);
        }
        byUid.compute(e.uid, (uid, owner) -> owner == null || mayTakeOver(c, owner, uid.equals(owner.uid)) ? c : owner);
        if (!cs.isEmpty()) {
            byCallsign.compute(cs, (name, owner) -> owner == null || mayTakeOver(c, owner, name.equals(owner.callsign)) ? c : owner);
        }
        if (first) {
            for (Consumer<Client> l : identified) {
                timer.execute(() -> l.accept(c));
            }
        }
    }

    /** True when a connection may receive what is addressed to a uid or callsign another live connection reported first. */
    private static boolean mayTakeOver(Client c, Client owner, boolean ownersOwn) {
        return owner.isClosed() || !ownersOwn || owner.identity().anonymous()
                || owner.identity().name().equalsIgnoreCase(c.identity().name());
    }

    /** True for control types the server answers itself and never routes. */
    public static boolean consumed(String type) {
        return CONSUMED.contains(type) || type.startsWith("t-x-takp");
    }

    public static boolean isSa(CotEvent e) {
        if (!e.type.startsWith("a-")) {
            return false;
        }
        Xml contact = e.detail.child("contact");
        return contact != null && (contact.attrs.containsKey("endpoint") || e.detail.child("takv") != null);
    }

    public static boolean isEmergency(CotEvent e) {
        return e.type.startsWith("b-a-") && e.detail.child("emergency") != null;
    }

    public static boolean isEmergencyCancel(CotEvent e) {
        Xml em = e.detail.child("emergency");
        return e.type.equals("b-a-o-can") || em != null && em.attr("cancel").equalsIgnoreCase("true");
    }

    /** Publishes a message to listeners, caches and clients. */
    public void publish(Message m) {
        m.viaPublish = true;
        m.addressTo(recipients(m));
        for (Consumer<Message> l : listeners) {
            try {
                l.accept(m);
            } catch (RuntimeException ex) {
                LOG.log(java.util.logging.Level.WARNING, "message listener failed", ex);
            }
        }
        CotEvent e = m.event;
        if (!m.noCache && m.readers() == null && isSa(e)) {
            latest.put(e.uid, m);
        }
        if (isEmergency(e) || e.type.equals("b-a-o-can")) {
            if (isEmergencyCancel(e)) {
                cancelRepeat(e.uid, m);
                Xml link = e.detail.child("link");
                if (link != null) {
                    cancelRepeat(link.attr("uid"), m);
                }
            } else {
                repeating.compute(e.uid, (uid, alert) -> alert == null || mayCancel(m, alert) ? m : alert);
            }
        }
        route(m);
    }

    private volatile java.util.function.BiPredicate<Message, Client> deliveryFilter;

    /** Sets a check every delivery must pass, such as the federation hub policy. */
    public void setDeliveryFilter(java.util.function.BiPredicate<Message, Client> f) {
        deliveryFilter = f;
    }

    // The connected clients a message names, leaving out any in other groups.
    private List<Client> recipients(Message m) {
        return m.event.destinations().stream().map(d -> d.uid.isEmpty() ? byCallsign.get(d.callsign) : byUid.get(d.uid))
                .filter(c -> c != null && m.readableBy(c.identity())).toList();
    }

    /** Delivers a message to the clients that may read it. */
    public void route(Message m) {
        if (!m.viaPublish) {
            for (Consumer<Message> l : routeOnly) {
                try {
                    l.accept(m);
                } catch (RuntimeException ex) {
                    LOG.log(java.util.logging.Level.WARNING, "route listener failed", ex);
                }
            }
        }
        List<CotEvent.Dest> dests = m.event.destinations();
        boolean direct = false;
        List<Client> targets = new ArrayList<>();
        for (CotEvent.Dest d : dests) {
            if (d.isMission()) {
                direct = true;
                continue;
            }
            Client t = null;
            if (!d.uid.isEmpty()) {
                t = byUid.get(d.uid);
                direct = true;
            } else if (!d.callsign.isEmpty()) {
                t = byCallsign.get(d.callsign);
                direct = true;
            }
            if (t != null && !targets.contains(t)) {
                targets.add(t);
            } else if (t == null) {
                notDelivered(m, d);
            }
        }
        java.util.function.BiPredicate<Message, Client> gate = deliveryFilter;
        Message[] forClients = {m.hasRouting() ? null : m};
        if (direct) {
            for (Client t : targets) {
                if (t != m.from && m.readableBy(t.identity()) && (gate == null || gate.test(m, t))) {
                    deliver(t, m, forClients);
                }
            }
            return;
        }
        for (Client t : clients.values()) {
            if (t == m.from || !m.readableBy(t.identity()) || !t.wants(m) || (gate != null && !gate.test(m, t))) {
                continue;
            }
            deliver(t, m, forClients);
        }
    }

    /** Sends a message to one client when routing it now would reach that client. */
    void sendTo(Client c, Message m) {
        List<CotEvent.Dest> named = m.event.destinations().stream().filter(d -> d.isMission() || !d.uid.isEmpty() || !d.callsign.isEmpty()).toList();
        boolean isForClient = named.isEmpty() ? c.wants(m) : recipients(m).contains(c);
        java.util.function.BiPredicate<Message, Client> gate = deliveryFilter;
        if (isForClient && m.readableBy(c.identity()) && (gate == null || gate.test(m, c))) {
            deliver(c, m, new Message[] {m.hasRouting() ? null : m});
        }
    }

    private void notDelivered(Message m, CotEvent.Dest recipient) {
        for (java.util.function.BiConsumer<Message, CotEvent.Dest> l : undelivered) {
            try {
                l.accept(m, recipient);
            } catch (RuntimeException e) {
                LOG.log(java.util.logging.Level.WARNING, "could not keep message " + m.event.uid + " for a recipient who is offline", e);
            }
        }
    }

    // Gives other servers the message as sent and clients the copy without routing, made once on first use.
    private void deliver(Client t, Message m, Message[] forClients) {
        if (t.linksServers()) {
            deliver(t, m);
            return;
        }
        if (forClients[0] == null) {
            forClients[0] = m.withoutRouting();
        }
        deliver(t, forClients[0]);
    }

    private void deliver(Client t, Message m) {
        Qos q = qos;
        if (q != null && m.from != null && !q.allowDelivery(t, m.event, clients.size())) {
            return;
        }
        if (t.send(m)) {
            routed.incrementAndGet();
        }
    }

    /** Sends a message to everyone, as server notices do. */
    public void broadcast(CotEvent e) {
        route(Message.server(e));
    }

    void sweep() {
        Instant now = Instant.now();
        latest.values().removeIf(m -> m.event.isStale(now) && (m.from == null || m.from.isClosed()));
        repeating.values().removeIf(m -> m.from != null && m.from.isClosed() && m.event.isStale(now));
        int idle = config.get().idleTimeoutSec;
        if (idle > 0) {
            Instant cut = now.minusSeconds(idle);
            for (Client c : clients.values()) {
                if (c.lastSeen.isBefore(cut)) {
                    LOG.info("closing client idle for over " + idle + " seconds: " + c.describe());
                    c.close();
                }
            }
        }
    }

    void repeat() {
        long now = System.nanoTime();
        if (now - lastRepeat < TimeUnit.SECONDS.toNanos(repeaterSeconds)) {
            return;
        }
        lastRepeat = now;
        for (Message m : repeating.values()) {
            route(m);
        }
    }

    public void shutdown() {
        timer.shutdownNow();
        for (Client c : clients.values()) {
            c.close();
        }
    }
}
