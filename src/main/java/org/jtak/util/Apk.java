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
    public record Info(
            String packageName,
            String versionName,
            String versionCode,
            String minSdk,
            String label,
            String pluginApi,
            byte[] icon) {}

    /** The manifest fields plus the resource ids of the label and icon. */
    record Manifest(Info info, long labelRef, long iconRef) {
    }

    private Apk() {
    }

    public static Info read(Path apk) {
        try (ZipFile z = new ZipFile(apk.toFile())) {
            ZipEntry e = z.getEntry("AndroidManifest.xml");
            if (e == null) {
                return empty();
            }
            Manifest m;
            try (InputStream in = z.getInputStream(e)) {
                m = manifest(in.readNBytes(8 << 20));
            }
            Info i = m.info();
            ZipEntry res = z.getEntry("resources.arsc");
            if (res == null || m.labelRef() == 0 && m.iconRef() == 0) {
                return i;
            }
            byte[] arsc;
            try (InputStream in = z.getInputStream(res)) {
                arsc = in.readNBytes(32 << 20);
            }
            Resources r = Resources.parse(arsc);
            String label = i.label().isEmpty() ? r.string(m.labelRef()) : i.label();
            byte[] icon = null;
            String path = r.bestPng(m.iconRef());
            ZipEntry ie = path.isEmpty() ? null : z.getEntry(path);
            if (ie != null && ie.getSize() <= 1 << 20) {
                try (InputStream in = z.getInputStream(ie)) {
                    icon = in.readNBytes(1 << 20);
                }
            }
            return new Info(i.packageName(), i.versionName(), i.versionCode(), i.minSdk(), label, i.pluginApi(), icon);
        } catch (IOException | RuntimeException e) {
            return empty();
        }
    }

    private static Info empty() {
        return new Info("", "", "", "", "", "", null);
    }

    /** Parses Android's binary XML format and picks the manifest attributes out of it. */
    public static Info parse(byte[] b) {
        return manifest(b).info();
    }

    // Reads Android's binary XML, whose chunk and attribute offsets are fixed by that format.
    @SuppressWarnings("checkstyle:magicnumber")
    static Manifest manifest(byte[] b) {
        String pkg = "";
        String version = "";
        String code = "";
        String minSdk = "";
        String label = "";
        String pluginApi = "";
        if (b.length < 8 || u16(b, 0) != 0x0003) {
            return new Manifest(empty(), 0, 0);
        }
        long labelRef = 0;
        long iconRef = 0;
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
                String metaName = "";
                String metaValue = "";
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
                        case "application/label" -> {
                            label = dtype == 0x03 ? val : label;
                            labelRef = dtype == 0x01 ? data : labelRef;
                        }
                        case "application/icon" -> iconRef = dtype == 0x01 ? data : iconRef;
                        case "meta-data/name" -> metaName = val;
                        case "meta-data/value" -> metaValue = val;
                        default -> {
                        }
                    }
                }
                if (metaName.equals("plugin-api")) {
                    pluginApi = metaValue;
                }
            }
            off += (int) size;
        }
        return new Manifest(new Info(pkg, version, code, minSdk, label, pluginApi, null), labelRef, iconRef);
    }

    private static int u16(byte[] b, int off) {
        return off < 0 || off + 2 > b.length ? 0 : (b[off] & 0xff) | (b[off + 1] & 0xff) << 8;
    }

    private static long u32(byte[] b, int off) {
        return off < 0 || off + 4 > b.length
                ? 0
                : (b[off] & 0xffL)
                        | (b[off + 1] & 0xffL) << 8
                        | (b[off + 2] & 0xffL) << 16
                        | (b[off + 3] & 0xffL) << 24;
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

    /** Values from an APK's compiled resource table, enough to resolve a label and an icon. */
    static final class Resources {
        final List<String> pool = new ArrayList<>();
        final java.util.Map<Long, List<long[]>> values = new java.util.HashMap<>();

        static Resources parse(byte[] b) {
            Resources r = new Resources();
            if (u16(b, 0) != 0x0002) {
                return r;
            }
            int off = u16(b, 2);
            while (off + 8 <= b.length) {
                int type = u16(b, off);
                long size = u32(b, off + 4);
                if (size < 8 || off + size > b.length) {
                    break;
                }
                if (type == 0x0001 && r.pool.isEmpty()) {
                    pool(b, off, r.pool);
                } else if (type == 0x0200) {
                    r.pkg(b, off, (int) size);
                }
                off += (int) size;
            }
            return r;
        }

        // Reads a resource table package chunk at the offsets Android's format fixes.
        @SuppressWarnings("checkstyle:magicnumber")
        private void pkg(byte[] b, int start, int size) {
            long pkgId = u32(b, start + 8);
            int off = start + u16(b, start + 2);
            int end = start + size;
            while (off + 8 <= end) {
                int type = u16(b, off);
                int hsize = u16(b, off + 2);
                long csize = u32(b, off + 4);
                if (csize < 8 || off + csize > end) {
                    break;
                }
                if (type == 0x0201) {
                    int typeId = b[off + 8] & 0xff;
                    int flags = b[off + 9] & 0xff;
                    long count = u32(b, off + 12);
                    int entries = off + (int) u32(b, off + 16);
                    int density = u16(b, off + 20 + 14);
                    boolean sparse = (flags & 0x01) != 0;
                    boolean off16 = (flags & 0x02) != 0;
                    int limit = (int) Math.min(count, 65536);
                    for (int i = 0; i < limit; i++) {
                        int idx;
                        long eo;
                        if (sparse) {
                            idx = u16(b, off + hsize + i * 4);
                            eo = u16(b, off + hsize + i * 4 + 2) * 4L;
                        } else if (off16) {
                            idx = i;
                            int v = u16(b, off + hsize + i * 2);
                            eo = v == 0xffff ? -1 : v * 4L;
                        } else {
                            idx = i;
                            long v = u32(b, off + hsize + i * 4);
                            eo = v == 0xffffffffL ? -1 : v;
                        }
                        if (eo < 0) {
                            continue;
                        }
                        int e = entries + (int) eo;
                        if (e + 8 > b.length) {
                            continue;
                        }
                        int eflags = u16(b, e + 2);
                        int dataType;
                        long data;
                        if ((eflags & 0x0008) != 0) {
                            dataType = eflags >> 8 & 0xff;
                            data = u32(b, e + 4);
                        } else if ((eflags & 0x0001) != 0) {
                            continue;
                        } else {
                            int v = e + u16(b, e);
                            dataType = b.length > v + 3 ? b[v + 3] & 0xff : -1;
                            data = u32(b, v + 4);
                        }
                        long id = (pkgId & 0xff) << 24 | (long) typeId << 16 | idx;
                        values.computeIfAbsent(id, k -> new ArrayList<>()).add(new long[] {dataType, data, density});
                    }
                }
                off += (int) csize;
            }
        }

        // Reads a string pool chunk at the offsets Android's format fixes.
        @SuppressWarnings("checkstyle:magicnumber")
        private static void pool(byte[] b, int off, List<String> out) {
            int hsize = u16(b, off + 2);
            long count = u32(b, off + 8);
            long flags = u32(b, off + 16);
            long start = u32(b, off + 20);
            boolean utf8 = (flags & 0x100) != 0;
            int limit = (int) Math.min(count, 1_000_000);
            for (int i = 0; i < limit; i++) {
                out.add(Apk.string(b, (int) (off + start + u32(b, off + hsize + i * 4)), utf8));
            }
        }

        /** The text of a string resource, following references, or empty. */
        String string(long id) {
            for (int depth = 0; depth < 8; depth++) {
                List<long[]> vs = values.get(id);
                if (vs == null || vs.isEmpty()) {
                    return "";
                }
                long[] v = vs.getFirst();
                if (v[0] == 0x03 && v[1] < pool.size()) {
                    return pool.get((int) v[1]);
                }
                if (v[0] != 0x01) {
                    return "";
                }
                id = v[1];
            }
            return "";
        }

        /** The path of the highest density PNG for a drawable or mipmap resource, or empty. */
        String bestPng(long id) {
            String best = "";
            int bestDensity = -1;
            List<long[]> vs = values.getOrDefault(id, List.of());
            for (long[] v : vs) {
                if (v[0] == 0x03 && v[1] < pool.size()) {
                    String path = pool.get((int) v[1]);
                    int d = (int) v[2];
                    int rank = d == 0xffff || d == 0xfffe ? 0 : d;
                    if (path.endsWith(".png") && rank > bestDensity) {
                        best = path;
                        bestDensity = rank;
                    }
                }
            }
            return best;
        }
    }
}
