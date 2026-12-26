package org.jtak.core;

/** Lets tests outside this package shorten the time a link waits. */
public final class LinkTestAccess {
    private LinkTestAccess() {
    }

    public static void readTimeout(Links links, int millis) {
        links.readTimeoutMs = millis;
    }
}
