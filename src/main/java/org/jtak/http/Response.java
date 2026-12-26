package org.jtak.http;

import org.jtak.util.Json;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** An HTTP response with a byte body, a file body or a streaming writer. */
public final class Response {
    private static final int WRITTEN_AT_ONCE_CHARS = 8192;

    /** Writes a streamed body. */
    public interface BodyWriter {
        void write(OutputStream out) throws IOException;
    }

    public int status;
    public final Map<String, String> headers = new LinkedHashMap<>();
    public final List<String> cookies = new ArrayList<>();
    public byte[] body = new byte[0];
    public Path file;
    /** The first byte of the file to send, for range requests. */
    public long fileOffset;
    /** How many bytes of the file to send, or -1 for the rest of it. */
    public long fileLength = -1;
    public BodyWriter writer;
    /** How many bytes the writer writes, or -1 when that is not known. */
    public long writtenLength = -1;
    /** Called after the response is written, with the connection and its streams, for protocol upgrades. */
    public Upgrade upgrade;

    /** Takes over a connection after a 101 response. */
    public interface Upgrade {
        void run(Socket socket, InputStream in, OutputStream out) throws IOException;
    }

    public Response(int status) {
        this.status = status;
    }

    public Response header(String k, String v) {
        headers.put(k, v);
        return this;
    }

    public Response status(int code) {
        this.status = code;
        return this;
    }

    public Response type(String ct) {
        return header("Content-Type", ct);
    }

    public static Response bytes(int status, String type, byte[] body) {
        Response r = new Response(status);
        r.body = body;
        r.type(type);
        return r;
    }

    public static Response text(int status, String text) {
        return bytes(status, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    public static Response ok(String text) {
        return text(200, text);
    }

    public static Response json(Object v) {
        return json(200, v);
    }

    public static Response json(int status, Object v) {
        return bytes(status, "application/json", Json.write(v).getBytes(StandardCharsets.UTF_8));
    }

    public static Response xml(String xml) {
        return bytes(200, "application/xml", xml.getBytes(StandardCharsets.UTF_8));
    }

    /** Writes the body while it is sent, so that it is never in memory as a whole. */
    public static Response written(String type, BodyWriter writer) {
        Response r = new Response(200).type(type);
        r.writer = writer;
        return r;
    }

    /** Like a written response, but runs the writer once before to tell the client the length. */
    public static Response measured(String type, BodyWriter writer) throws IOException {
        CountingStream counted = new CountingStream(OutputStream.nullOutputStream());
        writer.write(counted);
        Response r = written(type, writer);
        r.writtenLength = counted.bytes;
        return r;
    }

    /** Passes everything on and counts it. */
    static final class CountingStream extends FilterOutputStream {
        long bytes;

        CountingStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            bytes++;
        }

        @Override
        public void write(byte[] b, int offset, int length) throws IOException {
            out.write(b, offset, length);
            bytes += length;
        }
    }

    /** Writes a list one item after another, so that it is never in memory as a whole. */
    public static <T> Response jsonItems(Iterable<T> items) {
        return written("application/json", out -> {
            Writer text = new OutputStreamWriter(out, StandardCharsets.UTF_8);
            String separator = "[";
            for (T item : items) {
                text.append(separator);
                write(text, Json.write(item));
                separator = ",";
            }
            text.append(separator.equals("[") ? "[]" : "]").flush();
        });
    }

    // Piece by piece, because the writer copies whatever it gets at once.
    private static void write(Writer to, String text) throws IOException {
        for (int start = 0; start < text.length(); start += WRITTEN_AT_ONCE_CHARS) {
            to.write(text, start, Math.min(WRITTEN_AT_ONCE_CHARS, text.length() - start));
        }
    }

    /** Writes a document with these elements, each as its text, so that it is never in memory as a whole. */
    public static <T> Response xmlItems(String name, Iterable<T> elements) {
        return written("application/xml", out -> {
            Writer text = new OutputStreamWriter(out, StandardCharsets.UTF_8);
            text.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><").append(name).append('>');
            for (T element : elements) {
                write(text, element.toString());
            }
            text.append("</").append(name).append('>').flush();
        });
    }

    public static Response html(String html) {
        return bytes(200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
    }

    public static Response empty(int status) {
        return new Response(status);
    }

    public static Response file(Path p, String type) {
        Response r = new Response(200);
        r.file = p;
        r.type(type);
        return r;
    }

    public static Response redirect(String location) {
        return new Response(302).header("Location", location);
    }

    /** Wraps data in the TAK API result envelope that clients expect. */
    public static Response apiResult(String type, Object data) {
        return json(Json.map("version", "3", "type", type, "data", data, "nodeId", ApiInfo.nodeId()));
    }

    public Response attachment(String filename) {
        String safe = filename.replaceAll("[^A-Za-z0-9._ -]", "_");
        return header("Content-Disposition", "attachment; filename=\"" + safe + "\"");
    }

    public Response cookie(String c) {
        cookies.add(c);
        return this;
    }

    long length() throws IOException {
        if (writer != null) {
            return writtenLength;
        }
        if (file != null) {
            return fileLength >= 0 ? fileLength : Files.size(file) - fileOffset;
        }
        return body.length;
    }

    /** A file answering a single-range Range header with 206 or 416, or the whole file without one. */
    public static Response ranged(Path p, String type, String range) throws IOException {
        long size = Files.size(p);
        Response r = file(p, type).header("Accept-Ranges", "bytes");
        if (range == null || range.isBlank()) {
            return r;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(range.strip());
        if (!m.matches() || m.group(1).isEmpty() && m.group(2).isEmpty()) {
            return r;
        }
        long start;
        long end;
        try {
            if (m.group(1).isEmpty()) {
                long suffix = Long.parseLong(m.group(2));
                start = Math.max(0, size - suffix);
                end = size - 1;
            } else {
                start = Long.parseLong(m.group(1));
                end = m.group(2).isEmpty() ? size - 1 : Math.min(Long.parseLong(m.group(2)), size - 1);
            }
        } catch (NumberFormatException e) {
            return r;
        }
        if (start >= size || start > end) {
            Response bad = new Response(416).header("Content-Range", "bytes */" + size);
            bad.body = new byte[0];
            return bad;
        }
        r.status = 206;
        r.fileOffset = start;
        r.fileLength = end - start + 1;
        return r.header("Content-Range", "bytes " + start + "-" + end + "/" + size);
    }

    /** Holder for the node id shown in API envelopes. */
    public static final class ApiInfo {
        private static volatile String node = "";

        private ApiInfo() {
        }

        public static String nodeId() {
            return node;
        }

        public static void nodeId(String id) {
            node = id;
        }
    }
}
