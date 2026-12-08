package org.jtak.api;

import org.jtak.cot.CotEvent;

import java.util.List;

/** Gives tests access to package helpers of the API layer. */
public final class ApiTestAccess {
    private ApiTestAccess() {
    }

    public static List<CotEvent> decode(byte[] data) {
        return StreamSocketRoutes.decode(data, 8 << 20);
    }
}
