import { btn, field, flash, h, kv, panel } from "../dom.js";
import { fmtTime } from "../format.js";
import { api, changeConfig } from "../session.js";
import { DEFAULT_PORT, MAX_PORT } from "../units.js";

export async function pageSecurity() {
  const cfg = await api("GET", "/api/config");
  const l = cfg.auth.ldap;
  const note = h("div");
  const t = (v) => h("input", { type: "text", value: v || "" });
  const f = {
    urls: t((l.urls || []).join(" ")),
    bindDn: t(l.bindDn),
    bindPw: h("input", { type: "password", autocomplete: "new-password", placeholder: "unchanged" }),
    userBase: t(l.userBase),
    userFilter: t(l.userFilter),
    prefix: t(l.groupPrefix),
    anon: h("input", { type: "checkbox", checked: cfg.auth.allowAnonymous }),
    anonGroup: t(cfg.auth.anonymousGroup),
  };
  const testUser = h("input", { type: "text", autocomplete: "off" });
  const testPassword = h("input", { type: "password", autocomplete: "off" });
  const tnote = h("div");
  return h(
    "div",
    null,
    note,
    panel(
      "Directory (LDAP or Active Directory)",
      h(
        "div",
        { class: "body" },
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              try {
                await changeConfig(cfg, (c) => {
                  Object.assign(c.auth.ldap, {
                    urls: f.urls.value.split(/[\s,]+/).filter(Boolean),
                    bindDn: f.bindDn.value.trim(),
                    userBase: f.userBase.value.trim(),
                    userFilter: f.userFilter.value.trim(),
                    groupPrefix: f.prefix.value.trim(),
                  });
                  if (f.bindPw.value) c.auth.ldap.bindPassword = f.bindPw.value;
                  c.auth.allowAnonymous = f.anon.checked;
                  c.auth.anonymousGroup = f.anonGroup.value.trim() || "__ANON__";
                });
                flash(note, "ok", "Security settings saved.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Server addresses", f.urls, "For example ldaps://dc1.example.org:636. Separate several with spaces."),
          field("Bind DN", f.bindDn),
          field("Bind password", f.bindPw),
          field("User search base", f.userBase),
          field("User filter", f.userFilter, "{username} is replaced by the user name."),
          field("Group prefix", f.prefix, "Only directory groups starting with this become TAK groups."),
          field("Anonymous access", f.anon, "Lets plain TCP and HTTP clients in without signing in."),
          field("Anonymous group", f.anonGroup),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save security settings")),
        ),
      ),
    ),
    oidcPanel(cfg),
    await acmePanel(cfg),
    panel(
      "Test the directory",
      h(
        "div",
        { class: "body" },
        tnote,
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const r = await api("POST", "/api/ldap/test", {
                username: testUser.value,
                password: testPassword.value,
              });
              flash(
                tnote,
                r.ok ? "ok" : "error",
                r.message + (r.groups ? ". Groups: " + (r.groups.join(", ") || "none") : ""),
              );
            },
          },
          field("User name", testUser),
          field("Password", testPassword, "Leave empty to only look the user up."),
          h("div", { class: "actions" }, h("button", { type: "submit" }, "Test")),
        ),
      ),
    ),
  );
}

