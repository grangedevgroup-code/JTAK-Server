package tak.server.plugins;

/** A plugin that sees each message before delivery and may change or drop it. */
public interface Interceptor<T> extends PluginLifecycle {
    T intercept(T message);

    void send(T message);

    void send(T message, String feedUuid);
}
