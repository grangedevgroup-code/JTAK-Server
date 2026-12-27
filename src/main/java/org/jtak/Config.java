package org.jtak;

import org.jtak.util.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Server settings stored as JSON in the data folder. */
public final class Config {
    // The standard TAK TLS port, left out of addresses when the server uses it.
    public static final int DEFAULT_TLS_PORT = 8089;
    public static final int DEFAULT_TCP_PORT = 8087;
    // Certificates use at least 2048-bit RSA keys, and messages may never be capped below 4 KiB.
    private static final int MIN_KEY_BITS = 2048;
    private static final int MIN_MESSAGE_BYTES = 4096;
    public String name = "JTAK Server";
    public int repeaterSeconds = 10;
    public String basemap = "google-satellite";
    public String tileUrl = "";
    /** Connection packages and the enrollment profile bring Google and Esri maps. */
    public boolean mapSources = true;
    public String address = "";
    public String nodeId = UUID.randomUUID().toString().replace("-", "");
    public String bind = "0.0.0.0";

    // The Meshtastic bridge's MQTT broker port when its settings name none.
    public static final int DEFAULT_MQTT_PORT = 1883;
    public int tcpPort = DEFAULT_TCP_PORT;
    public int udpPort = 8087;
    public int tlsPort = DEFAULT_TLS_PORT;
    public int httpPort = 8080;
    public int httpsPort = 8443;
    public int enrollPort = 8446;

    public boolean multicastEnabled = false;
    public String multicastGroup = "239.2.3.1";
    public int multicastPort = 6969;

    public String certOrg = "JTAK";
    public String certUnit = "JTAK";
    public static final String DEFAULT_CERT_PASSWORD = "atakatak";
    public String certPassword = DEFAULT_CERT_PASSWORD;
    // Refuses to run with settings that carry data or passwords without TLS or that let unauthenticated callers in.
    public boolean hardened = false;
    // Requires a client certificate on the HTTPS port, so password-only callers cannot reach the dashboard or API.
    public boolean requireClientCert = false;
    public int keyBits = 2048;
    /** A hundred years, the longest time any setting in days may ask for. */
    public static final int MAX_SETTING_DAYS = 36_500;
    private static final int DEFAULT_HISTORY_DAYS = 7;

    public int clientDays = 365;
    public int serverDays = 825;
    public boolean legacyPkcs12 = true;

    /** Plain TCP and UDP clients join this group when they are not authenticated. */
    public String anonymousGroup = "__ANON__";
    public boolean allowAnonymous = true;
    public List<String> defaultGroups = new ArrayList<>(List.of("__ANON__"));

    public int maxClients = 5000;
    public int maxMessageBytes = 8 * 1024 * 1024;
    public int maxUploadMB = 400;
    public int queueLength = 2048;
    public int idleTimeoutSec = 0;
    // Open connections allowed from one address, or zero for no cap.
    public int maxConnectionsPerAddress = 0;
    // Open connections allowed in total, where zero follows the file descriptor limit and a negative number means none.
    public int maxConnections = 0;
    // Seconds a new connection may take to finish its handshake, and an HTTP client to send each request head.
    public int handshakeTimeoutSec = org.jtak.net.ConnectionGuard.DEFAULT_HANDSHAKE_SECONDS;

    public boolean protobuf = true;
    public boolean sendLatestSa = true;
    public boolean saveHistory = true;
    public int historyDays = DEFAULT_HISTORY_DAYS;
    public int fileDays = 0;
    public int missionDays = 0;
    public List<String> extraHostNames = new ArrayList<>();
    public int packageDays = 0;
    public int geochatDays = 0;
    public List<String> exemptKeywords = new ArrayList<>();
    public String retentionSchedule = "";
    public String archiveSchedule = "";
    public double archiveAfterDays = 0;
    public double archiveRemoveDays = 0;
    public boolean archiveByContent = false;
    public boolean archiveBySubscription = false;
    public boolean storeForwardChat = false;
    public String missionCreateGroupsRegex = "";
    // Kept for settings that come from another TAK server, because only owners can delete a mission here.
    public boolean missionDeleteRequiresOwner = false;
    public boolean missionAllowGroupChange = false;
    public boolean missionStrictUidMembership = false;

