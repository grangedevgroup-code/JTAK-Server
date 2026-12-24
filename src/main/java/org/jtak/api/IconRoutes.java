package org.jtak.api;

import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.SIGNED_IN;
import static org.jtak.api.Api.USER;

/** Stores uploaded ATAK icon sets and serves their icons to devices and the dashboard map. */
final class IconRoutes {
    private static final Pattern SAFE_UID = Pattern.compile("(?!\\.)[A-Za-z0-9._ -]{1,128}");
    // Printable ASCII names that every supported file system can store.
    private static final Pattern SAFE_NAME = Pattern.compile("(?![. ])[ -~&&[^/\\\\:*?\"<>|]]{1,128}(?<![. ])");
    private static final Pattern IMAGE_NAME = Pattern.compile("(?i).*\\.(png|jpg|jpeg|gif|svg|bmp)");
    private static final Pattern COT_TYPE = Pattern.compile("[A-Za-z0-9-]{1,40}");
    private static final Map<String, String> IMAGE_TYPES = Map.of(
            "png", "image/png",
            "svg", "image/svg+xml",
            "gif", "image/gif",
            "bmp", "image/bmp");
    private static final String MANIFEST = "iconset.xml";
    // Icons outside any folder are kept in a group of this name.
    private static final String NO_GROUP = "_";
    private static final long MAX_UPLOAD_BYTES = 50L << 20;
    private static final long MAX_UNPACKED_BYTES = 2 * MAX_UPLOAD_BYTES;
    private static final int MAX_ENTRY_BYTES = 10 << 20;
    private static final int MAX_ENTRIES = 5000;

    private final Collection iconsets;
    private final Path iconDir;

    /** Where one icon is kept, an icon set uid, a group and a file name. */
    private record IconPath(String uid, String group, String name) {
        boolean isSafe() {
            return SAFE_UID.matcher(uid).matches()
                    && SAFE_NAME.matcher(group).matches()
                    && SAFE_NAME.matcher(name).matches();
        }
    }

