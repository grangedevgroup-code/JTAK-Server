package org.jtak.http;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Matches requests to handlers by method and path pattern. */
public final class Router {
    /** Handles one request. */
    public interface Handler {
        Response handle(Request r) throws Exception;
    }

    /** One registered route, with the access level the API layer checks. */
    public record Route(String method, String pattern, String[] segments, Handler handler, String access) {
    }

    private final List<Route> routes = new ArrayList<>();

    /** Adds a route where {name} matches one segment and {name*} matches the rest of the path. */
    public void add(String method, String pattern, String access, Handler h) {
        String p = pattern.length() > 1 && pattern.endsWith("/") ? pattern.substring(0, pattern.length() - 1) : pattern;
        routes.add(new Route(method, p, split(p), h, access));
    }

    public List<Route> routes() {
        return routes;
    }

    /** True for a part of a pattern that stands for any text, such as {name}. */
    public static boolean isParameter(String segment) {
        return segment.startsWith("{");
    }

    private static String[] split(String path) {
        String p = path.startsWith("/") ? path.substring(1) : path;
        return p.isEmpty() ? new String[0] : p.split("/", -1);
    }

    /** The outcome of matching a request. */
    public record Match(Route route, Map<String, String> params, Set<String> allowed) {
    }

    public Match match(String method, String path) {
        String p = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        String[] segs = split(p);
        Set<String> allowed = new LinkedHashSet<>();
        Route best = null;
        Map<String, String> bestParams = null;
        int bestScore = -1;
        for (Route r : routes) {
            Map<String, String> params = new java.util.HashMap<>();
            int score = score(r.segments, segs, params);
            if (score < 0) {
                continue;
            }
            boolean methodOk = r.method.equals(method) || r.method.equals("*")
                    || (method.equals("HEAD") && r.method.equals("GET"));
            if (!methodOk) {
                allowed.add(r.method);
                continue;
            }
            if (score > bestScore) {
                best = r;
                bestParams = params;
                bestScore = score;
            }
        }
        return new Match(best, bestParams, allowed);
    }

    private static int score(String[] pat, String[] segs, Map<String, String> params) {
        int score = 0;
        for (int k = 0; k < pat.length; k++) {
            String ps = pat[k];
            if (ps.startsWith("{") && ps.endsWith("*}")) {
                String name = ps.substring(1, ps.length() - 2);
                params.put(name, k < segs.length ? String.join("/", java.util.Arrays.copyOfRange(segs, k, segs.length))
                        : "");
                return score;
            }
            if (k >= segs.length) {
                return -1;
            }
            if (isParameter(ps)) {
                if (segs[k].isEmpty()) {
                    return -1;
                }
                params.put(ps.substring(1, ps.length() - 1), segs[k]);
                score += 1;
            } else if (ps.equals(segs[k])) {
                score += 3;
            } else {
                return -1;
            }
        }
        return pat.length == segs.length ? score + 1 : -1;
    }
}