    /** Rules for who may create, delete and write to missions. */
    public record MissionPolicy(String createGroupsRegex, boolean deleteRequiresOwner, boolean allowGroupChange,
                                boolean strictUidMembership) {
    }

    public MissionPolicy missionPolicy() {
        return new MissionPolicy(missionCreateGroupsRegex, missionDeleteRequiresOwner, missionAllowGroupChange,
                missionStrictUidMembership);
    }

    public boolean metricsEnabled = true;
    /** A bearer token Prometheus can use instead of an administrator sign-in. */
    public String metricsToken = "";

    public boolean emailEnabled = false;
    public String emailHost = "";
    public int emailPort = 0;
    public String emailUsername = "";
    public String emailPassword = "";
    public String emailFrom = "";
    /** One of starttls, tls or none. */
    public String emailSecurity = "starttls";
    public String emailPublicUrl = "";
    public boolean allowRegistration = false;
    public boolean approveRegistrations = false;
    public List<String> allowedDomains = new ArrayList<>();
    public List<String> blockedDomains = new ArrayList<>();
    public List<String> registrationGroups = new ArrayList<>();
    /** Sign-up rules, each with an optional domain, token, group list and private group flag. */
    public List<Map<String, Object>> registrationWhitelist = new ArrayList<>();

    /** True when outgoing email is set up. */
    public boolean emailReady() {
        return emailEnabled && !emailHost.isBlank() && !emailFrom.isBlank();
    }

    public List<String> ldapUrls = new ArrayList<>();
    public String ldapBindDn = "";
    public String ldapBindPassword = "";
    public String ldapUserBase = "";
    public String ldapUserFilter = "(sAMAccountName={username})";
    public String ldapGroupPrefix = "";
    public Map<String, Object> oauth = new java.util.LinkedHashMap<>();
    public Map<String, Object> acme = new java.util.LinkedHashMap<>();
    public Map<String, Object> updates = new java.util.LinkedHashMap<>();
    public Map<String, Object> telegram = new java.util.LinkedHashMap<>();
    public Map<String, Object> video = new java.util.LinkedHashMap<>();
    public Map<String, Object> cluster = new java.util.LinkedHashMap<>();
    public Map<String, Object> cloudwatch = new java.util.LinkedHashMap<>();
    public Map<String, Object> meshtastic = new java.util.LinkedHashMap<>();
    public Map<String, Object> calls = new java.util.LinkedHashMap<>();
    public Map<String, Object> voice = new java.util.LinkedHashMap<>();

