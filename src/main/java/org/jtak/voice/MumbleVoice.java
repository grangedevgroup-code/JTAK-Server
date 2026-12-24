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

import static org.jtak.voice.MumbleProtocol.*;

/** Passes voice between users, over UDP where it works and the TCP tunnel otherwise. */
final class MumbleVoice {
    private static final long UDP_CLEAN_INTERVAL_MS = 60_000;
    private static final int SERVER_LOOPBACK_TARGET = 31;
    private static final int UDP_PACKET_BYTES = 2048;
    // A server list ping is four zero bytes followed by an 8-byte value to echo back.
    private static final int UDP_PING_BYTES = 12;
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
        if (data.length < 2) {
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
        Thread.ofVirtual().name("voice-udp").start(() -> {
            byte[] buf = new byte[UDP_PACKET_BYTES];
            Map<SocketAddress, Mumble.User> byAddr = new HashMap<>();
            long lastClean = System.currentTimeMillis();
            while (!socket.isClosed()) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(p);
                } catch (IOException e) {
                    if (socket.isClosed()) {
                        return;
                    }
                    continue;
                }
                byte[] pkt = Arrays.copyOf(p.getData(), p.getLength());
                SocketAddress from = p.getSocketAddress();
                if (pkt.length == UDP_PING_BYTES && pkt[0] == 0 && pkt[1] == 0 && pkt[2] == 0 && pkt[3] == 0) {
                    int count;
                    synchronized (server) {
                        count = server.users.size();
                    }
                    java.nio.ByteBuffer r = java.nio.ByteBuffer.allocate(24);
                    r.putInt(SERVER_VERSION).put(pkt, 4, 8).putInt(count).putInt(server.maxUsers).putInt(MAX_BANDWIDTH_BPS);
                    try {
                        socket.send(new DatagramPacket(r.array(), 24, from));
                    } catch (IOException e) {
                        Mumble.LOG.finest("voice ping reply failed: " + e.getMessage());
                    }
                    continue;
                }
                if (System.currentTimeMillis() - lastClean > UDP_CLEAN_INTERVAL_MS) {
                    byAddr.values().removeIf(x -> x.closed.get());
                    lastClean = System.currentTimeMillis();
                }
                Mumble.User u = byAddr.get(from);
                byte[] plain = null;
                if (u != null) {
                    if (u.closed.get()) {
                        byAddr.remove(from);
                        u = null;
                    } else {
                        plain = u.crypt.decrypt(pkt);
                        if (plain == null) {
                            continue;
                        }
                    }
                }
                if (u == null) {
                    List<Mumble.User> cands = new ArrayList<>();
                    InetAddress ip = ((InetSocketAddress) from).getAddress();
                    synchronized (server) {
                        for (Mumble.User o : server.users.values()) {
                            if (o.remoteIp.equals(ip) && o.crypt != null) {
                                cands.add(o);
                            }
                        }
                    }
                    for (Mumble.User o : cands) {
                        byte[] d = o.crypt.decrypt(pkt);
                        if (d != null) {
                            u = o;
                            plain = d;
                            break;
                        }
                    }
                    if (u == null) {
                        continue;
                    }
                    byAddr.put(from, u);
                }
                u.udpAddr = from;
                if (plain.length > 0) {
                    voice(u, plain);
                }
            }
        });
    }
}
