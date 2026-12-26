package org.jtak.core;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.net.ConnectionGuard;
import org.jtak.util.Json;
import org.jtak.voice.Mumble;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who may join the voice server. */
class VoiceSignInTest {
    private static final String PASSWORD = "Voice-pass-2026";

    @Test
    void visitorsJoinOnlyWhereThatIsAllowed(@TempDir Path dir) throws Exception {
        Config config = new Config();
        try (Directory directory = new Directory(dir, () -> config)) {
            directory.putUser("ann", PASSWORD, true, List.of("Blue"), List.of("Blue"));
            Voice voice = new Voice(() -> config, directory, () -> null, ConnectionGuard.uncapped());
            for (String none : new String[] {null, ""}) {
                config.voice = Map.of();
                assertNull(voice.check("visitor", none, ""));
                config.voice = Json.map("anonymous", true);
                assertNull(voice.check("ANN", none, ""), "a visitor used the name of an account");
                Mumble.Identity visitor = voice.check("visitor", none, "");
                assertEquals(Set.of(config.anonymousGroup), visitor.groups());
                assertFalse(visitor.admin());
            }
            assertNull(voice.check("ann", "wrong", ""));
            Mumble.Identity ann = voice.check("ann", PASSWORD, "");
            assertNotNull(ann);
            assertTrue(ann.admin() && ann.groups().contains("Blue") && ann.unchanged().getAsBoolean());
            directory.setPassword("ann", PASSWORD + "-new");
            assertFalse(ann.unchanged().getAsBoolean());
            voice.apply();
            voice.apply();
            config.voice = Json.map("port", 0);
            voice.apply();
            assertFalse(voice.running(), "a voice server without a certificate or port was started");
            assertFalse(voice.kick(1, "ann"));
            for (int port : new int[] {-1, 0, 70_000}) {
                config.voice = Json.map("port", port);
                assertEquals(0, voice.configuredPort());
            }
            assertEquals("localhost", voice.status("").get("address"));
            voice.close();
        }
    }

    @Test
    void aVisitorCannotUseTheNameOfADirectoryUser(@TempDir Path dir) throws Exception {
        Config config = new Config();
        config.voice = Json.map("anonymous", true);
        try (org.jtak.auth.DirectoryServer people = new org.jtak.auth.DirectoryServer(); Directory directory = new Directory(dir, () -> config);
                Voice voice = new Voice(() -> config, directory, () -> null, ConnectionGuard.uncapped())) {
            people.add("alice", "Blue");
            config.ldapUrls = List.of("ldap://127.0.0.1:" + people.port());
            config.ldapBindDn = org.jtak.auth.DirectoryServer.SERVICE;
            config.ldapBindPassword = org.jtak.auth.DirectoryServer.PASSWORD;
            config.ldapUserBase = "dc=example,dc=org";
            assertNull(voice.check("alice", "", ""));
            assertNotNull(voice.check("visitor", "", ""));
        }
    }

    @Test
    void voiceStartsOnceItsPortIsFree(@TempDir Path dir) throws Exception {
        Config config = new Config();
        config.bind = "127.0.0.1";
        java.security.cert.X509Certificate authority = org.jtak.pki.CertAuthority.loadOrCreate(dir.resolve("ca"), "Voice", "Test", 2048).cert();
        javax.net.ssl.SSLContext tls = org.jtak.net.Tls.withoutCertificate(List.of(authority));
        try (Directory directory = new Directory(dir, () -> config); Voice voice = new Voice(() -> config, directory, () -> tls, ConnectionGuard.uncapped())) {
            try (java.net.ServerSocket busy = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                config.voice = Json.map("enabled", true, "port", busy.getLocalPort());
                voice.apply();
                assertFalse(voice.running());
            }
            voice.apply();
            assertTrue(voice.running(), "voice stayed off after its port became free");
        }
    }

    @Test
    void voiceOverUdpGoesOnWhenTheSettingsChange(@TempDir Path dir) throws Exception {
        Config config = new Config();
        config.bind = "127.0.0.1";
        int port = org.jtak.TestPorts.free();
        java.security.cert.X509Certificate authority = org.jtak.pki.CertAuthority.loadOrCreate(dir.resolve("ca"), "Voice", "Test", 2048).cert();
        javax.net.ssl.SSLContext tls = org.jtak.net.Tls.withoutCertificate(List.of(authority));
        try (Directory directory = new Directory(dir, () -> config); DatagramSocket phone = new DatagramSocket(0, InetAddress.getLoopbackAddress());
                org.jtak.util.KeptLog log = new org.jtak.util.KeptLog(Mumble.class); Voice voice = new Voice(() -> config, directory, () -> tls, ConnectionGuard.uncapped())) {
            phone.setSoTimeout(5000);
            byte[] ping = {0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8};
            for (int i = 0; i < 20; i++) {
                config.voice = Json.map("port", port, "welcome", "change " + i);
                voice.apply();
                assertTrue(voice.running());
                assertFalse(log.has("voice UDP unavailable"), "voice lost its UDP port after change " + i);
            }
            phone.send(new DatagramPacket(ping, ping.length, InetAddress.getLoopbackAddress(), port));
            DatagramPacket answer = new DatagramPacket(new byte[64], 64);
            phone.receive(answer);
            assertEquals(24, answer.getLength());
        }
    }
}
