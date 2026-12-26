package org.jtak.fed;

import org.jtak.util.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** The federation settings, federates, trusted CAs and outgoing links, kept in federation.json. */
public final class FedConfig {
    // Federation ports used when the settings leave them out.
    public static final int DEFAULT_V1_PORT = 9000;
    public static final int DEFAULT_V2_PORT = 9001;
    public static final int DEFAULT_TOKEN_PORT = 9002;
    // Outgoing links retry after this many seconds, doubling up to the longest wait.
    public static final int DEFAULT_RECONNECT_SECONDS = 30;
    public static final int MAX_RECONNECT_SECONDS = 300;

    private final Path file;
    private Map<String, Object> data;

    public FedConfig(Path file, int defaultV2Port) throws IOException {
        this.file = file;
        Map<String, Object> d = Files.exists(file) ? Json.parseObject(Files.readString(file)) : new LinkedHashMap<>();
        d.putIfAbsent("enabled", false);
        d.putIfAbsent("v1Port", DEFAULT_V1_PORT);
        d.putIfAbsent("v2Port", defaultV2Port);
        d.putIfAbsent("maxHops", 4);
        d.putIfAbsent("groups", new ArrayList<>(List.of("__ANON__")));
        d.putIfAbsent("allowMissionFederation", true);
        d.putIfAbsent("allowDataFeedFederation", true);
        d.putIfAbsent("allowFederatedDelete", false);
        d.putIfAbsent("caDownload", false);
        d.putIfAbsent("trustedCAs", new ArrayList<>());
        d.putIfAbsent("federates", new ArrayList<>());
        d.putIfAbsent("federateCAs", new ArrayList<>());
        d.putIfAbsent("outgoing", new ArrayList<>());
        this.data = d;
    }

    /** A private copy of the settings that the caller may read freely. */
    public synchronized Map<String, Object> snapshot() {
        return Json.parseObject(Json.write(data));
    }

    /** Changes a copy of the settings and saves it, leaving the old settings in place when the change throws. */
    public synchronized Map<String, Object> update(Consumer<Map<String, Object>> change) throws IOException {
        Map<String, Object> next = snapshot();
        change.accept(next);
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, Json.write(next));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        data = next;
        return snapshot();
    }

    /** Lower-case hex with separators removed, so fingerprints compare the same however they were written. */
    public static String norm(String fp) {
        return fp == null ? "" : fp.replace(":", "").replace(" ", "").replace("-", "").toLowerCase(Locale.ROOT);
    }

    /** Upper-case hex pairs joined by colons, as the official API shows fingerprints. */
    public static String colon(String fp) {
        String n = norm(fp).toUpperCase(Locale.ROOT);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n.length(); i += 2) {
            if (i > 0) {
                b.append(':');
            }
            b.append(n, i, Math.min(i + 2, n.length()));
        }
        return b.toString();
    }

    /** Finds a federate by certificate fingerprint, id or name in a settings map. */
    public static Map<String, Object> federate(Map<String, Object> cfg, String id, String name) {
        String n = norm(id);
        for (Map<String, Object> f : Json.objects(cfg, "federates")) {
            String fid = Json.str(f, "id", "");
            if (!n.isEmpty() && norm(fid).equals(n) || !name.isEmpty() && fid.equals(name)) {
                return f;
            }
        }
        for (Map<String, Object> f : Json.objects(cfg, "federates")) {
            if (!name.isEmpty() && Json.str(f, "name", "").equalsIgnoreCase(name)) {
                return f;
            }
        }
        return null;
    }

    public static Map<String, Object> federateCa(Map<String, Object> cfg, String fp) {
        String n = norm(fp);
        if (n.isEmpty()) {
            return null;
        }
        for (Map<String, Object> ca : Json.objects(cfg, "federateCAs")) {
            if (norm(Json.str(ca, "fingerprint", "")).equals(n)) {
                return ca;
            }
        }
        return null;
    }

    /** The live, changeable list stored under a key, created when missing. */
    @SuppressWarnings("unchecked")
    public static List<Object> list(Map<String, Object> cfg, String key) {
        Object v = cfg.get(key);
        if (v instanceof List<?> l) {
            return (List<Object>) l;
        }
        List<Object> l = new ArrayList<>();
        cfg.put(key, l);
        return l;
    }

    /** Removes the entries of a list that fit. */
    public static void remove(Map<String, Object> cfg, String key, Predicate<Map<String, Object>> fits) {
        list(cfg, key).removeAll(Json.objects(cfg, key).stream().filter(fits).toList());
    }

    public static Map<String, Object> outgoing(Map<String, Object> cfg, String name) {
        for (Map<String, Object> o : Json.objects(cfg, "outgoing")) {
            if (Json.str(o, "name", "").equals(name)) {
                return o;
            }
        }
        return null;
    }
}
