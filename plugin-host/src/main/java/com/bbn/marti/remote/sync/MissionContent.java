package com.bbn.marti.remote.sync;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** File hashes and map item uids to add to or remove from a mission. */
public final class MissionContent {
    private final List<String> hashes = new ArrayList<>();
    private final List<String> uids = new ArrayList<>();
    private Map<String, List<MissionContent>> paths;
    private String after;

    public List<String> getHashes() {
        return hashes;
    }

    public List<String> getUids() {
        return uids;
    }

    public Map<String, List<MissionContent>> getPaths() {
        return paths;
    }

    public Map<String, List<MissionContent>> getOrCreatePaths() {
        if (paths == null) {
            paths = new HashMap<>();
        }
        return paths;
    }

    public String getAfter() {
        return after;
    }

    public void setAfter(String after) {
        this.after = after;
    }

    @Override
    public String toString() {
        return "MissionContent [hashes=" + hashes + ", uids=" + uids + ", paths=" + paths + ", after=" + after + "]";
    }
}
