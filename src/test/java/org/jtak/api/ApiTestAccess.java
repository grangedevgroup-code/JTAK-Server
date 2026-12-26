package org.jtak.api;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;

/** Gives tests access to package helpers of the API layer. */
public final class ApiTestAccess {
    private ApiTestAccess() {
    }

    public static List<CotEvent> decode(byte[] data) {
        return StreamSocketRoutes.decode(data, 8 << 20);
    }

    public static boolean visible(Identity id, List<String> groups, String owner) {
        return Api.visible(id, groups, owner);
    }

    public static Identity current(Api api, Identity id) {
        return api.current(id);
    }

    public static String baseUrl(Api api, Request r) {
        return api.baseUrl(r);
    }

    public static String offeredFileUrl(Api api, Request r, String hash) {
        return api.offeredFileUrl(r, hash);
    }

    /** Who a request comes from, or null when that is not known. */
    public static Identity identify(Api api, Request r) {
        return api.identify(r);
    }

    /** Whether a request skipped the second step of its account. */
    public static boolean skippedSecondStep(Api api, Request r, Identity id) {
        return api.skippedSecondStep(r, id);
    }

    /** Opens a dashboard session that ends at this time and returns the cookie for it. */
    public static String cookie(Api api, Identity id, Instant expires) {
        String session = api.newSession(id);
        api.sessions.put(session, new Api.Session(id, expires));
        return Api.SESSION_COOKIE + "=" + session;
    }

    public static boolean mayStoreIn(Api api, Identity id, String group) {
        return api.mayStoreIn(id, group);
    }

    public static boolean mayReadRecord(Identity id, Map<String, Object> rec) {
        return Api.mayReadRecord(id, rec);
    }

    public static String deviceUser(Api api, String uid) {
        return api.deviceUser(uid);
    }

    /** Adds a public page that always fails with this reason. */
    public static void addFailingPage(Api api, String path, String reason) {
        api.router().add("GET", path, Api.PUBLIC, q -> {
            throw new IOException(reason);
        });
    }

    /** Makes the web pages take this for the time of day. */
    public static void clock(Api api, java.time.InstantSource clock) {
        api.clock = clock;
    }
}
