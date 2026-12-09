package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The MinimalMissionFeed model with the public API plugins compile against. */
public class MinimalMissionFeed implements Serializable {
    private static final long serialVersionUID = 1L;

    private String missionName;
    private String filterPolygon;
    private List<String> filterCotTypes = new ArrayList<>();
    private UUID missionGuid;

    public MinimalMissionFeed() {
    }

    public String getMissionName() {
        return missionName;
    }

    public void setMissionName(String missionName) {
        this.missionName = missionName;
    }

    public String getFilterPolygon() {
        return filterPolygon;
    }

    public void setFilterPolygon(String filterPolygon) {
        this.filterPolygon = filterPolygon;
    }

    public List<String> getFilterCotTypes() {
        return filterCotTypes;
    }

    public void setFilterCotTypes(List<String> filterCotTypes) {
        this.filterCotTypes = filterCotTypes;
    }

    public UUID getMissionGuid() {
        return missionGuid;
    }

    public void setMissionGuid(UUID missionGuid) {
        this.missionGuid = missionGuid;
    }


    @Override
    public String toString() {
        return "MinimalMissionFeed [" + "missionName=" + missionName + ", " + "filterPolygon=" + filterPolygon + ", " + "filterCotTypes=" + filterCotTypes + ", " + "missionGuid=" + missionGuid + "]";
    }

}
