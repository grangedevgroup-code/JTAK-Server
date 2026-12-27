package org.jtak;

/** Names of computers for tests. */
public final class TestHosts {
    private static final int LONGEST_NAME_PART = 63;
    /** A name no computer can have, which the system refuses at once instead of asking a name server. */
    public static final String UNKNOWN = "x".repeat(LONGEST_NAME_PART + 1) + ".invalid";

    private TestHosts() {
    }
}
