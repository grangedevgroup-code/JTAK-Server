package tak.server.plugins;

/** A body and content type a plugin returns from its data API. */
public class PluginResponse {
    private String data;
    private String contentType;

    public PluginResponse() {
    }

    public PluginResponse(String data, String contentType) {
        this.data = data;
        this.contentType = contentType;
    }

    public String getData() {
        return data;
    }

    public void setData(String data) {
        this.data = data;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    @Override
    public String toString() {
        return "PluginResponse [contentType=" + contentType + ", data=" + data + "]";
    }
}
