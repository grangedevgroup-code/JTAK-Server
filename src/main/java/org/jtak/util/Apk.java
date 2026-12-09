package org.jtak.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads the package name, version and minimum SDK from an Android APK's binary manifest. */
public final class Apk {
    /** What the manifest says about the app; fields are empty when the APK does not say. */
    public record Info(String packageName, String versionName, String versionCode, String minSdk, String label) {
    }

    private Apk() {
    }

    public static Info read(Path apk) {
        try (ZipFile z = new ZipFile(apk.toFile())) {
            ZipEntry e = z.getEntry("AndroidManifest.xml");
            if (e == null) {
                return empty();
            }
            try (InputStream in = z.getInputStream(e)) {
                return parse(in.readNBytes(8 << 20));
            }
        } catch (IOException | RuntimeException e) {
            return empty();
        }
    }

    private static Info empty() {
        return new Info("", "", "", "", "");
    }

    /** Parses Android's binary XML format and picks the manifest attributes out of it. */
    public static Info parse(byte[] b) {
        String pkg = "";
        String version = "";
        String code = "";
        String minSdk = "";
        String label = "";
        if (b.length < 8 || u16(b, 0) != 0x0003) {
            return empty();
        }
        List<String> strs = new ArrayList<>();
        int off = u16(b, 2);
        while (off + 8 <= b.length) {
            int type = u16(b, off);
            int hsize = u16(b, off + 2);
            long size = u32(b, off + 4);
            if (size < 8 || off + size > b.length) {
                break;
            }
            if (type == 0x0001) {
                long count = u32(b, off + 8);
                long flags = u32(b, off + 16);
                long start = u32(b, off + 20);
                boolean utf8 = (flags & 0x100) != 0;
                if (count > 100_000 || off + hsize + count * 4 > off + size || off + start > b.length) {
                    break;
                }
                for (int i = 0; i < count; i++) {
                    strs.add(string(b, (int) (off + start + u32(b, off + hsize + i * 4)), utf8));
                }
            } else if (type == 0x0102) {
                long name = u32(b, off + 20);
                int attrStart = u16(b, off + 24);
                int attrSize = u16(b, off + 26);
                int attrCount = u16(b, off + 28);
                if (attrSize == 0) {
                    attrSize = 20;
                }
                String el = name < strs.size() ? strs.get((int) name) : "";
                for (int i = 0; i < attrCount; i++) {
                    int a = off + 16 + attrStart + i * attrSize;
                    if (a + 20 > b.length) {
                        break;
                    }
                    long an = u32(b, a + 4);
                    long raw = u32(b, a + 8);
                    int dtype = b[a + 15] & 0xff;
                    long data = u32(b, a + 16);
                    String attr = an < strs.size() ? strs.get((int) an) : "";
                    String val = "";
                    if (raw != 0xffffffffL && raw < strs.size()) {
                        val = strs.get((int) raw);
                    } else if (dtype == 0x10 || dtype == 0x11) {
                        val = String.valueOf((int) data);
                    } else if (dtype == 0x03 && data < strs.size()) {
                        val = strs.get((int) data);
                    }
                    switch (el + "/" + attr) {
                        case "manifest/package" -> pkg = val;
                        case "manifest/versionName" -> version = val;
                        case "manifest/versionCode" -> code = val;
                        case "uses-sdk/minSdkVersion" -> minSdk = val;
                        case "application/label" -> label = dtype == 0x03 ? val : label;
                        default -> {
                        }
                    }
                }
            }
            off += (int) size;
        }
        return new Info(pkg, version, code, minSdk, label);
    }

    private static int u16(byte[] b, int off) {
        return off < 0 || off + 2 > b.length ? 0 : (b[off] & 0xff) | (b[off + 1] & 0xff) << 8;
    }

    private static long u32(byte[] b, int off) {
        return off < 0 || off + 4 > b.length ? 0
                : (b[off] & 0xffL) | (b[off + 1] & 0xffL) << 8 | (b[off + 2] & 0xffL) << 16 | (b[off + 3] & 0xffL) << 24;
    }

    private static String string(byte[] b, int off, boolean utf8) {
        if (off < 0 || off >= b.length) {
            return "";
        }
        if (utf8) {
            int i = off + ((b[off] & 0x80) != 0 ? 2 : 1);
            if (i >= b.length) {
                return "";
            }
            int len = b[i++] & 0xff;
            if ((len & 0x80) != 0) {
                if (i >= b.length) {
                    return "";
                }
                len = (len & 0x7f) << 8 | (b[i++] & 0xff);
            }
            return i + len > b.length ? "" : new String(b, i, len, StandardCharsets.UTF_8);
        }
        int len = u16(b, off);
        int i = off + 2;
        if ((len & 0x8000) != 0) {
            len = (len & 0x7fff) << 16 | u16(b, off + 2);
            i += 2;
        }
        return i + len * 2 > b.length ? "" : new String(b, i, len * 2, StandardCharsets.UTF_16LE);
    }
}
