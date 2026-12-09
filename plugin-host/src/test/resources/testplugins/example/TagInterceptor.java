package example;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;
import tak.server.plugins.MessageInterceptor;
import tak.server.plugins.MessageSenderBase;
import tak.server.plugins.TakServerPlugin;

@TakServerPlugin(name = "Tagger", description = "Drops hostile markers and tags callsigns")
public class TagInterceptor extends MessageSenderBase implements MessageInterceptor {
    @Override
    public void start() {
    }

    @Override
    public void stop() {
    }

    @Override
    public Message intercept(Message message) {
        var e = message.getPayload().getCotEvent();
        if (e.getType().startsWith("a-h-")) {
            return null;
        }
        if (!e.getDetail().hasContact()) {
            return message;
        }
        Message.Builder b = message.toBuilder();
        var c = b.getPayloadBuilder().getCotEventBuilder().getDetailBuilder().getContactBuilder();
        c.setCallsign(c.getCallsign() + " [tagged]");
        return b.build();
    }
}
