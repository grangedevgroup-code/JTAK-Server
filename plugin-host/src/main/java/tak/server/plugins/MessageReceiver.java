package tak.server.plugins;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;

/** A plugin that receives TAK messages. */
public interface MessageReceiver extends Receiver<Message> {
}
