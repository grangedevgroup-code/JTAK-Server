package org.jtak.api;

import org.jtak.Config;
import org.jtak.cot.CotEvent;
import org.jtak.util.Xml;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Builds TAK data packages: connection packages, enrollment packages and device profiles. */
public final class Packages {
    private static final int LAST_ASCII = 0x7f;

    private Packages() {
    }

    /** One file inside a zip. */
    public record Entry(String name, byte[] data) {
    }

    /** One preference with its Java class name as ATAK writes it. */
    public record Pref(String key, String cls, String value) {
        public static Pref str(String k, String v) {
            return new Pref(k, "class java.lang.String", v);
        }

        public static Pref bool(String k, boolean v) {
            return new Pref(k, "class java.lang.Boolean", Boolean.toString(v));
        }

        public static Pref integer(String k, int v) {
            return new Pref(k, "class java.lang.Integer", Integer.toString(v));
        }
    }

    // The name itself, or with a number before its extension when the package already has that name.
    static String freeName(String name, Set<String> used) {
        int slash = name.lastIndexOf('/');
        int dot = name.lastIndexOf('.');
        int cut = dot > slash + 1 ? dot : name.length();
        String free = name;
        for (int n = 2; !used.add(free); n++) {
            free = name.substring(0, cut) + "-" + n + name.substring(cut);
        }
        return free;
    }

