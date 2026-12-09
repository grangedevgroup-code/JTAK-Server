package org.jtak.pluginhost;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** Starts the host in one class loader holding both the SDK classes and the plugin jars, as the official server does. */
public final class Launcher {
    private Launcher() {
    }

    public static void main(String[] args) throws Exception {
        Path home = Path.of(args.length > 0 ? args[0] : ".").toAbsolutePath().normalize();
        List<URL> urls = new ArrayList<>();
        urls.add(Launcher.class.getProtectionDomain().getCodeSource().getLocation());
        Path lib = home.resolve("lib");
        if (Files.isDirectory(lib)) {
            try (Stream<Path> s = Files.list(lib)) {
                for (Path p : s.filter(p -> p.toString().toLowerCase().endsWith(".jar")).sorted().toList()) {
                    urls.add(p.toUri().toURL());
                }
            }
        }
        URLClassLoader loader = new URLClassLoader("tak-plugins", urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        loader.loadClass("org.jtak.pluginhost.Main").getMethod("main", String[].class).invoke(null, (Object) args);
    }
}
