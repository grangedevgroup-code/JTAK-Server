package org.jtak.net;

import org.jtak.pki.CertAuthority;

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
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;

/** Builds TLS contexts from the server certificate and the trusted client CAs. */
public final class Tls {
    public static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

    static {
        // Without this a client can keep the server busy with one handshake after the other on a single connection.
        System.setProperty("jdk.tls.rejectClientInitiatedRenegotiation", "true");
    }

    private Tls() {
    }

    /** The server key and certificate chain, which can be replaced while listeners keep running. */
    public static final class Keys extends X509ExtendedKeyManager {
        private static final String ALIAS = "server";
        private static final String PUBLIC = "public";
        private volatile PrivateKey key;
        private volatile X509Certificate[] chain;
        private volatile Shown open;

        /** A key and its chain, which are always replaced together. */
        private record Shown(PrivateKey key, X509Certificate[] chain) {
        }

        public Keys(PrivateKey key, X509Certificate[] chain) {
            set(key, chain);
        }

        /** Replaces the key and chain that the next handshakes present. */
        public void set(PrivateKey newKey, X509Certificate[] newChain) {
            this.chain = newChain.clone();
            this.key = newKey;
        }

        /** Sets the publicly trusted certificate shown to clients that ask for its names, or clears it with nulls. */
        public void setPublic(PrivateKey newKey, X509Certificate[] newChain) {
            this.open = newChain == null ? null : new Shown(newKey, newChain.clone());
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
            SSLSession hs = socket instanceof SSLSocket ss ? ss.getHandshakeSession() : null;
            return choose(keyType, hs);
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
            return choose(keyType, engine.getHandshakeSession());
        }

        private String choose(String keyType, SSLSession hs) {
            Shown shown = open;
            if (shown != null && keyType.equalsIgnoreCase(shown.key.getAlgorithm())
                    && hs instanceof ExtendedSSLSession es && covers(shown.chain[0], es.getRequestedServerNames())) {
                return PUBLIC;
            }
            return keyType.equalsIgnoreCase(key.getAlgorithm()) ? ALIAS : null;
        }

        public static boolean covers(X509Certificate c, List<SNIServerName> names) {
            try {
                c.checkValidity();
                for (SNIServerName n : names) {
                    if (n instanceof SNIHostName h && matches(c, h.getAsciiName())) {
                        return true;
                    }
                }
            } catch (java.security.cert.CertificateException e) {
                return false;
            }
            return false;
        }

        /** Whether a wildcard name like *.example.com covers the host, which must add exactly one label. */
        static boolean wildcardCovers(String pattern, String host) {
            if (!pattern.startsWith("*.")) {
                return false;
            }
            String suffix = pattern.substring(1);
            if (!host.endsWith(suffix)) {
                return false;
            }
            String label = host.substring(0, host.length() - suffix.length());
            return !label.isEmpty() && label.indexOf('.') < 0;
        }

        static boolean matches(X509Certificate c, String host) {
            String h = host.toLowerCase(java.util.Locale.ROOT);
            return CertAuthority.dnsNamesOf(c).stream().map(d -> d.toLowerCase(java.util.Locale.ROOT)).anyMatch(d -> d.equals(h) || wildcardCovers(d, h));
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            Shown shown = open;
            if (ALIAS.equals(alias)) {
                return chain.clone();
            }
            return PUBLIC.equals(alias) && shown != null ? shown.chain.clone() : null;
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            if (ALIAS.equals(alias)) {
                return key;
            }
            Shown shown = open;
            return PUBLIC.equals(alias) && shown != null ? shown.key : null;
        }
    }

    public static SSLContext context(PrivateKey key, X509Certificate[] chain, List<X509Certificate> trusted)
            throws GeneralSecurityException, IOException {
        return context(new Keys(key, chain), trusted);
    }

    public static SSLContext context(Keys keys, List<X509Certificate> trusted)
            throws GeneralSecurityException, IOException {
        return context(new KeyManager[] {keys}, trusted);
    }

    /** The context of a client that shows no certificate and trusts these authorities. */
    public static SSLContext withoutCertificate(List<X509Certificate> trusted) throws GeneralSecurityException, IOException {
        return context(new KeyManager[0], trusted);
    }

    private static SSLContext context(KeyManager[] own, List<X509Certificate> trusted) throws GeneralSecurityException, IOException {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        int n = 0;
        for (X509Certificate c : trusted) {
            ts.setCertificateEntry("ca" + n++, c);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(own, tmf.getTrustManagers(), null);
        return ctx;
    }
}
