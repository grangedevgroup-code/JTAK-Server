package tak.server.plugins;

/** The base class of plugins that receive messages. */
public abstract class MessageReceiverBase extends PluginBase implements MessageReceiver {
    public MessageReceiverBase() throws ReservedConfigurationException {
    }
}
