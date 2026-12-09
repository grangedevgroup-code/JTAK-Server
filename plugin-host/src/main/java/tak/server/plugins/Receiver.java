package tak.server.plugins;

/** A plugin that receives every message the server routes. */
public interface Receiver<T> extends PluginLifecycle {
    void onMessage(T message);
}
