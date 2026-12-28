package org.jtak.api;

import org.jtak.agent.Agent;
import org.jtak.agent.ReleaseSignature;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.util.Failures;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.PublicKey;
import java.util.Map;
import java.util.logging.Logger;

import static org.jtak.api.Api.ADMIN;

/** Administrator routes that ask the root agent to restart, reboot, update or join a VPN. */
final class ControlRoutes {
    private static final Logger LOG = Logger.getLogger("jtak.control");
    private static final long MAX_UPDATE_BYTES = 512L << 20;
    private static final String SIGNATURE_HEADER = "X-JTAK-Signature";
    private final Api api;
    private final PublicKey releaseKey;

    /** Takes programs signed with the given key. */
    ControlRoutes(Api api, PublicKey releaseKey) {
        this.api = api;
        this.releaseKey = releaseKey;
    }

    void register(Router r) {
        r.add("GET", "/api/control", ADMIN, q -> status());
        r.add("POST", "/api/control/actions", ADMIN, this::request);
        r.add("GET", "/api/control/actions/{id}", ADMIN, this::result);
        r.add("POST", "/api/control/update", ADMIN, this::update);
    }

    private static Response error(int status, String msg) {
        return Response.json(status, Json.map("error", msg));
    }

    private Response status() {
        Map<String, Object> agent = api.server.agentFiles.agentStatus();
        return Response.json(Json.map("agent", agent, "version", api.server.version,
                "agentOutdated", agent != null && !api.server.version.equals(agent.get("version")),
                "certNeedsRestart", api.server.certNeedsRestart(), "extraHostNames", api.config().extraHostNames,
                "actions", Agent.ACTIONS));
    }

    private Response request(Request q) throws IOException {
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(q.body(64 << 10), StandardCharsets.UTF_8));
        } catch (Json.ParseException e) {
            return error(400, "expected an action");
        }
        String action = Json.str(body, "action", "");
        Map<String, Object> args = Json.obj(body, "args");
        if (action.equals("update")) {
            return error(400, "upload the new program to /api/control/update");
        }
        try {
            Agent.validate(action, args);
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        }
        return enqueue(action, args, Api.who(q).name());
    }

    private Response enqueue(String action, Map<String, Object> args, String by) {
        if (api.server.agentFiles.agentStatus() == null) {
            return error(503, "server control is not running; reinstall with the install command to set it up");
        }
        try {
            String id = api.server.agentFiles.request(action, args, by);
            LOG.info(by + " asked for " + action);
            return Response.json(202, Json.map("id", id, "action", action));
        } catch (IOException e) {
            return error(503, "could not reach server control: " + Failures.reason(e));
        }
    }

    private Response result(Request q) {
        Map<String, Object> r = api.server.agentFiles.readResult(q.param("id"));
        return r == null ? Response.json(Json.map("id", q.param("id"), "pending", true)) : Response.json(r);
    }

    private Response update(Request q) throws IOException {
        if (api.server.agentFiles.agentStatus() == null) {
            return error(503, "server control is not running; reinstall with the install command to set it up");
        }
        if (!ReleaseSignature.isSupported()) {
            return error(503, "this server cannot be updated here: " + ReleaseSignature.UNSUPPORTED);
        }
        String name;
        try {
            name = api.server.agentFiles.stage(SyncRoutes.openUpload(q).in(), MAX_UPDATE_BYTES);
        } catch (IOException e) {
            return error(400, Failures.reason(e));
        }
        var staged = api.server.agentFiles.staged().resolve(name);
        String version = Agent.jarVersion(staged);
        if (version.isEmpty()) {
            Files.deleteIfExists(staged);
            return error(400, "that file is not a JTAK Server program (lib/jtak-server.jar from a release)");
        }
        String sha = name.replace(".jar", "");
        String signature = q.header(SIGNATURE_HEADER);
        if (signature == null || !ReleaseSignature.valid(releaseKey, version, sha, signature)) {
            Files.deleteIfExists(staged);
            return error(400, "that program is not signed with the JTAK release key. Choose " + ReleaseSignature.programName(version)
                    + " and its .sig file from the release, or run jtak update FILE.jar as an administrator for your own build");
        }
        LOG.info("update to " + version + " staged");
        return enqueue("update", Json.map("file", name, "sha256", sha, "version", version, "signature", signature), Api.who(q).name());
    }
}
