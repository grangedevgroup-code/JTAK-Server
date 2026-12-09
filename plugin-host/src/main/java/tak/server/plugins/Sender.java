package tak.server.plugins;

/** A plugin that sends messages into the server. */
public interface Sender<T> extends PluginLifecycle {
    void send(T message);

    void send(T message, String feedUuid);
}
