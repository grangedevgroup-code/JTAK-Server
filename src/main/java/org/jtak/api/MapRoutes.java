package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.store.History;
import org.jtak.util.Geo;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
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
import java.util.stream.Stream;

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
    private static final int MAX_MEDEVAC_VALUES = 64;
    private static final Logger LOG = Logger.getLogger(MapRoutes.class.getName());
    private static final int MAX_TILE_BYTES = 2 << 20;
    private static final Duration TILE_MAX_AGE = Duration.ofDays(30);
    private static final String SERVER_LAYER_PREFIX = "layer-";
    private final Api api;
    private final Collection serverLayers;

    MapRoutes(Api api) {
        this.api = api;
        try {
            serverLayers = api.server.store("map-layers.jsonl");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
            new Basemap("google-roads", "Google roads",
                    "https://mt{g}.google.com/vt/lyrs=m&x={x}&y={y}&z={z}", "Map data \u00a9 Google"),
            new Basemap("google-terrain", "Google terrain",
                    "https://mt{g}.google.com/vt/lyrs=p&x={x}&y={y}&z={z}", "Map data \u00a9 Google"),
            new Basemap("google-terrain-plain", "Google terrain without labels",
                    "https://mt{g}.google.com/vt/lyrs=t&x={x}&y={y}&z={z}", "Map data \u00a9 Google"),
            new Basemap("google-roads-light", "Google roads, lighter",
                    "https://mt{g}.google.com/vt/lyrs=r&x={x}&y={y}&z={z}", "Map data \u00a9 Google"),
            new Basemap("google-labels", "Google roads and labels only",
                    "https://mt{g}.google.com/vt/lyrs=h&x={x}&y={y}&z={z}", "Map data \u00a9 Google"),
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
        return Stream.concat(BASEMAPS.stream(), serverBasemaps().stream())
                .filter(b -> b.id().equals(id))
                .findFirst()
                .orElse(null);
    }

    /** The enabled map layers kept on this server whose address names a tile. */
    private List<Basemap> serverBasemaps() {
        return serverLayers.values().stream()
                .filter(layer -> Json.bool(layer, "enabled", true))
                .filter(layer -> Json.str(layer, "url", "").contains("{z}"))
                .map(layer -> new Basemap(
                        SERVER_LAYER_PREFIX + Json.str(layer, "uid", ""),
                        Json.str(layer, "name", ""),
                        Json.str(layer, "url", ""),
                        ""))
                .toList();
    }

    private Response basemaps(Request q) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Basemap> all = new ArrayList<>(BASEMAPS);
        all.addAll(serverBasemaps());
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
            if (ev.type.startsWith("b-t-f") || ev.type.startsWith("b-f-t")) {
                continue;
            }
            Map<String, Object> shape = ev.detail.child("model") == null ? ShapeView.of(ev) : null;
            Geo.Position position = positionOf(ev, shape);
            if (position == null) {
                continue;
            }
            Map<String, Object> m = Json.map("uid", ev.uid, "type", ev.type, "callsign", ev.callsign(),
                    "lat", position.lat(), "lon", position.lon(), "time", ev.time.toString(), "stale", ev.isStale(now),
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
            PointStyle.addTo(m, ev);
            PointStyle.putIfPresent(m, "shape", shape);
            PointStyle.putIfPresent(m, "medevac", medevacOf(ev.detail));
            if (DataApiRoutes.imageOf(ev) != null) {
                m.put("image", true);
            }
            if (ev.isSituationalAwareness()) {
                m.put("chat", true);
            }
            out.add(m);
        }
        return Response.json(out);
    }

    /** Where an event is drawn, which for a drawing without a position is its first point. */
    private static Geo.Position positionOf(CotEvent ev, Map<String, Object> shape) {
        if (!Geo.isOnGlobe(ev.lat, ev.lon)) {
            return null;
        }
        boolean hasNoPosition = ev.lat == 0 && ev.lon == 0;
        if (hasNoPosition) {
            return shape == null ? null : ShapeView.firstPoint(shape);
        }
        return new Geo.Position(ev.lat, ev.lon);
    }

    /** The fields of a casualty report, with each patient's own fields under a numbered name. */
    private static Map<String, Object> medevacOf(Xml detail) {
        Xml report = detail.child("_medevac_");
        if (report == null) {
            return null;
        }
        Map<String, Object> out = Json.map();
        addFilled(out, "", report);
        Xml patients = report.child("zMistsMap");
        if (patients != null) {
            int number = 1;
            for (Xml patient : patients.all("zMist")) {
                addFilled(out, "zmist" + number + "_", patient);
                number++;
            }
        }
        return out.isEmpty() ? null : out;
    }

    private static void addFilled(Map<String, Object> out, String prefix, Xml source) {
        source.attrs.forEach((name, value) -> {
            if (!value.isBlank() && out.size() < MAX_MEDEVAC_VALUES) {
                out.put(prefix + name, value.strip());
            }
        });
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
            if (!Api.visible(id, List.copyOf(e.groups()), null) || !Geo.isLatitude(ev.lat)) {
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
}
