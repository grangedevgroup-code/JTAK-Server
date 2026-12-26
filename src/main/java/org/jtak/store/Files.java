package org.jtak.store;

import org.jtak.util.Digests;
import org.jtak.util.Json;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/** Enterprise sync files: content stored once by SHA-256 with metadata records keyed by uid. */
public final class Files implements java.io.Closeable {
    private static final int COPY_BUFFER_BYTES = 64 * 1024;
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(Files.class.getName());
    private static final java.time.Duration RECORD_TIME = java.time.Duration.ofHours(1);
    // Gives devices time to fetch content they were told about just before it was replaced.
    private static final java.time.Duration REPLACED_CONTENT_TIME = java.time.Duration.ofDays(1);
    // When content was replaced in seconds since 1970, on the record that keeps it for a mission.
    private static final String REPLACED = "replaced";
    private final Path blobs;
    // Content stored so recently that its record may not be written yet.
    private final Map<String, Instant> unrecorded = new java.util.concurrent.ConcurrentHashMap<>();
    private final Collection meta;
    // Tells whether a mission still lists content, which then outlives the upload that replaced it.
    public volatile Predicate<String> stillListed = hash -> false;
    private final AtomicLong nextKey = new AtomicLong();

    public Files(Path dir) throws IOException {
        this.blobs = dir.resolve("blobs");
        java.nio.file.Files.createDirectories(blobs);
        try (DirectoryStream<Path> unfinished = java.nio.file.Files.newDirectoryStream(blobs, "upload-*.tmp")) {
            for (Path upload : unfinished) {
                java.nio.file.Files.deleteIfExists(upload);
            }
        }
        this.meta = new Collection(dir.resolve("files.jsonl"));
        long max = 0;
        for (Map<String, Object> m : meta.values()) {
            max = Math.max(max, Json.num(m, "primaryKey", 0));
        }
        nextKey.set(max);
    }

