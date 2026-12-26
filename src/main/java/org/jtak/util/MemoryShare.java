package org.jtak.util;

/** How the memory of the server is divided among what devices can make it keep, which leaves a part of it for the work itself. */
public final class MemoryShare {
    /** For the buffers and encryption of open connections. */
    public static final int CONNECTIONS_PERCENT = 28;
    /** For the newest event of every object, which is also kept on disk. */
    public static final int LATEST_EVENTS_PERCENT = 12;
    /** For everything on its way to devices, browsers and other servers. */
    public static final int ON_ITS_WAY_PERCENT = 10;
    /** For the last position of every connected device. */
    public static final int POSITIONS_PERCENT = 3;
    /** For chat messages that have not arrived yet. */
    public static final int WAITING_CHATS_PERCENT = 3;
    /** For emergency alerts that are repeated until somebody ends them. */
    public static final int ALERTS_PERCENT = 2;
    /** For messages and requests that are being received or handled. */
    public static final int REQUESTS_PERCENT = 20;
    /** The most that a single XML document may take. */
    public static final int ONE_DOCUMENT_PERCENT = 5;
    /** For the newest pictures of live video, which browsers start with. */
    public static final int LIVE_VIDEO_PERCENT = 7;

    private static final int WHOLE_PERCENT = 100;

    private MemoryShare() {
    }

    public static long bytes(int percent) {
        return of(Runtime.getRuntime().maxMemory(), percent);
    }

    public static long of(long memory, int percent) {
        return memory / WHOLE_PERCENT * percent;
    }
}
