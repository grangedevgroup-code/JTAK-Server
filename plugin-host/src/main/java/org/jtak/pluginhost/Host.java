package org.jtak.pluginhost;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;
import tak.server.plugins.PluginCoreConfigApi;
import tak.server.plugins.PluginDataFeedApi;
import tak.server.plugins.PluginFileApi;
import tak.server.plugins.PluginLifecycle;
import tak.server.plugins.PluginMissionApi;
import tak.server.plugins.PluginSelfStopApi;
import tak.server.plugins.SystemInfoApi;
import tak.server.plugins.messaging.MessageConverter;

import java.nio.file.Path;

/** The services the plugin host hands to plugins, set once at startup. */
public final class Host {
    /** Delivers a message a plugin sends. */
    public interface Messenger {
        void send(PluginLifecycle plugin, Message message, String feedUuid);
    }

    private static volatile Path configDir = Path.of("conf", "plugins");
    private static volatile SystemInfoApi systemInfo = () -> "";
    private static volatile PluginMissionApi missions;
    private static volatile PluginFileApi files;
    private static volatile PluginCoreConfigApi coreConfig;
    private static volatile PluginDataFeedApi feeds;
    private static volatile Messenger messenger = (p, m, f) -> {
        throw new IllegalStateException("the plugin host is not connected to a server");
    };
    private static volatile PluginSelfStopApi selfStop = name -> { };
    private static final MessageConverter CONVERTER = new MessageConverter();

    private Host() {
    }

    /** Wires the host services before any plugin is created. */
    public static void init(Path config, SystemInfoApi info, PluginMissionApi m, PluginFileApi f, PluginCoreConfigApi c,
            PluginDataFeedApi d, Messenger send, PluginSelfStopApi stop) {
        configDir = config;
        systemInfo = info;
        missions = m;
        files = f;
        coreConfig = c;
        feeds = d;
        messenger = send;
        selfStop = stop;
    }

    public static Path configFile(String className) {
        return configDir.resolve(className + ".yaml");
    }

    public static SystemInfoApi systemInfo() {
        return systemInfo;
    }

    public static PluginMissionApi missions() {
        return missions;
    }

    public static PluginFileApi files() {
        return files;
    }

    public static PluginCoreConfigApi coreConfig() {
        return coreConfig;
    }

    public static PluginDataFeedApi feeds() {
        return feeds;
    }

    public static Messenger messenger() {
        return messenger;
    }

    public static PluginSelfStopApi selfStop() {
        return selfStop;
    }

    public static MessageConverter converter() {
        return CONVERTER;
    }
}
