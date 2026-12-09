package tak.server.plugins;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;

/** A plugin that both sends and receives TAK messages. */
public interface MessageSenderReceiver extends Sender<Message>, Receiver<Message> {
}
