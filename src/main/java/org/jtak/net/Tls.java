package org.jtak.net;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;
import java.net.Socket;
import java.security.Principal;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;

/** Builds TLS contexts from the server certificate and the trusted client CAs. */
public final class Tls {
    public static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

    private Tls() {
    }

    /** The server key and certificate chain, which can be replaced while listeners keep running. */
    public static final class Keys extends X509ExtendedKeyManager {
        private static final String ALIAS = "server";
        private volatile PrivateKey key;
        private volatile X509Certificate[] chain;

        public Keys(PrivateKey key, X509Certificate[] chain) {
            set(key, chain);
        }

        /** Replaces the key and chain that the next handshakes present. */
        public void set(PrivateKey newKey, X509Certificate[] newChain) {
            this.chain = newChain.clone();
            this.key = newKey;
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return new String[] {ALIAS};
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
            return ALIAS;
        }

        @Override
        public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
            return ALIAS;
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return new String[] {ALIAS};
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return keyType == null || keyType.equalsIgnoreCase(key.getAlgorithm()) ? ALIAS : null;
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
            return chooseServerAlias(keyType, issuers, null);
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return ALIAS.equals(alias) ? chain.clone() : null;
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return ALIAS.equals(alias) ? key : null;
        }
    }

    public static SSLContext context(PrivateKey key, X509Certificate[] chain, List<X509Certificate> trusted)
            throws GeneralSecurityException, IOException {
        return context(new Keys(key, chain), trusted);
    }

    public static SSLContext context(Keys keys, List<X509Certificate> trusted) throws GeneralSecurityException, IOException {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        int n = 0;
        for (X509Certificate c : trusted) {
            ts.setCertificateEntry("ca" + n++, c);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[] {keys}, tmf.getTrustManagers(), null);
        return ctx;
    }
}
