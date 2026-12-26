package org.jtak.auth;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import org.jtak.pki.Der;
import org.jtak.util.Digests;


/**
 * Signs passes that let one person watch one live stream. They go into the stream's address because ATAK plays an
 * address as it is, never asks for a sign-in and writes the address to its log, where a password must not end up.
 */
public final class VideoPass {
    /** The user name that stands before a pass in a stream address. */
    public static final String LOGIN = "videopass";
    /** Players made with FFmpeg, ATAK's among them, cut off what is longer than this before the @ of an address. */
    public static final int MAX_SIGN_IN_CHARS = 127;
    private static final Pattern IN_ADDRESS = Pattern.compile("(^|//)" + LOGIN + ":[^@/]*@");
    private static final int SIGNATURE_BYTES = 16;
    // The signature, the time the pass ends in seconds and the kind of holder come before the holder.
    private static final int KIND_AT = SIGNATURE_BYTES + Integer.BYTES;
    private static final byte USER = 'u';
    private static final byte CERTIFICATE = 'c';

    private final byte[] key;
    private final UnaryOperator<String> passwordMark;

    /** Signs with the key in a file, and with the mark of a user's password so that a new password ends the passes made before it. */
    public VideoPass(Path keyFile, UnaryOperator<String> passwordMark) throws IOException {
        this.key = org.jtak.core.Missions.loadKey(keyFile);
        this.passwordMark = passwordMark;
    }

    /** Who may use a pass, which is a user by name or the owner of a certificate by its serial number, with the other left empty. */
    public record Holder(String user, String certSerial) {
    }

    /** Signs a pass for a stream, or returns null when the user's name is too long for a stream address. */
    public String issue(Holder holder, String stream, Duration life) {
        boolean certificate = !holder.certSerial().isEmpty();
        byte[] who = certificate ? new BigInteger(holder.certSerial(), 16).toByteArray() : holder.user().getBytes(StandardCharsets.UTF_8);
        ByteBuffer pass = ByteBuffer.allocate(KIND_AT + 1 + who.length);
        pass.position(SIGNATURE_BYTES);
        pass.putInt((int) Instant.now().plus(life).getEpochSecond()).put(certificate ? CERTIFICATE : USER).put(who);
        pass.put(0, sign(pass.array(), holder, stream));
        String text = Base64.getUrlEncoder().withoutPadding().encodeToString(pass.array());
        return LOGIN.length() + 1 + text.length() > MAX_SIGN_IN_CHARS ? null : text;
    }

    /** Returns who holds a pass for this stream, or null when it is forged, expired or for another stream. */
    public Holder check(String pass, String stream) {
        byte[] raw;
        try {
            raw = Base64.getUrlDecoder().decode(pass);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (raw.length <= KIND_AT + 1) {
            return null;
        }
        Holder holder = holderOf(raw);
        boolean isSigned = MessageDigest.isEqual(Arrays.copyOf(raw, SIGNATURE_BYTES), sign(raw, holder, stream));
        boolean isOver = Integer.toUnsignedLong(ByteBuffer.wrap(raw).getInt(SIGNATURE_BYTES)) <= Instant.now().getEpochSecond();
        return isSigned && !isOver ? holder : null;
    }

    private static Holder holderOf(byte[] pass) {
        byte[] who = Arrays.copyOfRange(pass, KIND_AT + 1, pass.length);
        return pass[KIND_AT] == CERTIFICATE ? new Holder("", new BigInteger(who).toString(16))
                : new Holder(new String(who, StandardCharsets.UTF_8), "");
    }

    /** An address without the pass in it, so that nobody saves theirs for others to use. */
    public static String removeFrom(String address) {
        return IN_ADDRESS.matcher(address).replaceFirst("$1");
    }

    private byte[] sign(byte[] pass, Holder holder, String stream) {
        String mark = holder.user().isEmpty() ? "" : passwordMark.apply(holder.user());
        // The first line keeps a signature made here from passing as one of the other tokens signed with the same key.
        byte[] heading = (LOGIN + "\n" + stream + "\n" + mark + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] signed = Der.concat(heading, Arrays.copyOfRange(pass, SIGNATURE_BYTES, pass.length));
        return Arrays.copyOf(Digests.hmacSha256(key, signed), SIGNATURE_BYTES);
    }
}
