package org.jtak.net;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

/** Asks the call relay for a relay with the user name and password a browser was given. */
public final class RelayClient {
    private static final int WAIT_MILLIS = 5000;
    private static final int PACKET_BYTES = 2048;
    private static final byte[] OVER_UDP = {17, 0, 0, 0};

    private RelayClient() {
    }

    /** Whether the relay on this port of this computer gives out a relay for the login. */
    public static boolean canRelay(int port, Map<String, Object> login) throws IOException {
        String user = String.valueOf(login.get("username"));
        byte[] key = Turn.longTermKey(user, "jtak", String.valueOf(login.get("credential")));
        try (DatagramSocket socket = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            socket.setSoTimeout(WAIT_MILLIS);
            byte[] nonce = ask(socket, port, user, key, new byte[0]).get(Turn.A_NONCE);
            return ask(socket, port, user, key, nonce).get(Turn.A_RELAYED) != null;
        }
    }

    private static Turn.Msg ask(DatagramSocket socket, int port, String user, byte[] key, byte[] nonce) throws IOException {
        byte[] request = new Turn.Builder(Turn.ALLOCATE, Turn.REQUEST, new byte[Turn.TXID_BYTES]).add(Turn.A_USERNAME, user.getBytes(StandardCharsets.UTF_8))
                .add(Turn.A_NONCE, nonce).add(Turn.A_TRANSPORT, OVER_UDP).integrity(key).fingerprint();
        socket.send(new DatagramPacket(request, request.length, InetAddress.getLoopbackAddress(), port));
        DatagramPacket answer = new DatagramPacket(new byte[PACKET_BYTES], PACKET_BYTES);
        socket.receive(answer);
        return Turn.parse(Arrays.copyOf(answer.getData(), answer.getLength()));
    }
}