    public static byte[] zip(List<Entry> entries) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(o)) {
            Set<String> used = new HashSet<>();
            for (Entry e : entries) {
                z.putNextEntry(new ZipEntry(freeName(e.name, used)));
                z.write(e.data);
                z.closeEntry();
            }
        }
        return o.toByteArray();
    }

    public static String manifest(String uid, String name, boolean onReceiveDelete, List<String> entries) {
        Xml m = new Xml("MissionPackageManifest").attr("version", "2");
        Xml cfg = m.add("Configuration");
        cfg.add("Parameter").attr("name", "uid").attr("value", uid);
        cfg.add("Parameter").attr("name", "name").attr("value", name);
        if (onReceiveDelete) {
            cfg.add("Parameter").attr("name", "onReceiveDelete").attr("value", "true");
        }
        Xml contents = m.add("Contents");
        for (String e : entries) {
            contents.add("Content").attr("ignore", "false").attr("zipEntry", e);
        }
        return m.toString();
    }

    public static String prefs(Map<String, List<Pref>> sections) {
        StringBuilder b = new StringBuilder("<?xml version='1.0' encoding='ASCII' standalone='yes'?>\n<preferences>\n");
        for (Map.Entry<String, List<Pref>> s : sections.entrySet()) {
            b.append("<preference version=\"1\" name=\"").append(Xml.escape(s.getKey())).append("\">\n");
            for (Pref p : s.getValue()) {
                b.append("<entry key=\"").append(Xml.escape(p.key)).append("\" class=\"").append(p.cls).append("\">");
                Xml.escape(b, p.value, false);
                b.append("</entry>\n");
            }
            b.append("</preference>\n");
        }
        return b.append("</preferences>\n").toString();
    }

    // The preference files declare ASCII, so other characters are written as references.
    private static byte[] asciiXml(String xml) {
        StringBuilder b = new StringBuilder(xml.length());
        xml.codePoints().forEach(c -> {
            if (c <= LAST_ASCII) {
                b.append((char) c);
            } else {
                b.append("&#").append(c).append(';');
            }
        });
        return b.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** What a connection package should contain. */
    public enum Kind { TCP, ENROLL, CERT }

    /** Builds a connection data package that ATAK and WinTAK import from the data package menu. */
    public static byte[] connection(Config cfg, Kind kind, String host, String user, byte[] trustStore,
                                    byte[] clientP12) throws IOException {
        String sid = cfg.nodeId.length() > 6 ? cfg.nodeId.substring(0, 6) : cfg.nodeId;
        String trustName = "truststore-" + sid + ".p12";
        List<Pref> streams = new ArrayList<>(List.of(Pref.integer("count", 1), Pref.str("description0", cfg.name),
                Pref.bool("enabled0", true)));
        List<Pref> app = new ArrayList<>(List.of(Pref.bool("displayServerConnectionWidget", true)));
        List<Entry> files = new ArrayList<>();
        switch (kind) {
            case TCP -> streams.add(Pref.str("connectString0", host + ":" + cfg.tcpPort + ":tcp"));
            case ENROLL, CERT -> {
                streams.add(Pref.str("connectString0", host + ":" + cfg.tlsPort + ":ssl"));
                streams.add(Pref.str("caLocation0", "cert/" + trustName));
                streams.add(Pref.str("caPassword0", cfg.certPassword));
                app.add(Pref.str("caLocation", "cert/" + trustName));
                app.add(Pref.str("caPassword", cfg.certPassword));
                files.add(new Entry("certs/" + trustName, trustStore));
                if (kind == Kind.ENROLL) {
                    streams.add(Pref.bool("enrollForCertificateWithTrust0", true));
                    streams.add(Pref.bool("useAuth0", true));
                    streams.add(Pref.str("cacheCreds0", "Cache credentials"));
                    if (user != null && !user.isEmpty()) {
                        streams.add(Pref.str("username0", user));
                    }
                } else {
                    String userFile = user.replaceAll("[^A-Za-z0-9._-]", "_") + "-" + sid + ".p12";
                    streams.add(Pref.str("certificateLocation0", "cert/" + userFile));
                    streams.add(Pref.str("clientPassword0", cfg.certPassword));
                    app.add(Pref.str("certificateLocation", "cert/" + userFile));
                    app.add(Pref.str("clientPassword", cfg.certPassword));
                    files.add(new Entry("certs/" + userFile, clientP12));
                }
            }
            default -> throw new IllegalArgumentException("unknown package kind");
        }
        Map<String, List<Pref>> sections = new LinkedHashMap<>();
        sections.put("cot_streams", streams);
        sections.put("com.atakmap.app_preferences", app);
        List<Entry> entries = new ArrayList<>();
        entries.add(new Entry("certs/jtak-" + sid + ".pref", asciiXml(prefs(sections))));
        entries.addAll(files);
        List<String> names = entries.stream().map(Entry::name).toList();
        String title = user == null || user.isEmpty() ? cfg.name : cfg.name + " - " + user;
        List<Entry> all = new ArrayList<>();
        all.add(new Entry("MANIFEST/manifest.xml",
                manifest(CotEvent.newUid(), title, true, names).getBytes(StandardCharsets.UTF_8)));
        all.addAll(entries);
        return zip(all);
    }

    /** Builds the profile ATAK downloads right after enrollment or on connect. */
    public static byte[] profile(Config cfg, boolean enrollment, byte[] trustStore, List<Pref> extra)
            throws IOException {
        return profile(cfg, enrollment, trustStore, extra, List.of());
    }

    /** Builds a profile package with extra files from device profiles added after the built-in ones. */
    public static byte[] profile(Config cfg, boolean enrollment, byte[] trustStore, List<Pref> extra,
            List<Entry> files) throws IOException {
        String sid = cfg.nodeId.length() > 6 ? cfg.nodeId.substring(0, 6) : cfg.nodeId;
        String folder = "profile-" + sid;
        String trustPath = folder + "/truststore-" + sid + ".p12";
        List<Pref> app = new ArrayList<>(List.of(
                Pref.bool("deviceProfileEnableOnConnect", true),
                Pref.bool("repoStartupSync", true)));
        app.addAll(extra);
        Map<String, List<Pref>> sections = new LinkedHashMap<>();
        sections.put("com.atakmap.app_preferences", app);
        List<Entry> entries = new ArrayList<>(List.of(
                new Entry(folder + "/preference.pref", asciiXml(prefs(sections))),
                new Entry(trustPath, trustStore)));
        for (Entry f : files) {
            if (entries.stream().noneMatch(e -> e.name().equals(f.name()))) {
                entries.add(f);
            }
        }
        List<String> names = entries.stream().map(Entry::name).toList();
        List<Entry> all = new ArrayList<>();
        String label = enrollment ? " Enrollment Profile" : " Connection Profile";
        all.add(new Entry("MANIFEST/manifest.xml",
                manifest(CotEvent.newUid(), cfg.name + label, true, names).getBytes(StandardCharsets.UTF_8)));
        all.addAll(entries);
        return zip(all);
    }

    /** The tak:// link ATAK opens to enroll with a user name and password or token. */
    public static String enrollLink(Config cfg, String host, String user, String token) {
        String h = cfg.tlsPort != Config.DEFAULT_TLS_PORT ? host + ":" + cfg.tlsPort : host;
        return "tak://com.atakmap.app/enroll?host=" + enc(h) + "&username=" + enc(user) + "&token=" + enc(token);
    }

    /** The comma separated string iTAK reads from a QR code. */
    public static String itakString(Config cfg, String host, boolean tcp) {
        String name = cfg.name.replace(",", " ");
        return tcp ? name + "," + host + "," + cfg.tcpPort + ",TCP" : name + "," + host + "," + cfg.tlsPort + ",SSL";
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
