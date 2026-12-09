package org.jtak.net;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;

/** Feeds arbitrary datagrams to the STUN and TURN parser, which must never crash, hang or run out of memory. */
class TurnFuzzTest {

    @FuzzTest(maxDuration = "30s")
    void stunMessage(FuzzedDataProvider data) {
        try {
            Turn.Msg m = Turn.parse(data.consumeRemainingAsBytes());
            if (m != null) {
                m.get(Turn.A_USERNAME);
                m.get(Turn.A_XOR_MAPPED);
            }
        } catch (RuntimeException rejected) {
            // Bad datagrams are dropped by the listener.
        }
    }
}
