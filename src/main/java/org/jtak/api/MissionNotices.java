package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Tells mission subscribers and federates about changes, and stores CoT sent to a mission. */
final class MissionNotices {
    private final Api api;
    private final MissionRoutes missions;

    MissionNotices(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    // The subscription of the user streaming from this device, or null.
    private static Map<String, Object> senderSub(Map<String, Object> m, String uid, Identity sender) {
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (uid.equals(Json.str(s, "clientUid", ""))
                    && sender.name().equalsIgnoreCase(Json.str(s, "username", ""))) {
                return s;
            }
        }
        return null;
    }

    void notifyFeedChange(Map<String, Object> m, String typ, String author, Map<String, Object> f) {
        CotEvent e = missionEvent(m, "t-x-m-c", "CHANGE", author);
        Xml mc = changeXml(m, typ, author, null, null);
        Xml mf = mc.add("missionFeed");
        mf.add("uid").text = Json.str(f, "uid", "");
        mf.add("dataFeedUid").text = Json.str(f, "dataFeedUid", "");
        if (!Json.str(f, "filterPolygon", "").isEmpty()) {
            mf.add("filterPolygon").text = Json.str(f, "filterPolygon", "");
        }
        mf.add("filterCotTypesSerialized").text = Json.write(Json.strings(f, "filterCotTypes"));
        if (!Json.str(f, "filterCallsign", "").isEmpty()) {
            mf.add("filterCallsign").text = Json.str(f, "filterCallsign", "");
        }
        e.detail.child("mission").add("MissionChanges").add(mc);
        sendToSubscribers(m, e, null);
    }

    void notifyMapLayerChange(Map<String, Object> m, String typ, String author, Map<String, Object> l) {
        CotEvent e = missionEvent(m, "t-x-m-c", "CHANGE", author);
        Xml mc = changeXml(m, typ, author, null, null);
        Xml n = mc.add("mapLayer");
        for (String f : MissionLayers.LAYER_FIELDS) {
            Object v = l.get(f);
            if (v != null && !String.valueOf(v).isEmpty()) {
                n.add(f).text = String.valueOf(v);
            }
        }
        e.detail.child("mission").add("MissionChanges").add(mc);
        sendToSubscribers(m, e, null);
    }

    CotEvent missionEvent(Map<String, Object> m, String cotType, String msgType, String author) {
        CotEvent e = CotEvent.create(CotEvent.newUid(), cotType, CotEvent.CONTROL_STALE_SECONDS);
        e.how = "h-g-i-g-o";
        e.access = "Undefined";
        e.hae = 0;
        Xml mn = e.detail.add("mission").attr("type", msgType).attr("tool", MissionRoutes.first(Json.str(m, "tool", ""), "public"))
                .attr("name", MissionRoutes.name(m)).attr("guid", Json.str(m, "guid", ""));
        if (author != null && !author.isEmpty()) {
            mn.attr("authorUid", author);
        }
        return e;
    }

    private static Xml changeXml(Map<String, Object> m, String typ, String author, Map<String, Object> res,
                                 Map<String, Object> it) {
        Xml mc = new Xml("MissionChange");
        if (res != null) {
            Xml cr = mc.add("contentResource");
            cr.add("creatorUid").text = Json.str(res, "creatorUid", "");
            cr.add("expiration").text = Long.toString(Json.num(res, "expiration", -1));
            cr.add("groupVector").text = "0";
            cr.add("hash").text = Json.str(res, "hash", "");
            for (String k : Json.strings(res, "keywords")) {
                cr.add("keywords").text = k;
            }
            cr.add("mimeType").text = Json.str(res, "mimeType", "");
            cr.add("name").text = Json.str(res, "name", "");
            cr.add("size").text = Long.toString(Json.num(res, "size", 0));
            cr.add("submissionTime").text = Missions.isoOf(Json.str(res, "submitted", ""));
            cr.add("submitter").text = Json.str(res, "submitter", "");
            cr.add("tool").text = MissionRoutes.first(Json.str(res, "tool", ""), "public");
            cr.add("uid").text = Json.str(res, "uid", "");
            mc.add("contentUid").text = Json.str(res, "uid", "");
        }
        if (it != null) {
            Xml d = mc.add("details").attr("type", Json.str(it, "type", ""));
            for (String a : List.of("callsign", "color", "iconsetPath")) {
                if (!Json.str(it, a, "").isEmpty()) {
                    d.attr(a, Json.str(it, a, ""));
                }
            }
            d.add("location").attr("lat", Double.toString(Json.dbl(it, "lat", 0)))
                    .attr("lon", Double.toString(Json.dbl(it, "lon", 0)));
            mc.add("contentUid").text = Json.str(it, "uid", "");
        }
        mc.add("creatorUid").text = author == null ? "" : author;
        mc.add("isFederatedChange").text = "false";
        mc.add("missionGuid").text = Json.str(m, "guid", "");
        mc.add("missionName").text = MissionRoutes.name(m);
        mc.add("timestamp").text = CotEvent.fmtTime(Instant.now());
        mc.add("type").text = typ;
        return mc;
    }

