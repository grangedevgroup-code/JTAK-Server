package org.jtak.api;

import static org.jtak.api.Api.SIGNED_IN;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.function.Supplier;
import org.jtak.auth.Identity;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.util.Geo;
import org.jtak.util.Json;
import org.jtak.util.MagneticField;
import org.jtak.util.Mgrs;
import org.jtak.util.Numbers;
import org.jtak.util.PositionText;
import org.jtak.util.Utm;

/** Publishes drawings made on the dashboard map and answers its position questions. */
final class DrawingRoutes {
    private static final String UNNAMED_CREATOR = "Web";
    private final Api api;

    DrawingRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("POST", "/api/drawings", SIGNED_IN, this::draw);
        r.add("GET", "/api/goto", SIGNED_IN, q -> answer(() -> goTo(q.query("q"))));
        r.add("GET", "/api/declination", SIGNED_IN, q -> answer(() -> declination(q)));
    }

    private Response draw(Request q) throws IOException {
        String body = q.bodyText();
        Identity id = Api.who(q);
        return answer(() -> {
            DrawingRequest request = DrawingRequest.fromJson(Json.parseObject(body));
            String callsign = id.name() == null || id.name().isBlank() ? UNNAMED_CREATOR : id.name();
            Drawings.Creator creator = new Drawings.Creator("JTAK-" + api.config().nodeId, callsign);
            CotEvent e = Drawings.build(request, creator, Instant.now());
            Message m = new Message(e, null, new LinkedHashSet<>(api.writeGroups(id)));
            m.everyone = id.admin();
            api.server.broker.publish(m);
            return Response.json(Json.map("ok", true, "uid", e.uid));
        });
    }

    private static Response goTo(String text) {
        Geo.Position p = PositionText.parse(text == null ? "" : text);
        return Response.json(Json.map("lat", p.lat(), "lon", p.lon(), "mgrs", Mgrs.format(p.lat(), p.lon())));
    }

    /** The degrees from true north to magnetic and to grid north at a place. */
    private static Response declination(Request q) {
        Geo.Position p = new Geo.Position(coordinate(q, "lat"), coordinate(q, "lon"));
        if (!Geo.isOnGlobe(p.lat(), p.lon())) {
            throw new IllegalArgumentException("lat must be from -90 to 90 and lon from -180 to 180");
        }
        return Response.json(Json.map(
                "magnetic", MagneticField.declination(p, 0, Instant.now()),
                "grid", Utm.gridConvergence(p.lat(), p.lon())));
    }

    private static double coordinate(Request q, String key) {
        String text = q.query(key);
        if (text == null) {
            throw new IllegalArgumentException("send lat and lon in degrees");
        }
        return Numbers.decimal(text);
    }

    /** The response, or a 400 that says what to correct in the request. */
    private static Response answer(Supplier<Response> work) {
        try {
            return work.get();
        } catch (IllegalArgumentException | Json.ParseException e) {
            return Response.json(400, Json.map("error", e.getMessage()));
        }
    }
}
