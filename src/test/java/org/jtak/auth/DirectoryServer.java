package org.jtak.auth;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jtak.pki.Der;

/** A directory server that answers the bind and search requests this client sends. */
public final class DirectoryServer implements AutoCloseable {
    private static final int BIND = 0x60;
    private static final int BIND_ANSWER = 0x61;
    private static final int SEARCH = 0x63;
    private static final int ENTRY = 0x64;
    private static final int SEARCH_DONE = 0x65;
    private static final int REFERENCE = 0x73;
    private static final int INVALID_CREDENTIALS = 49;

    /** The account the server under test searches with. */
    public static final String SERVICE = "cn=service,dc=example,dc=org";
    /** The password of every account. */
    public static final String PASSWORD = "Live-pass-2026";

    final AtomicInteger searches = new AtomicInteger();
    volatile boolean twins;
    volatile boolean referral;
    volatile boolean anonymousBinds;
    /** What happens while the server under test waits for the answer to a search. */
    public volatile Runnable duringSearch = () -> { };
    private final Map<String, List<String>> people = new ConcurrentHashMap<>();
    private final List<Socket> open = java.util.Collections.synchronizedList(new ArrayList<>());
    private final ServerSocket listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    private final Thread accepting;

    public DirectoryServer() throws IOException {
        accepting = Thread.ofVirtual().start(() -> {
            while (!listener.isClosed()) {
                try {
                    Socket s = listener.accept();
                    open.add(s);
                    Thread.ofVirtual().start(() -> serve(s));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    public int port() {
        return listener.getLocalPort();
    }

    public void add(String name, String... groups) {
        people.put(name, List.of(groups));
    }

    public void remove(String name) {
        people.remove(name);
    }

    @Override
    public void close() throws IOException {
        listener.close();
        try {
            accepting.join();
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
        for (Socket s : List.copyOf(open)) {
            s.close();
        }
    }

    private void serve(Socket s) {
        try (s; DataInputStream in = new DataInputStream(s.getInputStream())) {
            while (true) {
                Der.Node message = Der.read(readMessage(in));
                byte[] id = message.children().get(0).encoded();
                Der.Node request = message.children().get(1);
                List<byte[]> answers = switch (request.tag()) {
                    case BIND -> List.of(result(BIND_ANSWER, bind(request)));
                    case SEARCH -> search(request);
                    default -> List.of();
                };
                for (byte[] a : answers) {
                    s.getOutputStream().write(Der.seq(id, a));
                }
            }
        } catch (IOException e) {
            // The client closed its connection.
            open.remove(s);
        }
    }

    private static byte[] readMessage(DataInputStream in) throws IOException {
        int tag = in.readUnsignedByte();
        int length = in.readUnsignedByte();
        if (length > 0x7f) {
            int bytes = length & 0x7f;
            length = 0;
            for (int i = 0; i < bytes; i++) {
                length = length << 8 | in.readUnsignedByte();
            }
        }
        byte[] body = new byte[length];
        in.readFully(body);
        return Der.tlv(tag, body);
    }

    private int bind(Der.Node request) {
        String dn = text(request.children().get(1));
        String password = text(request.children().get(2));
        boolean known = dn.equals(SERVICE) || people.keySet().stream().anyMatch(n -> dn.equals(entryName(n)));
        boolean accepted = known && password.equals(PASSWORD) || anonymousBinds && password.isEmpty();
        return accepted ? 0 : INVALID_CREDENTIALS;
    }

    private List<byte[]> search(Der.Node request) {
        searches.incrementAndGet();
        duringSearch.run();
        String wanted = text(request.children().get(6).children().get(1));
        List<byte[]> out = new ArrayList<>();
        List<String> groups = people.get(wanted);
        if (groups != null) {
            out.add(entry(entryName(wanted), groups));
            if (twins) {
                out.add(entry(entryName(wanted) + ",ou=other", groups));
            }
        }
        if (referral) {
            out.add(Der.tlv(REFERENCE, Der.octets("ldap://other.example.org/dc=example".getBytes(StandardCharsets.UTF_8))));
        }
        out.add(result(SEARCH_DONE, 0));
        return out;
    }

    private static byte[] entry(String dn, List<String> groups) {
        byte[][] values = groups.stream().map(DirectoryServer::octets).toArray(byte[][]::new);
        byte[] attribute = Der.seq(octets("memberOf"), Der.set(values));
        return Der.tlv(ENTRY, Der.concat(octets(dn), groups.isEmpty() ? Der.seq() : Der.seq(attribute)));
    }

    private static byte[] result(int tag, int code) {
        return Der.tlv(tag, Der.concat(Der.tlv(0x0a, new byte[] {(byte) code}), octets(""), octets("")));
    }

    private static byte[] octets(String s) {
        return Der.octets(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String entryName(String name) {
        return "uid=" + name + ",dc=example,dc=org";
    }

    private static String text(Der.Node n) {
        return new String(n.value(), StandardCharsets.UTF_8);
    }
}
