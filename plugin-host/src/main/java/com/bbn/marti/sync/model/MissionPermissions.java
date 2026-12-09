package com.bbn.marti.sync.model;

import java.io.Serializable;
import java.util.*;

/** The MissionPermissions model with the public API plugins compile against. */
public class MissionPermissions  {

    public MissionPermissions() {
    }

    private Set<MissionPermission> permissions = new TreeSet<>();

    public MissionPermissions(Set<MissionPermission> permissions) {
        this.permissions = permissions;
    }

}
