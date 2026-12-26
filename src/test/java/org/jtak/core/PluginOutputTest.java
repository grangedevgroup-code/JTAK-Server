package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** What the server keeps of the output of a plugin. */
class PluginOutputTest {
    private static final long ENDLESS_BYTES = 64L << 20;
    private static final long MOST_KEPT_BYTES = 16L << 20;

    /** A line that never ends, which notes how much memory its reader holds shortly before it is over. */
    private static final class EndlessLine extends InputStream {
        private final long before = usedMemory();
        private long left = ENDLESS_BYTES;
        private long kept;

        @Override
        public int read() {
            throw new UnsupportedOperationException("the output is read in blocks");
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (left <= 0) {
                kept = usedMemory() - before;
                return -1;
            }
            Arrays.fill(b, off, off + len, (byte) 'x');
            left -= len;
            return len;
        }
    }

    private static long usedMemory() {
        System.gc();
        return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
    }

    @Test
    void aLineThatNeverEndsTakesNoMemory() {
        ServerPlugins.Proc plugin = new ServerPlugins.Proc(new ServerPlugins.Def("endless", "x", List.of(), "", Map.of(), false, List.of(), true));
        EndlessLine output = new EndlessLine();
        ServerPlugins.pipe(plugin, output);
        assertTrue(output.kept < MOST_KEPT_BYTES, "the server held " + output.kept + " bytes of one line");
        assertTrue(plugin.logs.getFirst().endsWith("xxx"));
    }

    @Test
    void outputThatBreaksOffKeepsWhatCameBefore() {
        ServerPlugins.Proc plugin = new ServerPlugins.Proc(new ServerPlugins.Def("cut", "x", List.of(), "", Map.of(), false, List.of(), true));
        InputStream first = new java.io.ByteArrayInputStream("one\r\ntwo\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ServerPlugins.pipe(plugin, new java.io.SequenceInputStream(first, new InputStream() {
            @Override
            public int read() throws java.io.IOException {
                throw new java.io.IOException("cut");
            }
        }));
        assertEquals(2, plugin.logs.size(), plugin.logs.toString());
    }

    @Test
    void aPluginThatKeepsStoppingWaitsLongerUntilARunLasts() {
        long delay = 0;
        for (long expected : new long[] {1000, 2000, 4000, 8000, 16_000, 32_000, 60_000, 60_000}) {
            delay = ServerPlugins.restartDelay(delay, 5);
            assertEquals(expected, delay);
        }
        assertEquals(1000, ServerPlugins.restartDelay(delay, 60_000));
    }

    @Test
    void aRuntimeWithoutItsLauncherUsesTheOneOfTheComputer(@org.junit.jupiter.api.io.TempDir java.nio.file.Path empty) throws Exception {
        assertEquals("java", ServerPlugins.javaCommand(empty, "Linux"));
        java.nio.file.Path bin = java.nio.file.Files.createDirectory(empty.resolve("bin"));
        for (String name : new String[] {"java", "java.exe"}) {
            assertTrue(java.nio.file.Files.createFile(bin.resolve(name)).toFile().setExecutable(true));
        }
        assertEquals(bin.resolve("java").toString(), ServerPlugins.javaCommand(empty, "Linux"));
        assertEquals(bin.resolve("java.exe").toString(), ServerPlugins.javaCommand(empty, "Windows 11"));
    }
}
