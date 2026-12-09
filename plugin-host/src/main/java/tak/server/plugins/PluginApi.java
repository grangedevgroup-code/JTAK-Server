package tak.server.plugins;

/** Lets the plugin manager tell the server how many interceptors are running. */
public interface PluginApi {
    void addInterceptorPluginsActive(int n);
}
