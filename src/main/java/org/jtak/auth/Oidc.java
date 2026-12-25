package org.jtak.auth;

import org.jtak.Config;
import org.jtak.util.Json;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Sign-in through an outside OpenID Connect provider, and checks of the JSON web tokens it issues. */
public final class Oidc {
    private static final int MAX_TOKEN_CHARS = 16_384;
    private static final int MAX_PENDING_LOGINS = 10_000;

    private static final int REQUEST_TIMEOUT_SECONDS = 15;
    // Signing keys fetched within this long are not fetched again for an unknown key id.
    private static final int KEY_REFRESH_SECONDS = 30;
    private static final Logger LOG = Logger.getLogger(Oidc.class.getName());
    private static final Duration CACHE = Duration.ofMinutes(10);
    private static final Duration LOGIN_TIME = Duration.ofMinutes(10);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Supplier<Config> config;
    private final Directory directory;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private volatile Discovery discovery;
    private volatile Keys keys;

    /** A sign-in that went to the provider and has not come back yet. */
    public record Pending(String verifier, String next, Instant expires) {
    }

    record Discovery(String source, Map<String, Object> doc, String raw, Instant fetched) {
    }

    record Keys(String source, Map<String, PublicKey> byKid, List<PublicKey> unnamed, Instant fetched) {
    }

    /** What a provider's token says about the user. */
    public record Claims(String name, boolean admin, Set<String> groups, String callsign) {
    }

    public Oidc(Supplier<Config> config, Directory directory) {
        this.config = config;
        this.directory = directory;
    }

    private Map<String, Object> cfg() {
        return config.get().oauth;
    }

    private String opt(String k) {
        return Json.str(cfg(), k, "").strip();
    }

    /** True when outside tokens can be checked. */
    public boolean usable() {
        return Json.bool(cfg(), "enabled", false) && (!opt("issuer").isEmpty() || !opt("discoveryUrl").isEmpty()
                || !opt("jwksUrl").isEmpty() || !Json.strings(cfg(), "publicKeys").isEmpty());
    }

    /** True when the dashboard can send people to the provider to sign in. */
    public boolean loginReady() {
        return usable() && !opt("clientId").isEmpty();
    }

    /** The provider name for the sign-in button, or empty when no button should show. */
    public String buttonName() {
        if (!loginReady() || !Json.bool(cfg(), "loginButton", true)) {
            return "";
        }
        return opt("name").isEmpty() ? "your organization" : opt("name");
    }

    private static Map<String, Object> providerAnswer(String body) throws IOException {
        try {
            return Json.parseObject(body);
        } catch (Json.ParseException e) {
            throw new IOException("the identity provider did not answer with JSON", e);
        }
    }

