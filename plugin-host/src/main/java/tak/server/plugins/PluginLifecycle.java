package tak.server.plugins;

/** Start and stop calls every plugin gets from the plugin manager. */
public interface PluginLifecycle extends PluginDataApi {
    void start();

    void stop();

    void internalStart();

    void internalStop();

    PluginInfo getPluginInfo();

    void setPluginInfo(PluginInfo pluginInfo);

    void selfStop();
}
