package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The MissionRole model with the public API plugins compile against. */
public class MissionRole implements Serializable, Comparable<MissionRole> {
    private static final long serialVersionUID = 1L;

    private Long id;
    private MissionRole.Role role;
    private Set<MissionPermission> missionPermissions = new TreeSet<>();
    private boolean usingMissionDefault;

    public MissionRole() {
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public MissionRole.Role getRole() {
        return role;
    }

    public void setRole(MissionRole.Role role) {
        this.role = role;
    }

    public Set<MissionPermission> getMissionPermissions() {
        return missionPermissions;
    }

    public void setMissionPermissions(Set<MissionPermission> missionPermissions) {
        this.missionPermissions = missionPermissions;
    }

    public boolean isUsingMissionDefault() {
        return usingMissionDefault;
    }

    public void setUsingMissionDefault(boolean usingMissionDefault) {
        this.usingMissionDefault = usingMissionDefault;
    }

    public MissionPermissions getMissionPermissionsXml() {
        return null;
    }

    public Set<String> getPermissions() {
        return null;
    }

    public static final Role defaultRole = Role.MISSION_SUBSCRIBER;

    public MissionRole(Role role) {
        this.role = role;
    }

    public MissionRole(String role) {
        this.role = Role.valueOf(role);
    }

    public boolean hasPermission(MissionPermission.Permission p) {
        if (role == null) {
            return false;
        }
        return switch (role) {
            case MISSION_OWNER -> true;
            case MISSION_SUBSCRIBER ->
                    p == MissionPermission.Permission.MISSION_READ
                            || p == MissionPermission.Permission.MISSION_WRITE;
            case MISSION_READONLY_SUBSCRIBER -> p == MissionPermission.Permission.MISSION_READ;
        };
    }

    public boolean hasAllPermissions(MissionRole other) {
        for (MissionPermission.Permission p : MissionPermission.Permission.values()) {
            if (other.hasPermission(p) && !hasPermission(p)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int compareTo(MissionRole o) {
        return String.valueOf(role).compareTo(String.valueOf(o.role));
    }

    @Override
    public String toString() {
        return String.valueOf(role);
    }

    public static enum Role {
        MISSION_OWNER, MISSION_SUBSCRIBER, MISSION_READONLY_SUBSCRIBER
    }
}
