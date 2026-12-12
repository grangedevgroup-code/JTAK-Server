package org.jtak;

import org.jtak.store.DataFolderLock;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

// Hands command line requests to the server that holds the data folder, through files in that folder.
public final class AdminRequests {
    private static final Logger LOG = Logger.getLogger(AdminRequests.class.getName());
    private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(100);
    private static final Duration UNCLAIMED_RESULT_AGE = Duration.ofMinutes(10);
    private static final String JSON = ".json";

    // The folder inside the data folder that holds requests and answers while they are in flight.
    public static final String FOLDER = "admin";

    private AdminRequests() {
    }

    static Path requests(Path data) {
        return data.resolve(FOLDER).resolve("requests");
    }

    static Path results(Path data) {
        return data.resolve(FOLDER).resolve("results");
    }

    // Creates the request and result folders, readable only by the data folder's owner.
    static void prepare(Path data) throws IOException {
        for (Path dir : List.of(requests(data), results(data))) {
            Files.createDirectories(dir);
            restrict(data, dir.getParent(), "rwx------");
            restrict(data, dir, "rwx------");
        }
    }

    // Sends a request to the server holding the folder and waits for its answer, or returns empty when the
    // folder became free before anyone took the request, so the caller can run the command itself.
    static Optional<AdminCommands.Result> send(Path data, String cmd, List<String> rest, Map<String, String> opts,
                                               List<String> flags) throws IOException, InterruptedException {
        prepare(data);
        String id = UUID.randomUUID().toString();
        Path request = requests(data).resolve(id + JSON);
        Path tmp = requests(data).resolve(id + ".tmp");
        Map<String, Object> body = Json.map("id", id, "command", cmd, "rest", rest, "opts", opts, "flags", flags);
        Files.writeString(tmp, Json.write(body), StandardCharsets.UTF_8);
        restrict(data, tmp, "rw-------");
        Files.move(tmp, request, StandardCopyOption.ATOMIC_MOVE);
        Path result = results(data).resolve(id + JSON);
        Instant deadline = Instant.now().plus(ANSWER_TIMEOUT);
        while (Instant.now().isBefore(deadline)) {
            if (Files.exists(result)) {
                Map<String, Object> m = Json.parseObject(Files.readString(result, StandardCharsets.UTF_8));
                Files.deleteIfExists(result);
                return Optional.of(fromJson(m));
            }
            if (DataFolderLock.isFree(data) && Files.deleteIfExists(request)) {
                return Optional.empty();
            }
            Thread.sleep(POLL_INTERVAL);
        }
        Files.deleteIfExists(request);
        throw new IOException("the JTAK Server using " + data + " did not answer within " + ANSWER_TIMEOUT.toSeconds()
                + " seconds; check that it is running and read its log");
    }

    // Answers every waiting request; the server calls this on a timer.
    static void serve(Server s) {
        Path dir = requests(s.dataDir);
        if (!Files.isDirectory(dir)) {
            return;
        }
        List<Path> waiting = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*" + JSON)) {
            ds.forEach(waiting::add);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not read command line requests in " + dir, e);
            return;
        }
        for (Path p : waiting) {
            try {
                answer(s, p);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "could not answer the command line request " + p, e);
                deleteQuietly(p);
            }
        }
        removeUnclaimedResults(s.dataDir);
    }

    private static void answer(Server s, Path request) {
        Map<String, Object> m;
        try {
            m = Json.parseObject(Files.readString(request, StandardCharsets.UTF_8));
            Files.delete(request);
        } catch (NoSuchFileException e) {
            return;
        } catch (IOException | Json.ParseException e) {
            LOG.log(Level.WARNING, "dropped an unreadable command line request " + request, e);
            deleteQuietly(request);
            return;
        }
        String id = Json.str(m, "id", "");
        if (!id.matches("[0-9a-f-]{36}")) {
            LOG.warning("dropped a command line request with a bad id: " + request);
            return;
        }
        Map<String, String> opts = new LinkedHashMap<>();
        Json.obj(m, "opts").forEach((k, v) -> opts.put(k, String.valueOf(v)));
        String cmd = Json.str(m, "command", "");
        LOG.info("running command line request: " + cmd + " " + String.join(" ", Json.strings(m, "rest")));
        AdminCommands.Result r = AdminCommands.run(s, cmd, Json.strings(m, "rest"), opts, Json.strings(m, "flags"));
        Path tmp = results(s.dataDir).resolve(id + ".tmp");
        try {
            Files.writeString(tmp, Json.write(toJson(r)), StandardCharsets.UTF_8);
            restrict(s.dataDir, tmp, "rw-------");
            Files.move(tmp, results(s.dataDir).resolve(id + JSON), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not write the answer to command line request " + id, e);
        }
    }

    private static void removeUnclaimedResults(Path data) {
        Instant cut = Instant.now().minus(UNCLAIMED_RESULT_AGE);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(results(data))) {
            for (Path p : ds) {
                FileTime t = Files.getLastModifiedTime(p);
                if (t.toInstant().isBefore(cut)) {
                    deleteQuietly(p);
                }
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "could not clean old command line answers", e);
        }
    }

    private static Map<String, Object> toJson(AdminCommands.Result r) {
        Map<String, Object> files = new LinkedHashMap<>();
        r.files().forEach((name, bytes) -> files.put(name, Base64.getEncoder().encodeToString(bytes)));
        return Json.map("code", r.code(), "out", r.out(), "err", r.err(), "values", r.values(), "files", files);
    }

    private static AdminCommands.Result fromJson(Map<String, Object> m) {
        Map<String, String> values = new LinkedHashMap<>();
        Json.obj(m, "values").forEach((k, v) -> values.put(k, String.valueOf(v)));
        Map<String, byte[]> files = new LinkedHashMap<>();
        Json.obj(m, "files").forEach((k, v) -> files.put(k, Base64.getDecoder().decode(String.valueOf(v))));
        return new AdminCommands.Result((int) Json.num(m, "code", 1), Json.str(m, "out", ""), Json.str(m, "err", ""),
                values, files);
    }

    // Gives a file the data folder's owner and the given permissions where the file system supports them.
    private static void restrict(Path data, Path p, String mode) {
        try {
            UserPrincipal owner = Files.getOwner(data);
            if (!owner.equals(Files.getOwner(p))) {
                Files.setOwner(p, owner);
            }
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode));
        } catch (UnsupportedOperationException | IOException e) {
            LOG.log(Level.FINE, "could not set the owner and permissions of " + p, e);
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            LOG.log(Level.FINE, "could not delete " + p, e);
        }
    }
}