    private Map<String, Object> getJson(String url) throws IOException {
        URI u = URI.create(url);
        if (!"https".equals(u.getScheme()) && !"http".equals(u.getScheme())) {
            throw new IOException("identity provider addresses must use https");
        }
        try {
            HttpResponse<String> r =
                    http.send(
                            HttpRequest.newBuilder(u)
                                    .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                                    .header("Accept", "application/json")
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                throw new IOException("the identity provider answered " + r.statusCode() + " for " + url);
            }
            return providerAnswer(r.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }

    /** The provider's discovery document, from its issuer or a configured address, cached for ten minutes. */
    public Map<String, Object> discover() throws IOException {
        String url = opt("discoveryUrl");
        if (url.isEmpty() && !opt("issuer").isEmpty()) {
            url = org.jtak.util.Trim.end(opt("issuer"), "/") + "/.well-known/openid-configuration";
        }
        if (url.isEmpty()) {
            return Map.of();
        }
        Discovery d = discovery;
        if (d != null && d.source.equals(url) && d.fetched.plus(CACHE).isAfter(Instant.now())) {
            return d.doc;
        }
        Map<String, Object> doc = getJson(url);
        discovery = new Discovery(url, doc, Json.write(doc), Instant.now());
        return doc;
    }

    private String endpoint(String configKey, String discoveryKey) throws IOException {
        String v = opt(configKey);
        return v.isEmpty() ? Json.str(discover(), discoveryKey, "") : v;
    }

    private Keys keys(boolean force) throws IOException, GeneralSecurityException {
        String url = endpoint("jwksUrl", "jwks_uri");
        List<String> pinned = Json.strings(cfg(), "publicKeys");
        String source = url + "\n" + String.join("\n", pinned);
        Keys k = keys;
        boolean fresh = k != null && k.source.equals(source) && k.fetched.plus(CACHE).isAfter(Instant.now());
        boolean recent =
                k != null
                        && k.source.equals(source)
                        && k.fetched.plusSeconds(KEY_REFRESH_SECONDS).isAfter(Instant.now());
        if (fresh && !(force && !recent)) {
            return k;
        }
        Map<String, PublicKey> byKid = new LinkedHashMap<>();
        List<PublicKey> unnamed = new ArrayList<>();
        for (String pem : pinned) {
            unnamed.add(pemKey(pem));
        }
        if (!url.isEmpty()) {
            for (Map<String, Object> jwk : Json.objects(getJson(url), "keys")) {
                if (!Json.str(jwk, "use", "sig").equals("sig")) {
                    continue;
                }
                try {
                    PublicKey pk = jwk(jwk);
                    String kid = Json.str(jwk, "kid", "");
                    if (kid.isEmpty()) {
                        unnamed.add(pk);
                    } else {
                        byKid.put(kid, pk);
                    }
                } catch (GeneralSecurityException | IllegalArgumentException e) {
                    LOG.fine("skipped an identity provider key: " + e.getMessage());
                }
            }
        }
        k = new Keys(source, byKid, unnamed, Instant.now());
        keys = k;
        return k;
    }

    private static PublicKey pemKey(String pem) throws GeneralSecurityException {
        String body = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s+", "");
        byte[] der = Base64.getDecoder().decode(body);
        if (pem.contains("CERTIFICATE")) {
            return java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(der)).getPublicKey();
        }
        java.security.spec.X509EncodedKeySpec spec = new java.security.spec.X509EncodedKeySpec(der);
        for (String alg : List.of("RSA", "EC", "Ed25519")) {
            try {
                return KeyFactory.getInstance(alg).generatePublic(spec);
            } catch (GeneralSecurityException e) {
                LOG.finest("not an " + alg + " key");
            }
        }
        throw new GeneralSecurityException("unsupported public key");
    }

    private static BigInteger b64n(Map<String, Object> jwk, String k) {
        return new BigInteger(1, Base64.getUrlDecoder().decode(Json.str(jwk, k, "")));
    }

    static PublicKey jwk(Map<String, Object> jwk) throws GeneralSecurityException {
        switch (Json.str(jwk, "kty", "")) {
            case "RSA" -> {
                return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(b64n(jwk, "n"), b64n(jwk, "e")));
            }
            case "EC" -> {
                String curve = switch (Json.str(jwk, "crv", "")) {
                    case "P-256" -> "secp256r1";
                    case "P-384" -> "secp384r1";
                    case "P-521" -> "secp521r1";
                    default -> throw new GeneralSecurityException("unsupported curve");
                };
                AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
                p.init(new ECGenParameterSpec(curve));
                ECParameterSpec spec = p.getParameterSpec(ECParameterSpec.class);
                return KeyFactory.getInstance("EC").generatePublic(
                        new ECPublicKeySpec(new ECPoint(b64n(jwk, "x"), b64n(jwk, "y")), spec));
            }
            default -> throw new GeneralSecurityException("unsupported key type " + Json.str(jwk, "kty", ""));
        }
    }

