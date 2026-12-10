package org.jtak.auth;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

/** The bcrypt password hash, compatible with the $2a$, $2b$ and $2y$ formats. */
public final class Bcrypt {
    private static final String ALPHABET = "./ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final int[] DECODE = new int[128];
    // Blowfish keeps an 18-word P array and four S-boxes of 256 words, all started from the digits of pi.
    private static final int P_WORDS = 18;
    private static final int S_BOX_WORDS = 256;
    private static final int S_WORDS = S_BOX_WORDS * 4;
    private static final int[] PI_WORDS = piWords(P_WORDS + S_WORDS);
    // Bcrypt reads at most 72 password bytes and stores a 16-byte salt and a 23-byte hash.
    public static final int MAX_PASSWORD_BYTES = 72;
    private static final int SALT_BYTES = 16;
    private static final int HASH_BYTES = 23;
    private static final int MIN_COST = 4;
    private static final int MAX_COST = 31;
    // A setting reads like $2b$12$ followed by the 22-character salt.
    private static final int PREFIX_CHARS = 7;
    private static final int SETTING_CHARS = 29;
    private static final int[] MAGIC = words("OrpheanBeholderScryDoubt".getBytes(StandardCharsets.US_ASCII));
    private static final SecureRandom RNG = new SecureRandom();
    public static final int DEFAULT_COST = 10;

    static {
        Arrays.fill(DECODE, -1);
        for (int k = 0; k < ALPHABET.length(); k++) {
            DECODE[ALPHABET.charAt(k)] = k;
        }
    }

    private final int[] p = new int[P_WORDS];
    private final int[] s = new int[S_WORDS];

    private Bcrypt() {
        System.arraycopy(PI_WORDS, 0, p, 0, P_WORDS);
        System.arraycopy(PI_WORDS, P_WORDS, s, 0, S_WORDS);
    }

    /** Computes the fractional hexadecimal digits of pi that seed Blowfish. */
    // Computes the hexadecimal digits of pi with Machin's formula, which Blowfish uses as its starting state.
    @SuppressWarnings("checkstyle:magicnumber")
    static int[] piWords(int count) {
        int bits = count * 32 + 64;
        BigInteger one = BigInteger.ONE.shiftLeft(bits);
        BigInteger pi = arctanInverse(5, one).shiftLeft(4).subtract(arctanInverse(239, one).shiftLeft(2));
        BigInteger frac = pi.subtract(BigInteger.valueOf(3).shiftLeft(bits)).shiftRight(64);
        int[] out = new int[count];
        for (int k = 0; k < count; k++) {
            out[k] = frac.shiftRight((count - 1 - k) * 32).intValue();
        }
        return out;
    }

    private static BigInteger arctanInverse(int x, BigInteger one) {
        BigInteger xx = BigInteger.valueOf((long) x * x);
        BigInteger term = one.divide(BigInteger.valueOf(x));
        BigInteger sum = term;
        boolean neg = true;
        for (long n = 3; term.signum() != 0; n += 2) {
            term = term.divide(xx);
            BigInteger t = term.divide(BigInteger.valueOf(n));
            sum = neg ? sum.subtract(t) : sum.add(t);
            neg = !neg;
        }
        return sum;
    }

    private static int[] words(byte[] b) {
        int[] w = new int[b.length / 4];
        for (int k = 0; k < w.length; k++) {
            w[k] = ((b[4 * k] & 0xff) << 24) | ((b[4 * k + 1] & 0xff) << 16) | ((b[4 * k + 2] & 0xff) << 8)
                    | (b[4 * k + 3] & 0xff);
        }
        return w;
    }

    // The Blowfish round function, mixing one word through the four S-boxes.
    @SuppressWarnings("checkstyle:magicnumber")
    private int f(int x) {
        return ((s[x >>> 24] + s[256 | ((x >>> 16) & 0xff)]) ^ s[512 | ((x >>> 8) & 0xff)]) + s[768 | (x & 0xff)];
    }

    // Runs the 16 Blowfish rounds on one 64-bit block.
    @SuppressWarnings("checkstyle:magicnumber")
    private void encipher(int[] lr, int off) {
        int l = lr[off];
        int r = lr[off + 1];
        l ^= p[0];
        for (int k = 1; k <= 16; k += 2) {
            r ^= f(l) ^ p[k];
            l ^= f(r) ^ p[k + 1];
        }
        lr[off] = r ^ p[17];
        lr[off + 1] = l;
    }

    private static int streamWord(byte[] data, int[] pos) {
        int w = 0;
        for (int k = 0; k < 4; k++) {
            w = (w << 8) | (data[pos[0]] & 0xff);
            pos[0] = (pos[0] + 1) % data.length;
        }
        return w;
    }

    // Mixes the salt and key into the cipher state as the bcrypt setup step defines.
    @SuppressWarnings("checkstyle:magicnumber")
    private void expand(byte[] salt, byte[] key) {
        int[] kp = {0};
        for (int k = 0; k < 18; k++) {
            p[k] ^= streamWord(key, kp);
        }
        int[] lr = {0, 0};
        int[] sp = {0};
        for (int k = 0; k < 18; k += 2) {
            if (salt != null) {
                lr[0] ^= streamWord(salt, sp);
                lr[1] ^= streamWord(salt, sp);
            }
            encipher(lr, 0);
            p[k] = lr[0];
            p[k + 1] = lr[1];
        }
        for (int k = 0; k < 1024; k += 2) {
            if (salt != null) {
                lr[0] ^= streamWord(salt, sp);
                lr[1] ^= streamWord(salt, sp);
            }
            encipher(lr, 0);
            s[k] = lr[0];
            s[k + 1] = lr[1];
        }
    }

