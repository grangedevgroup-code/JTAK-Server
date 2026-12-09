package tak.server.plugins;

import java.util.Objects;
import java.util.UUID;

/** What the plugin manager knows about one loaded plugin. */
public class PluginInfo {
    private String name;
    private String description;
    private String className;
    private UUID id;
    private boolean sender;
    private boolean receiver;
    private boolean interceptor;
    private String exceptionMessage;
    private boolean enabled;
    private boolean started;
    private boolean archiveEnabled;
    private String version;
    private String tag;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getClassName() {
        return className;
    }

    public void setClassName(String className) {
        this.className = className;
    }

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public boolean isSender() {
        return sender;
    }

    public void setSender(boolean isSender) {
        this.sender = isSender;
    }

    public boolean isReceiver() {
        return receiver;
    }

    public void setReceiver(boolean isReceiver) {
        this.receiver = isReceiver;
    }

    public String getExceptionMessage() {
        return exceptionMessage;
    }

    public void setExceptionMessage(String exceptionMessage) {
        this.exceptionMessage = exceptionMessage;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean isEnabled) {
        this.enabled = isEnabled;
    }

    public boolean isStarted() {
        return started;
    }

    public void setStarted(boolean isStarted) {
        this.started = isStarted;
    }

    public boolean isInterceptor() {
        return interceptor;
    }

    public void setInterceptor(boolean isInterceptor) {
        this.interceptor = isInterceptor;
    }

    public boolean isArchiveEnabled() {
        return archiveEnabled;
    }

    public void setArchiveEnabled(boolean archiveEnabled) {
        this.archiveEnabled = archiveEnabled;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getTag() {
        return tag;
    }

    public void setTag(String tag) {
        this.tag = tag;
    }

    @Override
    public int hashCode() {
        return Objects.hash(className, id);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof PluginInfo p && Objects.equals(className, p.className) && Objects.equals(id, p.id);
    }
}
