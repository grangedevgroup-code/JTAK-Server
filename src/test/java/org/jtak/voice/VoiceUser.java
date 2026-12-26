package org.jtak.voice;

import java.io.DataOutputStream;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.jtak.net.Tls;

/** Someone who is signed in to the voice server and says nothing. */
public final class VoiceUser implements AutoCloseable {
    private final SSLSocket socket;

    public VoiceUser(int port, X509Certificate trusted, String user, String password) throws Exception {
        SSLContext context = Tls.withoutCertificate(List.of(trusted));
        socket = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port);
        send(MumbleProtocol.VERSION, new Pb.Buf().uint(1, 1 << 16 | 5 << 8).str(2, "test").toBytes());
        send(MumbleProtocol.AUTHENTICATE, new Pb.Buf().str(1, user).str(2, password).bool(5, true).toBytes());
    }

    /** Tells the server that this person muted the microphone, or also stopped listening. */
    public void mute(boolean isDeaf) throws IOException {
        send(MumbleProtocol.USER_STATE, new Pb.Buf().bool(9, true).bool(10, isDeaf).toBytes());
    }

    /** Announces a text message of this many bytes and sends only the first of them. */
    public void startText(int announced, int sent) throws IOException {
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeShort(MumbleProtocol.TEXT_MESSAGE);
        out.writeInt(announced);
        out.write(new byte[sent]);
        out.flush();
    }

    private void send(int type, byte[] payload) throws IOException {
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeShort(type);
        out.writeInt(payload.length);
        out.write(payload);
        out.flush();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
