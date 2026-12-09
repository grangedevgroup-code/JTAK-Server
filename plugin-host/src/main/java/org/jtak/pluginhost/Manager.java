package org.jtak.pluginhost;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tak.server.plugins.Interceptor;
import tak.server.plugins.PluginConfiguration;
import tak.server.plugins.PluginInfo;
import tak.server.plugins.PluginLifecycle;
import tak.server.plugins.Receiver;
import tak.server.plugins.Sender;
import tak.server.plugins.TakServerPlugin;
import tak.server.plugins.TakServerPluginVersion;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Finds official plugins in jar files, creates them and starts and stops them. */
public final class Manager {
    private static final Logger LOG = LoggerFactory.getLogger(Manager.class);

    /** One loaded plugin with its own message thread. */
    public static final class Loaded {
        public final Class<?> type;
        public final PluginInfo info;
        public volatile PluginLifecycle plugin;
        final ExecutorService worker;

        Loaded(Class<?> type, PluginInfo info) {
            this.type = type;
            this.info = info;
            this.worker = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "plugin-" + type.getSimpleName());
                t.setDaemon(true);
                return t;
            });
        }
    }

    private final List<Loaded> plugins = new CopyOnWriteArrayList<>();
    private final List<Runnable> changes = new CopyOnWriteArrayList<>();
    private ClassLoader loader = Manager.class.getClassLoader();

    public List<Loaded> all() {
        return Collections.unmodifiableList(plugins);
    }

    public void onChange(Runnable r) {
        changes.add(r);
    }

    /** Loads every plugin class from the jars in a folder. */
    public void load(Path lib) throws IOException {
        List<Path> jars = new ArrayList<>();
        if (Files.isDirectory(lib)) {
            try (var s = Files.list(lib)) {
                s.filter(p -> p.toString().toLowerCase().endsWith(".jar")).sorted().forEach(jars::add);
            }
        }
        ClassLoader own = Manager.class.getClassLoader();
        List<URL> missing = new ArrayList<>();
        for (Path jar : jars) {
            URL u = jar.toUri().toURL();
            if (!(own instanceof URLClassLoader ul) || !List.of(ul.getURLs()).contains(u)) {
                missing.add(u);
            }
        }
        loader = missing.isEmpty() ? own : new URLClassLoader("tak-plugins", missing.toArray(URL[]::new), own);
        for (Path jar : jars) {
            try (JarFile jf = new JarFile(jar.toFile())) {
                for (JarEntry e : Collections.list(jf.entries())) {
                    String n = e.getName();
                    if (!n.endsWith(".class") || n.contains("module-info") || n.startsWith("META-INF/")) {
                        continue;
                    }
                    String cn = n.substring(0, n.length() - 6).replace('/', '.');
                    if (isOwn(cn)) {
                        continue;
                    }
                    consider(cn);
                }
            }
        }
        LOG.info("found {} TAK Server plugin(s) in {}", plugins.size(), lib);
    }

    /** Whether a class resolves to the host's own copy, as SDK classes bundled into plugin jars do. */
    private boolean isOwn(String cn) {
        try {
            Class<?> c = Class.forName(cn, false, loader);
            var mine = Manager.class.getProtectionDomain().getCodeSource();
            return mine != null && mine.equals(c.getProtectionDomain().getCodeSource());
        } catch (Throwable t) {
            return false;
        }
    }

    private void consider(String cn) {
        Class<?> c;
        try {
            c = Class.forName(cn, false, loader);
        } catch (Throwable t) {
            return;
        }
        if (!PluginLifecycle.class.isAssignableFrom(c) || Modifier.isAbstract(c.getModifiers()) || c.isInterface()
                || c.getAnnotation(TakServerPlugin.class) == null) {
            return;
        }
        TakServerPlugin a = c.getAnnotation(TakServerPlugin.class);
        PluginInfo info = new PluginInfo();
        info.setId(UUID.randomUUID());
        info.setClassName(c.getName());
        info.setName(a.name().isEmpty() ? c.getSimpleName() : a.name());
        info.setDescription(a.description());
        info.setSender(Sender.class.isAssignableFrom(c) || Interceptor.class.isAssignableFrom(c));
        info.setReceiver(Receiver.class.isAssignableFrom(c));
        info.setInterceptor(Interceptor.class.isAssignableFrom(c));
        TakServerPluginVersion v = c.getAnnotation(TakServerPluginVersion.class);
        if (v != null && v.major() >= 0) {
            info.setVersion(v.major() + "." + Math.max(v.minor(), 0) + "." + Math.max(v.patch(), 0));
            info.setTag(v.tag());
        } else {
            info.setVersion("");
            info.setTag("");
        }
        Map<String, Object> sys = system(c.getName());
        info.setEnabled(!(sys.get("enable") instanceof Boolean b) || b);
        info.setArchiveEnabled(!(sys.get("archive") instanceof Boolean b) || b);
        plugins.add(new Loaded(c, info));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> system(String className) {
        Object s = PluginConfiguration.readAll(Host.configFile(className)).get("system");
        return s instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** Starts every enabled plugin. */
    public void startEnabled() {
        for (Loaded l : plugins) {
            if (l.info.isEnabled()) {
                start(l);
            }
        }
    }

    public Loaded find(String name) {
        for (Loaded l : plugins) {
            if (l.info.getClassName().equals(name) || l.info.getName().equals(name)) {
                return l;
            }
        }
        return null;
    }

    /** Creates the plugin if needed and calls its start on the plugin's thread. */
    public synchronized void start(Loaded l) {
        if (l.info.isStarted()) {
            return;
        }
        Thread.currentThread().setContextClassLoader(loader);
        try {
            if (l.plugin == null) {
                l.plugin = (PluginLifecycle) l.type.getDeclaredConstructor().newInstance();
                l.plugin.setPluginInfo(l.info);
            }
            PluginLifecycle p = l.plugin;
            l.worker.submit(() -> {
                Thread.currentThread().setContextClassLoader(loader);
                p.internalStart();
                return null;
            }).get();
            l.info.setStarted(true);
            l.info.setExceptionMessage(null);
            LOG.info("started {}", l.info.getClassName());
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            if (c.getCause() != null && c instanceof java.lang.reflect.InvocationTargetException) {
                c = c.getCause();
            }
            l.info.setExceptionMessage(c.toString());
            LOG.error("could not start {}: {}", l.info.getClassName(), c.toString());
        }
        changes.forEach(Runnable::run);
    }

    /** Calls the plugin's stop on its thread. */
    public synchronized void stop(Loaded l) {
        if (!l.info.isStarted() || l.plugin == null) {
            return;
        }
        PluginLifecycle p = l.plugin;
        try {
            l.worker.submit(() -> {
                p.internalStop();
                return null;
            }).get();
        } catch (Exception e) {
            l.info.setExceptionMessage(String.valueOf(e.getCause() == null ? e : e.getCause()));
        }
        l.info.setStarted(false);
        LOG.info("stopped {}", l.info.getClassName());
        changes.forEach(Runnable::run);
    }

    public void setEnabled(Loaded l, boolean on) {
        l.info.setEnabled(on);
        if (on) {
            start(l);
        } else {
            stop(l);
        }
    }

    public void stopAll() {
        for (Loaded l : plugins) {
            stop(l);
            l.worker.shutdownNow();
        }
    }

    public boolean anyStarted(Class<?> kind) {
        for (Loaded l : plugins) {
            if (l.info.isStarted() && kind.isInstance(l.plugin)) {
                return true;
            }
        }
        return false;
    }

    /** Hands a routed message to every started receiver on its own thread. */
    @SuppressWarnings("unchecked")
    public void deliver(Message m) {
        for (Loaded l : plugins) {
            if (l.info.isStarted() && l.plugin instanceof Receiver<?> r) {
                l.worker.execute(() -> {
                    try {
                        ((Receiver<Message>) r).onMessage(m);
                    } catch (Throwable t) {
                        LOG.warn("{} failed on a message: {}", l.info.getClassName(), t.toString());
                    }
                });
            }
        }
    }

    /** Runs the interceptors in order, returning the final message or null when one drops it. */
    @SuppressWarnings("unchecked")
    public Message intercept(Message m) {
        Message cur = m;
        for (Loaded l : plugins) {
            if (cur == null) {
                return null;
            }
            if (l.info.isStarted() && l.plugin instanceof Interceptor<?> i) {
                try {
                    cur = ((Interceptor<Message>) i).intercept(cur);
                } catch (Throwable t) {
                    LOG.warn("{} failed while intercepting: {}", l.info.getClassName(), t.toString());
                }
            }
        }
        return cur;
    }
}