    /** Thrown when an upload exceeds the size limit. */
    public static final class TooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        TooLargeException() {
            super("upload larger than the limit");
        }
    }

    public static boolean validHash(String h) {
        return h != null && h.matches("[0-9a-f]{64}");
    }

    public Path blob(String hash) {
        if (!validHash(hash)) {
            throw new IllegalArgumentException("bad hash");
        }
        return blobs.resolve(hash.substring(0, 2)).resolve(hash);
    }

    public boolean exists(String hash) {
        return validHash(hash) && java.nio.file.Files.exists(blob(hash));
    }

    /** Stored content's hash and size. */
    public record Stored(String hash, long size) {
    }

    /** A free name for a file that is still being received, which the next start deletes when it was left behind. */
    public Path newUpload() {
        return blobs.resolve("upload-" + UUID.randomUUID() + ".tmp");
    }

    /** Something that is written into a file. */
    public interface Content {
        void writeTo(OutputStream out) throws IOException;
    }

    /** Streams content into the blob store and returns its hash. */
    public Stored put(InputStream in, long limit) throws IOException {
        return put(out -> {
            byte[] buf = new byte[COPY_BUFFER_BYTES];
            long size = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                size += n;
                if (size > limit) {
                    throw new TooLargeException();
                }
                out.write(buf, 0, n);
            }
        });
    }

    /** Writes content into the blob store and returns its hash. */
    public Stored put(Content content) throws IOException {
        Path tmp = newUpload();
        MessageDigest md = Digests.sha256();
        try {
            try (OutputStream out = new DigestOutputStream(new BufferedOutputStream(java.nio.file.Files.newOutputStream(tmp), COPY_BUFFER_BYTES), md)) {
                content.writeTo(out);
            }
            long size = java.nio.file.Files.size(tmp);
            String hash = HexFormat.of().formatHex(md.digest());
            Path dest = blob(hash);
            java.nio.file.Files.createDirectories(dest.getParent());
            synchronized (blobs) {
                Instant now = Instant.now();
                unrecorded.values().removeIf(since -> since.isBefore(now.minus(RECORD_TIME)));
                unrecorded.put(hash, now);
                if (java.nio.file.Files.exists(dest)) {
                    java.nio.file.Files.delete(tmp);
                } else {
                    java.nio.file.Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE);
                }
            }
            return new Stored(hash, size);
        } finally {
            java.nio.file.Files.deleteIfExists(tmp);
        }
    }

    public Stored put(byte[] data) throws IOException {
        return put(new java.io.ByteArrayInputStream(data), Long.MAX_VALUE);
    }

    /** Saves metadata for content, assigning a primary key and submission time when missing. */
    public synchronized Map<String, Object> record(Map<String, Object> m) {
        String uid = Json.str(m, "uid", "");
        if (uid.isEmpty()) {
            uid = Json.str(m, "hash", "");
            m.put("uid", uid);
        }
        Map<String, Object> old = meta.get(uid);
        m.put("primaryKey", old != null ? Json.num(old, "primaryKey", 0) : nextKey.incrementAndGet());
        if (!m.containsKey("submitted")) {
            m.put("submitted", Instant.now().toString());
        }
        if (!m.containsKey("expiration")) {
            m.put("expiration", -1L);
        }
        meta.put(uid, m);
        unrecorded.remove(Json.str(m, "hash", ""));
        String oldHash = old == null ? "" : Json.str(old, "hash", "");
        if (!oldHash.isEmpty() && !oldHash.equals(Json.str(m, "hash", ""))) {
            retire(old, oldHash);
        }
        return meta.get(uid);
    }

    // Deletes replaced content, or keeps its record under the hash while a mission lists it.
    private void retire(Map<String, Object> old, String oldHash) {
        if (stillListed.test(oldHash)) {
            if (meta.get(oldHash) == null) {
                old.put("uid", oldHash);
                old.put("primaryKey", nextKey.incrementAndGet());
                old.put(REPLACED, Instant.now().getEpochSecond());
                meta.put(oldHash, old);
            }
            return;
        }
        try {
            dropIfUnused(oldHash);
        } catch (IOException e) {
            LOG.log(java.util.logging.Level.WARNING, "could not delete the replaced content " + oldHash, e);
        }
    }

    // Saves metadata like record, under a new uid when the record already holding its uid may not be replaced.
    public synchronized Map<String, Object> recordUnlessTaken(Map<String, Object> m,
            Predicate<Map<String, Object>> mayReplace) {
        Map<String, Object> old = meta.get(Json.str(m, "uid", ""));
        if (old != null && !mayReplace.test(old)) {
            m.put("uid", UUID.randomUUID().toString());
        }
        return record(m);
    }

    // The wanted record with this uid or, failing that, the first wanted record holding content with this hash.
    public Map<String, Object> get(String key, Predicate<Map<String, Object>> wanted) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        Map<String, Object> m = meta.get(key);
        if (m != null && wanted.test(m)) {
            return m;
        }
        for (Map<String, Object> v : meta.values()) {
            if (key.equalsIgnoreCase(Json.str(v, "hash", "")) && wanted.test(v)) {
                return v;
            }
        }
        return null;
    }

    /** Finds a record by uid or, failing that, by content hash. */
    public Map<String, Object> get(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        Map<String, Object> m = meta.get(key);
        if (m != null) {
            return m;
        }
        for (Map<String, Object> v : meta.values()) {
            if (key.equalsIgnoreCase(Json.str(v, "hash", ""))) {
                return v;
            }
        }
        return null;
    }

    public List<Map<String, Object>> all() {
        return meta.values();
    }

    public void update(String uid, Map<String, Object> m) {
        meta.put(uid, m);
    }

    /** Deletes a record and its content when nothing else refers to it. */
    public boolean delete(String uid) throws IOException {
        Map<String, Object> m = meta.get(uid);
        if (m == null) {
            return false;
        }
        meta.delete(uid);
        dropIfUnused(Json.str(m, "hash", ""));
        return true;
    }

    /** Deletes stored content when no record refers to its hash any more. */
    public void dropIfUnused(String hash) throws IOException {
        if (!validHash(hash)) {
            return;
        }
        synchronized (blobs) {
            if (unrecorded.containsKey(hash) || meta.values().stream().anyMatch(v -> hash.equals(Json.str(v, "hash", "")))) {
                return;
            }
            java.nio.file.Files.deleteIfExists(blob(hash));
        }
    }

    // True for replaced content that no mission lists any more.
    private boolean isLeftOver(Map<String, Object> m, Instant now) {
        long replaced = Json.num(m, REPLACED, 0);
        return replaced > 0 && Instant.ofEpochSecond(replaced).plus(REPLACED_CONTENT_TIME).isBefore(now) && !stillListed.test(Json.str(m, "hash", ""));
    }

    /** Removes records whose expiration time has passed and replaced content nothing lists, and returns how many went. */
    public int expire(Instant now) throws IOException {
        List<String> gone = new ArrayList<>();
        for (Map<String, Object> m : meta.values()) {
            long exp = Json.num(m, "expiration", -1);
            if (exp > 0 && exp * 1000 < now.toEpochMilli() || isLeftOver(m, now)) {
                gone.add(Json.str(m, "uid", ""));
            }
        }
        for (String uid : gone) {
            delete(uid);
        }
        return gone.size();
    }

    /** Removes files submitted before the cutoff and returns how many went. */
    public int expireOlderThan(Instant cutoff) throws IOException {
        return expireOlderThan(cutoff, cutoff, List.of(), h -> false);
    }

    /** True for data packages, which can be kept for a different time than other files. */
    public static boolean isPackage(Map<String, Object> m) {
        return Json.bool(m, "package", false) || Json.strings(m, "keywords").contains("missionpackage");
    }

    /**
     * Removes files and data packages submitted before their cutoffs, skipping exempt keywords and
     * content something still needs, and returns how many went.
     */
    public int expireOlderThan(Instant files, Instant packages, List<String> exemptKeywords,
            java.util.function.Predicate<String> keepHash) throws IOException {
        List<String> gone = new ArrayList<>();
        for (Map<String, Object> m : meta.values()) {
            Instant cutoff = isPackage(m) ? packages : files;
            if (cutoff == null || keepHash.test(Json.str(m, "hash", ""))) {
                continue;
            }
            boolean exempt = false;
            for (String k : Json.strings(m, "keywords")) {
                for (String e : exemptKeywords) {
                    exempt |= k.equalsIgnoreCase(e);
                }
            }
            if (exempt) {
                continue;
            }
            String sub = Json.str(m, "submitted", "");
            try {
                if (!sub.isEmpty() && Instant.parse(sub).isBefore(cutoff)) {
                    gone.add(Json.str(m, "uid", ""));
                }
            } catch (java.time.format.DateTimeParseException e) {
                continue;
            }
        }
        for (String uid : gone) {
            delete(uid);
        }
        return gone.size();
    }

    @Override
    public void close() throws IOException {
        meta.close();
    }
}
