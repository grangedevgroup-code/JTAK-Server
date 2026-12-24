package org.jtak.cot;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Splits a TAK client stream into XML CoT events or TAK protocol stream frames. */
public final class StreamReader {
    // A 32-bit length takes at most five 7-bit groups, so a longer prefix is malformed.
    private static final int MAX_VARINT_SHIFT = 35;
    private static final byte[] START = "<event".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] END = "</event>".getBytes(StandardCharsets.US_ASCII);
    public static final int MAGIC = 0xbf;

    private final InputStream in;
    private final int maxMessage;
    private byte[] buf = new byte[16 * 1024];
    private int pos;
    private int len;
    // How far past pos the unfinished event was already searched, and what was found there.
    private int tagScanned;
    private int endScanned;
    private char openQuote;
    private boolean protobuf;

    /** One framed message. */
    public record Frame(byte[] data, boolean protobuf) {
    }

    /** Thrown when a message is larger than the configured limit. */
    public static final class TooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        TooLargeException(int limit) {
            super("message larger than " + limit + " bytes");
        }
    }

    public StreamReader(InputStream in, int maxMessage) {
        this.in = in;
        this.maxMessage = maxMessage;
    }

    /** Switches the stream to TAK protocol framing after a successful negotiation. */
    public void useProtobuf() {
        protobuf = true;
    }

    public boolean isProtobuf() {
        return protobuf;
    }

    /** Returns the next message, or null at end of stream. */
    public Frame next() throws IOException {
        while (true) {
            if (protobuf || (len > pos && (buf[pos] & 0xff) == MAGIC)) {
                Frame f = nextProto();
                if (f != null) {
                    return f;
                }
            } else {
                Frame f = nextXml();
                if (f != null) {
                    return f;
                }
            }
            if (!fill()) {
                return null;
            }
        }
    }

    private Frame nextProto() throws IOException {
        int p = pos;
        while (p < len && (buf[p] & 0xff) != MAGIC) {
            p++;
        }
        if (p >= len) {
            pos = len;
            return null;
        }
        int q = p + 1;
        long size = 0;
        int shift = 0;
        while (true) {
            if (q >= len) {
                return null;
            }
            int b = buf[q++] & 0xff;
            size |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
            if (shift > MAX_VARINT_SHIFT) {
                throw new IOException("bad TAK protocol frame length");
            }
        }
        if (size > maxMessage) {
            throw new TooLargeException(maxMessage);
        }
        if (len - q < size) {
            ensure((int) (q - p + size));
            return null;
        }
        byte[] out = Arrays.copyOfRange(buf, q, q + (int) size);
        pos = q + (int) size;
        return new Frame(out, true);
    }

    private Frame nextXml() throws IOException {
        int s = indexOf(START, pos);
        if (s < 0) {
            int keep = Math.max(pos, len - START.length);
            pos = keep;
            return null;
        }
        pos = s;
        int tagEnd = -1;
        char quote = openQuote;
        for (int k = s + Math.max(START.length, tagScanned); k < len; k++) {
            char c = (char) (buf[k] & 0xff);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                tagEnd = k;
                break;
            }
        }
        if (tagEnd < 0) {
            tagScanned = len - s;
            openQuote = quote;
            checkSize(len - s);
            return null;
        }
        tagScanned = tagEnd - s;
        openQuote = 0;
        if (buf[tagEnd - 1] == '/') {
            startOver();
            byte[] out = Arrays.copyOfRange(buf, s, tagEnd + 1);
            pos = tagEnd + 1;
            return new Frame(out, false);
        }
        int e = indexOf(END, Math.max(tagEnd, s + endScanned));
        if (e < 0) {
            endScanned = Math.max(0, len - s - END.length);
            checkSize(len - s);
            return null;
        }
        startOver();
        int end = e + END.length;
        checkSize(end - s);
        byte[] out = Arrays.copyOfRange(buf, s, end);
        pos = end;
        return new Frame(out, false);
    }

    private void startOver() {
        tagScanned = 0;
        endScanned = 0;
        openQuote = 0;
    }

    private void checkSize(int pending) throws IOException {
        if (pending > maxMessage) {
            throw new TooLargeException(maxMessage);
        }
    }

    private int indexOf(byte[] pat, int from) {
        outer:
        for (int k = from; k <= len - pat.length; k++) {
            for (int j = 0; j < pat.length; j++) {
                if (buf[k + j] != pat[j]) {
                    continue outer;
                }
            }
            return k;
        }
        return -1;
    }

    private void ensure(int need) {
        if (need > buf.length) {
            buf = Arrays.copyOf(buf, Math.max(need, buf.length * 2));
        }
    }

    private boolean fill() throws IOException {
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, len - pos);
            len -= pos;
            pos = 0;
        }
        if (len == buf.length) {
            if (buf.length >= maxMessage + 16) {
                throw new TooLargeException(maxMessage);
            }
            buf = Arrays.copyOf(buf, Math.min(buf.length * 2, maxMessage + 16));
        }
        int n = in.read(buf, len, buf.length - len);
        if (n < 0) {
            return false;
        }
        if (n == 0) {
            throw new EOFException("stream returned no data");
        }
        len += n;
        return true;
    }
}
