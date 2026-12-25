package org.jtak;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jtak.util.Json;

/** Hides the passwords, keys and tokens in the settings an administrator sees, and puts them back when the settings are saved. */
public final class SettingsSecrets {
    /** What stands in for a secret that is saved. */
    static final String MASK = "********";
    private static final int LONGEST_PUBLIC_KEY_CHARS = "AQ==".length();
    // The secrets that are left out, with the settings that say which server receives them.
    private static final List<Secret> LEFT_OUT = List.of(
            new Secret("email", "password", List.of("host")),
            new Secret("oauth", "clientSecret", List.of("issuer", "discoveryUrl", "tokenEndpoint")),
            new Secret("telegram", "token", List.of("apiUrl")),
            new Secret("cloudwatch", "secretAccessKey", List.of("endpoint")),
            new Secret("cluster", "secret", List.of()),
            new Secret("metrics", "token", List.of()),
            new Secret("certificates", "password", List.of()));

    private record Secret(String section, String name, List<String> addresses) {
    }

    private SettingsSecrets() {
    }

    /** A copy of the settings without any secret in it. */
    static Map<String, Object> hide(Map<String, Object> settings) {
        Map<String, Object> shown = Json.parseObject(Json.write(settings));
        for (Secret s : LEFT_OUT) {
            Json.obj(shown, s.section).remove(s.name);
        }
        Json.obj(Json.obj(shown, "auth"), "ldap").remove("bindPassword");
        for (Map<String, Object> channel : channels(shown)) {
            if (Json.str(channel, "key", "").length() > LONGEST_PUBLIC_KEY_CHARS) {
                channel.put("key", MASK);
            }
        }
        for (Map<String, Object> rule : rules(shown)) {
            if (!Json.str(rule, "token", "").isEmpty()) {
                rule.put("token", MASK);
            }
        }
        Map<String, Object> mesh = Json.obj(shown, "meshtastic");
        if (mesh.containsKey("upstream")) {
            mesh.put("upstream", maskPassword(Json.str(mesh, "upstream", "")));
        }
        return shown;
    }

    /** Puts saved secrets back into settings that were sent without them, or refuses to send one to a new server. */
    public static void restore(Map<String, Object> sent, Map<String, Object> saved) {
        for (Secret s : LEFT_OUT) {
            if (sent.get(s.section) instanceof Map<?, ?>) {
                keep(s, Json.obj(sent, s.section), Json.obj(saved, s.section));
            }
        }
        unmask(channels(sent), "key", channels(saved), List.of("name"));
        unmask(rules(sent), "token", rules(saved), List.of("domain", "group", "groups"));
        Map<String, Object> mesh = Json.obj(sent, "meshtastic");
        String upstream = Json.str(mesh, "upstream", "");
        if (upstream.contains(MASK)) {
            String before = Json.str(Json.obj(saved, "meshtastic"), "upstream", "");
            if (!upstream.equals(maskPassword(before))) {
                throw new IllegalArgumentException("the Meshtastic upstream address changed, so enter its password again");
            }
            mesh.put("upstream", before);
        }
    }

    private static void keep(Secret s, Map<String, Object> sent, Map<String, Object> saved) {
        Object value = saved.get(s.name);
        if (value == null || value.equals("") || sent.containsKey(s.name)) {
            return;
        }
        for (String address : s.addresses) {
            String next = Json.str(sent, address, "");
            if (!next.isEmpty() && !next.equals(Json.str(saved, address, ""))) {
                throw new IllegalArgumentException("the " + s.section + " address changed, so enter its " + spaced(s.name) + " again");
            }
        }
        sent.put(s.name, value);
    }

    // Turns a setting such as clientSecret into words.
    private static String spaced(String name) {
        return name.replaceAll("([A-Z])", " $1").toLowerCase(Locale.ROOT);
    }

    // Gives each entry its saved secret, first looking at the same place in the saved list since two entries may look alike.
    private static void unmask(List<Map<String, Object>> sent, String secret, List<Map<String, Object>> saved, List<String> fields) {
        for (int i = 0; i < sent.size(); i++) {
            Map<String, Object> entry = sent.get(i);
            if (!MASK.equals(entry.get(secret))) {
                continue;
            }
            List<Map<String, Object>> candidates = new ArrayList<>(i < saved.size() ? List.of(saved.get(i)) : List.of());
            candidates.addAll(saved);
            Map<String, Object> old = candidates.stream().filter(c -> isSame(c, entry, fields)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("enter the " + secret + " of the changed entry again"));
            entry.put(secret, old.get(secret));
        }
    }

    private static boolean isSame(Map<String, Object> a, Map<String, Object> b, List<String> fields) {
        return fields.stream().allMatch(field -> Json.write(a.get(field)).equals(Json.write(b.get(field))));
    }

    private static List<Map<String, Object>> channels(Map<String, Object> settings) {
        return Json.objects(Json.obj(settings, "meshtastic"), "channels");
    }

    private static List<Map<String, Object>> rules(Map<String, Object> settings) {
        return Json.objects(Json.obj(settings, "email"), "whitelist");
    }

    // Hides the password in an address such as mqtt://user:password@host.
    private static String maskPassword(String address) {
        int user = address.indexOf("//") + 2;
        int colon = address.indexOf(':', user);
        int host = address.lastIndexOf('@');
        return user < 2 || colon < 0 || colon > host ? address : address.substring(0, colon + 1) + MASK + address.substring(host);
    }
}
