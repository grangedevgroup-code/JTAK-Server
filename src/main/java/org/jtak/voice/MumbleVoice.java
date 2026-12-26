package org.jtak.voice;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jtak.util.Failures;

import static org.jtak.voice.MumbleProtocol.*;

/** Passes voice between users, over UDP where it works and the TCP tunnel otherwise. */
final class MumbleVoice {
    static final int SERVER_LOOPBACK_TARGET = 31;
    private static final int UDP_PACKET_BYTES = 2048;
    // A server list ping is four zero bytes followed by an 8-byte value to echo back.
    private static final int UDP_PING_BYTES = 12;
    private static final int PING_ANSWER_BYTES = 24;
    private final Mumble server;

    MumbleVoice(Mumble server) {
        this.server = server;
    }

    /** Appends a Mumble voice varint, which differs from the protobuf one. */
    static void appendVarint(java.io.ByteArrayOutputStream b, long v) {
        if (v < 0x80) {
            b.write((int) v);
        } else if (v < 0x4000) {
            b.write((int) (v >>> 8) | 0x80);
            b.write((int) v);
        } else if (v < 0x200000) {
            b.write((int) (v >>> 16) | 0xc0);
            b.write((int) (v >>> 8));
            b.write((int) v);
        } else if (v < 0x10000000) {
            b.write((int) (v >>> 24) | 0xe0);
            b.write((int) (v >>> 16));
            b.write((int) (v >>> 8));
            b.write((int) v);
        } else {
            b.write(0xf0);
            b.write((int) (v >>> 24));
            b.write((int) (v >>> 16));
            b.write((int) (v >>> 8));
            b.write((int) v);
        }
    }

    record Dest(Mumble.User user, int flag) {
    }

    void voice(Mumble.User u, byte[] data) {
        if (data.length < 2 || data.length > MAX_VOICE_BYTES) {
            return;
        }
        int kind = (data[0] & 0xff) >>> 5;
        int tgt = data[0] & 0x1f;
        if (kind == 1) {
            u.sendVoice(data);
            return;
        }
        List<Dest> dests = new ArrayList<>();
        synchronized (server) {
            if (u.mute || u.selfMute) {
                return;
            }
            Set<Mumble.User> seen = new HashSet<>(Set.of(u));
            java.util.function.BiConsumer<Mumble.User, Integer> add = (o, flag) -> {
                if (!seen.contains(o) && !o.deaf && !o.selfDeaf) {
                    seen.add(o);
                    dests.add(new Dest(o, flag));
                }
            };
            if (tgt == SERVER_LOOPBACK_TARGET) {
                dests.add(new Dest(u, 0));
            } else if (tgt == 0) {
                Mumble.Chan c = server.channels.get(u.channel);
                if (c != null && server.canEnter(u, c)) {
                    for (Mumble.User o : server.users.values()) {
                        if (o.channel == u.channel || o.listening.contains(u.channel)) {
                            add.accept(o, 0);
                        }
                    }
                }
            } else {
                Mumble.Target t = u.targets.get(tgt);
                if (t != null) {
                    for (int sid : t.sessions()) {
                        Mumble.User o = server.users.get(sid);
                        if (o != null) {
                            add.accept(o, 2);
                        }
                    }
                    Set<Integer> chans = new HashSet<>();
                    for (int cid : t.channels()) {
                        Mumble.Chan c = server.channels.get(cid);
                        if (c != null) {
                            if (t.children()) {
                                server.channelTree(cid, chans);
                            } else {
                                chans.add(cid);
                            }
                        }
                    }
                    chans.removeIf(cid -> !server.canEnter(u, server.channels.get(cid)));
                    for (Mumble.User o : server.users.values()) {
                        if (chans.contains(o.channel)) {
                            add.accept(o, 1);
                        }
                    }
                }
            }
        }
        if (dests.isEmpty()) {
            return;
        }
        server.voicePackets.incrementAndGet();
        for (Dest d : dests) {
            java.io.ByteArrayOutputStream pkt = new java.io.ByteArrayOutputStream(UDP_PACKET_BYTES);
            pkt.write(kind << 5 | d.flag);
            appendVarint(pkt, u.session);
            pkt.write(data, 1, data.length - 1);
            d.user.sendVoice(pkt.toByteArray());
        }
    }

    /** Receives encrypted voice and pings over UDP, matching each sender to a signed-in user by address and key. */
    public void listenUdp(DatagramSocket socket) {
        server.udp = socket;
        Map<SocketAddress, Mumble.User> byAddress = new HashMap<>();
        server.udpReader = Thread.ofVirtual().name("voice-udp").start(() -> org.jtak.net.Datagrams.serve(socket, UDP_PACKET_BYTES, "the voice port",
                p -> receive(socket, byAddress, p.getSocketAddress(), Arrays.copyOf(p.getData(), p.getLength()))));
    }

    private void receive(DatagramSocket socket, Map<SocketAddress, Mumble.User> byAddress, SocketAddress from, byte[] packet) {
        if (packet.length == UDP_PING_BYTES && packet[0] == 0 && packet[1] == 0 && packet[2] == 0 && packet[3] == 0) {
            answerPing(socket, from, packet);
            return;
        }
        Mumble.User known = byAddress.get(from);
        if (known != null && known.closed.get()) {
            byAddress.remove(from);
            known = null;
        }
        for (Mumble.User u : known == null ? usersAt(((InetSocketAddress) from).getAddress()) : List.of(known)) {
            byte[] plain = u.crypt.decrypt(packet);
            if (plain == null) {
                continue;
            }
            if (known == null) {
                byAddress.values().removeIf(other -> other.closed.get());
                byAddress.put(from, u);
            }
            u.udpAddr = from;
            if (plain.length > 0) {
                voice(u, plain);
            }
            return;
        }
    }

    private void answerPing(DatagramSocket socket, SocketAddress from, byte[] ping) {
        int count;
        synchronized (server) {
            count = server.users.size();
        }
        java.nio.ByteBuffer answer = java.nio.ByteBuffer.allocate(PING_ANSWER_BYTES);
        answer.putInt(SERVER_VERSION).put(ping, 4, 8).putInt(count).putInt(server.maxUsers).putInt(MAX_BANDWIDTH_BPS);
        try {
            socket.send(new DatagramPacket(answer.array(), PING_ANSWER_BYTES, from));
        } catch (IOException e) {
            Mumble.LOG.finest("voice ping reply failed: " + Failures.reason(e));
        }
    }

    private List<Mumble.User> usersAt(InetAddress address) {
        synchronized (server) {
            return server.users.values().stream().filter(u -> u.remoteIp.equals(address)).toList();
        }
    }
}