    IconRoutes(Api api) {
        try {
            iconsets = api.server.store("iconsets.jsonl");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        iconDir = api.server.dataDir.resolve("iconsets").toAbsolutePath().normalize();
    }

    void register(Router r) {
        r.add("GET", "/api/iconsets", SIGNED_IN, q -> Response.json(allSets()));
        r.add("POST", "/Marti/api/iconset", ADMIN, this::upload);
        r.add("GET", "/Marti/api/iconset/all/uid", USER,
                q -> Response.apiResult("java.lang.String", iconsets.keys()));
        r.add("GET", "/Marti/api/iconseturl/{uid}", USER, q -> iconsets.has(q.param("uid"))
                ? Response.ok("/Marti/api/icon/" + q.param("uid")) : Response.text(404, "no such iconset"));
        r.add("GET", "/Marti/api/icon/{uid}/{group}/{name}", USER,
                q -> icon(new IconPath(q.param("uid"), q.param("group"), q.param("name"))));
        r.add("GET", "/Marti/api/iconurl", USER, this::iconUrl);
        r.add("GET", "/Marti/api/iconimage", USER, this::iconImage);
    }

    private Response upload(Request q) throws IOException {
        byte[] body = q.body(MAX_UPLOAD_BYTES);
        Map<String, byte[]> files = unzip(body);
        if (files == null) {
            return Response.text(413, "the iconset is too large");
        }
        byte[] manifest = manifestOf(files);
        if (manifest == null) {
            return Response.text(400, "the zip has no iconset.xml");
        }
        Xml set;
        try {
            set = Xml.parse(manifest);
        } catch (Xml.XmlException e) {
            return Response.text(400, "iconset.xml could not be read: " + e.getMessage());
        }
        String uid = set.attr("uid");
        if (!SAFE_UID.matcher(uid).matches()) {
            return Response.text(400, "iconset.xml needs a uid of letters, digits, dot, dash or underscore");
        }
        Map<IconPath, byte[]> icons = iconsOf(uid, files);
        if (icons.isEmpty()) {
            return Response.text(400, "the zip has no icons, which are png, jpg, gif, svg or bmp files");
        }
        replaceIcons(uid, icons);
        String name = set.attr("name").isBlank() ? uid : set.attr("name").strip();
        iconsets.put(uid, Json.map("uid", uid, "name", name, "version", set.attr("version"),
                "defaultGroup", set.attr("defaultGroup"), "icons", icons.size(), "types", typesOf(set),
                "uploaded", Instant.now().toString()));
        return Response.ok(uid);
    }

    // Writes the new icons beside the old ones first, so a failed upload leaves the old set in place.
    private void replaceIcons(String uid, Map<IconPath, byte[]> icons) throws IOException {
        Path set = iconDir.resolve(uid);
        Files.createDirectories(iconDir);
        Path fresh = Files.createTempDirectory(iconDir, ".upload-");
        try {
            for (Map.Entry<IconPath, byte[]> icon : icons.entrySet()) {
                Path f = fresh.resolve(set.relativize(fileOf(icon.getKey())));
                Files.createDirectories(f.getParent());
                Files.write(f, icon.getValue());
            }
            deleteTree(set);
            Files.move(fresh, set);
        } finally {
            deleteTree(fresh);
        }
    }

    /** The files of a zip by path, or null when they are too many or too large. */
    private static Map<String, byte[]> unzip(byte[] zip) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        long total = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (entry.isDirectory()) {
                    continue;
                }
                byte[] data = in.readNBytes(MAX_ENTRY_BYTES + 1);
                total += data.length;
                if (data.length > MAX_ENTRY_BYTES || total > MAX_UNPACKED_BYTES || files.size() >= MAX_ENTRIES) {
                    return null;
                }
                files.put(entry.getName().replace('\\', '/'), data);
            }
        }
        return files;
    }

    // Some sets are zipped with an outer folder, so the manifest may sit at any depth.
    private static byte[] manifestOf(Map<String, byte[]> files) {
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            if (baseName(file.getKey()).equalsIgnoreCase(MANIFEST)) {
                return file.getValue();
            }
        }
        return null;
    }

    private static Map<IconPath, byte[]> iconsOf(String uid, Map<String, byte[]> files) {
        Map<IconPath, byte[]> icons = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            String path = file.getKey();
            int slash = path.lastIndexOf('/');
            String group = slash < 0 ? NO_GROUP : baseName(path.substring(0, slash));
            IconPath icon = new IconPath(uid, group, baseName(path));
            if (icon.isSafe() && IMAGE_NAME.matcher(icon.name()).matches()) {
                icons.put(icon, file.getValue());
            }
        }
        return icons;
    }

    /** The CoT type ATAK gives a marker placed with each icon, by the icon's file name. */
    private static Map<String, Object> typesOf(Xml set) {
        Map<String, Object> types = new LinkedHashMap<>();
        for (Xml icon : set.all("icon")) {
            String type = icon.attr("type2525b").strip();
            if (COT_TYPE.matcher(type).matches()) {
                types.put(baseName(icon.attr("name")), type);
            }
        }
        return types;
    }

    private static String baseName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    // The names are checked first, and the finished path must still be inside the icon folder.
    private Path fileOf(IconPath icon) {
        Path f = iconDir.resolve(icon.uid()).resolve(icon.group()).resolve(icon.name()).normalize();
        if (!f.startsWith(iconDir)) {
            throw new IllegalArgumentException("bad icon path");
        }
        return f;
    }

    /** Every icon set with its icons, sorted by name. */
    private List<Map<String, Object>> allSets() throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> set : iconsets.values()) {
            String uid = Json.str(set, "uid", "");
            String name = Json.str(set, "name", "");
            out.add(Json.map("uid", uid, "name", name.isBlank() ? uid : name, "icons", iconsIn(uid, Json.obj(set, "types"))));
        }
        out.sort(Comparator.comparing(set -> Json.str(set, "name", "").toLowerCase(Locale.ROOT)));
        return out;
    }

    private List<Map<String, Object>> iconsIn(String uid, Map<String, Object> types) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Path group : childrenOf(iconDir.resolve(uid))) {
            for (Path file : childrenOf(group)) {
                String name = file.getFileName().toString();
                Map<String, Object> icon = Json.map("group", group.getFileName().toString(), "name", name);
                if (types.containsKey(name)) {
                    icon.put("type", types.get(name));
                }
                out.add(icon);
            }
        }
        return out;
    }

    private static List<Path> childrenOf(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> children = Files.list(dir)) {
            return children.sorted().toList();
        }
    }

    private Response icon(IconPath icon) throws IOException {
        if (!icon.isSafe()) {
            return Response.text(400, "bad icon path");
        }
        Path f = find(icon);
        if (f == null) {
            return Response.text(404, "no such icon");
        }
        String name = icon.name().toLowerCase(Locale.ROOT);
        String type = IMAGE_TYPES.getOrDefault(name.substring(name.lastIndexOf('.') + 1), "image/jpeg");
        return Response.bytes(200, type, Files.readAllBytes(f))
                .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'")
                .header("Cache-Control", "private, max-age=86400");
    }

    // A path without a group matches the icon in whichever group has it, as ATAK resolves such paths.
    private Path find(IconPath icon) throws IOException {
        Path exact = fileOf(icon);
        if (Files.isRegularFile(exact)) {
            return exact;
        }
        if (!icon.group().equals(NO_GROUP)) {
            return null;
        }
        for (Path group : childrenOf(iconDir.resolve(icon.uid()))) {
            Path f = group.resolve(icon.name());
            if (Files.isRegularFile(f)) {
                return f;
            }
        }
        return null;
    }

    private static IconPath iconPath(Request q) {
        String[] p = q.query("iconsetpath", "").split("/");
        if (p.length == 2) {
            return new IconPath(p[0], NO_GROUP, p[1]);
        }
        return p.length == 3 ? new IconPath(p[0], p[1], p[2]) : null;
    }

    private Response iconUrl(Request q) {
        IconPath p = iconPath(q);
        if (p == null) {
            return Response.text(404, "only iconsetpath icons (uid/group/name) are served");
        }
        return Response.ok("/Marti/api/icon/" + p.uid() + "/" + p.group() + "/" + p.name());
    }

    private Response iconImage(Request q) throws IOException {
        IconPath p = iconPath(q);
        return p == null ? Response.text(404, "only iconsetpath icons (uid/group/name) are served") : icon(p);
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
