package org.jtak.api;

import org.jtak.Config;
import org.jtak.cot.CotEvent;
import org.jtak.http.Response;
import org.jtak.store.Files;
import org.jtak.util.Xml;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Builds TAK data packages: connection packages, enrollment packages and device profiles. */
public final class Packages {
    private static final int LAST_ASCII = 0x7f;

    private Packages() {
    }

    /** One file inside a zip, whose content is read when it is written. */
    public record Entry(String name, Files.Content content) {
        public Entry(String name, byte[] data) {
            this(name, out -> out.write(data));
        }

        public Entry(String name, Path file) {
            this(name, out -> java.nio.file.Files.copy(file, out));
        }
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
        writeZip(entries, o);
        return o.toByteArray();
    }

    /** Writes a zip without holding the files in memory. */
    static void writeZip(List<Entry> entries, OutputStream out) throws IOException {
        ZipOutputStream z = new ZipOutputStream(out);
        Set<String> used = new HashSet<>();
        for (Entry e : entries) {
            z.putNextEntry(new ZipEntry(freeName(e.name, used)));
            e.content.writeTo(z);
            z.closeEntry();
        }
        z.finish();
    }

    /** A zip for a TAK client, which is told the length before the download. */
    static Response download(List<Entry> entries) throws IOException {
        return Response.measured("application/zip", out -> writeZip(entries, out));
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

    // ATAK deletes each certificate file as it imports it. The settings for one connection and those for the whole app
    // therefore name separate copies, or the connection gets no certificate of its own.
    private static final String APP_WIDE = "default-";
    private static final int SHORT_ID_CHARS = 6;

    /** The web API and enrollment ports, usual ones too because ATAK keeps the ports of the last server it was given. */
    private static List<Pref> apiPorts(Config cfg) {
        List<Pref> out = new ArrayList<>();
        addPort(out, "apiSecureServerPort", cfg.httpsPort);
        addPort(out, "apiUnsecureServerPort", cfg.httpPort);
        addPort(out, "apiCertEnrollmentPort", cfg.enrollPort);
        return out;
    }

    private static void addPort(List<Pref> out, String key, int port) {
        if (port > 0) {
            out.add(Pref.str(key, Integer.toString(port)));
        }
    }

    /** What a connection package signs in with, which is a password, a password that gets a certificate, or a certificate. */
    public enum Kind {
        TCP, ENROLL, CERT;

        /** The kind with this name in an address or a setting, or null. */
        static Kind of(String id) {
            return Stream.of(values()).filter(kind -> kind.id().equals(id)).findFirst().orElse(null);
        }

        String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    // The start of the server's id, which keeps the files of several servers apart.
    private static String shortId(Config cfg) {
        return cfg.nodeId.substring(0, Math.min(SHORT_ID_CHARS, cfg.nodeId.length()));
    }

    /** Builds a connection data package that ATAK and WinTAK import from the data package menu. */
    public static byte[] connection(Config cfg, Kind kind, String host, String user, byte[] trustStore,
                                    byte[] clientP12) throws IOException {
        String sid = shortId(cfg);
        String trustName = "truststore-" + sid + ".p12";
        List<Pref> streams = new ArrayList<>(List.of(Pref.integer("count", 1), Pref.str("description0", cfg.name),
                Pref.bool("enabled0", true)));
        List<Pref> app = new ArrayList<>(List.of(Pref.bool("displayServerConnectionWidget", true)));
        app.addAll(apiPorts(cfg));
        List<Entry> files = new ArrayList<>();
        if (kind == Kind.TCP) {
            streams.add(Pref.str("connectString0", host + ":" + cfg.tcpPort + ":tcp"));
        } else {
            streams.add(Pref.str("connectString0", host + ":" + cfg.tlsPort + ":ssl"));
            streams.add(Pref.str("caLocation0", "cert/" + trustName));
            streams.add(Pref.str("caPassword0", cfg.certPassword));
            app.add(Pref.str("caLocation", "cert/" + APP_WIDE + trustName));
            app.add(Pref.str("caPassword", cfg.certPassword));
            files.add(new Entry("certs/" + trustName, trustStore));
            files.add(new Entry("certs/" + APP_WIDE + trustName, trustStore));
        }
        if (kind == Kind.ENROLL) {
            streams.add(Pref.bool("enrollForCertificateWithTrust0", true));
            streams.add(Pref.bool("useAuth0", true));
            streams.add(Pref.str("cacheCreds0", "Cache credentials"));
            if (!user.isEmpty()) {
                streams.add(Pref.str("username0", user));
            }
        }
        if (kind == Kind.CERT) {
            String userFile = user.replaceAll("[^A-Za-z0-9._-]", "_") + "-" + sid + ".p12";
            streams.add(Pref.str("certificateLocation0", "cert/" + userFile));
            streams.add(Pref.str("clientPassword0", cfg.certPassword));
            app.add(Pref.str("certificateLocation", "cert/" + APP_WIDE + userFile));
            app.add(Pref.str("clientPassword", cfg.certPassword));
            files.add(new Entry("certs/" + userFile, clientP12));
            files.add(new Entry("certs/" + APP_WIDE + userFile, clientP12));
        }
        Map<String, List<Pref>> sections = new LinkedHashMap<>();
        sections.put("cot_streams", streams);
        sections.put("com.atakmap.app_preferences", app);
        List<Entry> entries = new ArrayList<>();
        entries.add(new Entry("certs/jtak-" + sid + ".pref", asciiXml(prefs(sections))));
        entries.addAll(files);
        if (cfg.mapSources) {
            entries.addAll(MapSources.entries());
        }
        List<String> names = entries.stream().map(Entry::name).toList();
        String title = user.isEmpty() ? cfg.name : cfg.name + " - " + user;
        List<Entry> all = new ArrayList<>();
        all.add(new Entry("MANIFEST/manifest.xml",
                manifest(CotEvent.newUid(), title, true, names).getBytes(StandardCharsets.UTF_8)));
        all.addAll(entries);
        return zip(all);
    }

    /** The profile ATAK downloads right after enrollment or on connect. */
    public static List<Entry> profile(Config cfg, boolean enrollment, byte[] trustStore, List<Pref> extra) {
        return profile(cfg, enrollment, trustStore, extra, List.of());
    }

    /** A profile package with extra files from device profiles added after the built-in ones. */
    public static List<Entry> profile(Config cfg, boolean enrollment, byte[] trustStore, List<Pref> extra, List<Entry> files) {
        String sid = shortId(cfg);
        String folder = "profile-" + sid;
        String trustPath = folder + "/truststore-" + sid + ".p12";
        List<Pref> app = new ArrayList<>(List.of(
                Pref.bool("deviceProfileEnableOnConnect", true),
                Pref.bool("repoStartupSync", true)));
        app.addAll(apiPorts(cfg));
        app.addAll(extra);
        Map<String, List<Pref>> sections = new LinkedHashMap<>();
        sections.put("com.atakmap.app_preferences", app);
        List<Entry> entries = new ArrayList<>(List.of(
                new Entry(folder + "/preference.pref", asciiXml(prefs(sections))),
                new Entry(trustPath, trustStore)));
        List<Entry> more = new ArrayList<>(files);
        if (enrollment && cfg.mapSources) {
            more.addAll(MapSources.entries());
        }
        for (Entry f : more) {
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
        return all;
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
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
