package tak.server.plugins;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;

/** A plugin that intercepts TAK messages. */
public interface MessageInterceptor extends Interceptor<Message> {
}