    static boolean verifySignature(String alg, PublicKey key, byte[] signed, byte[] sig) {
        try {
            Signature s;
            switch (alg) {
                case "RS256", "RS384", "RS512" -> s = Signature.getInstance("SHA" + alg.substring(2) + "withRSA");
                case "PS256", "PS384", "PS512" -> {
                    String hash = "SHA-" + alg.substring(2);
                    s = Signature.getInstance("RSASSA-PSS");
                    s.setParameter(new PSSParameterSpec(hash, "MGF1", new MGF1ParameterSpec(hash),
                            Integer.parseInt(alg.substring(2)) / 8, 1));
                }
                case "ES256", "ES384", "ES512" -> s = Signature.getInstance("SHA" + alg.substring(2) + "withECDSAinP1363Format");
                case "EdDSA" -> s = Signature.getInstance("Ed25519");
                default -> {
                    return false;
                }
            }
            if (!keyFitsAlgorithm(alg, key)) {
                return false;
            }
            s.initVerify(key);
            s.update(signed);
            return s.verify(sig);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    static boolean looksLikeJwt(String t) {
        return t != null && t.length() < MAX_TOKEN_CHARS && t.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    }

    private static Map<String, Object> tokenPart(String encoded) throws GeneralSecurityException {
        try {
            return Json.parseObject(new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8));
        } catch (Json.ParseException | IllegalArgumentException e) {
            throw new GeneralSecurityException("malformed token", e);
        }
    }

    /** Checks a provider token's signature, times, issuer and audience, returning its claims. */
    public Map<String, Object> verify(String token) throws IOException, GeneralSecurityException {
        if (!usable()) {
            throw new GeneralSecurityException("outside sign-in is off");
        }
        if (!looksLikeJwt(token)) {
            throw new GeneralSecurityException("malformed token");
        }
        String[] parts = token.split("\\.");
        Map<String, Object> header = tokenPart(parts[0]);
        String alg = Json.str(header, "alg", "");
        String kid = Json.str(header, "kid", "");
        if (alg.isEmpty() || alg.equals("none") || alg.startsWith("HS")) {
            throw new GeneralSecurityException("unsupported token algorithm");
        }
        byte[] signed = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
        byte[] sig = Base64.getUrlDecoder().decode(parts[2]);
        boolean ok = matches(keys(false), alg, kid, signed, sig) || matches(keys(true), alg, kid, signed, sig);
        if (!ok) {
            throw new GeneralSecurityException("the token signature does not match the identity provider's keys");
        }
        Map<String, Object> claims = tokenPart(parts[1]);
        long now = Instant.now().getEpochSecond();
        Object exp = claims.get("exp");
        if (!(exp instanceof Number n) || now > n.longValue() + 60) {
            throw new GeneralSecurityException("the token has expired");
        }
        if (claims.get("nbf") instanceof Number nbf && now + 60 < nbf.longValue()) {
            throw new GeneralSecurityException("the token is not valid yet");
        }
        String issuer = opt("issuer").isEmpty() ? Json.str(discover(), "issuer", "") : opt("issuer");
        if (!issuer.isEmpty()
                && !org.jtak.util.Trim.end(Json.str(claims, "iss", ""), "/")
                        .equals(org.jtak.util.Trim.end(issuer, "/"))) {
            throw new GeneralSecurityException("the token issuer does not match");
        }
        String audience = opt("audience").isEmpty() ? opt("clientId") : opt("audience");
        if (!audience.isEmpty()
                && !strings(claims.get("aud")).contains(audience)
                && !audience.equals(Json.str(claims, "azp", ""))) {
            throw new GeneralSecurityException("the token audience does not match");
        }
        return claims;
    }

    private static boolean matches(Keys k, String alg, String kid, byte[] signed, byte[] sig) {
        if (!kid.isEmpty() && k.byKid.containsKey(kid)) {
            return verifySignature(alg, k.byKid.get(kid), signed, sig);
        }
        for (PublicKey p : k.unnamed) {
            if (verifySignature(alg, p, signed, sig)) {
                return true;
            }
        }
        if (kid.isEmpty()) {
            for (PublicKey p : k.byKid.values()) {
                if (verifySignature(alg, p, signed, sig)) {
                    return true;
                }
            }
        }
        return false;
    }

    static Object claim(Map<String, Object> claims, String path) {
        Object cur = claims;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map<?, ?> m)) {
                return null;
            }
            cur = m.get(part);
        }
        return cur;
    }

    static List<String> strings(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof String s) {
            for (String p : s.split("[ ,]")) {
                if (!p.isBlank()) {
                    out.add(p.strip());
                }
            }
        } else if (v instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof String s && !s.isBlank()) {
                    out.add(s.strip());
                }
            }
        }
        return out;
    }

    /** Maps token claims to a user name, groups, administrator rights and callsign under the configured rules. */
    public Claims claims(Map<String, Object> claims) {
        String name = "";
        for (String k : new String[] {opt("usernameClaim"), "preferred_username", "username", "email", "sub"}) {
            if (!k.isEmpty() && claim(claims, k) instanceof String s && !s.isBlank()) {
                name = s.strip();
                break;
            }
        }
        if (!Directory.validName(name)) {
            throw new IllegalArgumentException("the provider's user name cannot be used here");
        }
        Pattern re = null;
        if (!opt("groupNameRegex").isEmpty()) {
            try {
                re = Pattern.compile(opt("groupNameRegex"));
            } catch (java.util.regex.PatternSyntaxException e) {
                throw new IllegalArgumentException("the groupNameRegex in the oauth settings is not a valid pattern", e);
            }
        }
        Set<String> groups = new LinkedHashSet<>();
        String prefix = opt("groupPrefix");
        for (String g : strings(claim(claims, opt("groupsClaim").isEmpty() ? "groups" : opt("groupsClaim")))) {
            int slash = g.lastIndexOf('/');
            if (slash >= 0) {
                g = g.substring(slash + 1);
            }
            if (re != null) {
                Matcher m = re.matcher(g);
                if (!m.find()) {
                    continue;
                }
                if (m.groupCount() > 0 && m.group(1) != null) {
                    g = m.group(1);
                }
            }
            if (!prefix.isEmpty() && !g.startsWith(prefix)) {
                continue;
            }
            if (Directory.validGroup(g)) {
                groups.add(g);
            }
        }
        if (Json.bool(cfg(), "addAnonymous", false)) {
            groups.add(config.get().anonymousGroup);
        }
        String adminGroup = opt("adminGroup");
        boolean admin = !adminGroup.isEmpty() && groups.stream().anyMatch(g -> g.equalsIgnoreCase(adminGroup));
        if (!opt("adminClaimName").isEmpty()) {
            Object v = claim(claims, opt("adminClaimName"));
            admin |= opt("adminClaimValue").isEmpty() ? Boolean.TRUE.equals(v) : strings(v).contains(opt("adminClaimValue"));
        }
        String callsign = opt("callsignClaim").isEmpty() ? "" : String.valueOf(claim(claims, opt("callsignClaim")));
        return new Claims(name, admin, groups, "null".equals(callsign) ? "" : callsign);
    }

    /** The identity for a verified provider token, refused when a local account already uses the name. */
    public Identity identity(String token) throws IOException, GeneralSecurityException {
        Claims c = claims(verify(token));
        Directory.User local = directory.user(c.name());
        if (local != null) {
            throw new GeneralSecurityException("a local account named " + c.name() + " exists, so the provider cannot sign in as it");
        }
        Set<String> groups = c.groups().isEmpty() ? Set.of(config.get().anonymousGroup) : c.groups();
        for (String g : groups) {
            directory.ensureGroup(g);
        }
        return directory.effective(new Identity(c.name(), c.admin(), groups, groups, "oauth"));
    }

    static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Starts a sign-in, returning the state for the browser cookie and the provider address to send it to. */
    public String[] start(String redirectUri, String next) throws IOException {
        String auth = endpoint("authEndpoint", "authorization_endpoint");
        if (auth.isEmpty()) {
            throw new IOException("the identity provider has no sign-in address");
        }
        pending.values().removeIf(p -> p.expires.isBefore(Instant.now()));
        if (pending.size() > MAX_PENDING_LOGINS) {
            throw new IOException("too many sign-ins are waiting; try again shortly");
        }
        String state = random(16);
        String verifier = random(32);
        pending.put(state, new Pending(verifier, next, Instant.now().plus(LOGIN_TIME)));
        String challenge;
        try {
            challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        String scope = opt("scope").isEmpty() ? "openid profile email" : opt("scope");
        String q = "response_type=code&client_id=" + enc(opt("clientId")) + "&redirect_uri=" + enc(redirectUri)
                + "&scope=" + enc(scope) + "&state=" + enc(state) + "&code_challenge=" + enc(challenge)
                + "&code_challenge_method=S256";
        return new String[] {state, auth + (auth.contains("?") ? "&" : "?") + q};
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** Takes back a waiting sign-in once, so a state is never used twice. */
    public Pending finish(String state) {
        Pending p = state == null ? null : pending.remove(state);
        return p == null || p.expires.isBefore(Instant.now()) ? null : p;
    }

    /** Trades the provider's one-time code for tokens and returns the identity in them. */
    public Identity exchange(String code, String verifier, String redirectUri)
            throws IOException, GeneralSecurityException {
        String tokenUrl = endpoint("tokenEndpoint", "token_endpoint");
        if (tokenUrl.isEmpty()) {
            throw new IOException("the identity provider has no token address");
        }
        StringBuilder form = new StringBuilder("grant_type=authorization_code&code=").append(enc(code))
                .append("&redirect_uri=").append(enc(redirectUri)).append("&code_verifier=").append(enc(verifier))
                .append("&client_id=").append(enc(opt("clientId")));
        if (!opt("clientSecret").isEmpty()) {
            form.append("&client_secret=").append(enc(Json.str(cfg(), "clientSecret", "")));
        }
        HttpResponse<String> r;
        try {
            r =
                    http.send(
                            HttpRequest.newBuilder(URI.create(tokenUrl))
                                    .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                                    .header("Content-Type", "application/x-www-form-urlencoded")
                                    .header("Accept", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString(form.toString()))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        if (r.statusCode() != 200) {
            throw new IOException("the identity provider refused the code (" + r.statusCode() + ")");
        }
        Map<String, Object> tok = providerAnswer(r.body());
        GeneralSecurityException last = new GeneralSecurityException("the identity provider sent no usable token");
        for (String k : List.of("id_token", "access_token")) {
            String t = Json.str(tok, k, "");
            if (looksLikeJwt(t)) {
                try {
                    return identity(t);
                } catch (GeneralSecurityException | IllegalArgumentException e) {
                    last = new GeneralSecurityException(e.getMessage());
                }
            }
        }
        throw last;
    }

    /** The provider's discovery document, or a description of this server's own token service. */
    public String openIdConfiguration(String base) {
        if (usable()) {
            try {
                discover();
                Discovery d = discovery;
                if (d != null) {
                    return d.raw;
                }
            } catch (IOException e) {
                LOG.fine("discovery failed: " + e.getMessage());
            }
        }
        return Json.write(Json.map("issuer", base, "token_endpoint", base + "/oauth/token",
                "grant_types_supported", List.of("password", "refresh_token"),
                "token_endpoint_auth_methods_supported", List.of("none", "client_secret_post")));
    }

    // Whether the key's type fits the signature algorithm, RSA for RS and PS, EC for ES and EdDSA otherwise.
    private static boolean keyFitsAlgorithm(String alg, java.security.Key key) {
        String type = key.getAlgorithm();
        if (alg.startsWith("RS") || alg.startsWith("PS")) {
            return type.startsWith("RSA");
        }
        if (alg.startsWith("ES")) {
            return type.equals("EC");
        }
        return type.startsWith("Ed");
    }
}
