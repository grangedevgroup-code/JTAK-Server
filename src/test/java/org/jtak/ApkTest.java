package org.jtak;

import org.jtak.util.Apk;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Reads a real APK built with aapt2 whose label and icon are resources. */
class ApkTest {
    @Test
    void readsManifestLabelPluginApiAndLargestIcon() throws Exception {
        Path f = Files.createTempFile("jtak", ".apk");
        try (InputStream in = ApkTest.class.getResourceAsStream("/test-plugin.apk")) {
            assertNotNull(in);
            Files.copy(in, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            Apk.Info i = Apk.read(f);
            assertEquals("com.example.jtaktest", i.packageName());
            assertEquals("1.2.0", i.versionName());
            assertEquals("7", i.versionCode());
            assertEquals("24", i.minSdk());
            assertEquals("JTAK Test Plugin", i.label(), "the label is a string resource");
            assertEquals("com.atakmap.app@5.5.0.CIV", i.pluginApi());
            assertNotNull(i.icon(), "the launcher icon was not found");
            int w =
                    (i.icon()[16] & 0xff) << 24
                            | (i.icon()[17] & 0xff) << 16
                            | (i.icon()[18] & 0xff) << 8
                            | i.icon()[19] & 0xff;
            assertEquals(144, w, "the highest density icon should win");
        } finally {
            Files.deleteIfExists(f);
        }
    }
}
