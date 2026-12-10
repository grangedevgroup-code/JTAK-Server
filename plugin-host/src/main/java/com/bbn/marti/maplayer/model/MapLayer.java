package com.bbn.marti.maplayer.model;

import java.io.Serializable;
import java.util.*;

/** The MapLayer model with the public API plugins compile against. */
public class MapLayer implements Serializable, Comparable<MapLayer> {
    private static final long serialVersionUID = 1L;

    private Long id;
    private String name;
    private String description;
    private String type;
    private String url;
    private String uid;
    private String creatorUid;
    private Date createTime;
    private Date modifiedTime;
    private boolean enabled;
    private boolean defaultLayer;
    private Integer minZoom;
    private Integer maxZoom;
    private String tileType;
    private String serverParts;
    private String backgroundColor;
    private String tileUpdate;
    private boolean ignoreErrors;
    private boolean invertYCoordinate;
    private Double north;
    private Double south;
    private Double east;
    private Double west;
    private String additionalParameters;
    private String coordinateSystem;
    private String layers;
    private String version;
    private Integer opacity;
    private String path;
    private String after;
    private com.bbn.marti.sync.model.Mission mission;

    public MapLayer() {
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

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getUid() {
        return uid;
    }

    public void setUid(String uid) {
        this.uid = uid;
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

    public Date getModifiedTime() {
        return modifiedTime;
    }

    public void setModifiedTime(Date modifiedTime) {
        this.modifiedTime = modifiedTime;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isDefaultLayer() {
        return defaultLayer;
    }

    public void setDefaultLayer(boolean defaultLayer) {
        this.defaultLayer = defaultLayer;
    }

    public Integer getMinZoom() {
        return minZoom;
    }

    public void setMinZoom(Integer minZoom) {
        this.minZoom = minZoom;
    }

    public Integer getMaxZoom() {
        return maxZoom;
    }

    public void setMaxZoom(Integer maxZoom) {
        this.maxZoom = maxZoom;
    }

    public String getTileType() {
        return tileType;
    }

    public void setTileType(String tileType) {
        this.tileType = tileType;
    }

    public String getServerParts() {
        return serverParts;
    }

    public void setServerParts(String serverParts) {
        this.serverParts = serverParts;
    }

    public String getBackgroundColor() {
        return backgroundColor;
    }

    public void setBackgroundColor(String backgroundColor) {
        this.backgroundColor = backgroundColor;
    }

    public String getTileUpdate() {
        return tileUpdate;
    }

    public void setTileUpdate(String tileUpdate) {
        this.tileUpdate = tileUpdate;
    }

    public boolean isIgnoreErrors() {
        return ignoreErrors;
    }

    public void setIgnoreErrors(boolean ignoreErrors) {
        this.ignoreErrors = ignoreErrors;
    }

    public boolean isInvertYCoordinate() {
        return invertYCoordinate;
    }

    public void setInvertYCoordinate(boolean invertYCoordinate) {
        this.invertYCoordinate = invertYCoordinate;
    }

    public Double getNorth() {
        return north;
    }

    public void setNorth(Double north) {
        this.north = north;
    }

    public Double getSouth() {
        return south;
    }

    public void setSouth(Double south) {
        this.south = south;
    }

    public Double getEast() {
        return east;
    }

    public void setEast(Double east) {
        this.east = east;
    }

    public Double getWest() {
        return west;
    }

    public void setWest(Double west) {
        this.west = west;
    }

    public String getAdditionalParameters() {
        return additionalParameters;
    }

    public void setAdditionalParameters(String additionalParameters) {
        this.additionalParameters = additionalParameters;
    }

    public String getCoordinateSystem() {
        return coordinateSystem;
    }

    public void setCoordinateSystem(String coordinateSystem) {
        this.coordinateSystem = coordinateSystem;
    }

    public String getLayers() {
        return layers;
    }

    public void setLayers(String layers) {
        this.layers = layers;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public Integer getOpacity() {
        return opacity;
    }

    public void setOpacity(Integer opacity) {
        this.opacity = opacity;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getAfter() {
        return after;
    }

    public void setAfter(String after) {
        this.after = after;
    }

    public com.bbn.marti.sync.model.Mission getMission() {
        return mission;
    }

    public void setMission(com.bbn.marti.sync.model.Mission mission) {
        this.mission = mission;
    }


    @Override
    public int hashCode() {
        return Objects.hash(id, name, description, type, url, uid);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof MapLayer x
                && Objects.equals(id, x.id)
                && Objects.equals(name, x.name)
                && Objects.equals(description, x.description)
                && Objects.equals(type, x.type)
                && Objects.equals(url, x.url)
                && Objects.equals(uid, x.uid);
    }

    @Override
    public int compareTo(MapLayer o) {
        return toString().compareTo(o.toString());
    }

    @Override
    public String toString() {
        return "MapLayer ["
                + "id="
                + id
                + ", "
                + "name="
                + name
                + ", "
                + "description="
                + description
                + ", "
                + "type="
                + type
                + ", "
                + "url="
                + url
                + ", "
                + "uid="
                + uid
                + "]";
    }

}
