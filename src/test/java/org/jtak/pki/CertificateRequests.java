package org.jtak.pki;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.Signature;
import javax.security.auth.x500.X500Principal;

/** Builds the certificate requests that devices send. */
public final class CertificateRequests {
    private static final int ATTRIBUTES_TAG = 0xA0;

    private CertificateRequests() {
    }

    /** A request for the subject signed with the key, naming the signature algorithm by its object ID. */
    public static byte[] request(String subject, KeyPair key, String algorithm, String oid) throws GeneralSecurityException {
        byte[] info = Der.seq(Der.integer(0), new X500Principal(subject).getEncoded(), key.getPublic().getEncoded(),
            Der.tlv(ATTRIBUTES_TAG, new byte[0]));
        Signature s = Signature.getInstance(algorithm);
        s.initSign(key.getPrivate());
        s.update(info);
        return Der.seq(info, Der.seq(Der.oid(oid)), Der.bits(s.sign()));
    }
}