    /** Tells subscribers and federates about a local content change. */
    void changed(Map<String, Object> m, String typ, String author, Map<String, Object> res,
                         Map<String, Object> it) {
        notifyChange(m, typ, author, res, it);
        missions.fed.changed(m, typ, author, res, it);
    }

    void notifyChange(Map<String, Object> m, String typ, String author, Map<String, Object> res,
                              Map<String, Object> it) {
        CotEvent e = missionEvent(m, "t-x-m-c", "CHANGE", author);
        e.detail.child("mission").add("MissionChanges").add(changeXml(m, typ, author, res, it));
        sendToSubscribers(m, e, null);
    }

    void notifyAll(Map<String, Object> m, String cotType, String msgType, String author) {
        CotEvent e = missionEvent(m, cotType, msgType, author);
        List<String> groups = Json.strings(m, "groups");
        Message msg = new Message(e, null, new LinkedHashSet<>(groups));
        msg.noCache = true;
        msg.everyone = groups.isEmpty();
        api.server.broker.route(msg);
    }

    void sendToUid(String uid, CotEvent e) {
        Client c = api.server.broker.byUid(uid);
        if (c != null) {
            c.send(Message.server(e));
        }
    }

    void sendToSubscribers(Map<String, Object> m, CotEvent e, String exceptUid) {
        deliverToSubscribers(m, Message.server(e), exceptUid);
    }

