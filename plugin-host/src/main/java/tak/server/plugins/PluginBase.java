package tak.server.plugins;

import org.jtak.pluginhost.Host;

/** The common part of every plugin: its settings, its info and the server APIs it may use. */
public abstract class PluginBase implements PluginLifecycle {
    protected PluginConfiguration config;
    protected PluginInfo pluginInfo;
    protected SystemInfoApi systemInfoApi;
    protected PluginMissionApi pluginMissionApi;
    protected PluginFileApi pluginFileApi;
    protected PluginCoreConfigApi coreConfigApi;

    public PluginBase() throws ReservedConfigurationException {
        this.config = createPluginConfiguration();
        this.systemInfoApi = Host.systemInfo();
        this.pluginMissionApi = Host.missions();
        this.pluginFileApi = Host.files();
        this.coreConfigApi = Host.coreConfig();
    }

    @Override
    public final void internalStart() {
        start();
    }

    @Override
    public final void internalStop() {
        stop();
    }

    @Override
    public final PluginInfo getPluginInfo() {
        return pluginInfo;
    }

    @Override
    public final void setPluginInfo(PluginInfo pluginInfo) {
        this.pluginInfo = pluginInfo;
    }

    @Override
    public final void selfStop() {
        Host.selfStop().pluginSelfStop(getClass().getName());
    }

    public PluginConfiguration createPluginConfiguration() {
        return new PluginConfiguration(getClass());
    }

    public void updatePluginConfiguration() {
        this.config = createPluginConfiguration();
    }
}