    public static Config load(Path file) throws IOException {
        Config c = new Config();
        if (Files.exists(file)) {
            c.apply(Json.parseObject(Files.readString(file)));
        }
        String address = System.getenv("JTAK_ADDRESS");
        if (address != null && !address.isBlank()) {
            c.address = address.strip();
        }
        return c;
    }

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        org.jtak.util.PrivateFiles.write(file, Json.pretty(toJson()));
    }

    /** Applies settings from a parsed JSON object, keeping defaults for anything missing. */
    public void apply(Map<String, Object> m) {
        name = Json.str(m, "name", name);
        address = Json.str(m, "address", address);
        nodeId = Json.str(m, "nodeId", nodeId);
        bind = Json.str(m, "bind", bind);
        hardened = Json.bool(m, "hardened", hardened);
        applyPorts(m);
        applyCertificates(Json.obj(m, "certificates"));
        applySignIn(Json.obj(m, "auth"));
        voice = section(m, "voice", voice);
        calls = section(m, "calls", calls);
        meshtastic = section(m, "meshtastic", meshtastic);
        cloudwatch = section(m, "cloudwatch", cloudwatch);
        cluster = section(m, "cluster", cluster);
        video = section(m, "video", video);
        telegram = section(m, "telegram", telegram);
        updates = section(m, "updates", updates);
        acme = section(m, "acme", acme);
        oauth = section(m, "oauth", oauth);
        applyLimits(Json.obj(m, "limits"));
        protobuf = Json.bool(m, "protobuf", protobuf);
        sendLatestSa = Json.bool(m, "sendLatestSa", sendLatestSa);
        tileUrl = Json.str(m, "tileUrl", tileUrl);
        basemap = Json.str(m, "basemap", basemap);
        mapSources = Json.bool(m, "mapSources", mapSources);
        repeaterSeconds = (int) Json.num(m, "repeaterSeconds", repeaterSeconds);
        if (m.get("extraHostNames") instanceof List<?>) {
            extraHostNames = new ArrayList<>(Json.strings(m, "extraHostNames"));
        }
        applyRetention(Json.obj(m, "retention"));
        storeForwardChat = Json.bool(m, "storeForwardChat", storeForwardChat);
        Map<String, Object> mp = Json.obj(m, "missionPolicy");
        missionCreateGroupsRegex = Json.str(mp, "createGroupsRegex", missionCreateGroupsRegex);
        missionDeleteRequiresOwner = Json.bool(mp, "deleteRequiresOwner", missionDeleteRequiresOwner);
        missionAllowGroupChange = Json.bool(mp, "allowGroupChange", missionAllowGroupChange);
        missionStrictUidMembership = Json.bool(mp, "strictUidMembership", missionStrictUidMembership);
        Map<String, Object> mt = Json.obj(m, "metrics");
        metricsEnabled = Json.bool(mt, "enabled", metricsEnabled);
        metricsToken = Json.str(mt, "token", metricsToken);
        applyEmail(Json.obj(m, "email"));
    }

    /** A copy of a section kept as it was written, or the current one when the settings leave it out. */
    private static Map<String, Object> section(Map<String, Object> m, String name, Map<String, Object> current) {
        return m.get(name) instanceof Map<?, ?> ? new java.util.LinkedHashMap<>(Json.obj(m, name)) : current;
    }

    private void applyPorts(Map<String, Object> m) {
        Map<String, Object> ports = Json.obj(m, "ports");
        tcpPort = port(ports, "tcp", tcpPort);
        udpPort = port(ports, "udp", udpPort);
        tlsPort = port(ports, "tls", tlsPort);
        httpPort = port(ports, "http", httpPort);
        httpsPort = port(ports, "https", httpsPort);
        enrollPort = port(ports, "enroll", enrollPort);
        Map<String, Object> mc = Json.obj(m, "multicast");
        multicastEnabled = Json.bool(mc, "enabled", multicastEnabled);
        multicastGroup = Json.str(mc, "group", multicastGroup);
        multicastPort = port(mc, "port", multicastPort);
    }

    private void applyCertificates(Map<String, Object> certs) {
        certOrg = Json.str(certs, "organization", certOrg);
        certUnit = Json.str(certs, "unit", certUnit);
        certPassword = Json.str(certs, "password", certPassword);
        keyBits = (int) Math.max(MIN_KEY_BITS, Json.num(certs, "keyBits", keyBits));
        clientDays = Math.clamp(Json.num(certs, "clientDays", clientDays), 1, MAX_SETTING_DAYS);
        serverDays = Math.clamp(Json.num(certs, "serverDays", serverDays), 1, MAX_SETTING_DAYS);
        legacyPkcs12 = Json.bool(certs, "legacyPkcs12", legacyPkcs12);
    }

    private void applySignIn(Map<String, Object> auth) {
        anonymousGroup = Json.str(auth, "anonymousGroup", anonymousGroup);
        allowAnonymous = Json.bool(auth, "allowAnonymous", allowAnonymous);
        requireClientCert = Json.bool(auth, "requireClientCert", requireClientCert);
        if (auth.containsKey("defaultGroups")) {
            defaultGroups = new ArrayList<>(Json.strings(auth, "defaultGroups"));
        }
        Map<String, Object> ldap = Json.obj(auth, "ldap");
        if (ldap.containsKey("urls")) {
            ldapUrls = new ArrayList<>(Json.strings(ldap, "urls"));
        }
        ldapBindDn = Json.str(ldap, "bindDn", ldapBindDn);
        ldapBindPassword = Json.str(ldap, "bindPassword", ldapBindPassword);
        ldapUserBase = Json.str(ldap, "userBase", ldapUserBase);
        ldapUserFilter = Json.str(ldap, "userFilter", ldapUserFilter);
        ldapGroupPrefix = Json.str(ldap, "groupPrefix", ldapGroupPrefix);
    }

    private void applyLimits(Map<String, Object> lim) {
        maxClients = (int) Json.num(lim, "maxClients", maxClients);
        maxMessageBytes = (int) Math.max(MIN_MESSAGE_BYTES, Json.num(lim, "maxMessageBytes", maxMessageBytes));
        maxUploadMB = (int) Math.max(1, Json.num(lim, "maxUploadMB", maxUploadMB));
        queueLength = (int) Math.max(16, Json.num(lim, "queueLength", queueLength));
        idleTimeoutSec = (int) Math.max(0, Json.num(lim, "idleTimeoutSec", idleTimeoutSec));
        maxConnectionsPerAddress = (int) Math.max(0, Json.num(lim, "maxConnectionsPerAddress", maxConnectionsPerAddress));
        maxConnections = (int) Math.max(-1, Json.num(lim, "maxConnections", maxConnections));
        handshakeTimeoutSec = (int) Math.max(1, Json.num(lim, "handshakeTimeoutSec", handshakeTimeoutSec));
    }

    /** Keeps a number of days between zero and a hundred years. */
    public static double keepDays(double days) {
        return Math.clamp(days, 0, MAX_SETTING_DAYS);
    }

    /** The time of the oldest events the history may hold. */
    public Instant historyStart(Instant now) {
        return historyDays > 0 ? now.minus(Duration.ofDays(historyDays)) : Instant.EPOCH;
    }

    // Files from before the switch existed turned the history off with 0 days.
    private void applyRetention(Map<String, Object> ret) {
        historyDays = (int) keepDays(Json.num(ret, "historyDays", historyDays));
        boolean isOldSwitch = !ret.containsKey("saveHistory") && ret.containsKey("historyDays") && historyDays == 0;
        saveHistory = !isOldSwitch && Json.bool(ret, "saveHistory", saveHistory);
        historyDays = isOldSwitch ? DEFAULT_HISTORY_DAYS : historyDays;
        fileDays = (int) keepDays(Json.num(ret, "fileDays", fileDays));
        missionDays = (int) keepDays(Json.num(ret, "missionDays", missionDays));
        packageDays = (int) keepDays(Json.num(ret, "packageDays", packageDays));
        geochatDays = (int) keepDays(Json.num(ret, "geochatDays", geochatDays));
        if (ret.get("exemptKeywords") instanceof List<?>) {
            exemptKeywords = new ArrayList<>(Json.strings(ret, "exemptKeywords"));
        }
        retentionSchedule = Json.str(ret, "schedule", retentionSchedule);
        Map<String, Object> arc = Json.obj(ret, "missionArchive");
        archiveSchedule = Json.str(arc, "schedule", archiveSchedule);
        archiveAfterDays = keepDays(Json.dbl(arc, "afterNoActivityDays", archiveAfterDays));
        archiveRemoveDays = keepDays(Json.dbl(arc, "removeAfterDays", archiveRemoveDays));
        archiveByContent = Json.bool(arc, "byNoContentActivity", archiveByContent);
        archiveBySubscription = Json.bool(arc, "byNoSubscriptionActivity", archiveBySubscription);
    }

    private void applyEmail(Map<String, Object> em) {
        emailEnabled = Json.bool(em, "enabled", emailEnabled);
        emailHost = Json.str(em, "host", emailHost).strip();
        emailPort = port(em, "port", emailPort);
        emailUsername = Json.str(em, "username", emailUsername);
        emailPassword = Json.str(em, "password", emailPassword);
        emailFrom = Json.str(em, "from", emailFrom).strip();
        String sec = Json.str(em, "security", emailSecurity);
        emailSecurity = List.of("starttls", "tls", "none").contains(sec) ? sec : emailSecurity;
        emailPublicUrl = Json.str(em, "publicUrl", emailPublicUrl).strip();
        allowRegistration = Json.bool(em, "allowRegistration", allowRegistration);
        approveRegistrations = Json.bool(em, "approveRegistrations", approveRegistrations);
        if (em.get("allowedDomains") instanceof List<?>) {
            allowedDomains = new ArrayList<>(Json.strings(em, "allowedDomains"));
        }
        if (em.get("blockedDomains") instanceof List<?>) {
            blockedDomains = new ArrayList<>(Json.strings(em, "blockedDomains"));
        }
        if (em.get("registrationGroups") instanceof List<?>) {
            registrationGroups = new ArrayList<>(Json.strings(em, "registrationGroups"));
        }
        applyWhitelist(em);
    }

    private void applyWhitelist(Map<String, Object> em) {
        if (em.get("whitelist") instanceof List<?> wl) {
            registrationWhitelist = new ArrayList<>();
            for (Object o : wl) {
                if (o instanceof Map<?, ?> w) {
                    Map<String, Object> rule = new java.util.LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : w.entrySet()) {
                        rule.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    registrationWhitelist.add(rule);
                }
            }
        }
    }

    // The settings that contradict the hardened profile, each saying what to change, or none when the profile is off.
    public List<String> hardeningProblems() {
        List<String> out = new ArrayList<>();
        if (!hardened) {
            return out;
        }
        if (allowAnonymous) {
            out.add("auth.allowAnonymous must be false");
        }
        if (!requireClientCert) {
            out.add("auth.requireClientCert must be true");
        }
        if (tcpPort > 0) {
            out.add("ports.tcp must be 0, since CoT over plain TCP is not encrypted");
        }
        if (udpPort > 0) {
            out.add("ports.udp must be 0, since CoT over UDP is not encrypted");
        }
        if (httpPort > 0) {
            out.add("ports.http must be 0, since plain HTTP sends passwords and data unencrypted");
        }
        if (multicastEnabled) {
            out.add("multicast.enabled must be false, since multicast CoT is not encrypted");
        }
        if (certPassword.equals(DEFAULT_CERT_PASSWORD)) {
            out.add("certificates.password must be changed from the default");
        }
        if (Json.bool(video, "enabled", true)) {
            out.add("video.enabled must be false, since RTSP and RTMP send video and passwords unencrypted");
        }
        if (Json.bool(meshtastic, "enabled", false) && Json.num(meshtastic, "brokerPort", DEFAULT_MQTT_PORT) > 0) {
            out.add("meshtastic.brokerPort must be 0, since its MQTT broker takes passwords unencrypted");
        }
        out.addAll(plainConnections());
        return out;
    }

    // The settings that make the server send passwords or data to another computer unencrypted.
    private List<String> plainConnections() {
        List<String> out = new ArrayList<>();
        if (ldapUrls.stream().anyMatch(Config::isPlain)) {
            out.add("auth.ldap.urls must start with ldaps://, since ldap:// sends passwords unencrypted");
        }
        if (emailEnabled && emailSecurity.equals("none")) {
            out.add("email.security must be starttls or tls, since mail and its password are sent unencrypted without them");
        }
        Map<String, Map<String, Object>> sections = Map.of("oauth", oauth, "telegram", telegram, "cloudwatch", cloudwatch, "meshtastic", meshtastic);
        for (Address a : ADDRESSES) {
            Map<String, Object> settings = sections.get(a.section);
            if (Json.bool(settings, "enabled", false) && isPlain(Json.str(settings, a.key, ""))) {
                out.add(a.section + "." + a.key + " must start with " + a.secure + ", since the connection is not encrypted otherwise");
            }
        }
        return out;
    }

    // A setting that holds the address of another service, and how an encrypted address starts.
    private record Address(String section, String key, String secure) {
    }

    private static final List<Address> ADDRESSES = List.of(
            new Address("oauth", "issuer", "https://"), new Address("oauth", "discoveryUrl", "https://"), new Address("oauth", "jwksUrl", "https://"),
            new Address("oauth", "authEndpoint", "https://"), new Address("oauth", "tokenEndpoint", "https://"),
            new Address("telegram", "apiUrl", "https://"), new Address("cloudwatch", "endpoint", "https://"), new Address("meshtastic", "upstream", "mqtts://"));

    private static boolean isPlain(String url) {
        return url.strip().toLowerCase(java.util.Locale.ROOT).matches("(ldap|http|mqtt|tcp)://.*");
    }

    /** Refuses to open an unencrypted connection to another computer while the hardened profile is on. */
    public void checkPlain(String connection) throws IOException {
        if (hardened) {
            throw new IOException("the hardened profile allows only TLS connections, so " + connection + " stays closed");
        }
    }

    // Throws when the hardened profile is on and these settings contradict it.
    public void checkHardening() {
        List<String> problems = hardeningProblems();
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("the hardened profile is on and these settings contradict it: "
                    + String.join("; ", problems));
        }
    }

    private static int port(Map<String, Object> m, String k, int def) {
        long v = Json.num(m, k, def);
        return v < 0 || v > org.jtak.net.Ports.MAX_PORT ? def : (int) v;
    }

    public Map<String, Object> toJson() {
        return Json.map(
                "name", name, "address", address, "extraHostNames", extraHostNames, "nodeId", nodeId, "bind", bind,
                "hardened", hardened,
                "ports", Json.map("tcp", tcpPort, "udp", udpPort, "tls", tlsPort, "http", httpPort,
                        "https", httpsPort, "enroll", enrollPort),
                "multicast", Json.map("enabled", multicastEnabled, "group", multicastGroup, "port", multicastPort),
                "certificates", Json.map("organization", certOrg, "unit", certUnit, "password", certPassword,
                        "keyBits", keyBits, "clientDays", clientDays, "serverDays", serverDays,
                        "legacyPkcs12", legacyPkcs12),
                "auth", Json.map("anonymousGroup", anonymousGroup, "allowAnonymous", allowAnonymous,
                        "requireClientCert", requireClientCert,
                        "defaultGroups", defaultGroups,
                        "ldap", Json.map("urls", ldapUrls, "bindDn", ldapBindDn, "bindPassword", ldapBindPassword,
                                "userBase", ldapUserBase, "userFilter", ldapUserFilter,
                                "groupPrefix", ldapGroupPrefix)),
                "limits", Json.map("maxClients", maxClients, "maxMessageBytes", maxMessageBytes,
                        "maxUploadMB", maxUploadMB, "queueLength", queueLength, "idleTimeoutSec", idleTimeoutSec,
                        "maxConnectionsPerAddress", maxConnectionsPerAddress, "maxConnections", maxConnections,
                        "handshakeTimeoutSec", handshakeTimeoutSec),
                "protobuf", protobuf, "sendLatestSa", sendLatestSa, "basemap", basemap, "tileUrl", tileUrl, "mapSources", mapSources, "storeForwardChat", storeForwardChat, "repeaterSeconds", repeaterSeconds,
                "retention", Json.map("saveHistory", saveHistory, "historyDays", historyDays, "fileDays", fileDays, "missionDays", missionDays,
                        "packageDays", packageDays, "geochatDays", geochatDays, "exemptKeywords", exemptKeywords,
                        "schedule", retentionSchedule, "missionArchive", Json.map("schedule", archiveSchedule,
                                "afterNoActivityDays", archiveAfterDays, "removeAfterDays", archiveRemoveDays,
                                "byNoContentActivity", archiveByContent,
                                "byNoSubscriptionActivity", archiveBySubscription)),
                "missionPolicy", Json.map("createGroupsRegex", missionCreateGroupsRegex,
                        "deleteRequiresOwner", missionDeleteRequiresOwner, "allowGroupChange", missionAllowGroupChange,
                        "strictUidMembership", missionStrictUidMembership),
                "metrics", Json.map("enabled", metricsEnabled, "token", metricsToken),
                "oauth", new java.util.LinkedHashMap<>(oauth),
                "acme", new java.util.LinkedHashMap<>(acme),
                "updates", new java.util.LinkedHashMap<>(updates),
                "telegram", new java.util.LinkedHashMap<>(telegram),
                "video", new java.util.LinkedHashMap<>(video),
                "cluster", new java.util.LinkedHashMap<>(cluster),
                "cloudwatch", new java.util.LinkedHashMap<>(cloudwatch),
                "meshtastic", new java.util.LinkedHashMap<>(meshtastic),
                "calls", new java.util.LinkedHashMap<>(calls),
                "voice", new java.util.LinkedHashMap<>(voice),
                "email", Json.map("enabled", emailEnabled, "host", emailHost, "port", emailPort,
                        "username", emailUsername, "password", emailPassword, "from", emailFrom,
                        "security", emailSecurity, "publicUrl", emailPublicUrl,
                        "allowRegistration", allowRegistration, "approveRegistrations", approveRegistrations,
                        "allowedDomains", allowedDomains, "blockedDomains", blockedDomains,
                        "registrationGroups", registrationGroups, "whitelist", registrationWhitelist));
    }

    /** Settings safe to show to signed-in users, without passwords. */
    public Map<String, Object> publicJson() {
        return SettingsSecrets.hide(toJson());
    }
}