    private void deliverToSubscribers(Map<String, Object> m, Message msg, String exceptUid) {
        Set<Client> sent = new HashSet<>();
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            String uid = Json.str(s, "clientUid", "");
            if (uid.equals(exceptUid)) {
                continue;
            }
            Client c = api.server.broker.byUid(uid);
            if (c != null && c != msg.from && sent.add(c)) {
                c.send(msg);
            }
        }
    }

    /** A mission's link to a data feed with its filters ready to test. */
    record FeedRef(String mission, List<String> types, String callsign, String area, double[][] polygon) {
        FeedRef(String mission, Map<String, Object> feed) {
            this(mission, Json.strings(feed, "filterCotTypes"), Json.str(feed, "filterCallsign", ""), Json.str(feed, "filterPolygon", ""),
                    InputRoutes.parsePolygon(Json.str(feed, "filterPolygon", "")));
        }

        boolean matches(CotEvent e) {
            if (!types.isEmpty() && types.stream().noneMatch(e.type::startsWith)) {
                return false;
            }
            if (!callsign.isEmpty() && !callsign.equalsIgnoreCase(e.callsign())) {
                return false;
            }
            return area.isEmpty() || polygon != null && InputRoutes.inside(e.lat, e.lon, polygon);
        }
    }

    private volatile long feedIndexVersion = -1;
    private volatile Map<String, List<FeedRef>> feedIndex = Map.of();

    private Map<String, List<FeedRef>> feedIndex() {
        long v = missions.ms().version();
        if (v != feedIndexVersion) {
            Map<String, List<FeedRef>> idx = new java.util.HashMap<>();
            for (Map<String, Object> m : missions.ms().all()) {
                for (Map<String, Object> f : Missions.list(m, "feeds")) {
                    idx.computeIfAbsent(Json.str(f, "dataFeedUid", ""), k -> new ArrayList<>()).add(new FeedRef(MissionRoutes.name(m), f));
                }
            }
            feedIndex = idx;
            feedIndexVersion = v;
        }
        return feedIndex;
    }

    /** Passes data feed CoT to the subscribers of missions that include the feed. */
    private void feedToMissions(Message msg) {
        Set<String> done = new HashSet<>();
        for (FeedRef r : feedIndex().getOrDefault(msg.feed, List.of())) {
            if (!done.contains(r.mission()) && r.matches(msg.event)) {
                Map<String, Object> m = missions.ms().get(r.mission());
                if (m != null) {
                    done.add(r.mission());
                    deliverToSubscribers(m, msg, null);
                }
            }
        }
    }

    /** Stores CoT sent to a mission and passes it to the mission's subscribers. */
    void onMessage(Message msg) {
        if (!msg.feed.isEmpty()) {
            feedToMissions(msg);
        }
        CotEvent e = msg.event;
        Set<String> names = new LinkedHashSet<>();
        for (CotEvent.Dest d : e.destinations()) {
            if (!d.mission.isEmpty()) {
                names.add(d.mission);
            } else if (!d.missionGuid.isEmpty()) {
                Map<String, Object> m = missions.ms().byGuid(d.missionGuid);
                if (m != null) {
                    names.add(MissionRoutes.name(m));
                }
            }
        }
        if (names.isEmpty()) {
            return;
        }
        String sender = msg.from == null ? "" : msg.from.uid;
        for (String n : names) {
            Map<String, Object> m = missions.ms().get(n);
            if (m == null) {
                continue;
            }
            if (msg.from != null) {
                Identity id = msg.from.identity();
                Map<String, Object> sub = senderSub(m, sender, id);
                String role = "";
                if (sub != null) {
                    role = Json.str(sub, "role", "");
                } else if (MissionRoutes.visible(id, m) && !Json.bool(m, "inviteOnly", false)
                        && Json.str(m, "passwordHash", "").isEmpty() && !missions.policy().strictUidMembership()) {
                    role = Missions.normalizeRole(Json.str(m, "defaultRole", ""));
                }
                if (id.admin()) {
                    role = Missions.OWNER;
                }
                if (!Missions.allows(role, "MISSION_WRITE") || !missions.fed.mayWrite(msg, m)) {
                    continue;
                }
            }
            boolean delete = e.type.equals("t-x-d-d");
            if (e.type.startsWith("b-t-f") || (e.type.startsWith("t-x") && !delete)) {
                deliverToSubscribers(m, msg, null);
                continue;
            }
            if (delete) {
                for (Xml link : e.detail.all("link")) {
                    String uid = link.attr("uid");
                    Map<String, Object>[] removed = MissionRoutes.newPair();
                    m = missions.ms().update(MissionRoutes.name(m), x -> {
                        Map<String, Object> it = Missions.item(x, uid);
                        if (it != null) {
                            Missions.list(x, "items").remove(it);
                            removed[0] = it;
                            Map<String, Object> ch = Missions.change("REMOVE_CONTENT", sender, uid);
                            ch.put("item", it);
                            Missions.addChange(x, ch);
                        }
                    });
                    if (removed[0] != null) {
                        missions.ms().deleteCot(MissionRoutes.name(m), uid);
                        changed(m, "REMOVE_CONTENT", sender, null, removed[0]);
                    }
                }
                deliverToSubscribers(m, msg, null);
                continue;
            }
            Map<String, Object>[] added = MissionRoutes.newPair();
            m = missions.ms().update(MissionRoutes.name(m), x -> {
                Map<String, Object> it = Missions.item(x, e.uid);
                if (it != null) {
                    MissionContents.fillItem(it, e);
                    return;
                }
                Map<String, Object> nu = Json.map("uid", e.uid, "creatorUid", sender, "added", Instant.now().toString());
                MissionContents.fillItem(nu, e);
                Missions.list(x, "items").add(nu);
                added[0] = nu;
                Map<String, Object> ch = Missions.change("ADD_CONTENT", sender, e.uid);
                ch.put("item", nu);
                Missions.addChange(x, ch);
            });
            missions.ms().setCot(MissionRoutes.name(m), e.uid, e.toXmlString());
            deliverToSubscribers(m, msg, null);
            if (added[0] != null) {
                changed(m, "ADD_CONTENT", sender, null, added[0]);
            }
        }
    }
}
