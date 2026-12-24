package org.jtak.core;

import org.jtak.auth.Identity;

import java.util.Collection;
import java.util.Locale;

/** Names the accounts and devices that a direct message is for. */
public final class Readers {
    private static final String ACCOUNT = "account:";
    private static final String DEVICE = "device:";

    private Readers() {
    }

    static String account(Identity id) {
        return id == null || id.anonymous() ? "" : ACCOUNT + id.name().toLowerCase(Locale.ROOT);
    }

    static String device(String uid) {
        return uid.isEmpty() ? "" : DEVICE + uid;
    }

    /** True when the person is one of the readers, by account or by the web address their chats use. */
    public static boolean include(Collection<String> readers, Identity viewer) {
        return !viewer.anonymous() && (readers.contains(account(viewer)) || readers.contains(device(viewer.webUid())));
    }
}
