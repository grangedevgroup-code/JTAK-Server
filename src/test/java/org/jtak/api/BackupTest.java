package org.jtak.api;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A backup of a data folder that changes while it is written. */
class BackupTest {
    /** Deletes files as soon as the first byte of the backup is written. */
    private static final class DeletingOutput extends ByteArrayOutputStream {
        private final List<Path> files;

        DeletingOutput(List<Path> files) {
            this.files = files;
        }

        @Override
        public synchronized void write(byte[] data, int offset, int length) {
            for (Path file : files) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            super.write(data, offset, length);
        }
    }

    @Test
    void aFileDeletedMeanwhileIsLeftOut(@TempDir Path data) throws Exception {
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            files.add(Files.writeString(data.resolve("part" + i + ".jsonl"), "content " + i));
        }
        DeletingOutput out = new DeletingOutput(files);
        OpsRoutes.writeBackup(data, true, out);
        List<String> kept = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                kept.add(new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).replaceAll("[0-9]", "").strip());
            }
        }
        assertEquals(List.of("content"), kept, "the backup has empty copies of deleted files");
    }

    @Test
    void theBackupLeavesOutWhatIsMadeAgain(@TempDir Path data) throws Exception {
        for (String file : List.of("config.json", org.jtak.store.DataFolderLock.FILE_NAME, org.jtak.AdminRequests.FOLDER + "/x.json", "files/blobs/ab/abc", "tiles/osm/1", "db/a.jsonl.tmp", "files/index.jsonl")) {
            Path path = data.resolve(file);
            Files.createDirectories(path.getParent());
            Files.writeString(path, file);
        }
        for (boolean withFiles : new boolean[] {false, true}) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            OpsRoutes.writeBackup(data, withFiles, out);
            List<String> names = new ArrayList<>();
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()))) {
                for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    names.add(entry.getName());
                }
            }
            names.sort(null);
            assertEquals(withFiles ? List.of("config.json", "files/blobs/ab/abc", "files/index.jsonl") : List.of("config.json", "files/index.jsonl"), names);
        }
    }

    private static Path linked(Path link, Path target) {
        try {
            return Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            return org.junit.jupiter.api.Assumptions.abort("this account may not make links: " + e);
        }
    }

    private static List<String> namesInBackup(Path data) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        OpsRoutes.writeBackup(data, true, out);
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                names.add(entry.getName());
            }
        }
        names.sort(null);
        return names;
    }

    /** Administrators put the data folder or its files on another disk with a link. */
    @Test
    void aBackupHoldsWhatIsBehindLinks(@TempDir Path folder) throws Exception {
        Path disk = Files.createDirectories(folder.resolve("disk/files/blobs"));
        Files.writeString(disk.resolve("abc"), "a data package");
        Path real = Files.createDirectory(folder.resolve("real"));
        Files.writeString(real.resolve("config.json"), "{}");
        linked(real.resolve("files"), folder.resolve("disk/files"));
        linked(real.resolve("gone"), folder.resolve("missing"));
        linked(real.resolve("circle"), real);
        assertEquals(List.of("config.json", "files/blobs/abc"), namesInBackup(real));
        assertEquals(List.of("config.json", "files/blobs/abc"), namesInBackup(linked(folder.resolve("data"), real)));
    }
}