async function acmePanel(cfg) {
  const acme = cfg.acme || {};
  const st = await api("GET", "/api/letsencrypt").catch(() => ({}));
  const note = h("div");
  const on = h("input", { type: "checkbox", checked: !!acme.enabled });
  const email = h("input", { type: "email", value: acme.email || "", placeholder: "ops@example.org" });
  const domains = h("input", {
    type: "text",
    value: (acme.domains || []).join(", "),
    placeholder: "tak.example.org",
  });
  const port = h("input", {
    type: "number",
    min: 1,
    max: MAX_PORT,
    value: acme.challengePort || DEFAULT_PORT.acmeChallenge,
  });
  const state = certificateState(st);
  return panel(
    "Let's Encrypt",
    h(
      "div",
      { class: "body" },
      note,
      h(
        "p",
        null,
        "Gets a free, publicly trusted certificate for the enrollment port, so browsers and devices that open it by name see no warning. TAK clients that connect by address keep using this server's own certificate authority. The names must point at this server, and the challenge port must be reachable from the internet.",
      ),
      kv([
        ["Status", state],
        ["Last error", st.error || "None"],
      ]),
      h(
        "form",
        {
          class: "fields",
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              await changeConfig(cfg, (c) => {
                c.acme = Object.assign({}, c.acme, {
                  enabled: on.checked,
                  email: email.value.trim(),
                  challengePort: Number(port.value) || DEFAULT_PORT.acmeChallenge,
                  domains: domains.value
                    .split(/[\s,]+/)
                    .map((d) => d.trim())
                    .filter(Boolean),
                });
              });
              flash(note, "ok", "Let's Encrypt settings saved.");
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        field("Let's Encrypt", h("label", { class: "check" }, on, " Turned on")),
        field("Email", email, "Let's Encrypt writes here before a certificate expires."),
        field("Names", domains, "DNS names for this server, separated by commas."),
        field(
          "Challenge port",
          port,
          "Let's Encrypt checks port 80. Change it only when port 80 is forwarded to another port here.",
        ),
        h(
          "div",
          { class: "actions" },
          h("button", { class: "primary", type: "submit" }, "Save"),
          " ",
          btn("Request now", {
            onclick: async () => {
              try {
                await api("POST", "/api/letsencrypt");
                flash(note, "ok", "Requesting a certificate. Reload this page in a minute to see the result.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          }),
        ),
      ),
    ),
  );
}

function oidcPanel(cfg) {
  const oauth = cfg.oauth || {};
  const note = h("div");
  const t = (v, ph) => h("input", { type: "text", value: v || "", placeholder: ph || "" });
  const chk = (v) => h("input", { type: "checkbox", checked: !!v });
  const fields = {
    enabled: chk(oauth.enabled),
    name: t(oauth.name, "Keycloak"),
    issuer: t(oauth.issuer, "https://sso.example.org/realms/tak"),
    clientId: t(oauth.clientId),
    secret: h("input", { type: "password", autocomplete: "new-password", placeholder: "unchanged" }),
    audience: t(oauth.audience),
    scope: t(oauth.scope, "openid profile email"),
    groupsClaim: t(oauth.groupsClaim, "groups"),
    usernameClaim: t(oauth.usernameClaim, "preferred_username"),
    groupPrefix: t(oauth.groupPrefix),
    adminGroup: t(oauth.adminGroup),
    addAnonymous: chk(oauth.addAnonymous),
    button: chk(oauth.loginButton !== false),
  };
  return panel(
    "Identity provider (OpenID Connect)",
    h(
      "div",
      { class: "body" },
      note,
      h(
        "p",
        null,
        "Lets people sign in with an outside provider such as Keycloak, Microsoft Entra ID, Okta or Google, and lets clients send that provider's tokens. In the provider, add this redirect address: ",
        h("span", { class: "mono" }, location.origin + "/login/redirect"),
      ),
      h(
        "form",
        {
          class: "fields",
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              await changeConfig(cfg, (c) => {
                c.oauth = Object.assign({}, c.oauth, {
                  enabled: fields.enabled.checked,
                  name: fields.name.value.trim(),
                  issuer: fields.issuer.value.trim(),
                  clientId: fields.clientId.value.trim(),
                  audience: fields.audience.value.trim(),
                  scope: fields.scope.value.trim(),
                  groupsClaim: fields.groupsClaim.value.trim(),
                  usernameClaim: fields.usernameClaim.value.trim(),
                  groupPrefix: fields.groupPrefix.value.trim(),
                  adminGroup: fields.adminGroup.value.trim(),
                  addAnonymous: fields.addAnonymous.checked,
                  loginButton: fields.button.checked,
                });
                if (fields.secret.value) c.oauth.clientSecret = fields.secret.value;
              });
              flash(note, "ok", "Identity provider settings saved.");
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        field("Sign-in", h("label", { class: "check" }, fields.enabled, " Turned on")),
        field("Name", fields.name, "Shown on the sign-in button."),
        field(
          "Issuer",
          fields.issuer,
          "The provider's issuer address. Its settings are read from /.well-known/openid-configuration there.",
        ),
        field("Client id", fields.clientId),
        field("Client secret", fields.secret, "Leave empty for a public client."),
        field("Audience", fields.audience, "Tokens must name this audience. Usually the client id."),
        field("Scope", fields.scope),
        field(
          "Groups claim",
          fields.groupsClaim,
          "Claim holding the user's groups. Paths like realm_access.roles work.",
        ),
        field("User name claim", fields.usernameClaim),
        field("Group prefix", fields.groupPrefix, "Only groups starting with this become TAK groups."),
        field("Administrator group", fields.adminGroup, "Members of this group get administrator rights."),
        field("Anonymous group", h("label", { class: "check" }, fields.addAnonymous, " Also add the anonymous group")),
        field("Sign-in button", h("label", { class: "check" }, fields.button, " Show on the sign-in page")),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save identity provider")),
      ),
    ),
  );
}

function certificateState(certificate) {
  if (certificate.expires) {
    const names = (certificate.names || []).join(", ");
    return h("span", { class: "status-on" }, "Valid until " + fmtTime(certificate.expires) + " for " + names);
  }
  return certificate.running ? "Requesting a certificate" : "No certificate yet";
}
