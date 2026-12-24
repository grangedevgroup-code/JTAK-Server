package org.jtak.auth;

import org.jtak.Config;
import org.jtak.pki.Der;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LdapTest {
    private static final String SERVICE = "cn=service,dc=example,dc=org";
    private static final String PASSWORD = "Ldap-pass-2026";

    @TempDir
    private Path dir;
    private final Config config = new Config();
    private DirectoryServer server;
    private Ldap ldap;

    @BeforeEach
    void start() throws IOException {
        server = new DirectoryServer();
        server.add("alice", "cn=TAK_Red,ou=g,dc=example,dc=org", "cn=Mail,ou=g,dc=example,dc=org", "ou=NoName,dc=example,dc=org", "broken");
        server.add("boss", "cn=TAK_ROLE_ADMIN,dc=example,dc=org");
        server.add("plain");
        config.ldapUrls = List.of("ldap://127.0.0.1:" + server.port());
        config.ldapBindDn = SERVICE;
        config.ldapBindPassword = PASSWORD;
        config.ldapUserBase = "dc=example,dc=org";
        config.ldapGroupPrefix = "TAK_";
        config.defaultGroups = List.of("Everyone");
        ldap = new Ldap(() -> config);
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
    }

    @Test
    void peopleSignInWithTheirDirectoryPasswordAndGroups() {
        Identity alice = ldap.authenticate("alice", PASSWORD);
        assertEquals(Set.of("Red"), alice.inGroups());
        assertFalse(alice.admin());
        assertEquals("ldap", alice.via());
        assertTrue(ldap.authenticate("boss", PASSWORD).admin());
        assertEquals(Set.of("Everyone"), ldap.authenticate("plain", PASSWORD).inGroups());
        assertNull(ldap.authenticate("alice", "wrong"));
        assertNull(ldap.authenticate("nobody", PASSWORD));
        config.ldapGroupPrefix = "";
        assertEquals(Set.of("TAK_Red", "Mail"), ldap.authenticate("alice", PASSWORD).inGroups());
    }

    @Test
    void namesCannotChangeTheSearch() {
        for (String name : List.of("*", "al*", "alice)(uid=*", "(alice)", "a\\6cice", "alice\0")) {
            assertNull(ldap.authenticate(name, PASSWORD), name + " signed in");
        }
        assertEquals("\\2a\\28\\29\\5c\\00", Ldap.filterEscape("*()\\\0"));
        server.twins = true;
        assertNull(ldap.authenticate("alice", PASSWORD), "two matching accounts were taken for one");
    }

    @Test
    void referralsFromActiveDirectoryAreSkipped() {
        server.referral = true;
        assertNotNull(ldap.authenticate("alice", PASSWORD));
        assertNull(ldap.lookup("nobody"));
        assertEquals("", ldap.problem());
    }

    @Test
    void lookupsAreRememberedWhileTheDirectoryIsDown() throws Exception {
        assertEquals("certificate", ldap.lookup("alice").via());
        int asked = server.searches.get();
        assertNotNull(ldap.lookup("ALICE"));
        assertEquals(asked, server.searches.get(), "the answer was not remembered");
        assertNull(ldap.lookup(""));
        server.close();
        assertNotNull(ldap.lookup("alice"));
        assertThrows(Ldap.UnavailableException.class, () -> ldap.lookup("boss"));
        assertNull(ldap.authenticate("alice", PASSWORD));
        assertFalse(ldap.problem().isEmpty());
        ldap.forget();
        assertThrows(Ldap.UnavailableException.class, () -> ldap.lookup("alice"));
        config.ldapUrls = List.of();
        assertNull(ldap.lookup("alice"));
        assertNull(ldap.authenticate("alice", PASSWORD));
    }

    @Test
    void aWrongServiceAccountIsReported() {
        config.ldapBindPassword = "wrong";
        assertTrue(ldap.problem().contains("49"), ldap.problem());
        assertNull(ldap.authenticate("alice", PASSWORD));
    }

    @Test
    void theUserDirectoryAsksLdapSafely() throws Exception {
        try (Directory users = new Directory(dir, () -> config)) {
            users.putUser("plain", "Local-pass-2026", false, List.of("Local"), List.of("Local"));
            assertEquals(Set.of("Local"), users.authenticate("plain", "Local-pass-2026").inGroups());
            assertNull(users.authenticate("plain", PASSWORD), "a local account was opened with the directory password");
            assertNotNull(users.authenticate("alice", PASSWORD));
            server.anonymousBinds = true;
            assertNull(users.authenticate("alice", ""), "an empty password signed in");
            assertTrue(users.isTaken("alice"));
            assertFalse(users.isTaken("nobody"));
            assertEquals(Set.of("Red"), users.signedIn("alice", "session").inGroups());
            server.remove("alice");
            ldap.forget();
            users.ldap().forget();
            assertNull(users.signedIn("alice", "session"), "a removed account stayed signed in");
            server.close();
            assertTrue(users.isTaken("somebody"), "an unknown name was free while the directory was down");
            assertNull(users.signedIn("somebody", "session"));
        }
    }

    /** A directory server that answers the bind and search requests this client sends. */
    private static final class DirectoryServer implements AutoCloseable {
        private static final int BIND = 0x60;
        private static final int BIND_ANSWER = 0x61;
        private static final int SEARCH = 0x63;
        private static final int ENTRY = 0x64;
        private static final int SEARCH_DONE = 0x65;
        private static final int REFERENCE = 0x73;
        private static final int INVALID_CREDENTIALS = 49;

        final AtomicInteger searches = new AtomicInteger();
        volatile boolean twins;
        volatile boolean referral;
        volatile boolean anonymousBinds;
        private final Map<String, List<String>> people = new ConcurrentHashMap<>();
        private final List<Socket> open = java.util.Collections.synchronizedList(new ArrayList<>());
        private final ServerSocket listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        private final Thread accepting;

        DirectoryServer() throws IOException {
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

        int port() {
            return listener.getLocalPort();
        }

        void add(String name, String... groups) {
            people.put(name, List.of(groups));
        }

        void remove(String name) {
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
}
