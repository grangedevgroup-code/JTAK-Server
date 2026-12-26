package org.jtak.core;

import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.net.Tls;
import org.jtak.util.Failures;
import org.jtak.util.Json;
import org.jtak.voice.Mumble;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** The built-in Mumble voice server: TAK accounts sign in and each TAK group is a channel. */
public final class Voice implements AutoCloseable {
    // The standard Mumble port.
    public static final int DEFAULT_PORT = 64738;
    private static final Logger LOG = Logger.getLogger(Voice.class.getName());

    private final Supplier<Config> config;
    private final org.jtak.net.ConnectionGuard guard;
    private final Directory directory;
    private final Supplier<SSLContext> tls;
    private Mumble server;
    private String key = "";
    private int port;
    private List<Mumble.Channel> lastChannels = List.of();

    public Voice(Supplier<Config> config, Directory directory, Supplier<SSLContext> tls,
                 org.jtak.net.ConnectionGuard guard) {
        this.config = config;
        this.guard = guard;
        this.directory = directory;
        this.tls = tls;
    }

    private Map<String, Object> cfg() {
        return config.get().voice;
    }

    public boolean enabled() {
        return Json.bool(cfg(), "enabled", true);
    }

    int configuredPort() {
        long p = Json.num(cfg(), "port", DEFAULT_PORT);
        return p > 0 && p <= org.jtak.net.Ports.MAX_PORT ? (int) p : 0;
    }

    /** Starts, restarts or stops the voice server to match the settings. */
    public synchronized void apply() {
        Config c = config.get();
        String next =
                enabled()
                        + "|"
                        + configuredPort()
                        + "|"
                        + c.bind
                        + "|"
                        + Json.bool(cfg(), "anonymous", false)
                        + "|"
                        + Json.num(cfg(), "maxUsers", org.jtak.voice.Mumble.DEFAULT_MAX_USERS)
                        + "|"
                        + Json.str(cfg(), "welcome", "")
                        + "|"
                        + c.name
                        + "|"
                        + c.anonymousGroup;
        if (next.equals(key)) {
            refreshChannels();
            return;
        }
        stop();
        key = next;
        if (!enabled() || configuredPort() == 0 || tls.get() == null) {
            return;
        }
        try {
            SSLServerSocket s = (SSLServerSocket) tls.get().getServerSocketFactory().createServerSocket();
            s.setReuseAddress(true);
            s.setEnabledProtocols(Tls.PROTOCOLS);
            s.setNeedClientAuth(false);
            s.setWantClientAuth(false);
            org.jtak.net.Ports.bind(s, new InetSocketAddress(c.bind, configuredPort()), 128, "voice");
            server =
                    Mumble.start(
                            c.name,
                            this::check,
                            (int) Json.num(cfg(), "maxUsers", org.jtak.voice.Mumble.DEFAULT_MAX_USERS),
                            Json.str(cfg(), "welcome", ""),
                            s,
                            c.bind,
                            configuredPort(),
                            guard);
            port = s.getLocalPort();
            lastChannels = List.of();
            refreshChannels();
            LOG.info("voice server listening on " + port);
        } catch (IOException e) {
            LOG.warning("voice server not started: " + Failures.reason(e));
            key = "";
        }
    }

    private void stop() {
        if (server != null) {
            server.close();
            server = null;
        }
        port = 0;
    }

    @Override
    public synchronized void close() {
        stop();
        key = "";
    }

    /** Makes one channel per group, restricted to that group's members. */
    public synchronized void refreshChannels() {
        if (server == null) {
            return;
        }
        List<Mumble.Channel> list = new ArrayList<>();
        for (String g : directory.groupNames()) {
            Map<String, Object> saved = directory.group(g);
            list.add(new Mumble.Channel(g, saved == null ? "" : Json.str(saved, "description", ""), g, list.size()));
        }
        if (list.equals(lastChannels)) {
            return;
        }
        lastChannels = list;
        server.setChannels(list);
    }

    Mumble.Identity check(String user, String password, String remote) {
        if (password == null || password.isEmpty()) {
            if (!Json.bool(cfg(), "anonymous", false) || directory.isTaken(user)) {
                return null;
            }
            return new Mumble.Identity(user, Set.of(config.get().anonymousGroup), false);
        }
        BooleanSupplier unchanged = directory.unchanged(user);
        Identity id = directory.authenticate(user, password);
        return id == null ? null : new Mumble.Identity(id.name(), new LinkedHashSet<>(id.allGroups()), id.admin(), unchanged);
    }

    /** Disconnects a voice user whose account was removed or changed. */
    public void refreshUser(String name) {
        Identity id = directory.signedIn(name, "voice");
        if (id != null && directory.usesSecondStep.test(name)) {
            id = id.withoutAdmin();
        }
        Mumble current = current();
        if (current != null) {
            current.recheck(name, id == null ? null : new Mumble.Identity(id.name(), new LinkedHashSet<>(id.allGroups()), id.admin()));
        }
    }

    /** Disconnects a voice user who signed in with an earlier password. */
    public void dropOutdated(String name) {
        Mumble current = current();
        if (current != null) {
            current.dropOutdated(name);
        }
    }

    private synchronized Mumble current() {
        return server;
    }

    /** What the dashboard shows about voice, using the host the browser reached. */
    public synchronized Map<String, Object> status(String host) {
        refreshChannels();
        List<Map<String, Object>> users = new ArrayList<>();
        long packets = 0;
        if (server != null) {
            for (Mumble.UserInfo u : server.users()) {
                users.add(u.toJson());
            }
            packets = server.voicePackets.get();
        }
        int p = port > 0 ? port : configuredPort();
        String h = host.isBlank() ? "localhost" : host;
        String hh = org.jtak.util.Hosts.forUrl(h);
        return Json.map("enabled", server != null, "port", p, "address", h, "url", "mumble://" + hh + ":" + p + "/",
                "anonymous", Json.bool(cfg(), "anonymous", false), "users", users, "packets", packets);
    }

    /** Disconnects a voice user, returning false when there is none with that session. */
    public synchronized boolean kick(int session, String by) {
        return server != null && server.kick(session, "disconnected by " + by);
    }

    public synchronized boolean running() {
        return server != null;
    }
}
