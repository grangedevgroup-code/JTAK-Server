package org.jtak.api;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.FULL_SIGN_IN;
import static org.jtak.api.Api.PUBLIC;
import static org.jtak.api.Api.SIGNED_IN;

import org.jtak.Config;
import org.jtak.auth.Accounts;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.util.Failures;
import org.jtak.util.Json;
import org.jtak.util.Mail;
import org.jtak.util.Qr;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

/** Self sign-up, invitations, password reset by email and two-step sign-in. */
final class RegistrationRoutes {
    private static final int MAX_FORM_BYTES = 65536;
    private static final String SIGN_IN_EXPIRED = "the sign-in expired; start again";
    private static final String EMAIL_IN_USE = "an account already uses that email address";
    private static final Logger LOG = Logger.getLogger(RegistrationRoutes.class.getName());
    private static final String USER_TYPE = "com.bbn.user.registration.model.User";

    private final Api api;

    RegistrationRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("POST", "/register/user", PUBLIC, Api.formAsQuery(this::officialSignUp));
        r.add("POST", "/register/admin/invite", ADMIN, Api.formAsQuery(this::invite));
        r.add("GET", "/register/token/{token}", PUBLIC, this::confirmInvite);
        r.add("GET", "/register/admin/users", ADMIN, this::registeredUsers);

