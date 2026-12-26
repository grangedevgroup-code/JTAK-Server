package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.jtak.LiveServer.RED;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Uploading, finding, editing and removing shared files the way TAK clients do. */
class SharedFilesTest {
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final int ONE_MB = 1 << 20;
    private static LiveServer live;
    private static HttpClient http;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> c.maxUploadMB = 1);
        live.addUser("both", false, "Blue", "Red");
        http = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        http.close();
        live.close();
    }

    private static HttpResponse<String> send(String who, String method, String path, String type, byte[] body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path))
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body)).header("Authorization", ServerTest.basic(who, PASSWORD));
        if (!type.isEmpty()) {
            b.header("Content-Type", type);
        }
        if (headers.length > 0) {
            b.headers(headers);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Uploads a file and returns its hash. */
    private static String upload(String who, String query, String type, String body) throws Exception {
        HttpResponse<String> r = send(who, "POST", "/Marti/sync/upload?" + query, type, body.getBytes(StandardCharsets.UTF_8));
        assertEquals(200, r.statusCode(), r.body());
        return Json.str(Json.parseObject(r.body()), "Hash", "");
    }

    private static void refused(int status, String type, byte[] body) throws Exception {
        assertEquals(status, send(BLUE, "POST", "/Marti/sync/upload?name=x", type, body).statusCode(), type);
    }

    @Test
    void uploadsWithoutAFileAreRefused() throws Exception {
        refused(400, FORM, "a=b".getBytes(StandardCharsets.UTF_8));
        String empty = "--B\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\nhello\r\n--B--\r\n";
        refused(400, "multipart/form-data; boundary=B", empty.getBytes(StandardCharsets.UTF_8));
        refused(413, "application/octet-stream", new byte[2 * ONE_MB]);
        live.expect(400, BLUE, "GET", "/Marti/sync/content", null, "hash or uid is required");
        live.expect(404, BLUE, "GET", "/Marti/sync/content?hash=none", null, "File not found");
    }

    @Test
    void namesAndTypesComeFromTheUpload() throws Exception {
        String part = "--B\r\nContent-Disposition: form-data; name=\"assetfile\"; filename=\"C:\\\\maps\\\\route.png\"\r\n\r\nroute-bytes\r\n--B--\r\n";
        String hash = upload(BLUE, "", "multipart/form-data; boundary=B", part);
        live.get(BLUE, "/Marti/sync/" + hash + "/metadata", "\"Name\":\"route.png\"", "\"MIMEType\":\"image/png\"");
        String unnamed = upload(BLUE, "", "text/plain; charset=utf-8", "no name");
        live.get(BLUE, "/Marti/sync/" + unnamed + "/metadata", "\"Name\":\"" + unnamed.substring(0, 12) + "\"", "\"MIMEType\":\"text/plain\"");
        String dots = upload(BLUE, "name=..", "", "dots");
        live.get(BLUE, "/Marti/sync/" + dots + "/metadata", "\"Name\":\"" + dots.substring(0, 12) + "\"");
        String longName = upload(BLUE, "name=" + "n".repeat(400), "", "long");
        assertTrue(Json.str(Json.parseObject(live.get(BLUE, "/Marti/sync/" + longName + "/metadata")), "Name", "").length() < 400);
    }

    @Test
    void aDownloadIsSkippedWhenTheClientHasIt() throws Exception {
        String hash = upload(BLUE, "name=same.txt", "text/plain", "same content");
        assertEquals(304, sendGet("/Marti/api/files/" + hash, "If-None-Match", "\"" + hash + "\"").statusCode());
        HttpResponse<String> r = sendGet("/Marti/sync/content?hash=" + hash, "If-None-Match", "\"other\"");
        assertEquals("same content", r.body());
        assertTrue(r.headers().firstValue("Content-Disposition").orElse("").contains("same.txt"));
        String lost = upload(BLUE, "name=lost.txt", "text/plain", "lost content");
        Files.delete(live.server.files.blob(lost));
        live.expect(404, BLUE, "GET", "/Marti/api/files/" + lost, null, "File content missing");
        live.expect(404, BLUE, "GET", "/Marti/sync/missionquery?hash=" + lost, null, "File not found");
    }

    private static HttpResponse<String> sendGet(String path, String... headers) throws Exception {
        return send(BLUE, "GET", path, "", new byte[0], headers);
    }

    @Test
    void searchesMatchEveryField() throws Exception {
        String hash = upload(BLUE, "name=Search-Plan.kml&keywords=alpha,%20bravo&keyword=charlie&tool=planner&creatorUid=DEV-1&uid=S-1&latitude=1.5", "text/xml", "search me");
        upload(BLUE, "name=other.kml&uid=S-2", "text/xml", "search other");
        for (String query : List.of("name=search-plan", "filename=PLAN", "keywords=ALPHA", "keyword=charlie", "tool=PLANNER", "uid=S-1", "hash=" + hash, "creatorUid=DEV-1",
                "mimetype=text/xml&uid=S-1")) {
            live.get(BLUE, "/Marti/sync/search?" + query, "S-1", "!S-2");
            live.get(BLUE, "/Marti/api/sync/search?" + query, "S-1", "!S-2", "\"latitude\":1.5");
            live.get(RED, "/Marti/sync/search?" + query, "\"resultCount\":0");
        }
        live.get(BLUE, "/Marti/sync/search?creatorUid=DEV-9", "\"resultCount\":0");
        live.get(BLUE, "/Marti/sync/search?mimetype=image/png&uid=S-1", "\"resultCount\":0");
        assertTrue(send(BLUE, "POST", "/Marti/sync/search", FORM, "uid=S-1".getBytes(StandardCharsets.UTF_8)).body().contains("Search-Plan.kml"));
    }

    @Test
    void onlyTheSubmitterOrAnAdminEditsAFile() throws Exception {
        String hash = upload("both", "name=edit.txt&uid=E-1", "text/plain", "edit me");
        String file = "/Marti/api/sync/metadata/" + hash;
        for (String edit : List.of(file + "/tool", file + "/keywords", file + "/expiration?expiration=5", "/Marti/api/files/" + hash + "/metadata")) {
            live.expect(403, BLUE, "PUT", edit, "x", "only the submitter or an administrator");
            live.expect(404, BLUE, "PUT", edit.replace(hash, "none"), "x", "File not found");
        }
        live.expect(403, RED, "DELETE", "/Marti/api/files/" + hash, null);
        live.expect(200, "both", "PUT", file + "/tool", "ops");
        live.expect(400, "both", "PUT", file + "/tool", "", "tool name is required");
        live.expect(400, "both", "PUT", file + "/tool", "t".repeat(65), "tool name is required");
        live.get(BLUE, file + "/tool", "ops");
        live.expect(404, BLUE, "GET", "/Marti/api/sync/metadata/none/tool", null);
        live.expect(200, "both", "PUT", file + "/keywords", "[\"one\",\"two\"]");
        live.get(BLUE, "/Marti/api/sync/search?uid=E-1", "[\"one\",\"two\"]");
        live.expect(200, ADMIN, "PUT", file + "/keywords", "three, four");
        live.get(BLUE, "/Marti/api/sync/search?uid=E-1", "[\"three\",\"four\"]");
        live.expect(200, "both", "PUT", file + "/expiration?expiration=4102444800", null);
        live.get(BLUE, "/Marti/api/sync/search?uid=E-1", "\"expiration\":4102444800");
        live.expect(200, "both", "PUT", "/Marti/api/files/" + hash + "/metadata?expiration=-1&keywords=five", null, "\"five\"", "\"expiration\":-1");
        live.expect(200, "both", "GET", "/Marti/sync/delete?hash=" + hash, null);
        live.expect(404, "both", "GET", "/Marti/api/files/" + hash, null);
    }

    @Test
    void packagesGoOnlyToGroupsTheSenderIsIn() throws Exception {
        byte[] zip = "zip".getBytes(StandardCharsets.UTF_8);
        assertEquals(403, send(BLUE, "POST", "/Marti/sync/missionupload?filename=plan&groups=Red", "application/zip", zip).statusCode());
        HttpResponse<String> r = send("both", "POST", "/Marti/sync/missionupload?filename=plan&groups=Red&groups=", "application/zip", zip);
        assertEquals(200, r.statusCode());
        String hash = r.body().substring(r.body().indexOf("hash=") + "hash=".length()).strip();
        live.get(RED, "/Marti/api/files/metadata?missionPackage=true&name=PLAN&sort=size&ascending=true", "plan.zip", hash);
        live.get(BLUE, "/Marti/api/files/metadata?missionPackage=true&name=plan", "!plan.zip");
        for (String page : List.of("9&limit=1", "2000000000&limit=2")) {
            live.get(RED, "/Marti/api/files/metadata?page=" + page, "\"data\":[]");
        }
        live.get(RED, "/Marti/sync/missionquery?hash=" + hash, "/Marti/sync/content?hash=" + hash);
    }

    @Test
    void adminsSeeAndRemoveEveryFile() throws Exception {
        upload(RED, "name=red-only.txt&uid=R-1", "text/plain", "red only");
        live.get(ADMIN, "/api/files", "red-only.txt");
        live.expect(403, BLUE, "GET", "/api/files", null);
        live.expect(204, ADMIN, "DELETE", "/api/files/R-1", null);
        live.expect(404, ADMIN, "DELETE", "/api/files/R-1", null, "no such file");
    }

    private static String form(String partHeaders, String content) {
        return "--B\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\nhello\r\n--B\r\n" + partHeaders + "\r\n\r\n" + content + "\r\n--B--\r\n";
    }

    @Test
    void theFileOfAFormIsFoundByNameOrByHavingAFileName() throws Exception {
        String type = "multipart/form-data; boundary=B";
        String resource = upload(BLUE, "name=map.png", type, form("Content-Disposition: form-data; name=\"resource\"\r\nContent-Type: multipart/mixed", "one"));
        live.get(BLUE, "/Marti/sync/" + resource + "/metadata", "\"Name\":\"map.png\"", "\"MIMEType\":\"image/png\"");
        String unnamed = upload(BLUE, "", type, form("Content-Disposition: form-data; name=\"assetfile\"", "two"));
        live.get(BLUE, "/Marti/sync/" + unnamed + "/metadata", "\"Name\":\"" + unnamed.substring(0, 12) + "\"");
        String other = upload(BLUE, "", type, form("Content-Disposition: form-data; name=\"other\"; filename=\"o.txt\"", "three"));
        live.get(BLUE, "/Marti/sync/" + other + "/metadata", "\"Name\":\"o.txt\"");
    }

    @Test
    void packagesAreCountedApart() throws Exception {
        String count = "/Marti/api/files/metadata/count";
        long files = Json.num(Json.parseObject(live.get(BLUE, count)), "data", -1);
        long packages = Json.num(Json.parseObject(live.get(BLUE, count + "?missionPackage=true")), "data", -1);
        live.server.files.record(Json.map("uid", "COUNT-1", "hash", "a".repeat(64), "name", "a.zip", "package", true, "groups", java.util.List.of("Blue")));
        live.server.files.record(Json.map("uid", "COUNT-2", "hash", "b".repeat(64), "name", "b.txt", "groups", java.util.List.of("Blue")));
        live.server.files.record(Json.map("uid", "COUNT-3", "hash", "c".repeat(64), "name", "c.zip", "package", true, "groups", java.util.List.of("Red")));
        live.get(BLUE, count, "\"data\":" + (files + 2));
        live.get(BLUE, count + "?missionPackage=true", "\"data\":" + (packages + 1));
    }
}
