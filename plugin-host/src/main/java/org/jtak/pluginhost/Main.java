package org.jtak.pluginhost;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/** Runs official TAK Server plugins as one JTAK server plugin. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("org.slf4j.simpleLogger.showDateTime", "false");
        System.setProperty("org.slf4j.simpleLogger.logFile", "System.out");
        Logger log = LoggerFactory.getLogger(Main.class);
        String url = env("JTAK_URL", "http://127.0.0.1:8080");
        String token = env("JTAK_TOKEN", "");
        if (token.isEmpty()) {
            log.error("JTAK_TOKEN is not set; register this host with: jtak plugin add tak-plugins --admin -- java -jar jtak-plugin-host.jar");
            System.exit(2);
        }
        Path home = Path.of(args.length > 0 ? args[0] : ".").toAbsolutePath().normalize();
        Jtak jtak = new Jtak(url, token);
        Manager manager = new Manager();
        Bridge bridge = new Bridge(jtak, manager);
        RestApis rest = new RestApis(jtak);
        Host.init(home.resolve("conf").resolve("plugins"), () -> url, rest, rest, rest, rest, bridge, name -> {
            Manager.Loaded l = manager.find(name);
            if (l != null) {
                Thread.ofVirtual().start(() -> manager.stop(l));
            }
        });
        manager.load(home.resolve("lib"));
        HttpApi http = new HttpApi(manager);
        String addr = env("JTAK_PLUGIN_HTTP", "");
        if (!addr.isEmpty()) {
            http.start(addr);
        }
        bridge.start();
        manager.startEnabled();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            manager.stopAll();
            bridge.close();
            http.stop();
        }));
        Thread.currentThread().join();
    }

    private static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? d : v;
    }
}
