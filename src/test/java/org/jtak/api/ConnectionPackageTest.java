package org.jtak.api;

import org.jtak.Config;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What ATAK 5.6 on a tablet needed from the packages that set up its connection. */
class ConnectionPackageTest {
    private static final Pattern ENTRY = Pattern.compile("<entry key=\"([^\"]+)\" class=\"class java.lang.(\\w+)\">([^<]*)</entry>");
    private static final byte[] TRUST = {1};
    private static final byte[] CLIENT = {2};
    private final Config config = new Config();

    private static Map<String, String> files(byte[] zip) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = z.getNextEntry(); e != null; e = z.getNextEntry()) {
                out.put(e.getName(), new String(z.readAllBytes(), StandardCharsets.ISO_8859_1));
            }
        }
        return out;
    }

    private static Map<String, String> settings(Map<String, String> files) {
        Map<String, String> out = new TreeMap<>();
        files.forEach((name, text) -> {
            if (name.endsWith(".pref")) {
                Matcher m = ENTRY.matcher(text);
                while (m.find()) {
                    out.put(m.group(1), m.group(2) + " " + m.group(3));
                }
            }
        });
        return out;
    }

    private Map<String, String> connection(Packages.Kind kind) throws IOException {
        return files(Packages.connection(config, kind, "tak.example.org", "alice", TRUST, CLIENT));
    }

    /** ATAK deletes a certificate file once it is imported, so a file that two settings name is missing for the second. */
    @Test
    void everyCertificateSettingHasAFileOfItsOwn() throws Exception {
        Map<Packages.Kind, List<String>> wanted = Map.of(Packages.Kind.ENROLL, List.of("caLocation", "caLocation0"),
                Packages.Kind.CERT, List.of("caLocation", "caLocation0", "certificateLocation", "certificateLocation0"));
        for (Map.Entry<Packages.Kind, List<String>> e : wanted.entrySet()) {
            Map<String, String> files = connection(e.getKey());
            Map<String, String> settings = settings(files);
            List<String> named = e.getValue().stream().map(k -> settings.get(k).replace("String cert/", "certs/")).toList();
            assertEquals(named.size(), named.stream().distinct().count(), e.getKey() + " names a file twice: " + named);
            for (int i = 0; i < named.size(); i++) {
                byte[] content = e.getValue().get(i).startsWith("ca") ? TRUST : CLIENT;
                assertEquals(new String(content, StandardCharsets.ISO_8859_1), files.get(named.get(i)), named.get(i));
                assertTrue(files.get("MANIFEST/manifest.xml").contains("zipEntry=\"" + named.get(i) + "\""), named.get(i) + " is not in the manifest");
            }
        }
    }

    @Test
    void clientsAreToldEveryPortThatIsOn() throws Exception {
        for (Packages.Kind kind : Packages.Kind.values()) {
            Map<String, String> settings = settings(connection(kind));
            assertEquals("String 8443", settings.get("apiSecureServerPort"), "the secure port in " + kind);
            assertEquals("String 8080", settings.get("apiUnsecureServerPort"), "the plain port in " + kind);
            assertEquals("String 8446", settings.get("apiCertEnrollmentPort"), "the enrollment port in " + kind);
        }
        config.httpPort = 0;
        config.httpsPort = 9443;
        config.enrollPort = 9446;
        byte[] profile = Packages.zip(Packages.profile(config, true, TRUST, List.of()));
        for (Map<String, String> files : List.of(connection(Packages.Kind.TCP), connection(Packages.Kind.ENROLL), connection(Packages.Kind.CERT), files(profile))) {
            Map<String, String> settings = settings(files);
            assertEquals("String 9443", settings.get("apiSecureServerPort"));
            assertEquals("String 9446", settings.get("apiCertEnrollmentPort"));
            assertEquals(null, settings.get("apiUnsecureServerPort"), "a port that is off was announced");
        }
    }

    @Test
    void lettersOutsideAsciiAndExtraFilesArrive() throws IOException {
        config.name = "Z\u00fcrich \ud83d\ude80";
        Map<String, String> made = files(Packages.connection(config, Packages.Kind.TCP, "tak.example", "", TRUST, CLIENT));
        assertEquals("String Z&#252;rich &#128640;", settings(made).get("description0"));
        List<Packages.Entry> extra = List.of(new Packages.Entry("maps/a.xml", CLIENT), new Packages.Entry("maps/a.xml", TRUST));
        Map<String, String> profile = files(Packages.zip(Packages.profile(config, true, TRUST, List.of(), extra)));
        assertEquals("\u0002", profile.get("maps/a.xml"), "the first file of a name wins");
        assertTrue(files(Packages.zip(Packages.profile(config, false, TRUST, List.of(), List.of()))).get("MANIFEST/manifest.xml").contains("Connection Profile"));
    }

    private static long maps(Map<String, String> files) {
        return files.entrySet().stream().filter(file -> file.getValue().contains("<customMapSource>")).peek(file ->
                assertTrue(files.get("MANIFEST/manifest.xml").contains("zipEntry=\"" + file.getKey() + "\""), file.getKey() + " is not in the manifest, so ATAK would not import it")).count();
    }

    @Test
    void devicesGetMapsWithTheirConnection() throws IOException {
        for (boolean wanted : List.of(true, false)) {
            config.mapSources = wanted;
            long count = wanted ? MapSources.ALL.size() : 0;
            for (Packages.Kind kind : Packages.Kind.values()) {
                assertEquals(count, maps(connection(kind)), "maps in the package " + kind);
            }
            assertEquals(count, maps(files(Packages.zip(Packages.profile(config, true, TRUST, List.of())))), "maps in the enrollment profile");
        }
        config.mapSources = true;
        assertEquals(0, maps(files(Packages.zip(Packages.profile(config, false, TRUST, List.of())))), "a device that connects again already has the maps");
    }

    @Test
    void everyMapFileIsWhatAtakReads() {
        assertEquals(List.of("Google Satellite", "Google Hybrid", "Google Streets", "Google Terrain", "Esri Satellite", "Esri Firefly"), MapSources.ALL.stream().map(MapSources.Source::name).toList());
        for (MapSources.Source map : MapSources.ALL) {
            Xml file = Xml.parse(map.xml());
            assertEquals("customMapSource", file.name);
            assertEquals(map.name(), file.child("name").text);
            assertEquals(map.url(), file.child("url").text);
            assertEquals(Integer.toString(map.maxZoom()), file.child("maxZoom").text);
            assertTrue(List.of("jpg", "png").contains(file.child("tileType").text), map.name());
            assertEquals(map.url().contains("{$serverpart}"), file.child("serverParts") != null, map.name());
            String tile = map.url().replace("{$serverpart}", "1").replace("{$x}", "20789").replace("{$y}", "46081").replace("{$z}", "17");
            assertEquals("https", URI.create(tile).getScheme(), tile);
        }
    }

    @Test
    void theNameOfAPersonIsOnlyAddedWhenKnown() throws IOException {
        config.nodeId = "abc";
        config.name = "Ridge";
        Map<String, String> open = files(Packages.connection(config, Packages.Kind.ENROLL, "tak.example", "", TRUST, CLIENT));
        assertEquals(null, settings(open).get("username0"));
        assertTrue(open.get("MANIFEST/manifest.xml").contains("value=\"Ridge\"") && open.containsKey("certs/truststore-abc.p12"), open.toString());
        Map<String, String> named = files(Packages.connection(config, Packages.Kind.ENROLL, "tak.example", "alice", TRUST, CLIENT));
        assertEquals("String alice", settings(named).get("username0"));
        assertTrue(named.get("MANIFEST/manifest.xml").contains("value=\"Ridge - alice\""));
    }
}
