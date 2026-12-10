package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The UidDetails model with the public API plugins compile against. */
public class UidDetails implements Serializable {
    private static final long serialVersionUID = 1L;

    public String type;
    public String callsign;
    public String title;
    public String iconsetPath;
    public String color;
    public List<String> attachments;
    public String name;
    public String category;
    public Location location;

    public UidDetails() {
    }


    @Override
    public int hashCode() {
        return Objects.hash(type, callsign, title, iconsetPath, color, attachments, name, category, location);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof UidDetails x
                && Objects.equals(type, x.type)
                && Objects.equals(callsign, x.callsign)
                && Objects.equals(title, x.title)
                && Objects.equals(iconsetPath, x.iconsetPath)
                && Objects.equals(color, x.color)
                && Objects.equals(attachments, x.attachments)
                && Objects.equals(name, x.name)
                && Objects.equals(category, x.category)
                && Objects.equals(location, x.location);
    }

    @Override
    public String toString() {
        return "UidDetails ["
                + "type="
                + type
                + ", "
                + "callsign="
                + callsign
                + ", "
                + "title="
                + title
                + ", "
                + "iconsetPath="
                + iconsetPath
                + ", "
                + "color="
                + color
                + ", "
                + "attachments="
                + attachments
                + ", "
                + "name="
                + name
                + ", "
                + "category="
                + category
                + ", "
                + "location="
                + location
                + "]";
    }

}
