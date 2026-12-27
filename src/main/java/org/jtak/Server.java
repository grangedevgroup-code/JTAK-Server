package org.jtak;

import org.jtak.api.Api;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.core.Broker;
import org.jtak.http.HttpServer;
import org.jtak.net.StreamServer;
import org.jtak.net.Tls;
import org.jtak.net.UdpServer;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.store.Files;
import org.jtak.store.History;
import org.jtak.util.Closing;
import org.jtak.util.Hosts;
import org.jtak.util.Interruptible;
import org.jtak.util.PrivateFiles;
import org.jtak.util.Proc;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;

/** Wires storage, certificates, the broker and every listener together. */
public final class Server implements AutoCloseable {
    private static final Duration CERTIFICATE_CHECK_EVERY = Duration.ofHours(12);
    private static final long FULL_DISK_BYTES = 1 << 20;
    // Updates are checked once an hour at an odd minute, so servers do not all ask at once.
    private static final int UPDATE_CHECK_MINUTE = 17;
    private static final int CERT_RENEW_BEFORE_DAYS = 30;
    private static final java.time.Duration ADMIN_REQUEST_POLL = java.time.Duration.ofMillis(250);
    private static final double SECONDS_PER_DAY = java.time.Duration.ofDays(1).toSeconds();

    private static final Logger LOG = Logger.getLogger(Server.class.getName());

