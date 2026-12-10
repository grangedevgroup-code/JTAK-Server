package org.jtak.voice;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/** Mumble's AES-128 OCB2 voice packet encryption with its rolling nonces, replay check and loss counters. */
final class OcbCrypt {
    private static final int BLOCK = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    // The first IV byte counts packets and wraps around, and late packets up to this many back are still accepted.
    private static final int IV_BYTE_VALUES = 256;
    private static final int LATE_WINDOW_PACKETS = 30;

    final byte[] key = new byte[BLOCK];
    final byte[] encryptIv = new byte[BLOCK];
    final byte[] decryptIv = new byte[BLOCK];
    private final byte[] history = new byte[IV_BYTE_VALUES];
    private final boolean[] seen = new boolean[IV_BYTE_VALUES];
    private final Cipher enc;
    private final Cipher dec;
    final AtomicInteger good = new AtomicInteger();
    final AtomicInteger late = new AtomicInteger();
    final AtomicInteger lost = new AtomicInteger();

    /** A state with a fresh random key and nonces. */
    OcbCrypt() {
        this(randomKey());
        RANDOM.nextBytes(encryptIv);
        RANDOM.nextBytes(decryptIv);
    }

    /** A state with the given key and zero nonces. */
    OcbCrypt(byte[] k) {
        System.arraycopy(k, 0, key, 0, BLOCK);
        try {
            enc = Cipher.getInstance("AES/ECB/NoPadding");
            enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            dec = Cipher.getInstance("AES/ECB/NoPadding");
            dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] randomKey() {
        byte[] k = new byte[BLOCK];
        RANDOM.nextBytes(k);
        return k;
    }

    private void aesEncrypt(byte[] in, byte[] out) {
        try {
            enc.doFinal(in, 0, BLOCK, out, 0);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private void aesDecrypt(byte[] in, byte[] out) {
        try {
            dec.doFinal(in, 0, BLOCK, out, 0);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // Doubles a block in the OCB field, where a carry out of the top bit folds back in as 0x87.
    private static void s2(byte[] b) {
        int carry = (b[0] & 0xff) >>> 7;
        for (int i = 0; i < BLOCK - 1; i++) {
            b[i] = (byte) ((b[i] & 0xff) << 1 | (b[i + 1] & 0xff) >>> 7);
        }
        b[BLOCK - 1] = (byte) (((b[BLOCK - 1] & 0xff) << 1) ^ (carry * 0x87));
    }

    private static void s3(byte[] b) {
        byte[] t = b.clone();
        s2(b);
        for (int i = 0; i < BLOCK; i++) {
            b[i] ^= t[i];
        }
    }

    private static void xor(byte[] dst, int dOff, byte[] a, int aOff, byte[] b, int bOff) {
        for (int i = 0; i < BLOCK; i++) {
            dst[dOff + i] = (byte) (a[aOff + i] ^ b[bOff + i]);
        }
    }

    /** Encrypts plain into out with the given nonce and returns the full tag. */
    byte[] ocbEncrypt(byte[] plain, byte[] out, int outOff, byte[] nonce) {
        byte[] delta = new byte[BLOCK];
        byte[] checksum = new byte[BLOCK];
        byte[] tmp = new byte[BLOCK];
        byte[] pad = new byte[BLOCK];
        aesEncrypt(nonce, delta);
        int n = plain.length;
        int off = 0;
        while (n > BLOCK) {
            boolean flip = false;
            if (n - BLOCK <= BLOCK) {
                int sum = 0;
                for (int i = 0; i < BLOCK - 1; i++) {
                    sum |= plain[off + i];
                }
                flip = sum == 0;
            }
            s2(delta);
            xor(tmp, 0, delta, 0, plain, off);
            if (flip) {
                tmp[0] ^= 1;
            }
            aesEncrypt(tmp, tmp);
            xor(out, outOff + off, delta, 0, tmp, 0);
            xor(checksum, 0, checksum, 0, plain, off);
            if (flip) {
                checksum[0] ^= 1;
            }
            n -= BLOCK;
            off += BLOCK;
        }
        s2(delta);
        Arrays.fill(tmp, (byte) 0);
        int bits = n * Byte.SIZE;
        tmp[BLOCK - 2] = (byte) (bits >>> Byte.SIZE);
        tmp[BLOCK - 1] = (byte) bits;
        xor(tmp, 0, tmp, 0, delta, 0);
        aesEncrypt(tmp, pad);
        System.arraycopy(plain, off, tmp, 0, n);
        System.arraycopy(pad, n, tmp, n, BLOCK - n);
        xor(checksum, 0, checksum, 0, tmp, 0);
        xor(tmp, 0, tmp, 0, pad, 0);
        System.arraycopy(tmp, 0, out, outOff + off, n);
        s3(delta);
        byte[] tag = new byte[BLOCK];
        xor(tmp, 0, delta, 0, checksum, 0);
        aesEncrypt(tmp, tag);
        return tag;
    }

    /** Decrypts enc into plain, returning the tag, or null when the last block looks forged. */
    byte[] ocbDecrypt(byte[] src, int srcOff, int len, byte[] plain, byte[] nonce) {
        byte[] delta = new byte[BLOCK];
        byte[] checksum = new byte[BLOCK];
        byte[] tmp = new byte[BLOCK];
        byte[] pad = new byte[BLOCK];
        aesEncrypt(nonce, delta);
        int n = len;
        int off = 0;
        while (n > BLOCK) {
            s2(delta);
            xor(tmp, 0, delta, 0, src, srcOff + off);
            aesDecrypt(tmp, tmp);
            xor(plain, off, delta, 0, tmp, 0);
            xor(checksum, 0, checksum, 0, plain, off);
            n -= BLOCK;
            off += BLOCK;
        }
        s2(delta);
        Arrays.fill(tmp, (byte) 0);
        int bits = n * Byte.SIZE;
        tmp[BLOCK - 2] = (byte) (bits >>> Byte.SIZE);
        tmp[BLOCK - 1] = (byte) bits;
        xor(tmp, 0, tmp, 0, delta, 0);
        aesEncrypt(tmp, pad);
        Arrays.fill(tmp, (byte) 0);
        System.arraycopy(src, srcOff + off, tmp, 0, n);
        xor(tmp, 0, tmp, 0, pad, 0);
        xor(checksum, 0, checksum, 0, tmp, 0);
        System.arraycopy(tmp, 0, plain, off, n);
        boolean ok = !MessageDigest.isEqual(Arrays.copyOf(tmp, BLOCK - 1), Arrays.copyOf(delta, BLOCK - 1));
        s3(delta);
        byte[] tag = new byte[BLOCK];
        xor(tmp, 0, delta, 0, checksum, 0);
        aesEncrypt(tmp, tag);
        return ok ? tag : null;
    }

    /** Encrypts one voice packet with the next nonce. */
    synchronized byte[] encrypt(byte[] plain) {
        for (int i = 0; i < BLOCK; i++) {
            encryptIv[i]++;
            if (encryptIv[i] != 0) {
                break;
            }
        }
        byte[] out = new byte[plain.length + 4];
        byte[] tag = ocbEncrypt(plain, out, 4, encryptIv);
        out[0] = encryptIv[0];
        System.arraycopy(tag, 0, out, 1, 3);
        return out;
    }

    /** Decrypts one voice packet, or returns null when it is forged, replayed or too old. */
    synchronized byte[] decrypt(byte[] src) {
        if (src.length < 4) {
            return null;
        }
        byte[] save = decryptIv.clone();
        int ivbyte = src[0] & 0xff;
        int cur = decryptIv[0] & 0xff;
        boolean restore = false;
        int lateN = 0;
        int lostN = 0;
        if (((cur + 1) & 0xff) == ivbyte) {
            if (ivbyte > cur) {
                decryptIv[0] = (byte) ivbyte;
            } else {
                decryptIv[0] = (byte) ivbyte;
                for (int i = 1; i < BLOCK; i++) {
                    decryptIv[i]++;
                    if (decryptIv[i] != 0) {
                        break;
                    }
                }
            }
        } else {
            int diff = ivbyte - cur;
            if (diff > IV_BYTE_VALUES / 2) {
                diff -= IV_BYTE_VALUES;
            } else if (diff < -IV_BYTE_VALUES / 2) {
                diff += IV_BYTE_VALUES;
            }
            if (ivbyte < cur && diff > -LATE_WINDOW_PACKETS && diff < 0) {
                lateN = 1;
                lostN = -1;
                decryptIv[0] = (byte) ivbyte;
                restore = true;
            } else if (ivbyte > cur && diff > -LATE_WINDOW_PACKETS && diff < 0) {
                lateN = 1;
                lostN = -1;
                decryptIv[0] = (byte) ivbyte;
                for (int i = 1; i < BLOCK; i++) {
                    decryptIv[i]--;
                    if (decryptIv[i] != (byte) 0xff) {
                        break;
                    }
                }
                restore = true;
            } else if (ivbyte > cur && diff > 0) {
                lostN = ivbyte - cur - 1;
                decryptIv[0] = (byte) ivbyte;
            } else if (ivbyte < cur && diff > 0) {
                lostN = IV_BYTE_VALUES - cur + ivbyte - 1;
                decryptIv[0] = (byte) ivbyte;
                for (int i = 1; i < BLOCK; i++) {
                    decryptIv[i]++;
                    if (decryptIv[i] != 0) {
                        break;
                    }
                }
            } else {
                return null;
            }
            int slot = decryptIv[0] & 0xff;
            if (seen[slot] && history[slot] == decryptIv[1]) {
                System.arraycopy(save, 0, decryptIv, 0, BLOCK);
                return null;
            }
        }
        byte[] plain = new byte[src.length - 4];
        byte[] tag = ocbDecrypt(src, 4, src.length - 4, plain, decryptIv);
        if (tag == null || !MessageDigest.isEqual(Arrays.copyOf(tag, 3), Arrays.copyOfRange(src, 1, 4))) {
            System.arraycopy(save, 0, decryptIv, 0, BLOCK);
            return null;
        }
        int slot = decryptIv[0] & 0xff;
        history[slot] = decryptIv[1];
        seen[slot] = true;
        if (restore) {
            System.arraycopy(save, 0, decryptIv, 0, BLOCK);
        }
        good.incrementAndGet();
        if (lateN > 0) {
            late.addAndGet(lateN);
        }
        if (lostN > 0) {
            lost.addAndGet(lostN);
        }
        return plain;
    }
}
