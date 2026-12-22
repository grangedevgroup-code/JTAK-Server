package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.util.Geo;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.regex.Pattern;

import static org.jtak.api.Api.SIGNED_IN;

/** Places points on every device's map, built the way ATAK's point dropper builds them. */
final class MarkerRoutes {
    private static final long DEFAULT_KEEP_MINUTES = 24L * 60;
    private static final long MAX_KEEP_MINUTES = 365L * 24 * 60;
    private static final int SECONDS_PER_MINUTE = 60;
    private static final int MAX_NAME_CHARS = 200;
    private static final int MAX_ICON_PATH_CHARS = 512;
    private static final double MAX_COURSE_DEGREES = 360;
    private static final double MAX_MODEL_HEIGHT_METERS = 1000;
    private static final Pattern UID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern TYPE = Pattern.compile("[a-zA-Z0-9-]{1,40}");
    // An icon path has three parts, such as an icon set uid, a group and a file name.
    private static final Pattern ICON_PATH = Pattern.compile("[^/\\p{Cntrl}]+/[^/\\p{Cntrl}]+/[^/\\p{Cntrl}]+");

    private static final String DEFAULT_TYPE = "a-u-G";
    private static final String VEHICLE_MODEL_TYPE = "u-d-v-m";
    private static final String TYPED_IN = "h-e";
    private static final int OPAQUE_WHITE = -1;
    private static final int RGB_MASK = 0x00ffffff;
    private static final int MODEL_STROKE_WEIGHT = 4;

    private final Api api;

    /** A request the caller has to correct, with a message that says how. */
    private static final class BadMarker extends Exception {
        private static final long serialVersionUID = 1L;

        BadMarker(String message) {
            super(message);
        }
    }

    MarkerRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("POST", "/api/markers", SIGNED_IN, q -> place(q, this::marker));
    }

    private interface Builder {
        void fill(CotEvent e, Map<String, Object> body) throws BadMarker;
    }

    private Response place(Request q, Builder builder) throws IOException {
        Identity id = Api.who(q);
        Map<String, Object> body = Json.parseObject(q.bodyText());
        CotEvent e;
        try {
            e = newEvent(body);
            builder.fill(e, body);
        } catch (BadMarker ex) {
            return Response.json(400, Json.map("error", ex.getMessage()));
        }
        Message m = new Message(e, null, new LinkedHashSet<>(api.writeGroups(id)));
        m.everyone = id.admin();
        api.server.broker.publish(m);
        return Response.json(Json.map("ok", true, "uid", e.uid));
    }

    private static CotEvent newEvent(Map<String, Object> body) throws BadMarker {
        double lat = Json.dbl(body, "lat", Double.NaN);
        double lon = Json.dbl(body, "lon", Double.NaN);
        if (!Geo.isOnGlobe(lat, lon)) {
            throw new BadMarker("latitude or longitude out of range");
        }
        long minutes = Json.num(body, "minutes", 0);
        if (minutes <= 0 || minutes > MAX_KEEP_MINUTES) {
            minutes = DEFAULT_KEEP_MINUTES;
        }
        String uid = Json.str(body, "uid", "").strip();
        if (!UID.matcher(uid).matches()) {
            uid = CotEvent.newUid();
        }
        String type = Json.str(body, "type", "").strip();
        if (!TYPE.matcher(type).matches()) {
            type = DEFAULT_TYPE;
        }
        CotEvent e = CotEvent.create(uid, type, minutes * SECONDS_PER_MINUTE);
        e.lat = lat;
        e.lon = lon;
        double hae = Json.dbl(body, "hae", CotEvent.UNKNOWN);
        e.hae = Double.isFinite(hae) ? hae : CotEvent.UNKNOWN;
        return e;
    }

    private void marker(CotEvent e, Map<String, Object> body) throws BadMarker {
        addName(e, body, "Marker");
        Integer color = argb(body, "color");
        boolean isModel = body.get("model") != null;
        if (isModel) {
            addModel(e, Json.obj(body, "model"), color == null ? OPAQUE_WHITE : color, course(body));
        } else {
            addCourse(e, course(body));
        }
        if (body.get("box") != null) {
            addReferenceBox(e, Json.obj(body, "box"));
        }
        String icon = Json.str(body, "icon", "").strip();
        if (!icon.isEmpty()) {
            e.detail.add("usericon").attr("iconsetpath", checkedIconPath(icon));
        }
        addRemarks(e, body);
        if (color != null && !isModel) {
            e.detail.add("color").attr("argb", color);
        }
        addCreator(e);
    }

    private static void addName(CotEvent e, Map<String, Object> body, String fallback) throws BadMarker {
        String name = Json.str(body, "name", "").strip();
        if (name.length() > MAX_NAME_CHARS) {
            throw new BadMarker("name must be at most " + MAX_NAME_CHARS + " characters");
        }
        e.detail.add("contact").attr("callsign", name.isEmpty() ? fallback : name);
    }

    private static void addRemarks(CotEvent e, Map<String, Object> body) {
        String remarks = Json.str(body, "remarks", "");
        if (!remarks.isBlank()) {
            e.detail.add("remarks").text = remarks;
        }
    }

    private void addCreator(CotEvent e) {
        e.detail.add("link").attr("uid", "JTAK-" + api.config().nodeId).attr("relation", "p-p").attr("type", "a-f-G-U-C");
        e.detail.add("archive");
    }

    private static void addCourse(CotEvent e, Double course) {
        if (course != null) {
            e.detail.add("track").attr("course", course);
        }
    }

    private static void addModel(CotEvent e, Map<String, Object> model, int color, Double course) throws BadMarker {
        String name = Json.str(model, "name", "").strip();
        String category = Json.str(model, "category", "");
        if (name.isEmpty() || name.length() > MAX_NAME_CHARS || category.length() > MAX_NAME_CHARS) {
            throw new BadMarker("model needs a name, and its name and category must be at most "
                    + MAX_NAME_CHARS + " characters");
        }
        double height = Json.dbl(model, "height", 0);
        if (!(height >= 0 && height <= MAX_MODEL_HEIGHT_METERS)) {
            throw new BadMarker("model height must be from 0 to 1000 meters");
        }
        boolean outline = Json.bool(model, "outline", false);
        e.type = VEHICLE_MODEL_TYPE;
        e.how = TYPED_IN;
        e.detail.add("model").attr("outline", outline).attr("name", name).attr("type", "vehicle").attr("category", category);
        addCourse(e, course);
        // ATAK draws only the outline of a model whose fill is fully clear.
        addStrokeAndFill(e.detail, color, MODEL_STROKE_WEIGHT, outline ? color & RGB_MASK : color);
        e.detail.add("labels_on").attr("value", "true");
        e.detail.add("height").attr("value", height);
    }

    private static void addStrokeAndFill(Xml detail, int stroke, int weight, int fill) {
        detail.add("strokeColor").attr("value", stroke);
        detail.add("strokeWeight").attr("value", weight);
        detail.add("strokeStyle").attr("value", "solid");
        detail.add("fillColor").attr("value", fill);
    }

    private static void addReferenceBox(CotEvent e, Map<String, Object> box) throws BadMarker {
        Integer background = argb(box, "background");
        Integer text = argb(box, "text");
        if (background == null || text == null) {
            throw new BadMarker("box needs a background and a text color");
        }
        e.detail.add("__refpoint").attr("bgColor", background).attr("fontColor", text);
        e.detail.add("hideLabel");
    }

    private static Double course(Map<String, Object> body) throws BadMarker {
        if (body.get("course") == null) {
            return null;
        }
        double course = Json.dbl(body, "course", Double.NaN);
        if (!(course >= 0 && course <= MAX_COURSE_DEGREES)) {
            throw new BadMarker("course must be a compass bearing from 0 to 360 degrees");
        }
        return course;
    }

    private static String checkedIconPath(String path) throws BadMarker {
        if (path.length() > MAX_ICON_PATH_CHARS || path.contains("..") || !ICON_PATH.matcher(path).matches()) {
            throw new BadMarker("icon must be an icon set path such as <iconset uid>/<group>/<file>.png "
                    + "or COT_MAPPING_SPOTMAP/b-m-p-s-m/<argb>");
        }
        return path;
    }

    private static Integer argb(Map<String, Object> m, String key) throws BadMarker {
        String text = Json.str(m, key, "").strip();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(text);
        } catch (NumberFormatException e) {
            throw new BadMarker(key + " must be an ARGB value as a signed 32-bit number, for example -65536 for red");
        }
    }
}
