package org.jtak.fed;

/** Lets tests hand a program to a server without a second server. */
public final class RolAccess {
    private RolAccess() {
    }

    public static Rol.App appOf(Rol rol) {
        return rol.app;
    }
}
