package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The MissionFeed model with the public API plugins compile against. */
public class MissionFeed implements Serializable, Comparable<MissionFeed> {
    private static final long serialVersionUID = 1L;

    private String uid;
    private String dataFeedUid;
    private String name;
    private String filterPolygon;
    private String filterCotTypesSerialized;
    private List<String> filterCotTypes = new ArrayList<>();
    private String filterCallsign;
    private Mission mission;

    public MissionFeed() {
    }

    public String getUid() {
        return uid;
    }

    public void setUid(String uid) {
        this.uid = uid;
    }

    public String getDataFeedUid() {
        return dataFeedUid;
    }

    public void setDataFeedUid(String dataFeedUid) {
        this.dataFeedUid = dataFeedUid;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getFilterPolygon() {
        return filterPolygon;
    }

    public void setFilterPolygon(String filterPolygon) {
        this.filterPolygon = filterPolygon;
    }

    public String getFilterCotTypesSerialized() {
        return filterCotTypesSerialized;
    }

    public void setFilterCotTypesSerialized(String filterCotTypesSerialized) {
        this.filterCotTypesSerialized = filterCotTypesSerialized;
    }

    public List<String> getFilterCotTypes() {
        return filterCotTypes;
    }

    public void setFilterCotTypes(List<String> filterCotTypes) {
        this.filterCotTypes = filterCotTypes;
    }

    public String getFilterCallsign() {
        return filterCallsign;
    }

    public void setFilterCallsign(String filterCallsign) {
        this.filterCallsign = filterCallsign;
    }

    public Mission getMission() {
        return mission;
    }

    public void setMission(Mission mission) {
        this.mission = mission;
    }


    @Override
    public int hashCode() {
        return Objects.hash(uid, dataFeedUid, name, filterPolygon, filterCotTypesSerialized, filterCotTypes);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof MissionFeed x
                && Objects.equals(uid, x.uid)
                && Objects.equals(dataFeedUid, x.dataFeedUid)
                && Objects.equals(name, x.name)
                && Objects.equals(filterPolygon, x.filterPolygon)
                && Objects.equals(filterCotTypesSerialized, x.filterCotTypesSerialized)
                && Objects.equals(filterCotTypes, x.filterCotTypes);
    }

    @Override
    public int compareTo(MissionFeed o) {
        return toString().compareTo(o.toString());
    }

    @Override
    public String toString() {
        return "MissionFeed ["
                + "uid="
                + uid
                + ", "
                + "dataFeedUid="
                + dataFeedUid
                + ", "
                + "name="
                + name
                + ", "
                + "filterPolygon="
                + filterPolygon
                + ", "
                + "filterCotTypesSerialized="
                + filterCotTypesSerialized
                + ", "
                + "filterCotTypes="
                + filterCotTypes
                + "]";
    }

}
