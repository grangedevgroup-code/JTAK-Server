package org.jtak.api;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import org.jtak.http.Response;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Large reports are stored a few at a time. */
class ReportSlotsTest {
    private static final Duration SHORT = Duration.ofMillis(20);

    @Test
    void aReportIsRefusedWhileEverySlotIsTaken() throws Exception {
        Semaphore slots = new Semaphore(1);
        Response outer = CiTrapRoutes.inSlot(slots, SHORT, () -> {
            try {
                return CiTrapRoutes.inSlot(slots, SHORT, () -> Response.text(200, "stored without a slot"));
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        });
        assertEquals(503, outer.status);
        assertEquals(200, CiTrapRoutes.inSlot(slots, SHORT, () -> Response.text(200, "stored")).status);
    }

    @Test
    void aReportThatCannotBeStoredGivesItsSlotBack() {
        Semaphore slots = new Semaphore(1);
        assertThrows(IOException.class, () -> CiTrapRoutes.inSlot(slots, SHORT, () -> {
            throw new IOException("disk full");
        }));
        assertEquals(1, slots.availablePermits());
    }
}
