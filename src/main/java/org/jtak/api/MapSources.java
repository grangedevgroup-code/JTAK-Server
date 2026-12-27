package org.jtak.api;

import org.jtak.util.Xml;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** The internet maps that ATAK and WinTAK list with their imagery once a device has its connection. */
final class MapSources {
    private static final String GOOGLE_TILES = "https://mt{$serverpart}.google.com/vt/x={$x}&y={$y}&z={$z}&lyrs=";
    private static final String GOOGLE_SERVERS = "0 1 2 3";
    private static final int GOOGLE_MAX_ZOOM = 20;
    private static final String ESRI_TILE = "/MapServer/tile/{$z}/{$y}/{$x}";
    private static final int ESRI_MAX_ZOOM = 19;

    static final List<Source> ALL = List.of(
            google("Google Satellite", "s", "jpg"),
            google("Google Hybrid", "y", "jpg"),
            google("Google Streets", "m", "png"),
            google("Google Terrain", "p", "jpg"),
            esri("Esri Satellite", "https://services.arcgisonline.com/ArcGIS/rest/services/World_Imagery"),
            esri("Esri Firefly", "https://fly.maptiles.arcgis.com/arcgis/rest/services/World_Imagery_Firefly"));

    private MapSources() {
    }

    /** One map, whose server names are empty when its address has only one. */
    record Source(String name, String url, String servers, String tileType, int maxZoom) {
        /** The map in the format of Mobile Atlas Creator, which TAK clients read. */
        String xml() {
            Xml map = new Xml("customMapSource");
            put(map, "name", name);
            put(map, "minZoom", "0");
            put(map, "maxZoom", Integer.toString(maxZoom));
            put(map, "tileType", tileType);
            put(map, "tileUpdate", "None");
            put(map, "url", url);
            if (!servers.isEmpty()) {
                put(map, "serverParts", servers);
            }
            put(map, "backgroundColor", "#000000");
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + map;
        }

        private static void put(Xml map, String tag, String value) {
            map.add(tag).text = value;
        }
    }

    private static Source google(String name, String layer, String tileType) {
        return new Source(name, GOOGLE_TILES + layer, GOOGLE_SERVERS, tileType, GOOGLE_MAX_ZOOM);
    }

    private static Source esri(String name, String service) {
        return new Source(name, service + ESRI_TILE, "", "jpg", ESRI_MAX_ZOOM);
    }

    /** The map files of a package. */
    static List<Packages.Entry> entries() {
        return ALL.stream().map(map -> new Packages.Entry("maps/" + map.name().replace(' ', '-') + ".xml",
                map.xml().getBytes(StandardCharsets.UTF_8))).toList();
    }
}