        r.add("GET", "/api/auth/options", PUBLIC, this::options);
        r.add("POST", "/api/login/verify", PUBLIC, this::loginVerify);
        r.add("POST", "/api/password/forgot", PUBLIC, this::forgot);
        r.add("POST", "/api/password/reset", PUBLIC, this::reset);
        r.add("POST", "/api/register", PUBLIC, this::signUp);
        r.add("POST", "/api/register/verify", PUBLIC, this::verify);
        r.add("GET", "/api/account", SIGNED_IN, this::account);
        r.add("PUT", "/api/account/email", FULL_SIGN_IN, this::setEmail);
        r.add("POST", "/api/account/2fa/totp", FULL_SIGN_IN, this::totpSetup);
        r.add("POST", "/api/account/2fa/enable", FULL_SIGN_IN, this::enable);
        r.add("DELETE", "/api/account/2fa", FULL_SIGN_IN, this::disable);
        r.add("DELETE", "/api/users/{name}/2fa", ADMIN, this::resetTwoFactor);
        r.add("POST", "/api/users/{name}/approve", ADMIN, this::approve);
        r.add("POST", "/api/settings/email/test", ADMIN, this::testEmail);
    }

    private Config cfg() {
        return api.config();
    }

    private Accounts acct() {
        return api.server.accounts;
    }

    private static Response error(int status, String msg) {
        return Response.json(status, Json.map("error", msg));
    }

    private static Response message(String msg) {
        return Response.json(Json.map("message", msg));
    }

    /** The address links in emails point at. */
    private String publicBase(Request q) {
        String u = org.jtak.util.Trim.end(cfg().emailPublicUrl, "/");
        return u.isEmpty() ? api.trustedBaseUrl(q) : u;
    }

    /** Starts the second sign-in step for an account that has one, or returns null. */
    Response startSecondStep(Identity id, String passwordMark) throws IOException {
        Accounts.Account a = acct().get(id.name());
        if (a.twoFactor().isEmpty() || api.server.directory.user(id.name()) == null) {
            return null;
        }
        String code = "";
        if (a.twoFactor().equals("email")) {
            code = Accounts.sixDigits();
            try {
                Mail.send(cfg(), a.email(), "Your " + cfg().name + " sign-in code", "Your sign-in code is " + code
                        + ".\n\nIt expires in 5 minutes. If you did not try to sign in, change your password.");
            } catch (IOException e) {
                LOG.warning("sign-in code for " + id.name() + " could not be emailed: " + Failures.reason(e));
                return error(503, "the sign-in code could not be emailed; ask an administrator");
            }
        }
        String challenge = acct().startChallenge(id.name(), a.twoFactor(), code, passwordMark);
        return Response.json(Json.map("twoFactor", a.twoFactor(), "challenge", challenge));
    }

    private Response loginVerify(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        if (acct().blocked(q.remote)) {
            return error(429, "too many attempts; wait a few minutes");
        }
        String cid = Json.str(m, "challenge", "");
        Accounts.Challenge ch = acct().tryChallenge(cid);
        if (ch == null) {
            return error(401, SIGN_IN_EXPIRED);
        }
        Directory.User u = api.server.directory.user(ch.user);
        if (u == null || u.disabled()) {
            return error(401, "the account is not available");
        }
        if (acct().codesBlocked(u.name())) {
            return error(429, "too many wrong codes for this account; wait a few minutes");
        }
        String code = Json.str(m, "code", "").replace(" ", "").strip();
        boolean good = ch.method.equals("totp") ? acct().checkTotp(u.name(), acct().get(u.name()).totp(), code)
                : !ch.code.isEmpty() && MessageDigest.isEqual(code.getBytes(StandardCharsets.UTF_8), ch.code.getBytes(StandardCharsets.UTF_8));
        if (!good && code.length() > 6) {
            good = acct().useRecoveryCode(u.name(), code);
            if (good) {
                LOG.warning("recovery code used to sign in as " + u.name());
            }
        }
        if (!good) {
            acct().fail(q.remote);
            acct().wrongCode(u.name());
            LOG.warning("two-step code rejected for " + u.name() + " from " + q.remote);
            return error(401, "that code is not correct");
        }
        acct().endChallenge(cid);
        Identity id = api.server.directory.identity(u, "password");
        String sid = api.newSession(id, ch.passwordMark);
        if (sid == null) {
            return error(401, SIGN_IN_EXPIRED);
        }
        return Response.json(Json.map("name", id.name(), "admin", id.admin()))
                .cookie(api.sessionCookie(q, sid, Api.SESSION_SECONDS));
    }

    private Response options(Request q) {
        Config c = cfg();
        return Response.json(Json.map("registration", c.emailReady() && c.allowRegistration,
                "passwordReset", c.emailReady(), "external", api.server.oidc.buttonName()));
    }

    private Response account(Request q) {
        Identity id = Api.who(q);
        if (api.server.directory.user(id.name()) == null) {
            return error(404, "this account is not stored on this server");
        }
        Accounts.Account a = acct().get(id.name());
        return Response.json(Json.map("name", id.name(), "email", a.email(), "twoFactor", a.twoFactor(),
                "recoveryCodes", a.recovery().size(), "emailEnabled", cfg().emailReady()));
    }

    private Response setEmail(Request q) throws Exception {
        Identity id = Api.who(q);
        Map<String, Object> m = Json.parseObject(q.bodyText());
        if (api.server.directory.user(id.name()) == null) {
            return error(404, "this account is not stored on this server");
        }
        if (api.server.directory.authenticate(id.name(), Json.str(m, "password", "")) == null) {
            return error(403, "the password is not correct");
        }
        String addr = Json.str(m, "email", "").strip();
        if (!addr.isEmpty() && !Mail.validAddress(addr)) {
            return error(400, "that is not a valid email address");
        }
        if (!addr.isEmpty()) {
            return acct().claimEmail(id.name(), addr) ? Response.json(Json.map("ok", true)) : error(409, "another account already uses that email address");
        }
        acct().update(id.name(), a -> {
            a.remove("email");
            if ("email".equals(a.get("twoFactor"))) {
                a.remove("twoFactor");
                a.remove("recovery");
            }
            return a;
        });
        return Response.json(Json.map("ok", true));
    }

    private Response totpSetup(Request q) {
        Identity id = Api.who(q);
        if (api.server.directory.user(id.name()) == null) {
            return error(404, "this account is not stored on this server");
        }
        String secret = Accounts.newTotpSecret();
        acct().setPending(id.name(), secret);
        String issuer = cfg().name;
        String uri = "otpauth://totp/" + enc(issuer + ":" + id.name()).replace("+", "%20") + "?secret=" + secret
                + "&issuer=" + enc(issuer) + "&algorithm=SHA1&digits=6&period=30";
        return Response.json(Json.map("secret", secret, "uri", uri, "qr", Qr.encode(uri).svg()));
    }

    private Response enable(Request q) throws Exception {
        Identity id = Api.who(q);
        if (api.server.directory.user(id.name()) == null) {
            return error(404, "this account is not stored on this server");
        }
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String method = Json.str(m, "method", "");
        String code = Json.str(m, "code", "").strip();
        String secret = "";
        switch (method) {
            case "totp" -> {
                secret = acct().pending(id.name());
                if (secret.isEmpty() || !acct().checkTotp(id.name(), secret, code)) {
                    return error(400, "that code is not correct");
                }
            }
            case "email" -> {
                String email = acct().get(id.name()).email();
                if (email.isEmpty()) {
                    return error(400, "add an email address first");
                }
                if (code.isEmpty()) {
                    String sent = Accounts.sixDigits();
                    try {
                        Mail.send(cfg(), email, "Confirm two-step sign-in", "Your confirmation code is " + sent + ".");
                    } catch (IOException e) {
                        return error(503, Failures.reason(e));
                    }
                    acct().setPending("email:" + id.name(), sent);
                    return Response.json(Json.map("codeSent", true));
                }
                String want = acct().pending("email:" + id.name());
                if (want.isEmpty() || !MessageDigest.isEqual(want.getBytes(StandardCharsets.US_ASCII),
                        code.getBytes(StandardCharsets.US_ASCII))) {
                    return error(400, "that code is not correct");
                }
            }
            default -> {
                return error(400, "method must be totp or email");
            }
        }
        List<String> codes = new ArrayList<>();
        List<String> hashes = new ArrayList<>();
        for (String[] c : Accounts.recoveryCodes()) {
            codes.add(c[0]);
            hashes.add(c[1]);
        }
        String totp = secret;
        acct().update(id.name(), a -> {
            a.put("twoFactor", method);
            a.put("totp", totp);
            a.put("recovery", hashes);
            return a;
        });
        acct().clearPending(id.name());
        LOG.info("two-step sign-in turned on for " + id.name() + " (" + method + ")");
        return Response.json(Json.map("recoveryCodes", codes));
    }

    private Response disable(Request q) throws Exception {
        Identity id = Api.who(q);
        String text = new String(q.body(MAX_FORM_BYTES), StandardCharsets.UTF_8);
        Map<String, Object> m = text.isBlank() ? Map.of() : Json.parseObject(text);
        if (api.server.directory.authenticate(id.name(), Json.str(m, "password", "")) == null) {
            return error(403, "the password is not correct");
        }
        clearTwoFactor(id.name());
        LOG.info("two-step sign-in turned off for " + id.name());
        return Response.json(Json.map("ok", true));
    }

    private void clearTwoFactor(String user) {
        acct().update(user, a -> {
            a.remove("twoFactor");
            a.remove("totp");
            a.remove("recovery");
            return a;
        });
    }

    private Response resetTwoFactor(Request q) {
        String name = q.param("name");
        if (api.server.directory.user(name) == null) {
            return error(404, "no such user");
        }
        clearTwoFactor(name);
        LOG.info("two-step sign-in of " + name + " reset by " + Api.who(q).name());
        return Response.empty(204);
    }

    private Response forgot(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        if (acct().blocked(q.remote)) {
            return error(429, "too many attempts; wait a few minutes");
        }
        acct().fail(q.remote);
        String login = Json.str(m, "login", "").strip();
        Directory.User target = null;
        for (Directory.User u : api.server.directory.users()) {
            String email = acct().get(u.name()).email();
            if (!u.disabled() && !email.isEmpty() && !login.isEmpty()
                    && (u.name().equalsIgnoreCase(login) || email.equalsIgnoreCase(login))) {
                target = u;
                break;
            }
        }
        if (target != null && cfg().emailReady()) {
            String token = acct().issue("reset", target.name(), Duration.ofHours(1));
            String link = publicBase(q) + "/#/reset/" + token;
            Mail.sendLater(cfg(), acct().get(target.name()).email(), "Reset your " + cfg().name + " password",
                    "Someone asked to reset the password for " + target.name()
                            + ".\n\nOpen this link within an hour to choose a new password:\n" + link
                            + "\n\nIf it was not you, ignore this message.");
            LOG.info("password reset requested for " + target.name() + " from " + q.remote);
        }
        return message("If an account with that name or email exists, a reset link is on its way.");
    }

    private Response reset(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String password = Json.str(m, "password", "");
        try {
            Directory.checkPassword(password);
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        }
        String user = acct().redeem("reset", Json.str(m, "token", ""));
        if (user == null || !api.server.directory.setPassword(user, password)) {
            return error(400, "this link has expired or was already used");
        }
        LOG.info("password of " + user + " reset by email link from " + q.remote);
        return Response.json(Json.map("ok", true));
    }

    /** The groups a new account from this address joins, or null when the address may not sign up. */
    static List<String> signUpGroups(Config c, String addr, String token) {
        String dom = domainOf(addr);
        if (dom == null) {
            return null;
        }
        for (String b : c.blockedDomains) {
            if (domainMatches(dom, b)) {
                return null;
            }
        }
        if (!c.allowedDomains.isEmpty() && c.allowedDomains.stream().noneMatch(a -> domainMatches(dom, a))) {
            return null;
        }
        if (c.registrationWhitelist.isEmpty()) {
            return token.isEmpty() ? c.registrationGroups : null;
        }
        for (Map<String, Object> w : c.registrationWhitelist) {
            String wt = Json.str(w, "token", "");
            if (!token.isEmpty()) {
                if (wt.isEmpty() || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                        wt.getBytes(StandardCharsets.UTF_8))) {
                    continue;
                }
            } else if (!wt.isEmpty()) {
                continue;
            }
            String wd = Json.str(w, "domain", "").strip();
            if (!wd.isEmpty() && !domainMatches(dom, wd)) {
                continue;
            }
            List<String> groups = new ArrayList<>(Json.strings(w, "groups"));
            String g = Json.str(w, "group", "").strip();
            if (!g.isEmpty()) {
                groups.addFirst(g);
            } else if (Json.bool(w, "privateGroup", false) && !wd.isEmpty()) {
                groups.addFirst(wd.toLowerCase(Locale.ROOT).replaceFirst("^@", "").replaceFirst("^\\.", ""));
            }
            return groups.isEmpty() ? c.registrationGroups : groups;
        }
        return null;
    }

    private static String domainOf(String addr) {
        int at = addr.lastIndexOf('@');
        return at < 0 ? null : addr.substring(at + 1).toLowerCase(Locale.ROOT);
    }

    static boolean domainMatches(String dom, String rule) {
        String r = rule.strip().toLowerCase(Locale.ROOT).replaceFirst("^@", "");
        if (r.isEmpty()) {
            return false;
        }
        if (r.startsWith(".")) {
            return dom.endsWith(r);
        }
        return dom.equals(r) || dom.endsWith("." + r);
    }

    private Response signUp(Request q) throws Exception {
        Config c = cfg();
        if (!c.emailReady() || !c.allowRegistration) {
            return error(404, "registration is not open on this server");
        }
        Map<String, Object> m = Json.parseObject(q.bodyText());
        if (acct().blocked(q.remote)) {
            return error(429, "too many attempts; wait a few minutes");
        }
        acct().fail(q.remote);
        String addr = Json.str(m, "email", "").strip();
        if (!Mail.validAddress(addr)) {
            return error(400, "enter a valid email address");
        }
        List<String> groups = signUpGroups(c, addr, Json.str(m, "token", "").strip());
        if (groups == null) {
            return error(403, "accounts cannot be created with that email address");
        }
        String name = Json.str(m, "username", "").strip();
        String password = Json.str(m, "password", "");
        if (password.contains("@") || password.contains(":")) {
            return error(400, "passwords cannot contain @ or : because they break video and server links");
        }
        if (acct().userByEmail(addr) != null) {
            return error(409, EMAIL_IN_USE);
        }
        try {
            Directory.checkPassword(password);
            if (api.server.directory.createUser(name, password, groups, true) == null) {
                return error(409, "that user name is taken");
            }
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        }
        if (!acct().claimEmail(name, addr)) {
            api.server.directory.deleteUser(name);
            return error(409, EMAIL_IN_USE);
        }
        acct().update(name, a -> {
            a.put("pending", "verify");
            return a;
        });
        String token = acct().issue("verify", name, Duration.ofDays(1));
        try {
            Mail.send(c, addr, "Confirm your " + c.name + " account",
                    "Open this link within a day to confirm your email address:\n" + publicBase(q) + "/#/verify/" + token);
        } catch (IOException e) {
            api.server.directory.deleteUser(name);
            LOG.warning("registration email failed: " + Failures.reason(e));
            return error(503, "the confirmation email could not be sent; try again later");
        }
        LOG.info("account " + name + " registered, waiting for email confirmation");
        return message("Check your email for a link to confirm the account.");
    }

    private Response verify(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String user = acct().redeem("verify", Json.str(m, "token", ""));
        boolean isWaiting = user != null && api.server.directory.user(user) != null && acct().get(user).pending().equals("verify");
        if (!isWaiting) {
            return error(400, "this link has expired or was already used");
        }
        return finishConfirmation(user);
    }

    private Response finishConfirmation(String user) {
        if (cfg().approveRegistrations) {
            acct().update(user, a -> {
                a.put("pending", "approval");
                return a;
            });
            for (Directory.User admin : api.server.directory.users()) {
                String email = acct().get(admin.name()).email();
                if (admin.admin() && !email.isEmpty()) {
                    Mail.sendLater(cfg(), email, "New account waiting for approval", user + " registered on "
                            + cfg().name + ". Approve it in the dashboard under Users.");
                }
            }
            return message("Your email is confirmed. An administrator will approve the account.");
        }
        acct().update(user, a -> {
            a.remove("pending");
            return a;
        });
        api.server.directory.setDisabled(user, false);
        return message("Your account is ready. Sign in.");
    }

    private Response approve(Request q) {
        String name = q.param("name");
        Directory.User u = api.server.directory.user(name);
        if (u == null || acct().get(name).pending().isEmpty()) {
            return error(404, "no account waiting for approval with that name");
        }
        acct().update(name, a -> {
            a.remove("pending");
            return a;
        });
        api.server.directory.setDisabled(name, false);
        String email = acct().get(name).email();
        if (!email.isEmpty()) {
            Mail.sendLater(cfg(), email, "Your " + cfg().name + " account is approved",
                    "You can now sign in as " + u.name() + ".");
        }
        LOG.info("account " + name + " approved by " + Api.who(q).name());
        return Response.empty(204);
    }

    private Response testEmail(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String to = Json.str(m, "to", "").strip();
        if (to.isEmpty()) {
            return error(400, "enter an address to send the test to");
        }
        try {
            Mail.send(cfg(), to, "JTAK Server test message", "Email from " + cfg().name + " works.");
        } catch (IOException e) {
            return error(502, Failures.reason(e));
        }
        return Response.json(Json.map("ok", true));
    }

    private Response officialSignUp(Request q) throws IOException {
        Config c = cfg();
        String addr = q.query("emailAddress", "").strip();
        if (!Mail.validAddress(addr)) {
            return Response.apiResult("error", "enter a valid email address").status(400);
        }
        List<String> groups = signUpGroups(c, addr, q.query("token", "").strip());
        if (!c.emailReady() || !c.allowRegistration || groups == null) {
            return Response.apiResult("error", "registration is not open for that email address").status(403);
        }
        if (acct().blocked(q.remote)) {
            return Response.apiResult("error", "too many attempts; wait a few minutes").status(429);
        }
        acct().fail(q.remote);
        String token = acct().issue("invite", Json.write(Json.map("email", addr, "groups", groups)), Duration.ofDays(1));
        try {
            Mail.send(c, addr, "Confirm your " + c.name + " account",
                    "Open this link within a day to create your account:\n" + publicBase(q) + "/register/token/" + token);
        } catch (IOException e) {
            return Response.apiResult("error", "the confirmation email could not be sent").status(503);
        }
        return Response.apiResult("java.lang.String", "Check your email for a link to create the account.");
    }

    private Response invite(Request q) throws IOException {
        String addr = q.query("emailAddress", "").strip();
        if (!Mail.validAddress(addr)) {
            return Response.apiResult("error", "enter a valid email address").status(400);
        }
        List<String> groups = q.query.getOrDefault("group", List.of()).stream().map(String::strip)
                .filter(g -> !g.isEmpty()).toList();
        for (String g : groups) {
            if (!Directory.validGroup(g)) {
                return Response.apiResult("error", "invalid group name " + g).status(400);
            }
        }
        List<String> use = groups.isEmpty() ? List.of(cfg().anonymousGroup) : groups;
        String token = acct().issue("invite", Json.write(Json.map("email", addr, "groups", use)), Duration.ofDays(7));
        try {
            Mail.send(cfg(), addr, "Your " + cfg().name + " account", "You are invited to " + cfg().name
                    + ".\n\nOpen this link within 7 days to create your account:\n" + publicBase(q) + "/register/token/" + token);
        } catch (IOException e) {
            return Response.apiResult("error", "the invitation email could not be sent: " + Failures.reason(e)).status(503);
        }
        LOG.info("registration invitation sent to " + addr + " by " + Api.who(q).name());
        return Response.apiResult("java.lang.String", "invitation sent");
    }

    private Response confirmInvite(Request q) {
        String raw = acct().redeem("invite", q.param("token"));
        if (raw == null) {
            return page(400, "Link expired", "This link was already used or has expired. Ask an administrator for a new invitation.", "", "");
        }
        Map<String, Object> inv;
        try {
            inv = Json.parseObject(raw);
        } catch (RuntimeException e) {
            return page(400, "Invalid link", "This invitation could not be read.", "", "");
        }
        String email = Json.str(inv, "email", "");
        String password = org.jtak.Main.randomPassword();
        String name;
        try {
            name = acct().userByEmail(email) == null ? accountFor(email, password, Json.strings(inv, "groups")) : null;
        } catch (IllegalArgumentException e) {
            return page(400, "Account not created", e.getMessage(), "", "");
        }
        if (name == null || !acct().claimEmail(name, email)) {
            if (name != null) {
                api.server.directory.deleteUser(name);
            }
            return page(409, "Account exists", "An account already uses this email address. Sign in or reset your password.", "", "");
        }
        if (cfg().approveRegistrations) {
            finishConfirmation(name);
        }
        Mail.sendLater(cfg(), email, "Your " + cfg().name + " account",
                "User name: " + name + "\nPassword: " + password + "\n\nChange the password after you sign in.");
        LOG.info("account " + name + " created from an invitation");
        String note = cfg().approveRegistrations ? "An administrator will approve the account before you can sign in. "
                : "";
        return page(200, "Account created", note + "The details were also emailed to you. Change the password after you sign in.",
                name, password);
    }

    /** Creates an account named after an email address, with a number behind it when that name is taken. */
    private String accountFor(String email, String password, List<String> groups) {
        String base = email.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._@\\-]", "");
        if (base.length() > 60) {
            base = base.substring(0, 60);
        }
        String name = base;
        for (int i = 2; api.server.directory.user(name) != null || api.server.directory.createUser(name, password, groups, cfg().approveRegistrations) == null; i++) {
            name = base + "-" + i;
        }
        return name;
    }

    private Response registeredUsers(Request q) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Directory.User u : api.server.directory.users()) {
            Accounts.Account a = acct().get(u.name());
            if (a.email().isEmpty()) {
                continue;
            }
            out.add(Json.map("username", u.name(), "emailAddress", a.email(), "pending", a.pending(),
                    "disabled", u.disabled(), "groups", u.inGroups(), "created", u.created()));
        }
        return Response.apiResult(USER_TYPE, out);
    }

    private Response page(int status, String title, String msg, String user, String password) {
        StringBuilder b = new StringBuilder("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><title>")
                .append(esc(title)).append("</title><style>body{margin:0;background:#000;color:#fff;font:16px system-ui,sans-serif}"
                        + "main{max-width:32rem;margin:10vh auto;padding:1.5rem;background:#141414;border:1px solid #333;"
                        + "border-left:3px solid #cdc8b0}h1{font-size:1.3rem;margin:0 0 1rem}p{color:#ccc;line-height:1.5}"
                        + "dl{display:grid;grid-template-columns:auto 1fr;gap:.4rem 1rem}dt{color:#979797}"
                        + "dd{margin:0;font-family:ui-monospace,monospace;user-select:all}a{color:#cdc8b0}</style></head><body><main><h1>")
                .append(esc(title)).append("</h1><p>").append(esc(msg)).append("</p>");
        if (!user.isEmpty()) {
            b.append("<dl><dt>User name</dt><dd>").append(esc(user)).append("</dd><dt>Password</dt><dd>")
                    .append(esc(password)).append("</dd></dl>");
        }
        b.append("<p><a href=\"/\">Open ").append(esc(cfg().name)).append("</a></p></main></body></html>");
        return Response.bytes(status, "text/html; charset=utf-8", b.toString().getBytes(StandardCharsets.UTF_8))
                .header("Cache-Control", "no-store");
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
