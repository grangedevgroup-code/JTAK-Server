package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.jtak.api.Api.SIGNED_IN;

/** Map data for the dashboard: markers, shapes, tracks and cached base map tiles. */
final class MapRoutes {
    private static final int TILE_CONNECT_TIMEOUT_MS = 10_000;
    private static final int TILE_READ_TIMEOUT_MS = 15_000;

    // Track requests cover six hours by default and at most a week.
    private static final int DEFAULT_TRACK_HOURS = 6;
    private static final int MAX_TRACK_HOURS = 168;
    private static final int MAX_TRACK_EVENTS = 5000;
    private static final int MAX_TILE_ZOOM = 19;
    // Zoom levels past 30 would overflow the tile count, so they are clamped before shifting.
    private static final int MAX_SHIFT_ZOOM = 30;
    private static final int MAX_SHAPE_POINTS = 2000;
    private static final double MAX_COLOR_CHANNEL = 255.0;
    private static final Logger LOG = Logger.getLogger(MapRoutes.class.getName());
    private static final int MAX_TILE_BYTES = 2 << 20;
    private static final Duration TILE_MAX_AGE = Duration.ofDays(30);
    private final Api api;

    MapRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/api/map", SIGNED_IN, this::markers);
        r.add("GET", "/api/tracks/{uid}", SIGNED_IN, this::track);
        r.add("GET", "/api/basemaps", SIGNED_IN, this::basemaps);
        r.add("GET", "/api/tiles/{layer}/{z}/{x}/{y}", SIGNED_IN, this::tile);
    }

    record Basemap(String id, String name, String url, String attribution) {
    }

    static final List<Basemap> BASEMAPS = List.of(
            new Basemap("google-satellite", "Google satellite",
                    "https://mt{g}.google.com/vt/lyrs=s&x={x}&y={y}&z={z}", "Imagery \u00a9 Google"),
            new Basemap("google-hybrid", "Google hybrid",
                    "https://mt{g}.google.com/vt/lyrs=y&x={x}&y={y}&z={z}", "Imagery and labels \u00a9 Google"),
            new Basemap("esri-imagery", "Esri World Imagery",
                    "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}",
                    "Imagery \u00a9 Esri, Maxar, Earthstar Geographics"),
            new Basemap("osm", "OpenStreetMap", "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
                    "\u00a9 OpenStreetMap contributors"));

    private Basemap basemap(String id) {
        if ("custom".equals(id)) {
            String url = api.config().tileUrl;
            return url == null || url.isBlank() ? null : new Basemap("custom", "Custom", url, "");
        }
        for (Basemap b : BASEMAPS) {
            if (b.id().equals(id)) {
                return b;
            }
        }
        return null;
    }

    private Response basemaps(Request q) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Basemap> all = new ArrayList<>(BASEMAPS);
        Basemap custom = basemap("custom");
        if (custom != null) {
            all.add(custom);
        }
        for (Basemap b : all) {
            out.add(Json.map("id", b.id(), "name", b.name(), "attribution", b.attribution()));
        }
        String def = basemap(api.config().basemap) == null ? BASEMAPS.getFirst().id() : api.config().basemap;
        return Response.json(Json.map("default", def, "basemaps", out));
    }

    private Response markers(Request q) {
        Identity id = Api.who(q);
        Instant now = Instant.now();
        Instant oldest = now.minus(Duration.ofHours(24));
        List<Map<String, Object>> out = new ArrayList<>();
        for (History.Entry e : api.server.history.latestAll()) {
            CotEvent ev = e.event();
            if (!Api.visible(id, List.copyOf(e.groups()), null) || ev.stale.isBefore(oldest)) {
                continue;
            }
            if (!org.jtak.util.Geo.isOnGlobe(ev.lat, ev.lon) || (ev.lat == 0 && ev.lon == 0)) {
                continue;
            }
            if (ev.type.startsWith("b-t-f") || ev.type.startsWith("b-f-t")) {
                continue;
            }
            Map<String, Object> m = Json.map("uid", ev.uid, "type", ev.type, "callsign", ev.callsign(),
                    "lat", ev.lat, "lon", ev.lon, "time", ev.time.toString(), "stale", ev.isStale(now),
                    "team", ev.groupName(), "role", ev.groupRole(), "how", ev.how);
            if (ev.hae != CotEvent.UNKNOWN) {
                m.put("hae", ev.hae);
            }
            Xml track = ev.detail.child("track");
            if (track != null) {
                putNumber(m, "course", track.attr("course"));
                putNumber(m, "speed", track.attr("speed"));
            }
            Xml remarks = ev.detail.child("remarks");
            if (remarks != null && !remarks.text.isBlank()) {
                m.put("remarks", remarks.text.strip());
            }
            Map<String, Object> shape = shapeOf(ev);
            if (shape != null) {
                m.put("shape", shape);
            }
            out.add(m);
        }
        return Response.json(out);
    }

    private static void putNumber(Map<String, Object> m, String key, String v) {
        if (v == null || v.isBlank()) {
            return;
        }
        try {
            double d = Double.parseDouble(v.strip());
            if (Double.isFinite(d)) {
                m.put(key, d);
            }
        } catch (NumberFormatException ignored) {
            // Leave malformed numbers out.
        }
    }

    private Response track(Request q) throws IOException {
        Identity id = Api.who(q);
        String uid = q.param("uid");
        int hours =
                (int)
                        Math.max(
                                1,
                                Math.min(
                                        MAX_TRACK_HOURS,
                                        MartiRoutes.parseLong(
                                                q.query("hours"), DEFAULT_TRACK_HOURS)));
        Instant to = Instant.now();
        List<History.Entry> hits = api.server.history.search(to.minus(Duration.ofHours(hours)), to,
                rec -> uid.equals(Json.str(rec, "uid", "")), MAX_TRACK_EVENTS);
        List<List<Object>> points = new ArrayList<>();
        for (History.Entry e : hits) {
            CotEvent ev = e.event();
            if (!Api.visible(id, List.copyOf(e.groups()), null) || !org.jtak.util.Geo.isLatitude(ev.lat)) {
                continue;
            }
            points.add(List.of(ev.lat, ev.lon, ev.time.toString()));
        }
        return Response.json(Json.map("uid", uid, "points", points));
    }

    private Response tile(Request q) throws IOException {
        int z;
        long x;
        long y;
        try {
            z = Integer.parseInt(q.param("z"));
            x = Long.parseLong(q.param("x"));
            y = Long.parseLong(q.param("y").replaceFirst("\\.(png|jpg|jpeg)$", ""));
        } catch (NumberFormatException e) {
            return Response.text(400, "a tile address is /z/x/y with whole numbers, for example /12/654/1583.png");
        }
        long n = 1L << Math.max(0, Math.min(z, MAX_SHIFT_ZOOM));
        if (z < 0 || z > MAX_TILE_ZOOM || x < 0 || y < 0 || x >= n || y >= n) {
            return Response.text(400, "a tile address is /z/x/y with whole numbers, for example /12/654/1583.png");
        }
        Basemap layer = basemap(q.param("layer"));
        if (layer == null) {
            return Response.text(404, "no such base map");
        }
        String template = layer.url();
        Path dir = api.server.dataDir.resolve("tiles").resolve(layer.id() + "-" + Integer.toHexString(template.hashCode()));
        Path file = dir.resolve(z + "/" + x + "/" + y);
        if (Files.exists(file)
                && Files.getLastModifiedTime(file).toInstant().isAfter(Instant.now().minus(TILE_MAX_AGE))) {
            return tileResponse(Files.readAllBytes(file));
        }
        byte[] data;
        try {
            data = fetch(template.replace("{z}", Integer.toString(z)).replace("{x}", Long.toString(x))
                    .replace("{y}", Long.toString(y)).replace("{-y}", Long.toString(n - 1 - y))
                    .replace("{s}", "abc".substring((int) ((x + y) % 3), (int) ((x + y) % 3) + 1))
                    .replace("{g}", Long.toString((x + y) % 4)));
        } catch (IOException e) {
            LOG.log(Level.FINE, "tile fetch failed", e);
            if (Files.exists(file)) {
                return tileResponse(Files.readAllBytes(file));
            }
            return Response.text(502, "the base map server could not be reached");
        }
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(y + ".tmp" + Thread.currentThread().threadId());
        Files.write(tmp, data);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return tileResponse(data);
    }

    private Response tileResponse(byte[] data) {
        String type = "image/png";
        if (data.length > 3 && (data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xd8) {
            type = "image/jpeg";
        } else if (data.length > 4 && data[0] == 'R' && data[1] == 'I') {
            type = "image/webp";
        }
        return Response.bytes(200, type, data).header("Cache-Control", "private, max-age=86400");
    }

    private byte[] fetch(String url) throws IOException {
        URI uri = URI.create(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw new IOException("tile address must be http or https");
        }
        HttpURLConnection c = (HttpURLConnection) uri.toURL().openConnection();
        c.setConnectTimeout(TILE_CONNECT_TIMEOUT_MS);
        c.setReadTimeout(TILE_READ_TIMEOUT_MS);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "JTAK-Server/" + api.server.version + " (tile cache)");
        try {
            if (c.getResponseCode() != 200) {
                throw new IOException("tile server answered " + c.getResponseCode());
            }
            String type = c.getContentType() == null ? "" : c.getContentType();
            if (!type.startsWith("image/")) {
                throw new IOException("tile server sent " + type);
            }
            try (InputStream in = c.getInputStream()) {
                byte[] data = in.readNBytes(MAX_TILE_BYTES + 1);
                if (data.length > MAX_TILE_BYTES) {
                    throw new IOException("tile too large");
                }
                return data;
            }
        } finally {
            c.disconnect();
        }
    }

    static Map<String, Object> shapeOf(CotEvent e) {
        String t = e.type;
        Xml d = e.detail;
        Map<String, Object> sv = new java.util.LinkedHashMap<>();
        Xml n = d.child("strokeColor");
        if (n != null) {
            putIf(sv, "stroke", argbColor(n.attr("value")));
        }
        n = d.child("fillColor");
        if (n != null) {
            putIf(sv, "fill", argbColor(n.attr("value")));
        }
        n = d.child("strokeWeight");
        if (n != null) {
            putNumber(sv, "width", n.attr("value"));
        }
        List<double[]> pts = new ArrayList<>();
        for (Xml l : d.all("link")) {
            double[] p = parsePoint(l.attr("point"));
            if (p != null) {
                pts.add(p);
            }
        }
        boolean closed = false;
        if (t.startsWith("b-m-r")) {
            sv.put("route", true);
            Xml la = d.child("link_attr");
            if (la != null && !sv.containsKey("stroke")) {
                putIf(sv, "stroke", argbColor(la.attr("color")));
            }
        } else if (t.startsWith("u-rb-a")) {
            Double rng = num(d.child("range"));
            Double brg = num(d.child("bearing"));
            if (rng == null || brg == null || rng <= 0) {
                return null;
            }
            pts = List.of(new double[] {e.lat, e.lon}, destination(e.lat, e.lon, rng, brg));
        } else if (t.startsWith("u-d-c") || t.startsWith("u-r-b-c")) {
            Xml shape = d.child("shape");
            Xml el = shape == null ? null : shape.child("ellipse");
            if (el == null) {
                return null;
            }
            double major = parse(el.attr("major"));
            if (!(major > 0)) {
                return null;
            }
            sv.put("radius", major);
            double minor = parse(el.attr("minor"));
            if (minor > 0) {
                sv.put("minor", minor);
            }
            double angle = parse(el.attr("angle"));
            if (Double.isFinite(angle)) {
                sv.put("angle", angle);
            }
            sv.put("closed", true);
            return sv;
        } else if (t.startsWith("u-d-r")) {
            closed = true;
        } else if (t.startsWith("u-d-")) {
            if (sv.containsKey("fill") || (pts.size() > 2 && java.util.Arrays.equals(pts.getFirst(), pts.getLast()))) {
                closed = true;
            }
            Xml shape = d.child("shape");
            Xml pl = shape == null ? null : shape.child("polyline");
            if (pl != null && "true".equals(pl.attr("closed"))) {
                closed = true;
            }
        } else {
            return null;
        }
        if (pts.size() < 2) {
            return null;
        }
        List<List<Double>> out = new ArrayList<>();
        for (double[] p : pts.subList(0, Math.min(pts.size(), MAX_SHAPE_POINTS))) {
            out.add(List.of(p[0], p[1]));
        }
        sv.put("points", out);
        if (closed) {
            sv.put("closed", true);
        }
        return sv;
    }

    private static void putIf(Map<String, Object> m, String k, String v) {
        if (v != null && !v.isEmpty()) {
            m.put(k, v);
        }
    }

    private static double parse(String v) {
        try {
            return v == null ? Double.NaN : Double.parseDouble(v.strip());
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static Double num(Xml n) {
        if (n == null) {
            return null;
        }
        double v = parse(n.attr("value"));
        return Double.isFinite(v) ? v : null;
    }

    private static double[] parsePoint(String s) {
        if (s == null) {
            return null;
        }
        String[] f = s.split(",");
        if (f.length < 2) {
            return null;
        }
        double lat = parse(f[0]);
        double lon = parse(f[1]);
        if (!org.jtak.util.Geo.isOnGlobe(lat, lon)) {
            return null;
        }
        return new double[] {lat, lon};
    }

    static String argbColor(String v) {
        if (v == null) {
            return "";
        }
        long u;
        try {
            u = Long.parseLong(v.strip()) & 0xffffffffL;
        } catch (NumberFormatException e) {
            return "";
        }
        return String.format(Locale.ROOT, "rgba(%d,%d,%d,%.2f)", (u >> 16) & 0xff, (u >> 8) & 0xff, u & 0xff,
                ((u >> 24) & 0xff) / MAX_COLOR_CHANNEL);
    }

    static double[] destination(double lat, double lon, double meters, double bearingDeg) {
        double earthRadiusMeters = 6371008.8;
        double d = meters / earthRadiusMeters;
        double b = Math.toRadians(bearingDeg);
        double p1 = Math.toRadians(lat);
        double l1 = Math.toRadians(lon);
        double p2 = Math.asin(Math.sin(p1) * Math.cos(d) + Math.cos(p1) * Math.sin(d) * Math.cos(b));
        double l2 =
                l1
                        + Math.atan2(
                                Math.sin(b) * Math.sin(d) * Math.cos(p1),
                                Math.cos(d) - Math.sin(p1) * Math.sin(p2));
        return new double[] {Math.toDegrees(p2), org.jtak.util.Geo.normalizeLongitude(Math.toDegrees(l2))};
    }
}
