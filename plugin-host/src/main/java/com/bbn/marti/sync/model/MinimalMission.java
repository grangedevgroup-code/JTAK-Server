package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The MinimalMission model with the public API plugins compile against. */
public class MinimalMission implements Serializable, Comparable<MinimalMission> {
    private static final long serialVersionUID = 1L;

    private String name;
    private String tool;
    private String boundingPolygon;
    private String bbox;
    private Long id;

    public MinimalMission() {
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

    public String getBoundingPolygon() {
        return boundingPolygon;
    }

    public void setBoundingPolygon(String boundingPolygon) {
        this.boundingPolygon = boundingPolygon;
    }

    public String getBbox() {
        return bbox;
    }

    public void setBbox(String bbox) {
        this.bbox = bbox;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }


    @Override
    public int hashCode() {
        return Objects.hash(name, tool, boundingPolygon, bbox, id);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof MinimalMission x
                && Objects.equals(name, x.name)
                && Objects.equals(tool, x.tool)
                && Objects.equals(boundingPolygon, x.boundingPolygon)
                && Objects.equals(bbox, x.bbox)
                && Objects.equals(id, x.id);
    }

    @Override
    public int compareTo(MinimalMission o) {
        return toString().compareTo(o.toString());
    }

    @Override
    public String toString() {
        return "MinimalMission [" + "name=" + name + ", " + "tool=" + tool + ", " + "boundingPolygon=" + boundingPolygon + ", " + "bbox=" + bbox + ", " + "id=" + id + "]";
    }

}
