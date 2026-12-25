package org.jtak.agent;

import org.jtak.util.Json;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The request, result and staging folders shared by the server and the root agent. */
public final class AgentFiles {
    // An agent that has not checked in for this long counts as gone.
    private static final int ALIVE_SECONDS = 30;
    private static final String GROUP = "jtak";
    private final Path base;

    public AgentFiles(Path dataDir) {
        this.base = baseFor(dataDir);
    }

    /** The agent folder sits beside the data folder so the server account cannot replace it. */
    public static Path baseFor(Path dataDir) {
        Path abs = dataDir.toAbsolutePath().normalize();
        return abs.resolveSibling(abs.getFileName() + "-agent");
    }

    public Path base() {
        return base;
    }

    public Path requests() {
        return base.resolve("requests");
    }

    public Path results() {
        return base.resolve("results");
    }

    public Path staged() {
        return base.resolve("staged");
    }

    /** Creates the folders; as root it gives the server group write access to requests and staging only. */
    public void prepare(boolean asAgent) throws IOException {
        for (Path p : List.of(base, requests(), results(), staged())) {
            if (Files.isSymbolicLink(p)) {
                throw new IOException(p + " must not be a link");
            }
            Files.createDirectories(p);
        }
        if (!asAgent || !isRoot()) {
            return;
        }
        GroupPrincipal group = group();
        perms(base, "rwxr-x---", group);
        perms(requests(), "rwx-wx---", group);
        perms(staged(), "rwx-wx---", group);
        perms(results(), "rwxr-x---", group);
    }

    private static boolean isRoot() {
        return "root".equals(System.getProperty("user.name"));
    }

    private static GroupPrincipal group() {
        try {
            UserPrincipalLookupService l = java.nio.file.FileSystems.getDefault().getUserPrincipalLookupService();
            return l.lookupPrincipalByGroupName(GROUP);
        } catch (IOException | UnsupportedOperationException e) {
            // The group is optional, so files fall back to owner-only access.
            return null;
        }
    }

    private static void perms(Path p, String mode, GroupPrincipal group) throws IOException {
        PosixFileAttributeView v =
                Files.getFileAttributeView(
                        p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (v == null) {
            return;
        }
        if (group != null) {
            v.setGroup(group);
        }
        v.setPermissions(PosixFilePermissions.fromString(mode));
    }

    /** True when an agent has reported in during the last 30 seconds. */
    public Map<String, Object> agentStatus() {
        Map<String, Object> s = readResult("agent");
        if (s == null) {
            return null;
        }
        try {
            if (Instant.parse(Json.str(s, "alive", "")).isBefore(Instant.now().minusSeconds(ALIVE_SECONDS))) {
                return null;
            }
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
        return s;
    }

    /** Writes a request for the agent and returns its id. */
    public String request(String action, Map<String, Object> args, String by) throws IOException {
        Agent.validate(action, args);
        String id = UUID.randomUUID().toString();
        Path tmp = Files.createTempFile(requests(), ".req-", ".tmp");
        try {
            Files.writeString(tmp, Json.write(Json.map("id", id, "action", action, "args", args, "by", by,
                    "requested", Instant.now().toString())), StandardCharsets.UTF_8);
            Files.move(tmp, requests().resolve(id + ".json"), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return id;
    }

    // Deletes half written downloads and uploads that a crash or restart left in staging, once they are old.
    public void removeUnfinished(java.time.Duration olderThan) throws IOException {
        java.nio.file.attribute.FileTime cutoff = java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(olderThan));
        try (var listing = Files.list(staged())) {
            for (Path p : listing.toList()) {
                if (p.getFileName().toString().startsWith(".") && Files.getLastModifiedTime(p).compareTo(cutoff) < 0) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    /** Copies an uploaded program into staging and returns the staged file name. */
    public String stage(InputStream in, long limit) throws IOException {
        Path tmp = Files.createTempFile(staged(), ".up-", ".tmp");
        try {
            long n = 0;
            try (var out = Files.newOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) {
                    n += r;
                    if (n > limit) {
                        throw new IOException("the upload is larger than the limit");
                    }
                    out.write(buf, 0, r);
                }
            }
            String name = Agent.sha256(tmp) + ".jar";
            Path dest = staged().resolve(name);
            try {
                Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE);
            } catch (FileAlreadyExistsException e) {
                Files.deleteIfExists(tmp);
            }
            return name;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public Map<String, Object> readResult(String id) {
        if (!id.matches("[0-9a-f-]{36}|agent")) {
            return null;
        }
        Path p = results().resolve(id + ".json");
        try {
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            return Json.parseObject(Files.readString(p, StandardCharsets.UTF_8));
        } catch (IOException | Json.ParseException | ClassCastException e) {
            return null;
        }
    }

    /** Writes a result through a fresh temp file and a rename so links in the folder are never followed. */
    void writeResult(String id, Map<String, Object> result) throws IOException {
        Path tmp = Files.createTempFile(results(), ".res-", ".tmp");
        try {
            Files.writeString(tmp, Json.write(result), StandardCharsets.UTF_8);
            if (isRoot()) {
                perms(tmp, "rw-r-----", group());
            }
            Files.move(tmp, results().resolve(id + ".json"), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    void trimResults(int keep) throws IOException {
        List<Path> all = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(results(), "*.json")) {
            for (Path p : ds) {
                if (!p.getFileName().toString().equals("agent.json")) {
                    all.add(p);
                }
            }
        }
        if (all.size() <= keep) {
            return;
        }
        all.sort((a, b) -> {
            try {
                return Files.getLastModifiedTime(a, LinkOption.NOFOLLOW_LINKS)
                        .compareTo(Files.getLastModifiedTime(b, LinkOption.NOFOLLOW_LINKS));
            } catch (IOException e) {
                // Files whose times cannot be read keep their current order.
                return 0;
            }
        });
        for (Path p : all.subList(0, all.size() - keep)) {
            Files.deleteIfExists(p);
        }
    }
}
