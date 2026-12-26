package org.jtak.cot;

import org.jtak.util.Xml;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** One Cursor on Target event with the fields the server routes on. */
public final class CotEvent {
    public static final double UNKNOWN = 9999999.0;
    // Control messages such as deletes and pings only matter for a few seconds.
    public static final int CONTROL_STALE_SECONDS = 20;
    // A file share offer stays open for ten minutes.
    public static final int FILE_SHARE_STALE_SECONDS = 600;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ISO_INSTANT;
    private static final Instant FIRST_TIME = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant END_OF_TIMES = Instant.parse("+10000-01-01T00:00:00Z");

    public String version = "2.0";
    public String uid = "";
    public String type = "";
    public String how = "";
    public String access = "";
    public String qos = "";
    public String opex = "";
    public String caveat = "";
    public String releasableTo = "";
    public Instant time = Instant.EPOCH;
    public Instant start = Instant.EPOCH;
    public Instant stale = Instant.EPOCH;
    public double lat;
    public double lon;
    public double hae = UNKNOWN;
    public double ce = UNKNOWN;
    public double le = UNKNOWN;
    /** The detail element, never null after parsing. */
    public Xml detail = new Xml("detail");

    public static CotEvent parse(String xml) {
        return fromXml(Xml.parse(xml));
    }

    public static CotEvent parse(byte[] xml) {
        return parse(new String(xml, StandardCharsets.UTF_8));
    }

    public static CotEvent fromXml(Xml ev) {
        if (!ev.name.equals("event")) {
            throw new Xml.XmlException("root element is " + ev.name + ", not event");
        }
        CotEvent e = new CotEvent();
        e.version = ev.attrs.getOrDefault("version", "2.0");
        e.uid = ev.attr("uid");
        e.type = ev.attr("type");
        e.how = ev.attr("how");
        e.access = ev.attr("access");
        e.qos = ev.attr("qos");
        e.opex = ev.attr("opex");
        e.caveat = ev.attr("caveat");
        e.releasableTo = ev.attr("releasableTo");
        e.time = time(ev.attr("time"));
        e.start = time(ev.attr("start"));
        e.stale = time(ev.attr("stale"));
        Xml pt = ev.child("point");
        if (pt != null) {
            e.lat = num(pt.attr("lat"), 0);
            e.lon = num(pt.attr("lon"), 0);
            e.hae = num(pt.attr("hae"), UNKNOWN);
            e.ce = num(pt.attr("ce"), UNKNOWN);
            e.le = num(pt.attr("le"), UNKNOWN);
        }
        Xml d = ev.child("detail");
        if (d != null) {
            e.detail = d;
        }
        if (e.uid.isEmpty()) {
            throw new Xml.XmlException("event has no uid");
        }
        if (e.type.isEmpty()) {
            throw new Xml.XmlException("event has no type");
        }
        return e;
    }

    /** The time a text gives, or the start of 1970 when it is missing or not a time. */
    public static Instant time(String s) {
        Instant t = timeOrNull(s);
        return t == null ? Instant.EPOCH : t;
    }

    /** The time a text gives, read as UTC when it names no offset, or null when it is missing, not a time or has no four-digit year. */
    public static Instant timeOrNull(String s) {
        Instant t = parsedTime(s);
        return t == null || t.isBefore(FIRST_TIME) || !t.isBefore(END_OF_TIMES) ? null : t;
    }

