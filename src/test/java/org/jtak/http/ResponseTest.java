package org.jtak.http;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Parts of a file, as video players and resumed downloads ask for them. */
class ResponseTest {
    private static final int SIZE = 10;
    @TempDir
    Path dir;

    private Response ask(String range) throws IOException {
        return Response.ranged(Files.writeString(dir.resolve("video.mp4"), "0123456789"), "video/mp4", range);
    }

    private void part(String range, long from, long to) throws IOException {
        Response r = ask(range);
        assertEquals(206, r.status, range);
        assertEquals("bytes " + from + "-" + to + "/" + SIZE, r.headers.get("Content-Range"), range);
        assertEquals(from, r.fileOffset, range);
        assertEquals(to - from + 1, r.length(), range);
    }

    @Test
    void partsAreCutToTheFile() throws IOException {
        part("bytes=2-4", 2, 4);
        part(" bytes=2-2 ", 2, 2);
        part("bytes=7-", 7, 9);
        part("bytes=7-99", 7, 9);
        part("bytes=-3", 7, 9);
        part("bytes=-99", 0, 9);
    }

    @Test
    void partsOutsideTheFileAreRefused() throws IOException {
        for (String range : new String[] {"bytes=10-", "bytes=5-4", "bytes=-0"}) {
            Response r = ask(range);
            assertEquals(416, r.status, range);
            assertEquals("bytes */" + SIZE, r.headers.get("Content-Range"), range);
            assertEquals(0, r.length(), range);
        }
    }

    @Test
    void unreadableRangesGetTheWholeFile() throws IOException {
        for (String range : new String[] {null, " ", "bytes=-", "bytes=a-b", "items=1-2", "bytes=1-2,4-5", "bytes=99999999999999999999-"}) {
            Response r = ask(range);
            assertEquals(200, r.status, range);
            assertEquals(SIZE, r.length(), range);
        }
    }
}
