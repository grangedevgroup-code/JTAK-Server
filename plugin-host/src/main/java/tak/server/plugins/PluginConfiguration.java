package tak.server.plugins;

import com.fasterxml.jackson.core.exc.StreamReadException;
import com.fasterxml.jackson.databind.DatabindException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.jtak.pluginhost.Host;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A plugin's settings, read from conf/plugins/CLASSNAME.yaml. */
public class PluginConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(PluginConfiguration.class);
    private static final List<String> RESERVED = List.of("server", "tak", "system");

    private final Path file;
    private final Map<String, Object> values;

    public PluginConfiguration() {
        this.file = null;
        this.values = new LinkedHashMap<>();
    }

    public PluginConfiguration(Class<?> clazz) {
        this.file = Host.configFile(clazz.getName());
        this.values = read(file);
    }

    /** The whole YAML file as a map, including the keys the server keeps for itself. */
    public static Map<String, Object> readAll(Path f) {
        try {
            if (!Files.exists(f)) {
                Files.createDirectories(f.getParent());
                Files.createFile(f);
            }
            try (InputStream in = Files.newInputStream(f)) {
                Object o = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    m.forEach((k, v) -> out.put(String.valueOf(k), v));
                    return out;
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.error("could not read plugin configuration {}: {}", f, e.getMessage());
        }
        return new LinkedHashMap<>();
    }

    private static Map<String, Object> read(Path f) {
        Map<String, Object> m = readAll(f);
        RESERVED.forEach(m::remove);
        return m;
    }

    /** A value by dotted path, such as feed.url, or null. */
    public Object getProperty(String key) {
        Object cur = values;
        for (String part : key.split("\\.")) {
            if (!(cur instanceof Map<?, ?> m)) {
                LOG.error("No such property: {}", key);
                return null;
            }
            cur = m.get(part);
        }
        return cur;
    }

    public boolean containsProperty(String property) {
        return getProperty(property) != null;
    }

    /** Every key, nested ones as dotted paths. */
    public List<String> getProperties() {
        List<String> out = new ArrayList<>();
        walk("", values, out);
        return out;
    }

    private static void walk(String prefix, Map<?, ?> m, List<String> out) {
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = prefix + e.getKey();
            out.add(k);
            if (e.getValue() instanceof Map<?, ?> sub) {
                walk(k + ".", sub, out);
            }
        }
    }

    public PluginConfiguration reloadPluginConfiguration(Class<?> pluginClazz) {
        return new PluginConfiguration(pluginClazz);
    }

    public <T> T parseConfigToObject(Class<T> objectType) throws DatabindException, IOException, StreamReadException {
        ObjectMapper mapper = new ObjectMapper(new YAMLFactory());
        mapper.configure(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY, true);
        return parseConfigToObject(objectType, mapper);
    }

    /** Reads the configuration file with the caller's mapper, so its settings and modules apply. */
    public <T> T parseConfigToObject(Class<T> objectType, ObjectMapper customMapper)
            throws DatabindException, IOException, StreamReadException {
        if (file == null) {
            throw new IOException("this configuration has no file");
        }
        return customMapper.readValue(file.toFile(), objectType);
    }
}