    // Runs the expensive bcrypt setup and encrypts the fixed text 64 times.
    @SuppressWarnings("checkstyle:magicnumber")
    private static byte[] raw(byte[] password, byte[] salt, int cost) {
        Bcrypt b = new Bcrypt();
        b.expand(salt, password);
        long rounds = 1L << cost;
        for (long k = 0; k < rounds; k++) {
            b.expand(null, password);
            b.expand(null, salt);
        }
        int[] c = MAGIC.clone();
        for (int k = 0; k < 64; k++) {
            for (int j = 0; j < c.length; j += 2) {
                b.encipher(c, j);
            }
        }
        byte[] out = new byte[c.length * 4];
        for (int k = 0; k < c.length; k++) {
            out[4 * k] = (byte) (c[k] >>> 24);
            out[4 * k + 1] = (byte) (c[k] >>> 16);
            out[4 * k + 2] = (byte) (c[k] >>> 8);
            out[4 * k + 3] = (byte) c[k];
        }
        return Arrays.copyOf(out, 23);
    }

    private static String encode(byte[] d, int len) {
        StringBuilder b = new StringBuilder();
        int k = 0;
        while (k < len) {
            int c1 = d[k++] & 0xff;
            b.append(ALPHABET.charAt(c1 >> 2));
            c1 = (c1 & 0x03) << 4;
            if (k >= len) {
                b.append(ALPHABET.charAt(c1));
                break;
            }
            int c2 = d[k++] & 0xff;
            c1 |= c2 >> 4;
            b.append(ALPHABET.charAt(c1));
            c1 = (c2 & 0x0f) << 2;
            if (k >= len) {
                b.append(ALPHABET.charAt(c1));
                break;
            }
            c2 = d[k++] & 0xff;
            c1 |= c2 >> 6;
            b.append(ALPHABET.charAt(c1));
            b.append(ALPHABET.charAt(c2 & 0x3f));
        }
        return b.toString();
    }

    private static byte[] decode(String s, int max) {
        byte[] out = new byte[max];
        int n = 0;
        int k = 0;
        while (k < s.length() - 1 && n < max) {
            int c1 = val(s.charAt(k++));
            int c2 = val(s.charAt(k++));
            out[n++] = (byte) ((c1 << 2) | ((c2 & 0x30) >> 4));
            if (n >= max || k >= s.length()) {
                break;
            }
            int c3 = val(s.charAt(k++));
            out[n++] = (byte) (((c2 & 0x0f) << 4) | ((c3 & 0x3c) >> 2));
            if (n >= max || k >= s.length()) {
                break;
            }
            int c4 = val(s.charAt(k++));
            out[n++] = (byte) (((c3 & 0x03) << 6) | c4);
        }
        return Arrays.copyOf(out, n);
    }

    private static int val(char c) {
        int v = c < 128 ? DECODE[c] : -1;
        if (v < 0) {
            throw new IllegalArgumentException("bad bcrypt character");
        }
        return v;
    }

    private static byte[] keyBytes(String password) {
        byte[] pw = password.getBytes(StandardCharsets.UTF_8);
        byte[] key = Arrays.copyOf(pw, Math.min(pw.length + 1, MAX_PASSWORD_BYTES));
        if (pw.length < MAX_PASSWORD_BYTES) {
            key[pw.length] = 0;
        }
        return key;
    }

    public static String hash(String password) {
        return hash(password, DEFAULT_COST);
    }

    public static String hash(String password, int cost) {
        byte[] salt = new byte[SALT_BYTES];
        RNG.nextBytes(salt);
        return hash(password, "$2b$" + (cost < 10 ? "0" : "") + cost + "$" + encode(salt, SALT_BYTES));
    }

    /** Hashes a password with the version, cost and salt of an existing hash or salt string. */
    public static String hash(String password, String setting) {
        if (setting.length() < SETTING_CHARS
                || setting.charAt(0) != '$'
                || setting.charAt(1) != '2'
                || setting.charAt(3) != '$'
                || setting.charAt(6) != '$') {
            throw new IllegalArgumentException("not a bcrypt hash");
        }
        char minor = setting.charAt(2);
        if (minor != 'a' && minor != 'b' && minor != 'y') {
            throw new IllegalArgumentException("unsupported bcrypt version");
        }
        int cost = Integer.parseInt(setting.substring(4, 6));
        if (cost < MIN_COST || cost > MAX_COST) {
            throw new IllegalArgumentException("bcrypt cost out of range");
        }
        String saltText = setting.substring(PREFIX_CHARS, SETTING_CHARS);
        byte[] salt = decode(saltText, SALT_BYTES);
        byte[] h = raw(keyBytes(password), salt, cost);
        return setting.substring(0, PREFIX_CHARS) + encode(salt, SALT_BYTES) + encode(h, HASH_BYTES);
    }

    public static boolean isHash(String s) {
        return s != null && s.length() == 60 && s.startsWith("$2") && s.charAt(3) == '$' && s.charAt(6) == '$';
    }

    public static boolean verify(String password, String hash) {
        if (!isHash(hash)) {
            return false;
        }
        try {
            byte[] a = hash(password, hash).getBytes(StandardCharsets.US_ASCII);
            return MessageDigest.isEqual(a, hash.getBytes(StandardCharsets.US_ASCII));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
