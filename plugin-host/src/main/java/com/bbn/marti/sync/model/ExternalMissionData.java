package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The ExternalMissionData model with the public API plugins compile against. */
public class ExternalMissionData implements Serializable, Comparable<ExternalMissionData> {
    private static final long serialVersionUID = 1L;

    private String id;
    private String name;
    private String tool;
    private String urlData;
    private String urlDisplay;
    private String notes;
    private Mission mission;

    public ExternalMissionData() {
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getTool() {
        return tool;
    }

    public void setTool(String tool) {
        this.tool = tool;
    }

    public String getUrlData() {
        return urlData;
    }

    public void setUrlData(String urlData) {
        this.urlData = urlData;
    }

    public String getUrlDisplay() {
        return urlDisplay;
    }

    public void setUrlDisplay(String urlDisplay) {
        this.urlDisplay = urlDisplay;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
    }

    public Mission getMission() {
        return mission;
    }

    public void setMission(Mission mission) {
        this.mission = mission;
    }

    public ExternalMissionData(String name, String tool, String urlData, String urlView, String notes) {
        this.name = name;
        this.tool = tool;
        this.urlData = urlData;
        this.urlDisplay = urlView;
        this.notes = notes;
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, name, tool, urlData, urlDisplay, notes);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ExternalMissionData x
                && Objects.equals(id, x.id)
                && Objects.equals(name, x.name)
                && Objects.equals(tool, x.tool)
                && Objects.equals(urlData, x.urlData)
                && Objects.equals(urlDisplay, x.urlDisplay)
                && Objects.equals(notes, x.notes);
    }

    @Override
    public int compareTo(ExternalMissionData o) {
        return toString().compareTo(o.toString());
    }

    @Override
    public String toString() {
        return "ExternalMissionData ["
                + "id="
                + id
                + ", "
                + "name="
                + name
                + ", "
                + "tool="
                + tool
                + ", "
                + "urlData="
                + urlData
                + ", "
                + "urlDisplay="
                + urlDisplay
                + ", "
                + "notes="
                + notes
                + "]";
    }

}
