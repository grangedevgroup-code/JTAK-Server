package org.jtak.core;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The names and addresses of links to other servers. */
class LinkAddressTest {
    @Test
    void addressesGetTheUsualPortAndKind() {
        Map<String, Links.Target> addresses = Map.of(
                "tls://tak.example", new Links.Target("tls", "tak.example", 8089),
                " SSL://tak.example:9000 ", new Links.Target("tls", "tak.example", 9000),
                "tcp://tak.example", new Links.Target("tcp", "tak.example", 8087),
                "stcp://[2001:db8::1]:8087", new Links.Target("tcp", "2001:db8::1", 8087));
        addresses.forEach((url, target) -> assertEquals(target, Links.target(url), url));
    }

    @Test
    void namesBecomeShortFileNames() {
        assertEquals("north-base", Links.slug("  North / Base! "));
        assertEquals("", Links.slug(null));
        assertEquals("", Links.slug("///"));
        assertEquals("a".repeat(39), Links.slug("a".repeat(39) + "-long-tail"), "a cut name ends in punctuation");
    }
}
