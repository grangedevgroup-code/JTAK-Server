package tak.server.plugins;

/** Lets a plugin ask the plugin manager to stop it. */
public interface PluginSelfStopApi {
    void pluginSelfStop(String pluginName);
}
