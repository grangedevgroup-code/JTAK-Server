package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The Mission model with the public API plugins compile against. */
public class Mission implements Serializable, Comparable<Mission> {
    private static final long serialVersionUID = 1L;

    private Long id;
    private String name;
    private String description;
    private String chatRoom;
    private String baseLayer;
    private String bbox;
    private String boundingPolygon;
    private String path;
    private String classification;
    private String tool;
    private Long expiration;
    private Set<Resource> contents = new TreeSet<>();
    private Set<String> uids = new TreeSet<>();
    private Set<String> keywords = new TreeSet<>();
    private String creatorUid;
    private Date createTime;
    private Date lastEdited;
    private List<Mission.MissionAdd<String>> uidAdds = new ArrayList<>();
    private List<Mission.MissionAdd<Resource>> resourceAdds = new ArrayList<>();
    private String groupVector;
    private NavigableSet<String> groups = new TreeSet<>();
    private Mission parent;
    private Set<Mission> children = new TreeSet<>();
    private Set<ExternalMissionData> externalData = new TreeSet<>();
    private Set<com.bbn.marti.maplayer.model.MapLayer> mapLayers = new TreeSet<>();
    private Set<MissionFeed> feeds = new TreeSet<>();
    private String passwordHash;
    private String token;
    private Boolean inviteOnly;
    private MissionRole ownerRole;
    private MissionRole defaultRole;
    private Set<MissionChange> missionChanges = new TreeSet<>();
    private List<LogEntry> logs = new ArrayList<>();
    private String guid;

