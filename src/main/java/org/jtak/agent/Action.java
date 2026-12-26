package org.jtak.agent;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Everything the server and the command line may ask the control service to do. */
enum Action {
    RESTART, REBOOT, UPDATE, TAILSCALE_UP, TAILSCALE_DOWN, ZEROTIER_JOIN, ZEROTIER_LEAVE, VPN_STATUS, FIREWALL;

    static Action of(String name) {
        return Arrays.stream(values()).filter(a -> a.toString().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown action " + name));
    }

    static List<String> names() {
        return Arrays.stream(values()).map(Action::toString).toList();
    }

    /** The name that requests use, such as tailscale-up. */
    @Override
    public String toString() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
