package org.jtak.api;

import java.util.Arrays;
import java.util.stream.Collectors;

/** The drawings ATAK and the dashboard map can make, with the CoT type each one is sent as. */
enum DrawingKind {
    RECTANGLE("rectangle", "u-d-r", "Rectangle", 4, true),
    POLYGON("polygon", "u-d-f", "Shape", 3, false),
    LINE("line", "u-d-f", "Shape", 2, false),
    FREEHAND("freehand", "u-d-f-m", "Freehand", 0, false),
    CIRCLE("circle", "u-d-c-c", "Drawing Circle", 1, true),
    ELLIPSE("ellipse", "u-d-c-e", "Ellipse", 1, true),
    RANGE_RING("range-ring", "u-r-b-c-c", "R&B Circle", 1, true),
    RANGE_BEARING("range-bearing", "u-rb-a", "R&B", 2, true),
    ROUTE("route", "b-m-r", "Route", 2, false),
    BATTLE_POSITION("bpha", "u-d-r", "BP HA", 1, false);

    final String id;
    final String cotType;
    final String defaultName;
    final int pointCount;
    /** Whether the drawing takes exactly that many points rather than at least that many. */
    final boolean isExactCount;

    DrawingKind(String id, String cotType, String defaultName, int pointCount, boolean isExactCount) {
        this.id = id;
        this.cotType = cotType;
        this.defaultName = defaultName;
        this.pointCount = pointCount;
        this.isExactCount = isExactCount;
    }

    static DrawingKind of(String id) {
        for (DrawingKind kind : values()) {
            if (kind.id.equals(id)) {
                return kind;
            }
        }
        String known = Arrays.stream(values()).map(kind -> kind.id).collect(Collectors.joining(", "));
        throw new IllegalArgumentException("unknown drawing kind \"" + id + "\", use one of " + known);
    }
}
