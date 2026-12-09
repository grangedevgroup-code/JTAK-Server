package example;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;
import tak.server.plugins.MessageSenderReceiverBase;
import tak.server.plugins.PluginResponse;
import tak.server.plugins.TakServerPlugin;
import tak.server.plugins.TakServerPluginVersion;

import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

@TakServerPlugin(name = "Echo", description = "Answers each friendly position with a marker")
@TakServerPluginVersion(major = 1, minor = 2, patch = 3)
public class EchoPlugin extends MessageSenderReceiverBase {
    private final AtomicInteger seen = new AtomicInteger();
    private String prefix = "ECHO-";

    @Override
    public void start() {
        Object p = config.getProperty("echo.prefix");
        if (p != null) {
            prefix = String.valueOf(p);
        }
    }

    @Override
    public void stop() {
    }

    @Override
    public void onMessage(Message message) {
        var e = message.getPayload().getCotEvent();
        if (!e.getType().startsWith("a-f-G") || e.getUid().startsWith(prefix)) {
            return;
        }
        seen.incrementAndGet();
        String xml = "<event version=\"2.0\" uid=\"" + prefix + e.getUid() + "\" type=\"a-u-G\" how=\"m-g\" time=\"2026-01-01T00:00:00Z\""
                + " start=\"2026-01-01T00:00:00Z\" stale=\"2099-01-01T00:00:00Z\"><point lat=\"" + e.getLat() + "\" lon=\"" + e.getLon()
                + "\" hae=\"0\" ce=\"9999999\" le=\"9999999\"/><detail><contact callsign=\"echo of " + e.getDetail().getContact().getCallsign()
                + "\"/></detail></event>";
        try {
            Message out = getConverter().cotStringToDataMessage(xml, new HashSet<>(message.getGroupsList()), "echo");
            send(out);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Override
    public PluginResponse onRequestData(Map<String, String> params, String accept) {
        return new PluginResponse("{\"seen\":" + seen.get() + ",\"q\":\"" + params.getOrDefault("q", "") + "\"}", "application/json");
    }

    @Override
    public PluginResponse onSubmitDataWithResult(Map<String, String> params, String data, String contentType) {
        return new PluginResponse(data.toUpperCase(), "text/plain");
    }
}
