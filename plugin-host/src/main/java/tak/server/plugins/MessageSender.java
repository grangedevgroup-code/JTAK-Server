package tak.server.plugins;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;

/** A plugin that sends TAK messages. */
public interface MessageSender extends Sender<Message> {
}
