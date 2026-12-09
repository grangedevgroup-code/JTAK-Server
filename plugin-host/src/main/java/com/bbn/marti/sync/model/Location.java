package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The Location model with the public API plugins compile against. */
public class Location implements Serializable {
    private static final long serialVersionUID = 1L;

    public Double lat;
    public Double lon;

    public Location() {
    }

    public Location(double lat, double lon) {
        this.lat = lat;
        this.lon = lon;
    }

    @Override
    public int hashCode() {
        return Objects.hash(lat, lon);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Location x && Objects.equals(lat, x.lat) && Objects.equals(lon, x.lon);
    }

    @Override
    public String toString() {
        return "Location [" + "lat=" + lat + ", " + "lon=" + lon + "]";
    }

}
