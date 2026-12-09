package example;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;
import tak.server.plugins.MessageReceiverBase;
import tak.server.plugins.TakServerPlugin;

@TakServerPlugin(name = "Broken", description = "Fails on start")
public class BrokenPlugin extends MessageReceiverBase {
    @Override
    public void start() {
        throw new IllegalStateException("broken on purpose");
    }

    @Override
    public void stop() {
    }

    @Override
    public void onMessage(Message message) {
    }
}
