package org.jtak.auth;

import java.util.function.BooleanSupplier;

/** Who signed in to a connection, and whether that still holds, which a listener asks again once the server knows the connection. */
public record SignIn(String user, BooleanSupplier unchanged) {
    /** Someone who did not have to sign in. */
    public static final SignIn NOBODY = new SignIn("", () -> true);

    public boolean isCurrent() {
        return unchanged.getAsBoolean();
    }

    /** True when this user signed in before the last change to the account. */
    public boolean isOutdated(String name) {
        return user.equalsIgnoreCase(name) && !isCurrent();
    }
}
