package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The MissionPermission model with the public API plugins compile against. */
public class MissionPermission implements Serializable, Comparable<MissionPermission> {
    private static final long serialVersionUID = 1L;

    private Long id;
    private MissionPermission.Permission permission;

    public MissionPermission() {
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public MissionPermission.Permission getPermission() {
        return permission;
    }

    public void setPermission(MissionPermission.Permission permission) {
        this.permission = permission;
    }

    public MissionPermission(Permission permission) {
        this.permission = permission;
    }

    public MissionPermission(String permission) {
        this.permission = Permission.valueOf(permission);
    }

    @Override
    public int compareTo(MissionPermission o) {
        return String.valueOf(permission).compareTo(String.valueOf(o.permission));
    }

    @Override
    public String toString() {
        return String.valueOf(permission);
    }

    public static enum Permission {
        MISSION_READ,
        MISSION_WRITE,
        MISSION_DELETE,
        MISSION_SET_ROLE,
        MISSION_SET_PASSWORD,
        MISSION_UPDATE_GROUPS,
        MISSION_MANAGE_FEEDS,
        MISSION_MANAGE_LAYERS
    }
}
