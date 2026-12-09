package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The MissionChange model with the public API plugins compile against. */
public class MissionChange implements Serializable, Comparable<MissionChange> {
    private static final long serialVersionUID = 1L;

    private Long id;
    private com.bbn.marti.remote.sync.MissionChangeType type;
    private String contentHash;
    private Date timestamp;
    private Date serverTime;
    private Mission mission;
    private String missionName;
    private UUID missionGuid;
    private boolean isFederatedChange;
    private String contentUid;
    private UidDetails uidDetails;
    private Resource contentResource;
    private Resource tempResource;
    private LogEntry tempLogEntry;
    private String creatorUid;
    private String externalDataUid;
    private String externalDataName;
    private String externalDataTool;
    private String externalDataToken;
    private String externalDataNotes;
    private String missionFeedUid;
    private MissionFeed missionFeed;
    private String mapLayerUid;
    private com.bbn.marti.maplayer.model.MapLayer mapLayer;
    private ExternalMissionData tempExternalData;
    private ExternalMissionData externalMissionData;
    private String xmlContentForNotification;

    public MissionChange() {
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public com.bbn.marti.remote.sync.MissionChangeType getType() {
        return type;
    }

    public void setType(com.bbn.marti.remote.sync.MissionChangeType type) {
        this.type = type;
    }

    public String getContentHash() {
        return contentHash;
    }

    public void setContentHash(String contentHash) {
        this.contentHash = contentHash;
    }

    public Date getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(Date timestamp) {
        this.timestamp = timestamp;
    }

    public Date getServerTime() {
        return serverTime;
    }

    public void setServerTime(Date serverTime) {
        this.serverTime = serverTime;
    }

    public Mission getMission() {
        return mission;
    }

    public void setMission(Mission mission) {
        this.mission = mission;
    }

    public String getMissionName() {
        return missionName;
    }

    public void setMissionName(String missionName) {
        this.missionName = missionName;
    }

    public UUID getMissionGuid() {
        return missionGuid;
    }

    public void setMissionGuid(UUID missionGuid) {
        this.missionGuid = missionGuid;
    }

    public boolean getIsFederatedChange() {
        return isFederatedChange;
    }

    public void setIsFederatedChange(boolean isFederatedChange) {
        this.isFederatedChange = isFederatedChange;
    }

    public String getContentUid() {
        return contentUid;
    }

    public void setContentUid(String contentUid) {
        this.contentUid = contentUid;
    }

    public UidDetails getUidDetails() {
        return uidDetails;
    }

    public void setUidDetails(UidDetails uidDetails) {
        this.uidDetails = uidDetails;
    }

    public Resource getContentResource() {
        return contentResource;
    }

    public void setContentResource(Resource contentResource) {
        this.contentResource = contentResource;
    }

    public Resource getTempResource() {
        return tempResource;
    }

    public void setTempResource(Resource tempResource) {
        this.tempResource = tempResource;
    }

    public LogEntry getTempLogEntry() {
        return tempLogEntry;
    }

    public void setTempLogEntry(LogEntry tempLogEntry) {
        this.tempLogEntry = tempLogEntry;
    }

    public String getCreatorUid() {
        return creatorUid;
    }

    public void setCreatorUid(String creatorUid) {
        this.creatorUid = creatorUid;
    }

    public String getExternalDataUid() {
        return externalDataUid;
    }

    public void setExternalDataUid(String externalDataUid) {
        this.externalDataUid = externalDataUid;
    }

    public String getExternalDataName() {
        return externalDataName;
    }

    public void setExternalDataName(String externalDataName) {
        this.externalDataName = externalDataName;
    }

    public String getExternalDataTool() {
        return externalDataTool;
    }

    public void setExternalDataTool(String externalDataTool) {
        this.externalDataTool = externalDataTool;
    }

    public String getExternalDataToken() {
        return externalDataToken;
    }

    public void setExternalDataToken(String externalDataToken) {
        this.externalDataToken = externalDataToken;
    }

    public String getExternalDataNotes() {
        return externalDataNotes;
    }

    public void setExternalDataNotes(String externalDataNotes) {
        this.externalDataNotes = externalDataNotes;
    }

    public String getMissionFeedUid() {
        return missionFeedUid;
    }

    public void setMissionFeedUid(String missionFeedUid) {
        this.missionFeedUid = missionFeedUid;
    }

    public MissionFeed getMissionFeed() {
        return missionFeed;
    }

    public void setMissionFeed(MissionFeed missionFeed) {
        this.missionFeed = missionFeed;
    }

    public String getMapLayerUid() {
        return mapLayerUid;
    }

    public void setMapLayerUid(String mapLayerUid) {
        this.mapLayerUid = mapLayerUid;
    }

    public com.bbn.marti.maplayer.model.MapLayer getMapLayer() {
        return mapLayer;
    }

    public void setMapLayer(com.bbn.marti.maplayer.model.MapLayer mapLayer) {
        this.mapLayer = mapLayer;
    }

    public ExternalMissionData getTempExternalData() {
        return tempExternalData;
    }

    public void setTempExternalData(ExternalMissionData tempExternalData) {
        this.tempExternalData = tempExternalData;
    }

    public ExternalMissionData getExternalMissionData() {
        return externalMissionData;
    }

    public void setExternalMissionData(ExternalMissionData externalMissionData) {
        this.externalMissionData = externalMissionData;
    }

    public String getXmlContentForNotification() {
        return xmlContentForNotification;
    }

    public void setXmlContentForNotification(String xmlContentForNotification) {
        this.xmlContentForNotification = xmlContentForNotification;
    }

    public MissionChange(com.bbn.marti.remote.sync.MissionChangeType type, Mission mission, String hash, String uid) {
        this.type = type;
        this.mission = mission;
        this.contentHash = hash;
        this.contentUid = uid;
        this.timestamp = new Date();
    }

    public MissionChange(com.bbn.marti.remote.sync.MissionChangeType type, Mission mission) {
        this(type, mission, null, null);
    }

    @Override
    public int compareTo(MissionChange o) {
        return Objects.compare(timestamp, o.timestamp, Comparator.nullsFirst(Comparator.naturalOrder()));
    }

    @Override
    public String toString() {
        return "MissionChange [type=" + type + ", hash=" + contentHash + ", uid=" + contentUid + "]";
    }

}
