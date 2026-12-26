package org.jtak.core;

import java.time.Duration;

/** Gives tests of other packages access to the timing of cluster links. */
public final class ClusterTestAccess {
    private ClusterTestAccess() {
    }

    /** Makes every wait of later links as short as this. */
    public static void waitOnly(Cluster cluster, Duration wait) {
        cluster.waits = new Cluster.Waits(wait, wait, wait, wait);
    }
}
