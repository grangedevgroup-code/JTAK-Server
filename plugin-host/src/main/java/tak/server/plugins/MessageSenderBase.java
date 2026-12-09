package tak.server.plugins;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;
import org.jtak.pluginhost.Host;
import tak.server.plugins.messaging.MessageConverter;

/** The base class of plugins that send messages. */
public abstract class MessageSenderBase extends PluginBase implements MessageSender {
    public MessageSenderBase() throws ReservedConfigurationException {
    }

    protected MessageConverter getConverter() {
        return Host.converter();
    }

    protected PluginDataFeedApi getPluginDataFeedApi() {
        return Host.feeds();
    }

    @Override
    public void send(Message message) {
        Host.messenger().send(this, message, null);
    }

    @Override
    public void send(Message message, String feedUuid) {
        Host.messenger().send(this, message, feedUuid);
    }
}
