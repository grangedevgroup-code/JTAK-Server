package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The MissionLayer model with the public API plugins compile against. */
public class MissionLayer  {
    private String uid;
    private String name;
    private MissionLayer.Type type;
    private String after;
    private MissionLayer parent;
    private List<MissionLayer> children = new ArrayList<>();
    private List<Mission.MissionAdd<String>> uidAdds = new ArrayList<>();
    private List<Mission.MissionAdd<Resource>> resourceAdds = new ArrayList<>();
    private List<Mission.MissionAdd<com.bbn.marti.maplayer.model.MapLayer>> maplayerAdds = new ArrayList<>();

    public MissionLayer() {
    }

    public String getUid() {
        return uid;
    }

    public void setUid(String uid) {
        this.uid = uid;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public MissionLayer.Type getType() {
        return type;
    }

    public void setType(MissionLayer.Type type) {
        this.type = type;
    }

    public String getAfter() {
        return after;
    }

    public void setAfter(String after) {
        this.after = after;
    }

    public MissionLayer getParent() {
        return parent;
    }

    public void setParent(MissionLayer parent) {
        this.parent = parent;
    }

    public List<MissionLayer> getChildren() {
        return children;
    }

    public void setChildren(List<MissionLayer> children) {
        this.children = children;
    }

    public List<Mission.MissionAdd<String>> getUidAdds() {
        return uidAdds;
    }

    public void setUidAdds(List<Mission.MissionAdd<String>> uidAdds) {
        this.uidAdds = uidAdds;
    }

    public List<Mission.MissionAdd<Resource>> getResourceAdds() {
        return resourceAdds;
    }

    public void setResourceAdds(List<Mission.MissionAdd<Resource>> resourceAdds) {
        this.resourceAdds = resourceAdds;
    }

    public List<Mission.MissionAdd<com.bbn.marti.maplayer.model.MapLayer>> getMaplayerAdds() {
        return maplayerAdds;
    }

    public void setMaplayerAdds(List<Mission.MissionAdd<com.bbn.marti.maplayer.model.MapLayer>> maplayerAdds) {
        this.maplayerAdds = maplayerAdds;
    }

    public String getParentUid() {
        return null;
    }

    public String getAbsolutePath() {
        return null;
    }


    public static enum Type {
        GROUP, UID, CONTENTS, MAPLAYER, ITEM
    }
}