    public Mission() {
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getChatRoom() {
        return chatRoom;
    }

    public void setChatRoom(String chatRoom) {
        this.chatRoom = chatRoom;
    }

    public String getBaseLayer() {
        return baseLayer;
    }

    public void setBaseLayer(String baseLayer) {
        this.baseLayer = baseLayer;
    }

    public String getBbox() {
        return bbox;
    }

    public void setBbox(String bbox) {
        this.bbox = bbox;
    }

    public String getBoundingPolygon() {
        return boundingPolygon;
    }

    public void setBoundingPolygon(String boundingPolygon) {
        this.boundingPolygon = boundingPolygon;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getClassification() {
        return classification;
    }

    public void setClassification(String classification) {
        this.classification = classification;
    }

    public String getTool() {
        return tool;
    }

    public void setTool(String tool) {
        this.tool = tool;
    }

    public Long getExpiration() {
        return expiration;
    }

    public void setExpiration(Long expiration) {
        this.expiration = expiration;
    }

    public Set<Resource> getContents() {
        return contents;
    }

    public void setContents(Set<Resource> contents) {
        this.contents = contents;
    }

    public Set<String> getUids() {
        return uids;
    }

    public void setUids(Set<String> uids) {
        this.uids = uids;
    }

    public Set<String> getKeywords() {
        return keywords;
    }

    public void setKeywords(Set<String> keywords) {
        this.keywords = keywords;
    }

    public String getCreatorUid() {
        return creatorUid;
    }

    public void setCreatorUid(String creatorUid) {
        this.creatorUid = creatorUid;
    }

    public Date getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Date createTime) {
        this.createTime = createTime;
    }

    public Date getLastEdited() {
        return lastEdited;
    }

    public void setLastEdited(Date lastEdited) {
        this.lastEdited = lastEdited;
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

    public String getGroupVector() {
        return groupVector;
    }

    public void setGroupVector(String groupVector) {
        this.groupVector = groupVector;
    }

    public NavigableSet<String> getGroups() {
        return groups;
    }

    public void setGroups(NavigableSet<String> groups) {
        this.groups = groups;
    }

    public Mission getParent() {
        return parent;
    }

    public void setParent(Mission parent) {
        this.parent = parent;
    }

    public Set<Mission> getChildren() {
        return children;
    }

    public void setChildren(Set<Mission> children) {
        this.children = children;
    }

    public Set<ExternalMissionData> getExternalData() {
        return externalData;
    }

    public void setExternalData(Set<ExternalMissionData> externalData) {
        this.externalData = externalData;
    }

    public Set<com.bbn.marti.maplayer.model.MapLayer> getMapLayers() {
        return mapLayers;
    }

    public void setMapLayers(Set<com.bbn.marti.maplayer.model.MapLayer> mapLayers) {
        this.mapLayers = mapLayers;
    }

    public Set<MissionFeed> getFeeds() {
        return feeds;
    }

    public void setFeeds(Set<MissionFeed> feeds) {
        this.feeds = feeds;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public Boolean isInviteOnly() {
        return inviteOnly;
    }

    public void setInviteOnly(Boolean inviteOnly) {
        this.inviteOnly = inviteOnly;
    }

    public MissionRole getOwnerRole() {
        return ownerRole;
    }

    public void setOwnerRole(MissionRole ownerRole) {
        this.ownerRole = ownerRole;
    }

    public MissionRole getDefaultRole() {
        return defaultRole;
    }

    public void setDefaultRole(MissionRole defaultRole) {
        this.defaultRole = defaultRole;
    }

    public Set<MissionChange> getMissionChanges() {
        return missionChanges;
    }

    public void setMissionChanges(Set<MissionChange> missionChanges) {
        this.missionChanges = missionChanges;
    }

    public List<LogEntry> getLogs() {
        return logs;
    }

    public void setLogs(List<LogEntry> logs) {
        this.logs = logs;
    }

    public String getGuid() {
        return guid;
    }

    public void setGuid(String guid) {
        this.guid = guid;
    }

    public Mission(String name) {
        this.name = name;
    }

    public Mission(Mission m) {
        this.id = m.id;
        this.name = m.name;
        this.description = m.description;
        this.chatRoom = m.chatRoom;
        this.baseLayer = m.baseLayer;
        this.bbox = m.bbox;
        this.boundingPolygon = m.boundingPolygon;
        this.path = m.path;
        this.classification = m.classification;
        this.tool = m.tool;
        this.expiration = m.expiration;
        this.creatorUid = m.creatorUid;
        this.createTime = m.createTime;
        this.lastEdited = m.lastEdited;
        this.groupVector = m.groupVector;
        this.passwordHash = m.passwordHash;
        this.inviteOnly = m.inviteOnly;
        this.defaultRole = m.defaultRole;
        this.ownerRole = m.ownerRole;
        this.guid = m.guid;
        if (m.contents != null) {
            this.contents = new TreeSet<>(m.contents);
        }
        if (m.uids != null) {
            this.uids = new TreeSet<>(m.uids);
        }
        if (m.keywords != null) {
            this.keywords = new TreeSet<>(m.keywords);
        }
    }

    public boolean isPasswordProtected() {
        return passwordHash != null && !passwordHash.isEmpty();
    }

    public void setPasswordProtected(boolean passwordProtected) {
        if (!passwordProtected) {
            passwordHash = null;
        } else if (passwordHash == null) {
            passwordHash = "set";
        }
    }

    public UUID getGuidAsUUID() {
        try {
            return guid == null ? null : UUID.fromString(guid);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public void clear() {
        contents = new TreeSet<>();
        uids = new TreeSet<>();
        keywords = new TreeSet<>();
        uidAdds = new ArrayList<>();
        resourceAdds = new ArrayList<>();
    }

    @Override
    public int compareTo(Mission o) {
        return String.valueOf(name).compareTo(String.valueOf(o.name));
    }

    @Override
    public String toString() {
        return "Mission [name=" + name + ", guid=" + guid + ", tool=" + tool + "]";
    }

    public static class MissionAdd<T>  {
        private T data;
        private Date timestamp;
        private String creatorUid;
        private List<String> keywords = new ArrayList<>();
    
        public MissionAdd() {
        }
    
        public T getData() {
            return data;
        }
    
        public void setData(T data) {
            this.data = data;
        }
    
        public Date getTimestamp() {
            return timestamp;
        }
    
        public void setTimestamp(Date timestamp) {
            this.timestamp = timestamp;
        }
    
        public String getCreatorUid() {
            return creatorUid;
        }
    
        public void setCreatorUid(String creatorUid) {
            this.creatorUid = creatorUid;
        }
    
        public List<String> getKeywords() {
            return keywords;
        }
    
        public void setKeywords(List<String> keywords) {
            this.keywords = keywords;
        }
    
    
        @Override
        public String toString() {
            return "MissionAdd [" + "data=" + data + ", " + "timestamp=" + timestamp + ", " + "creatorUid=" + creatorUid + ", " + "keywords=" + keywords + "]";
        }
    
    }
    public static class MissionAddDetails<T> extends Mission.MissionAdd<T> {
        private UidDetails uidDetails;
    
        public MissionAddDetails() {
        }
    
        public UidDetails getUidDetails() {
            return uidDetails;
        }
    
        public void setUidDetails(UidDetails uidDetails) {
            this.uidDetails = uidDetails;
        }
    
    
        @Override
        public String toString() {
            return "MissionAddDetails [" + "uidDetails=" + uidDetails + "]";
        }
    
    }
}