    private static Instant parsedTime(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException notAnInstant) {
            try {
                return java.time.OffsetDateTime.parse(s).toInstant();
            } catch (DateTimeParseException noOffset) {
                try {
                    return java.time.LocalDateTime.parse(s).toInstant(java.time.ZoneOffset.UTC);
                } catch (DateTimeParseException notATime) {
                    return null;
                }
            }
        }
    }

    /** The value itself, or the default when it is not a number or is endless. */
    public static double finite(double v, double def) {
        return Double.isFinite(v) ? v : def;
    }

    private static double num(String s, double def) {
        if (s.isEmpty()) {
            return def;
        }
        try {
            return finite(Double.parseDouble(s), def);
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    public static String fmtTime(Instant t) {
        return TIME.format(t.truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
    }

    private static String fmtNum(double d) {
        if (d == Math.rint(d) && Math.abs(d) < 1e15) {
            return Long.toString((long) d) + ".0";
        }
        return Double.toString(d);
    }

    public Xml toXml() {
        Xml ev = new Xml("event");
        ev.attr("version", version.isEmpty() ? "2.0" : version);
        ev.attr("uid", uid);
        ev.attr("type", type);
        if (!access.isEmpty()) {
            ev.attr("access", access);
        }
        if (!qos.isEmpty()) {
            ev.attr("qos", qos);
        }
        if (!opex.isEmpty()) {
            ev.attr("opex", opex);
        }
        if (!caveat.isEmpty()) {
            ev.attr("caveat", caveat);
        }
        if (!releasableTo.isEmpty()) {
            ev.attr("releasableTo", releasableTo);
        }
        ev.attr("how", how);
        ev.attr("time", fmtTime(time));
        ev.attr("start", fmtTime(start));
        ev.attr("stale", fmtTime(stale));
        ev.add("point").attr("lat", fmtNum(lat)).attr("lon", fmtNum(lon)).attr("hae", fmtNum(hae))
                .attr("ce", fmtNum(ce)).attr("le", fmtNum(le));
        ev.add(detail);
        return ev;
    }

    public String toXmlString() {
        return toXml().toString();
    }

    public byte[] toBytes() {
        return toXmlString().getBytes(StandardCharsets.UTF_8);
    }

    public boolean isStale(Instant now) {
        return !stale.equals(Instant.EPOCH) && stale.isBefore(now);
    }

    /** True for self-reported position updates from a client. */
    public boolean isSituationalAwareness() {
        return type.startsWith("a-") && detail.child("contact") != null && detail.child("takv") != null
                || type.startsWith("a-") && contactEndpoint().length() > 0;
    }

    public String callsign() {
        Xml c = detail.child("contact");
        return c == null ? "" : c.attr("callsign");
    }

    public String contactEndpoint() {
        Xml c = detail.child("contact");
        return c == null ? "" : c.attr("endpoint");
    }

    public String groupName() {
        Xml g = detail.child("__group");
        return g == null ? "" : g.attr("name");
    }

    public String groupRole() {
        Xml g = detail.child("__group");
        return g == null ? "" : g.attr("role");
    }

    /** Destinations named in the marti element. */
    public static final class Dest {
        public final String callsign;
        public final String uid;
        public final String mission;
        public final String missionGuid;

        Dest(String callsign, String uid, String mission, String missionGuid) {
            this.callsign = callsign;
            this.uid = uid;
            this.mission = mission;
            this.missionGuid = missionGuid;
        }

        public boolean isMission() {
            return !mission.isEmpty() || !missionGuid.isEmpty();
        }
    }

    public List<Dest> destinations() {
        List<Dest> out = new ArrayList<>();
        Xml m = detail.child("marti");
        if (m == null) {
            return out;
        }
        for (Xml d : m.all("dest")) {
            out.add(new Dest(d.attr("callsign"), d.attr("uid"), d.attr("mission"), d.attr("mission-guid")));
        }
        return out;
    }

    public static String newUid() {
        return UUID.randomUUID().toString();
    }

    /** Builds an event with the usual time fields filled in. */
    public static CotEvent create(String uid, String type, long staleSeconds) {
        CotEvent e = new CotEvent();
        Instant now = Instant.now();
        e.uid = uid;
        e.type = type;
        e.how = "h-g-i-g-o";
        e.time = now;
        e.start = now;
        e.stale = now.plusSeconds(staleSeconds);
        return e;
    }
}