    public final Path dataDir;
    // The time that decides which scheduled jobs are due.
    volatile java.time.Clock clock = java.time.Clock.systemDefaultZone();
    private final org.jtak.store.DataFolderLock folderLock;
    public final String version;
    private volatile Config config;
    private final Object configLock = new Object();
    public final CertAuthority ca;
    public final Directory directory;
    public final org.jtak.auth.Accounts accounts;
    public final org.jtak.core.Jobs backgroundJobs = new org.jtak.core.Jobs();
    public final Broker broker;
    public final org.jtak.core.Audit audit;
    public final org.jtak.net.ConnectionGuard guard = new org.jtak.net.ConnectionGuard(
            () -> config().maxConnectionsPerAddress, () -> config().maxConnections, () -> config().handshakeTimeoutSec);
    public final org.jtak.core.Qos qos;
    public final Files files;
    public final History history;
    public final org.jtak.auth.Tokens tokens;
    public final org.jtak.auth.OAuth oauth;
    public final org.jtak.auth.Oidc oidc;
    public final org.jtak.fed.Federation federation;
    public final org.jtak.core.Subscriptions subscriptions;
    public final org.jtak.core.ServerPlugins plugins;
    public final org.jtak.core.Metrics metrics;
    public final org.jtak.core.SystemMonitor system;
    public final org.jtak.agent.AgentFiles agentFiles;
    private org.jtak.agent.Agent localAgent;
    public final org.jtak.core.Missions missions;
    public final org.jtak.core.Inputs inputs;
    private final org.jtak.core.WebContacts webContacts;
    public final org.jtak.core.ChatStore chatStore;
    public final org.jtak.core.Repeated repeated;
    public final org.jtak.core.Links links;
    public final org.jtak.core.Updates updates;
    public final org.jtak.core.Telegram telegram;
    public final org.jtak.store.Collection videoConnections;
    public final org.jtak.core.LiveVideo liveVideo;
    public org.jtak.core.Cluster cluster;
    public final org.jtak.core.CloudWatch cloudWatch;
    public final org.jtak.core.MeshBridge mesh;
    public final org.jtak.core.Calls calls;
    public final org.jtak.core.Voice voice;
    private static final int PARTNER_CHECK_SECONDS = 5;
    private final java.util.concurrent.ScheduledExecutorService jobs =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("server-jobs").daemon().factory());
    private X509Certificate serverCert;
    private PrivateKey serverKey;
    private SSLContext sslContext;
    private Tls.Keys serverKeys;
    private Tls.Keys enrollKeys;
    private SSLContext enrollContext;
    public org.jtak.core.LetsEncrypt letsEncrypt;
    private final List<AutoCloseable> listeners = new ArrayList<>();
    private final List<org.jtak.store.Collection> stores = new ArrayList<>();
    private final Instant started = Instant.now();
    private volatile Api api;

    public Server(Path dataDir, String version) throws IOException, GeneralSecurityException {
        this(dataDir, version, java.time.Duration.ZERO);
    }

    // Opens the data folder, waiting up to lockWait for another process to let go of it.
    public Server(Path dataDir, String version, java.time.Duration lockWait)
            throws IOException, GeneralSecurityException {
        this.folderLock = Interruptible.call(() -> org.jtak.store.DataFolderLock.acquire(dataDir, lockWait));
        try {
            org.jtak.store.Restore.refuseUnfinished(dataDir);
            this.dataDir = dataDir;
            this.version = version;
            java.nio.file.Files.createDirectories(dataDir);
            Path cfgFile = dataDir.resolve("config.json");
            this.config = Config.load(cfgFile);
            // A settings file written by hand may lack the server's id, which has to stay the same from one start to the next.
            if (!java.nio.file.Files.exists(cfgFile) || !java.nio.file.Files.readString(cfgFile).contains(config.nodeId)) {
                config.save(cfgFile);
            }
            CertAuthority.useCompatiblePkcs12(config.legacyPkcs12);
            org.jtak.http.Response.ApiInfo.nodeId(config.nodeId);
            this.ca = CertAuthority.loadOrCreate(dataDir.resolve("certs"), config.certOrg, config.certUnit,
                    config.keyBits);
            this.audit = new org.jtak.core.Audit(dataDir.resolve("audit"));
            this.directory = new Directory(dataDir.resolve("db"), this::config);
            directory.audit = audit;
            guard.onRefused = why -> audit.record("connection.refused", org.jtak.util.Json.map("reason", why));
            this.oidc = new org.jtak.auth.Oidc(this::config, directory);
            this.broker = new Broker(this::config);
            directory.onUserChanged(this::refreshUser);
            directory.onCertificateRevoked(serial -> broker.clients().stream().filter(c -> c.certSerial.equalsIgnoreCase(serial))
                    .forEach(org.jtak.core.Client::close));
            directory.onOutsideUserSwitched(name -> clientsOf(name).forEach(c -> c.identity(directory.switched(c.identity()))));
            this.accounts = new org.jtak.auth.Accounts(store("accounts.jsonl"), store("auth-links.jsonl"));
            this.qos = new org.jtak.core.Qos(dataDir.resolve("qos.json"));
            this.broker.qos(qos);
            broker.setRepeaterSeconds(config.repeaterSeconds);
            this.files = new Files(dataDir.resolve("files"));
            this.history = new History(dataDir.resolve("db"), this::config);
            this.tokens = new org.jtak.auth.Tokens(dataDir.resolve("db"));
            this.oauth = new org.jtak.auth.OAuth(dataDir.resolve("certs"), dataDir.resolve("db"));
            directory.onUserChangedHere(name -> {
                if (directory.user(name) == null) {
                    accounts.delete(name);
                    tokens.deleteAll(name);
                    oauth.revokeUser(name);
                }
            });
            directory.onPasswordChangedHere(oauth::revokeUser);
            directory.onPasswordChanged(accounts::endResets);
            directory.usesSecondStep = accounts::usesSecondStep;
            this.federation = new org.jtak.fed.Federation(this);
            broker.setDeliveryFilter(federation.hub()::allows);
            this.subscriptions = new org.jtak.core.Subscriptions(this);
            org.jtak.util.LogBuffer.install();
            this.plugins = new org.jtak.core.ServerPlugins(this);
            this.metrics = new org.jtak.core.Metrics(broker, dataDir);
            this.system = new org.jtak.core.SystemMonitor(dataDir);
            this.agentFiles = new org.jtak.agent.AgentFiles(dataDir);
            this.missions = new org.jtak.core.Missions(dataDir.resolve("db"), dataDir.resolve("certs"));
            files.stillListed = missions::listsContent;
            this.inputs = new org.jtak.core.Inputs(dataDir.resolve("db"), broker, directory, this::config,
                    this::sslContext, version, guard);
            this.webContacts = new org.jtak.core.WebContacts(dataDir.resolve("db"), broker);
            this.chatStore = new org.jtak.core.ChatStore(dataDir.resolve("db"), broker, this::config, (m, to) -> cluster.takesCareOf(m, to));
            this.repeated = new org.jtak.core.Repeated(dataDir.resolve("db"), broker);
            this.links = new org.jtak.core.Links(this);
            this.updates = new org.jtak.core.Updates(this::config, agentFiles, version);
            this.cloudWatch = new org.jtak.core.CloudWatch(this::config);
            this.mesh = new org.jtak.core.MeshBridge(broker, directory, this::config, guard);
            this.calls = new org.jtak.core.Calls(this::config, this::publicHost);
            this.voice = new org.jtak.core.Voice(this::config, directory, this::sslContext, guard);
            directory.onUserChanged(name -> Thread.ofVirtual().name("refresh-" + name).start(() -> {
                voice.refreshUser(name);
                mesh.refreshUser(name);
            }));
            this.telegram = new org.jtak.core.Telegram(broker, directory, this::config);
            this.videoConnections = store("video-connections.jsonl");
            this.liveVideo = new org.jtak.core.LiveVideo(this::config, directory,
                    new org.jtak.auth.VideoPass(dataDir.resolve("certs").resolve("oauth-token.key"), directory::passwordMark), videoConnections,
                    this::publicHost, dataDir.resolve("recordings"), guard);
            directory.onUserChanged(name -> Thread.ofVirtual().name("video-" + name).start(() -> liveVideo.refreshUser(name)));
            directory.onPasswordChanged(name -> Thread.ofVirtual().name("signout-" + name).start(() -> {
                voice.dropOutdated(name);
                mesh.dropOutdated(name);
                liveVideo.dropOutdated(name);
            }));
            directory.onPasswordChanged(calls::signOut);
            directory.onCertificateRevoked(liveVideo::certificateRevoked);
            directory.onCertificateRevoked(serial -> federation.recheck());
            broker.setRelays(links::isLinkUser, "JTAK-Server-" + config.nodeId);
            backgroundJobs.register("metrics", "Sample performance", "every 10 seconds", metrics::sample);
            backgroundJobs.register("vpnnames", "Sync remote access device names", "every minute", this::syncVpnNames);
            backgroundJobs.register("retention", "Delete old data", "on the retention schedule, or hourly",
                    this::runRetention);
            backgroundJobs.register("missionarchive", "Archive inactive missions", "on the mission archive schedule",
                    this::runMissionArchive);
            backgroundJobs.register("repeated", "Send repeated objects", "every minute", repeated::repeatAll);
            backgroundJobs.register("updates", "Check for a newer release", "every hour", updates::job);
            backgroundJobs.register("cloudwatch", "Send metrics to CloudWatch", "on the CloudWatch step",
                    cloudWatch::job);
            backgroundJobs.register("letsencrypt", "Renew the Let's Encrypt certificate", "every 12 hours", () -> {
                if (letsEncrypt.enabled()) {
                    String err = letsEncrypt.renew(false);
                    if (!err.isEmpty()) {
                        throw new java.io.IOException(err);
                    }
                }
            });
            jobs.scheduleAtFixedRate(() -> backgroundJobs.run("metrics"), 10, 10,
                    java.util.concurrent.TimeUnit.SECONDS);
            jobs.scheduleAtFixedRate(
                    () -> backgroundJobs.run("letsencrypt"),
                    1,
                    CERTIFICATE_CHECK_EVERY.toMinutes(),
                    java.util.concurrent.TimeUnit.MINUTES);
            jobs.scheduleAtFixedRate(org.jtak.core.Jobs.repeatable("scheduled jobs", () -> scheduledJobs(java.time.ZonedDateTime.now(clock))), 60 - java.time.LocalTime.now().getSecond(), 60,
                    java.util.concurrent.TimeUnit.SECONDS);
            jobs.scheduleWithFixedDelay(org.jtak.core.Jobs.repeatable("ending lost partner access", federation::recheck), PARTNER_CHECK_SECONDS,
                    PARTNER_CHECK_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            broker.addListener(history::record);
            history.latestAll(org.jtak.util.MemoryBudget.UNLIMITED).forEach(stored -> broker.resumeAlert(stored.event(), stored.groups(), stored.readers()));
            loadServerCert();
            this.cluster = new org.jtak.core.Cluster(this);
        } catch (IOException | GeneralSecurityException | RuntimeException | Error e) {
            closeStoresAndLock();
            throw e;
        }
    }

    /** The name of a data feed, or null when no feed has that uid. */
    public String dataFeedName(String uid) {
        return inputs.feedName(uid);
    }

    public Config config() {
        return config;
    }

    /** Saves new settings, which take effect for listeners on the next restart. */
    void updateConfig(Config c) throws IOException {
        synchronized (configLock) {
            useConfig(c);
        }
    }

    /** Changes a copy of the settings, saves it and puts it into use, one change at a time. */
    public void changeConfig(Consumer<Config> change) throws IOException {
        synchronized (configLock) {
            Config c = new Config();
            c.apply(config.toJson());
            change.accept(c);
            useConfig(c);
        }
    }

    private void useConfig(Config c) throws IOException {
        c.checkHardening();
        if (!c.address.isBlank() && !c.address.equals(config.address) && !org.jtak.util.Hosts.isNameOrAddress(c.address.strip())) {
            throw new IllegalArgumentException("the server address \"" + c.address + "\" cannot be used; " + org.jtak.util.Hosts.INVALID);
        }
        Map<String, Object> before = config.toJson();
        Map<String, Object> after = c.toJson();
        List<String> changed = new ArrayList<>();
        for (String k : after.keySet()) {
            if (!org.jtak.util.Json.write(after.get(k)).equals(org.jtak.util.Json.write(before.get(k)))) {
                changed.add(k);
            }
        }
        c.save(dataDir.resolve("config.json"));
        audit.record("settings.changed", org.jtak.util.Json.map("sections", changed));
        config = c;
        directory.ldap().forget();
        broker.setRepeaterSeconds(c.repeaterSeconds);
        // A command that only changes the data folder never starts the server, so it opens no ports either.
        if (api != null) {
            applyConnections();
        }
    }

    // Starts, changes or stops the connections that the settings describe.
    private void applyConnections() {
        telegram.apply();
        mesh.apply();
        calls.apply();
        voice.apply();
    }

    /** Prunes history and removes expired or old files, returning what was removed. */
    public synchronized java.util.Map<String, Object> runRetention() throws IOException {
        Config c = config;
        history.prune();
        int chats = history.purgeChat(c.geochatDays);
        int expired = files.expire(Instant.now());
        int recordings = liveVideo.pruneRecordings();
        if (recordings > 0) {
            LOG.info("retention removed " + recordings + " old video recordings");
        }
        Instant now = Instant.now();
        Instant fileCutoff = c.fileDays > 0 ? now.minus(java.time.Duration.ofDays(c.fileDays)) : null;
        Instant packageCutoff = fileCutoff;
        if (c.packageDays > 0) {
            packageCutoff = now.minus(java.time.Duration.ofDays(c.packageDays));
        }
        int old = files.expireOlderThan(fileCutoff, packageCutoff, c.exemptKeywords, missions.listedContent()::contains);
        if (expired + old > 0) {
            LOG.info("retention removed " + (expired + old) + " file(s)");
        }
        java.util.List<String> missionsGone = missions.expire(c.missionDays);
        if (!missionsGone.isEmpty()) {
            LOG.info("retention removed mission(s) " + missionsGone);
        }
        return org.jtak.util.Json.map("filesRemoved", expired + old, "missionsRemoved", missionsGone.size(),
                "chatsRemoved", chats, "historyDays", c.historyDays, "fileDays", c.fileDays,
                "missionDays", c.missionDays);
    }

    /** Archives missions with no activity for the configured time and drops old archive entries. */
    public synchronized java.util.Map<String, Object> runMissionArchive() {
        Config c = config;
        java.util.List<String> archived = new java.util.ArrayList<>();
        if (c.archiveAfterDays > 0) {
            Instant cut = Instant.now().minusSeconds((long) (c.archiveAfterDays * SECONDS_PER_DAY));
            boolean contentOnly = c.archiveByContent && !c.archiveBySubscription;
            boolean subsOnly = c.archiveBySubscription && !c.archiveByContent;
            for (java.util.Map<String, Object> m : missions.all()) {
                String name = org.jtak.util.Json.str(m, "name", "");
                if (org.jtak.core.Missions.isBuiltIn(m)) {
                    continue;
                }
                if (org.jtak.core.Missions.lastActivity(m, contentOnly, subsOnly).isBefore(cut)) {
                    missions.archive(name);
                    archived.add(name);
                }
            }
        }
        int dropped =
                c.archiveRemoveDays > 0
                        ? missions.dropArchivedBefore(
                                Instant.now()
                                        .minusSeconds(
                                                (long) (c.archiveRemoveDays * SECONDS_PER_DAY)))
                        : 0;
        if (!archived.isEmpty() || dropped > 0) {
            LOG.info("mission archive moved " + archived + " and removed " + dropped + " old archive entries");
        }
        return org.jtak.util.Json.map("archived", archived, "removed", dropped);
    }

    /** Runs server control inside this process when it already has root or administrator rights. */
    private void startLocalAgentIfPrivileged() {
        if (!controlsComputer(Proc.isAdministrator(), System.getenv("JTAK_LOCAL_AGENT"), System.getProperty("jtak.localAgent"))) {
            return;
        }
        try {
            if (Interruptible.call(org.jtak.install.Installer::hasWindowsControl)) {
                LOG.info("server control runs as a task of its own");
                return;
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not look for the task of server control", e);
        }
        localAgent = new org.jtak.agent.Agent(dataDir, Main.home());
        Thread t = new Thread(localAgent, "jtak-agent");
        t.setDaemon(true);
        t.start();
        LOG.info("server control runs inside the server because it has administrator rights");
    }

    /** True when this process may control the computer and neither its environment nor a property turns that off. */
    static boolean controlsComputer(boolean isAdministrator, String environment, String property) {
        return isAdministrator && !"false".equals(environment) && !"false".equals(property);
    }

    /** Adds Tailscale and ZeroTier names the agent reports to the extra certificate names. */
    void syncVpnNames() {
        java.util.Map<String, Object> st = agentFiles.agentStatus();
        if (st == null) {
            return;
        }
        List<String> added = new ArrayList<>(org.jtak.agent.Agent.vpnNames(st));
        added.removeAll(config.extraHostNames);
        added.remove(config.address);
        if (!added.isEmpty()) {
            try {
                changeConfig(c -> c.extraHostNames.addAll(added));
                LOG.info("added VPN names to the certificate list: " + config.extraHostNames
                        + "; restart the server to put them in its certificate");
            } catch (IOException e) {
                LOG.log(Level.WARNING, "could not save VPN names", e);
            }
        }
    }

    // Starts the jobs that are due in this minute.
    void scheduledJobs(java.time.ZonedDateTime now) {
        Config c = config;
        backgroundJobs.run("vpnnames");
        backgroundJobs.run("repeated");
        backgroundJobs.run("cloudwatch");
        if (now.getMinute() == UPDATE_CHECK_MINUTE) {
            backgroundJobs.run("updates");
        }
        boolean retention = org.jtak.util.Cron.off(c.retentionSchedule) ? now.getMinute() == 0
                : org.jtak.util.Cron.due(c.retentionSchedule, now);
        if (retention) {
            backgroundJobs.run("retention");
        }
        if (org.jtak.util.Cron.due(c.archiveSchedule, now)) {
            backgroundJobs.run("missionarchive");
        }
    }

    public Instant started() {
        return started;
    }

    public X509Certificate serverCert() {
        return serverCert;
    }

    public SSLContext sslContext() {
        return sslContext;
    }

    /** A TLS context with the server certificate that also trusts the given federation CAs. */
    public SSLContext federationContext(List<X509Certificate> extraTrust) throws GeneralSecurityException, IOException {
        List<X509Certificate> trust = new ArrayList<>();
        trust.add(ca.cert());
        trust.addAll(extraTrust);
        return Tls.context(serverKeys, trust);
    }

    /** Host names and addresses that clients may use to reach this server. */
    public Set<String> hostNames() {
        Set<String> hosts = new LinkedHashSet<>();
        if (!config.address.isBlank()) {
            hosts.add(config.address.trim());
        }
        for (String n : config.extraHostNames) {
            if (!n.isBlank()) {
                hosts.add(n.trim());
            }
        }
        String own = Hosts.ownName();
        if (!own.isEmpty()) {
            hosts.add(own);
        }
        hosts.add("localhost");
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp()) {
                    continue;
                }
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!a.isLinkLocalAddress()) {
                        String h = a.getHostAddress();
                        int pct = h.indexOf('%');
                        hosts.add(pct < 0 ? h : h.substring(0, pct));
                    }
                }
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "could not list network interfaces", e);
        }
        return hosts;
    }

    /** The address to put in packages and links when the request does not say. */
    public String publicHost() {
        if (!config.address.isBlank()) {
            return config.address.trim();
        }
        return reachable(hostNames());
    }

    /** The first of these addresses that other computers can use. */
    static String reachable(java.util.Collection<String> hosts) {
        return hosts.stream().filter(h -> h.matches("[0-9.]+") && !h.startsWith("127.")).findFirst().orElse("localhost");
    }

    /** True when a certificate names the configured address and every extra host name. */
    private boolean certCovers(X509Certificate c) {
        List<String> covered = CertAuthority.hostsOf(c).stream().map(Hosts::comparable).toList();
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(config.address), config.extraHostNames.stream())
                .filter(host -> !host.isBlank()).map(Hosts::comparable).allMatch(covered::contains);
    }

    /** True when the server certificate in use is missing a configured name, so a restart is needed. */
    public boolean certNeedsRestart() {
        return !certCovers(serverCert);
    }

    private void loadServerCert() throws IOException, GeneralSecurityException {
        loadServerCert(false);
    }

    /** Issues a new server certificate now and returns its names and expiry, without dropping listeners. */
    public synchronized Map<String, Object> renewServerCert() throws IOException, GeneralSecurityException {
        loadServerCert(true);
        return Map.of("expires", serverCert.getNotAfter().toInstant().toString(), "names", List.copyOf(hostNames()));
    }

    private void loadServerCert(boolean force) throws IOException, GeneralSecurityException {
        Path dir = dataDir.resolve("certs");
        Path certFile = dir.resolve("server.pem");
        Path keyFile = dir.resolve("server-key.pem");
        if (force || !reuseServerCert(certFile, keyFile)) {
            Set<String> hosts = hostNames();
            CertAuthority.Issued is = ca.issueServer("takserver", new ArrayList<>(hosts), Duration.ofDays(config.serverDays));
            PrivateFiles.replace(new PrivateFiles.Content(keyFile, Pem.privateKey(is.key()).getBytes(StandardCharsets.US_ASCII), true),
                    new PrivateFiles.Content(certFile, Pem.certificate(is.cert()).getBytes(StandardCharsets.US_ASCII), false));
            serverCert = is.cert();
            serverKey = is.key();
            LOG.info("issued server certificate for " + hosts);
        }
        X509Certificate[] chain = {serverCert, ca.cert()};
        if (serverKeys == null) {
            serverKeys = new Tls.Keys(serverKey, chain);
            sslContext = Tls.context(serverKeys, List.of(ca.cert()));
            enrollKeys = new Tls.Keys(serverKey, chain);
            enrollContext = Tls.context(enrollKeys, List.of(ca.cert()));
            letsEncrypt = new org.jtak.core.LetsEncrypt(dataDir.resolve("certs"), this::config, enrollKeys, guard);
        } else {
            serverKeys.set(serverKey, chain);
            enrollKeys.set(serverKey, chain);
        }
    }

    // Uses the saved server certificate, or returns false when a new one is needed.
    private boolean reuseServerCert(Path certFile, Path keyFile) {
        if (!java.nio.file.Files.exists(certFile) || !java.nio.file.Files.exists(keyFile)) {
            return false;
        }
        try {
            X509Certificate cert = Pem.readCertificates(java.nio.file.Files.readString(certFile)).getFirst();
            PrivateKey key = Pem.readPrivateKey(java.nio.file.Files.readString(keyFile));
            boolean isFresh = cert.getNotAfter().toInstant().isAfter(Instant.now().plus(Duration.ofDays(CERT_RENEW_BEFORE_DAYS)));
            if (!isFresh || !CertAuthority.signed(cert, ca.cert()) || !certCovers(cert) || !CertAuthority.belongTogether(cert, key)) {
                return false;
            }
            serverCert = cert;
            serverKey = key;
            return true;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            LOG.log(Level.WARNING, "the server certificate in " + certFile + " cannot be used, so a new one is made", e);
            return false;
        }
    }

    // The HTTP API, which exists once the server has started.
    org.jtak.api.Api api() {
        return api;
    }

    private long maxUploadBytes() {
        return (long) config.maxUploadMB << 20;
    }

    /** Opens every configured listener. */
    public void start() throws IOException {
        Config c = config;
        c.checkHardening();
        api = new Api(this);
        if (c.tcpPort > 0) {
            start(StreamServer.tcp(c.bind, c.tcpPort, broker, directory, this::config, version, guard));
        }
        if (c.tlsPort > 0) {
            start(StreamServer.tls(c.bind, c.tlsPort, sslContext, broker, directory, this::config, version, guard));
        }
        if (c.udpPort > 0) {
            UdpServer u = UdpServer.unicast(c.bind, c.udpPort, broker, this::config);
            u.start();
            listeners.add(u);
        }
        if (c.multicastEnabled) {
            try {
                UdpServer m = UdpServer.multicast(c.multicastGroup, c.multicastPort, broker, this::config);
                m.start();
                listeners.add(m);
            } catch (IOException e) {
                LOG.log(Level.WARNING, "could not join multicast group " + c.multicastGroup, e);
            }
        }
        if (c.httpPort > 0) {
            HttpServer h = HttpServer.plain(c.bind, c.httpPort, api::handle, this::maxUploadBytes, guard);
            h.start();
            listeners.add(h);
        }
        if (c.httpsPort > 0) {
            HttpServer.ClientAuth https = c.requireClientCert ? HttpServer.ClientAuth.NEED : HttpServer.ClientAuth.WANT;
            HttpServer h = HttpServer.tls(c.bind, c.httpsPort, sslContext, https, api::handle,
                    this::maxUploadBytes, guard);
            h.start();
            listeners.add(h);
        }
        if (c.enrollPort > 0) {
            HttpServer h = HttpServer.tls(c.bind, c.enrollPort, enrollContext, HttpServer.ClientAuth.NONE, api::handle,
                    this::maxUploadBytes, guard);
            h.start();
            listeners.add(h);
        }
        inputs.start();
        federation.apply();
        subscriptions.start();
        links.start();
        applyConnections();
        liveVideo.start();
        plugins.start();
        cluster.start();
        startLocalAgentIfPrivileged();
        AdminRequests.prepare(dataDir);
        jobs.scheduleWithFixedDelay(org.jtak.core.Jobs.repeatable("command line requests", () -> AdminRequests.serve(this)), 0, ADMIN_REQUEST_POLL.toMillis(),
                java.util.concurrent.TimeUnit.MILLISECONDS);
        LOG.info("JTAK Server " + version + " started: tcp=" + c.tcpPort + " tls=" + c.tlsPort + " udp=" + c.udpPort
                + " http=" + c.httpPort + " https=" + c.httpsPort + " enroll=" + c.enrollPort);
    }

    private void start(StreamServer s) {
        s.start();
        listeners.add(s);
    }

    private List<org.jtak.core.Client> clientsOf(String user) {
        return broker.clients().stream().filter(c -> c.identity().name().equalsIgnoreCase(user) && !c.identity().anonymous()
                && !c.kind.equals("federate") && !c.kind.equals("subscription")).toList();
    }

    /** Gives a user's live connections their current groups, or closes them when the user is gone or disabled. */
    public void refreshUser(String name) {
        Directory.User u = directory.user(name);
        if (u != null ? u.disabled() : !directory.ldap().enabled()) {
            calls.signOut(name);
        }
        Closing.all(clientsOf(name), c -> {
            Identity id = c.identity();
            if (u != null && !u.disabled()) {
                useOrClose(c, directory.refreshed(id, c.certSerial));
            } else if (u != null || !directory.ldap().enabled()) {
                LOG.info("closing connections of " + name + " because the account was removed or disabled");
                c.close();
            } else {
                Thread.ofVirtual().start(() -> useOrClose(c, directory.refreshed(id)));
            }
        });
    }

    private static void useOrClose(org.jtak.core.Client c, Identity fresh) {
        if (fresh == null) {
            c.close();
        } else {
            c.identity(fresh);
        }
    }

    /** Whether the disk with the data folder has too little room left to save changes. */
    public boolean isDiskFull() {
        return dataDir.toFile().getUsableSpace() < FULL_DISK_BYTES;
    }

    /** Opens a store in the database folder that closes with the server, or returns it when it is already open. */
    public synchronized org.jtak.store.Collection store(String name) {
        for (org.jtak.store.Collection open : stores) {
            if (open.name().equals(name)) {
                return open;
            }
        }
        try {
            org.jtak.store.Collection c = new org.jtak.store.Collection(dataDir.resolve("db").resolve(name));
            stores.add(c);
            return c;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("could not open " + name, e);
        }
    }

    @Override
    public void close() {
        Closing.orWarn(inputs::close, "could not save the data inputs while shutting down");
        if (localAgent != null) {
            localAgent.stop();
        }
        federation.close();
        plugins.close();
        subscriptions.close();
        links.close();
        telegram.close();
        mesh.close();
        calls.close();
        voice.close();
        liveVideo.close();
        cluster.close();
        for (AutoCloseable l : listeners) {
            Closing.quietly(l);
        }
        broker.shutdown();
        closeStoresAndLock();
        audit.close();
    }

    // Saves and closes every store this server opened, then lets other processes use the data folder.
    private void closeStoresAndLock() {
        jobs.shutdownNow();
        for (java.io.Closeable c : java.util.Arrays.asList(files, history, tokens, oauth, missions, webContacts, chatStore, repeated,
                directory)) {
            Closing.orWarn(c, "could not save a data store while shutting down");
        }
        synchronized (this) {
            for (org.jtak.store.Collection c : stores) {
                Closing.orWarn(c::close, "could not save the " + c.name() + " store while shutting down");
            }
            stores.clear();
        }
        Closing.orWarn(folderLock, "could not release the lock on " + dataDir);
    }
}
