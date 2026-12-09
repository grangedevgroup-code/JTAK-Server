package org.jtak.fuzz;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import org.jtak.cot.CotEvent;
import org.jtak.fed.FedProto;
import org.jtak.proto.TakProto;
import org.jtak.util.Json;

/** Feeds untrusted network input to the parsers, which may reject it but must never crash, hang or run out of memory. */
class ParserFuzzTest {

    @FuzzTest(maxDuration = "30s")
    void cotXml(FuzzedDataProvider data) {
        try {
            CotEvent e = CotEvent.parse(data.consumeRemainingAsBytes());
            e.toXmlString();
        } catch (RuntimeException rejected) {
            // Malformed events are dropped by the stream readers.
        }
    }

    @FuzzTest(maxDuration = "30s")
    void takProtobuf(FuzzedDataProvider data) {
        try {
            TakProto.Message m = TakProto.decode(data.consumeRemainingAsBytes());
            if (m.event() != null) {
                TakProto.encodeEvent(m.event());
            }
        } catch (RuntimeException rejected) {
            // Malformed frames are dropped by the stream readers.
        }
    }

    @FuzzTest(maxDuration = "30s")
    void federationProtobuf(FuzzedDataProvider data) {
        try {
            FedProto.decode(data.consumeRemainingAsBytes());
        } catch (RuntimeException rejected) {
            // Malformed federation events end that message only.
        }
    }

    @FuzzTest(maxDuration = "30s")
    void json(FuzzedDataProvider data) {
        try {
            Json.parse(data.consumeRemainingAsString());
        } catch (RuntimeException rejected) {
            // Bad request bodies get a 400 answer.
        }
    }
}
