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

    private Tls() {
    }

    /** The server key and certificate chain, which can be replaced while listeners keep running. */
    public static final class Keys extends X509ExtendedKeyManager {
        private static final String ALIAS = "server";
        private static final String PUBLIC = "public";
        private volatile PrivateKey key;
        private volatile X509Certificate[] chain;
        private volatile PrivateKey publicKey;
        private volatile X509Certificate[] publicChain;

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
            this.publicChain = newChain == null ? null : newChain.clone();
            this.publicKey = newKey;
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
            return choose(keyType, engine == null ? null : engine.getHandshakeSession());
        }

        private String choose(String keyType, SSLSession hs) {
            PrivateKey pk = publicKey;
            X509Certificate[] pc = publicChain;
            if (pk != null && pc != null && (keyType == null || keyType.equalsIgnoreCase(pk.getAlgorithm()))
                    && hs instanceof ExtendedSSLSession es && covers(pc[0], es.getRequestedServerNames())) {
                return PUBLIC;
            }
            return keyType == null || keyType.equalsIgnoreCase(key.getAlgorithm()) ? ALIAS : null;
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

        static boolean matches(X509Certificate c, String host) throws java.security.cert.CertificateParsingException {
            var sans = c.getSubjectAlternativeNames();
            if (sans == null) {
                return false;
            }
            String h = host.toLowerCase(java.util.Locale.ROOT);
            for (List<?> san : sans) {
                if (san.size() > 1 && Integer.valueOf(2).equals(san.get(0)) && san.get(1) instanceof String dns) {
                    String d = dns.toLowerCase(java.util.Locale.ROOT);
                    if (d.equals(h) || wildcardCovers(d, h)) {
                        return true;
                    }
                }
            }
            return false;
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            X509Certificate[] pc = publicChain;
            if (ALIAS.equals(alias)) {
                return chain.clone();
            }
            if (PUBLIC.equals(alias) && pc != null) {
                return pc.clone();
            }
            return null;
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            if (ALIAS.equals(alias)) {
                return key;
            }
            if (PUBLIC.equals(alias)) {
                return publicKey;
            }
            return null;
        }
    }

    public static SSLContext context(PrivateKey key, X509Certificate[] chain, List<X509Certificate> trusted)
            throws GeneralSecurityException, IOException {
        return context(new Keys(key, chain), trusted);
    }

    public static SSLContext context(Keys keys, List<X509Certificate> trusted)
            throws GeneralSecurityException, IOException {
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
