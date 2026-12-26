package org.jtak;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Stream;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MapTilesTest {
    private static final int TOO_BIG = (2 << 20) + 1;
    private static final Map<String, byte[]> PICTURES = new ConcurrentHashMap<>();
    private static final Queue<String> ASKED = new ConcurrentLinkedQueue<>();
    private static HttpServer source;
    private static String address;
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        source = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        source.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            ASKED.add(path);
            byte[] picture = PICTURES.get(path);
            x.getResponseHeaders().set("Content-Type", path.contains("page") ? "text/html" : "image/png");
            x.sendResponseHeaders(picture == null ? 404 : 200, picture == null ? -1 : picture.length);
            if (picture != null) {
                x.getResponseBody().write(picture);
            }
            x.close();
        });
        source.start();
        address = "http://127.0.0.1:" + source.getAddress().getPort();
        live = new LiveServer(c -> c.tileUrl = address + "/{s}/{g}/{z}/{x}/{y}/{-y}");
    }

    @AfterAll
    static void stop() {
        live.close();
        source.stop(0);
    }

    private static HttpResponse<byte[]> tile(String layer, String tile) throws Exception {
        return live.send(BLUE, "GET", "/api/tiles/" + layer + "/" + tile, null);
    }

    @Test
    void picturesAreKeptAndUsedWhileTheMapServerIsDown() throws Exception {
        byte[] first = {'1', '2', '3', '4', '5'};
        PICTURES.put("/a/3/4/5/10/5", first);
        HttpResponse<byte[]> got = tile("custom", "4/5/10.png");
        assertEquals(200, got.statusCode(), "asked for " + ASKED);
        assertArrayEquals(first, got.body());
        assertEquals("image/png", got.headers().firstValue("content-type").orElse(""));
        int asked = ASKED.size();
        assertArrayEquals(first, tile("custom", "4/5/10").body());
        assertEquals(asked, ASKED.size(), "a kept picture was fetched again");
        Path kept;
        try (Stream<Path> all = Files.walk(live.dir.resolve("tiles"))) {
            kept = all.filter(Files::isRegularFile).findFirst().orElseThrow();
        }
        Files.setLastModifiedTime(kept, FileTime.from(Instant.now().minus(Duration.ofDays(31))));
        PICTURES.remove("/a/3/4/5/10/5");
        assertArrayEquals(first, tile("custom", "4/5/10").body(), "an old picture was not used while the map server failed");
        PICTURES.put("/a/3/4/5/10/5", "RIFF\0\0\0\0WEBPVP8 ".getBytes(StandardCharsets.US_ASCII));
        assertEquals("image/webp", tile("custom", "4/5/10").headers().firstValue("content-type").orElse(""));
        PICTURES.put("/a/0/1/0/0/1", new byte[] {(byte) 0xff, (byte) 0xd8, 0, 0});
        assertEquals("image/jpeg", tile("custom", "1/0/0.jpg").headers().firstValue("content-type").orElse(""));
    }

    @Test
    void badAddressesAndAnswersAreRefused() throws Exception {
        for (String bad : List.of("a/0/0", "1/x/0", "1/0/0.gif", "20/0/0", "-1/0/0", "1/2/0", "1/0/2", "1/-1/0", "1/0/-1")) {
            live.expect(400, BLUE, "GET", "/api/tiles/custom/" + bad, null, "whole numbers");
        }
        live.expect(404, BLUE, "GET", "/api/tiles/none/1/0/0", null, "no such base map");
        live.expect(502, BLUE, "GET", "/api/tiles/custom/9/9/9", null, "could not be reached");
        PICTURES.put("/page/1/1/1", new byte[] {1});
        PICTURES.put("/big/1/1/1", new byte[TOO_BIG]);
        for (String url : List.of(address + "/page/{z}/{x}/{y}", address + "/big/{z}/{x}/{y}", "file:///{z}/{x}/{y}", "{z}/{x}/{y}")) {
            save("refused", url);
            assertEquals(502, tile("layer-refused", "1/1/1").statusCode(), url);
        }
        live.expect(400, ADMIN, "POST", "/Marti/api/maplayers", json("name", "Local", "url", "file:///{z}/{x}/{y}"), "must start with http");
    }

    private static void save(String uid, String url) throws Exception {
        live.server.store("map-layers.jsonl").put(uid, new LinkedHashMap<>(Map.of("uid", uid, "name", "Saved " + uid, "url", url)));
    }

    @Test
    void layersNeverWriteOutsideTheTileFolder() throws Exception {
        PICTURES.put("/deep/1/1/1", new byte[] {1, 2, 3, 4, 5});
        save("..\\..\\..\\escaped", address + "/deep/{z}/{x}/{y}");
        assertEquals(200, tile("layer-..%5C..%5C..%5Cescaped", "1/1/1").statusCode());
        try (Stream<Path> around = Files.list(live.dir.getParent())) {
            assertTrue(around.noneMatch(p -> p.getFileName().toString().startsWith("escaped")), "a tile was written outside the tile folder");
        }
        try (Stream<Path> tiles = Files.list(live.dir.resolve("tiles"))) {
            assertTrue(tiles.anyMatch(p -> p.getFileName().toString().startsWith("layer-.._.._.._escaped-")), "the tile was not kept in a folder of its own");
        }
        live.get(BLUE, "/api/basemaps", "Saved ..", "\"custom\"");
    }

    @Test
    void aMapThatIsNotSetUpIsNotOffered() throws Exception {
        String own = live.server.config().tileUrl;
        try {
            for (String none : new String[] {null, " "}) {
                live.server.config().tileUrl = none;
                live.get(BLUE, "/api/basemaps", "!\"custom\"");
                live.expect(404, BLUE, "GET", "/api/tiles/custom/1/0/0", null, "no such base map");
            }
            live.server.config().basemap = "never made";
            String first = live.get(BLUE, "/api/basemaps");
            assertFalse(first.contains("never made"), first);
            live.server.config().tileUrl = own;
            live.server.config().basemap = "custom";
            live.get(BLUE, "/api/basemaps", "\"default\":\"custom\"");
        } finally {
            live.server.config().tileUrl = own;
            live.server.config().basemap = new org.jtak.Config().basemap;
        }
        source.createContext("/untyped", x -> {
            x.sendResponseHeaders(200, 1);
            x.getResponseBody().write(1);
            x.close();
        });
        save("untyped", address + "/untyped/{z}/{x}/{y}");
        assertEquals(502, tile("layer-untyped", "1/1/1").statusCode());
        PICTURES.put("/plain/1/1/1", new byte[] {1, 2});
        save("shouted", address.replace("http:", "HTTP:") + "/plain/{z}/{x}/{y}");
        assertEquals(200, tile("layer-shouted", "1/1/1").statusCode());
    }
}
