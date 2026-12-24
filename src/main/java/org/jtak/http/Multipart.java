package org.jtak.http;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Streaming multipart/form-data reader that hands each part to the caller without buffering it. */
public final class Multipart {
    private static final int READ_BUFFER_BYTES = 8192;
    private static final int MAX_BOUNDARY_CHARS = 200;
    private static final int MAX_PART_HEADER_BYTES = 16 * 1024;

    private static final byte[] LINE_END = {'\r', '\n'};

    private final PushbackInputStream in;
    private final byte[] delimiter;
    private boolean finished;
    private Part current;

    /** The upload does not follow the multipart format. */
    public static final class FormatException extends IOException {
        private static final long serialVersionUID = 1L;

        FormatException(String message) {
            super(message);
        }
    }

    /** One part of the body. */
    public final class Part extends InputStream {
        public final Map<String, String> headers;
        public final String name;
        public final String filename;
        private boolean done;

        Part(Map<String, String> headers) {
            this.headers = headers;
            String cd = headers.getOrDefault("content-disposition", "");
            this.name = param(cd, "name");
            this.filename = param(cd, "filename");
        }

        public String contentType() {
            return headers.getOrDefault("content-type", "");
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (done || len == 0) {
                return done ? -1 : 0;
            }
            int want = Math.min(len, READ_BUFFER_BYTES) + delimiter.length;
            byte[] buf = new byte[want];
            int got = readSome(buf, want);
            if (got < delimiter.length) {
                throw new FormatException("multipart body ended before the closing boundary");
            }
            int at = indexOf(buf, got, delimiter);
            if (at == 0) {
                in.unread(buf, delimiter.length, got - delimiter.length);
                done = true;
                afterDelimiter();
                return -1;
            }
            int give = at > 0 ? at : got - (delimiter.length - 1);
            give = Math.min(give, len);
            System.arraycopy(buf, 0, b, off, give);
            in.unread(buf, give, got - give);
            return give;
        }

        void skipRest() throws IOException {
            byte[] tmp = new byte[READ_BUFFER_BYTES];
            while (read(tmp, 0, tmp.length) >= 0) {
                continue;
            }
        }
    }

    public Multipart(InputStream body, String boundary) {
        this.in = new PushbackInputStream(new SequenceInputStream(new ByteArrayInputStream(LINE_END), body), 64 * 1024);
        this.delimiter = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Returns the boundary parameter of a multipart content type, or null. */
    public static String boundary(String contentType) {
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/")) {
            return null;
        }
        String b = param(contentType, "boundary");
        return b == null || b.isEmpty() || b.length() > MAX_BOUNDARY_CHARS ? null : b;
    }

    static String param(String header, String name) {
        for (String p : splitOutsideQuotes(header)) {
            String t = p.trim();
            int eq = t.indexOf('=');
            if (eq > 0 && t.substring(0, eq).trim().equalsIgnoreCase(name)) {
                String v = t.substring(eq + 1).trim();
                if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                    v = v.substring(1, v.length() - 1).replace("\\\"", "\"").replace("%22", "\"");
                }
                return v;
            }
        }
        return null;
    }

    private static List<String> splitOutsideQuotes(String header) {
        List<String> parts = new ArrayList<>();
        boolean quoted = false;
        int start = 0;
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (c == '"' && (i == 0 || header.charAt(i - 1) != '\\')) {
                quoted = !quoted;
            } else if (c == ';' && !quoted) {
                parts.add(header.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(header.substring(start));
        return parts;
    }

    /** Advances to the next part, returning null after the last one. */
    public Part next() throws IOException {
        if (current == null && !finished) {
            // Text before the first boundary is skipped like a part nobody asked for.
            try (Part preamble = new Part(Map.of())) {
                preamble.skipRest();
            }
        } else if (current != null) {
            current.skipRest();
        }
        if (finished) {
            return null;
        }
        Map<String, String> headers = new HashMap<>();
        int total = 0;
        while (true) {
            String line = new String(HttpServer.readLine(in, false).getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            if (line.isEmpty()) {
                break;
            }
            total += line.length();
            if (total > MAX_PART_HEADER_BYTES) {
                throw new FormatException("multipart headers too large");
            }
            int c = line.indexOf(':');
            if (c > 0) {
                headers.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
            }
        }
        current = new Part(headers);
        return current;
    }

    private void afterDelimiter() throws IOException {
        int a = in.read();
        int b = in.read();
        if (a == '-' && b == '-') {
            finished = true;
            return;
        }
        while (a == ' ' || a == '\t') {
            a = b;
            b = in.read();
        }
        if (a != '\r' || b != '\n') {
            throw new FormatException("bad multipart boundary line");
        }
    }

    private int readSome(byte[] buf, int want) throws IOException {
        int got = 0;
        while (got < want) {
            int n = in.read(buf, got, want - got);
            if (n < 0) {
                break;
            }
            got += n;
        }
        return got;
    }

    private static int indexOf(byte[] b, int len, byte[] pat) {
        outer:
        for (int k = 0; k <= len - pat.length; k++) {
            for (int j = 0; j < pat.length; j++) {
                if (b[k + j] != pat[j]) {
                    continue outer;
                }
            }
            return k;
        }
        return -1;
    }
}
