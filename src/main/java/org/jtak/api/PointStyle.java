package org.jtak.api;

import org.jtak.cot.CotEvent;
import org.jtak.util.Geo;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.util.Locale;
import java.util.Map;

/** Reads how ATAK draws a point from its event, for the dashboard map. */
final class PointStyle {
    private static final double MAX_COLOR_CHANNEL = 255.0;
    private static final double MAX_SENSOR_RANGE_METERS = 1e6;
    private static final double FULL_TURN_DEGREES = 360;

    private PointStyle() {
    }

    /** Adds the color, icon, label box, sensor and vehicle model of an event to its map entry. */
    static void addTo(Map<String, Object> entry, CotEvent e) {
        putIfPresent(entry, "color", colorOf(e.detail));
        putIfPresent(entry, "icon", iconOf(e.detail));
        putIfPresent(entry, "box", boxOf(e.detail));
        putIfPresent(entry, "sensor", sensorOf(e.detail));
        putIfPresent(entry, "model", modelOf(e.detail));
        if (e.detail.child("hideLabel") != null) {
            entry.put("hideLabel", true);
        }
    }

    /** The CSS color for a signed 32-bit ARGB number, or an empty string when the text is not one. */
    static String argbColor(String argb) {
        if (argb == null) {
            return "";
        }
        long u;
        try {
            u = Long.parseLong(argb.strip()) & 0xffffffffL;
        } catch (NumberFormatException e) {
            return "";
        }
        return String.format(Locale.ROOT, "rgba(%d,%d,%d,%.2f)", (u >> 16) & 0xff, (u >> 8) & 0xff, u & 0xff,
                ((u >> 24) & 0xff) / MAX_COLOR_CHANNEL);
    }

    // ATAK writes a point's color as either argb or value.
    private static String colorOf(Xml detail) {
        Xml color = detail.child("color");
        if (color == null) {
            return "";
        }
        String argb = color.attr("argb");
        return argbColor(argb.isEmpty() ? color.attr("value") : argb);
    }

    private static String iconOf(Xml detail) {
        Xml icon = detail.child("usericon");
        return icon == null ? "" : icon.attr("iconsetpath").strip();
    }

    private static Map<String, Object> boxOf(Xml detail) {
        Xml ref = detail.child("__refpoint");
        if (ref == null) {
            return null;
        }
        String background = argbColor(ref.attr("bgColor"));
        String text = argbColor(ref.attr("fontColor"));
        return background.isEmpty() && text.isEmpty() ? null : Json.map("background", background, "text", text);
    }

    private static Map<String, Object> modelOf(Xml detail) {
        Xml model = detail.child("model");
        if (model == null || model.attr("name").isBlank()) {
            return null;
        }
        Map<String, Object> out = Json.map(
                "name", model.attr("name").strip(),
                "category", model.attr("category"),
                "outline", "true".equals(model.attr("outline")));
        putIfPresent(out, "stroke", argbColor(valueOf(detail, "strokeColor")));
        putIfPresent(out, "fill", argbColor(valueOf(detail, "fillColor")));
        double weight = parse(valueOf(detail, "strokeWeight"));
        if (Double.isFinite(weight)) {
            out.put("weight", weight);
        }
        return out;
    }

    private static Map<String, Object> sensorOf(Xml detail) {
        Xml sensor = detail.child("sensor");
        if (sensor == null || "true".equals(sensor.attr("hideFov"))) {
            return null;
        }
        double azimuth = parse(sensor.attr("azimuth"));
        double fov = parse(sensor.attr("fov"));
        double range = parse(sensor.attr("range"));
        boolean usable = Double.isFinite(azimuth)
                && fov > 0
                && fov <= FULL_TURN_DEGREES
                && range > 0
                && range <= MAX_SENSOR_RANGE_METERS;
        if (!usable) {
            return null;
        }
        Map<String, Object> out = Json.map("azimuth", Geo.normalizeBearing(azimuth), "fov", fov, "range", range);
        putIfPresent(out, "stroke", argbColor(sensor.attr("strokeColor")));
        putIfPresent(out, "fill", fractionColor(sensor));
        return out;
    }

    // A sensor's fill comes as four channels that each run from 0 to 1.
    private static String fractionColor(Xml sensor) {
        double red = parse(sensor.attr("fovRed"));
        double green = parse(sensor.attr("fovGreen"));
        double blue = parse(sensor.attr("fovBlue"));
        double alpha = parse(sensor.attr("fovAlpha"));
        if (!isFraction(red) || !isFraction(green) || !isFraction(blue) || !isFraction(alpha)) {
            return "";
        }
        return String.format(Locale.ROOT, "rgba(%.0f,%.0f,%.0f,%.2f)", red * MAX_COLOR_CHANNEL,
                green * MAX_COLOR_CHANNEL, blue * MAX_COLOR_CHANNEL, alpha);
    }

    private static boolean isFraction(double v) {
        return v >= 0 && v <= 1;
    }

    /** The value attribute of a detail element, or null without that element. */
    static String valueOf(Xml detail, String name) {
        Xml n = detail.child(name);
        return n == null ? null : n.attr("value");
    }

    /** The number in the text, or NaN when there is none. */
    static double parse(String v) {
        try {
            return v == null ? Double.NaN : Double.parseDouble(v.strip());
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    static void putIfPresent(Map<String, Object> m, String key, Object value) {
        boolean isEmptyText = value instanceof String text && text.isEmpty();
        if (value != null && !isEmptyText) {
            m.put(key, value);
        }
    }
}
