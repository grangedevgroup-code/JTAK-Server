package org.jtak.agent;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Checks that a release program was signed with the JTAK release key. */
public final class ReleaseSignature {
    private static final String ALGORITHM = "Ed25519";
    // The public half of the release key, as a base64 X.509 key.
    private static final String RELEASE_KEY = "MCowBQYDK2VwAyEAQC4EI/SPkZkyFaCVuo530XT46J1oeZDkoua2Icn7wb4=";
    /** The ending of the signature file published beside each release program. */
    public static final String FILE_SUFFIX = ".sig";
    /** No signature file is longer than this. */
    public static final int MAX_FILE_BYTES = 1024;

    private ReleaseSignature() {
    }

    /** The key that signs published releases. */
    public static PublicKey releaseKey() {
        try {
            return KeyFactory.getInstance(ALGORITHM).generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(RELEASE_KEY)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("the built-in release key cannot be read", e);
        }
    }

    /** The file name of a release program. */
    public static String programName(String version) {
        return "jtak-server-" + version + ".jar";
    }

    /** The checksum line that the release key signs, in the format sha256sum prints. */
    public static byte[] signedLine(String version, String sha256) {
        return (sha256 + "  " + programName(version) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** True when the base64 signature was made by the key for this version and checksum. */
    public static boolean valid(PublicKey key, String version, String sha256, String signature) {
        try {
            Signature check = Signature.getInstance(ALGORITHM);
            check.initVerify(key);
            check.update(signedLine(version, sha256));
            return check.verify(Base64.getDecoder().decode(signature.strip()));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // A signature that cannot be decoded is treated the same as a wrong one.
            return false;
        }
    }
}
