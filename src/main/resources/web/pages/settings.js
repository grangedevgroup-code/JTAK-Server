import { field, flash, h, panel } from "../dom.js";
import { commaList } from "../format.js";
import { announce, route } from "../router.js";
import { api, changeConfig } from "../session.js";
import { MAX_PORT } from "../units.js";

export async function pageSettings() {
  const cfg = await api("GET", "/api/config");
  const note = h("div");

  const raw = h("textarea", { rows: 18 });
  raw.value = JSON.stringify(cfg, null, 2);
  const submit = async (change) => {
    try {
      await changeConfig(cfg, change);
      await route();
      announce("ok", "Settings saved. Restart the service for port changes to take effect.");
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  return h(
    "div",
    null,
    note,
    generalSettingsPanel(cfg, submit),
    emailSettings(cfg, submit),
    rawSettingsPanel(note, raw, submit),
  );
}

function generalSettingsPanel(cfg, submit) {
  const text = h("input", { type: "text" });
  const num = (v) => h("input", { type: "number", value: v, min: 0, max: MAX_PORT });
  const fields = {
    name: Object.assign(text.cloneNode(), { value: cfg.name }),
    address: Object.assign(text.cloneNode(), { value: cfg.address }),
    tls: num(cfg.ports.tls),
    tcp: num(cfg.ports.tcp),
    udp: num(cfg.ports.udp),
    https: num(cfg.ports.https),
    enroll: num(cfg.ports.enroll),
    http: num(cfg.ports.http),
    anon: h("input", { type: "checkbox", checked: cfg.auth.allowAnonymous }),
    groups: Object.assign(text.cloneNode(), { value: cfg.auth.defaultGroups.join(", ") }),
    maps: h("input", { type: "checkbox", checked: cfg.mapSources }),
    protobuf: h("input", { type: "checkbox", checked: cfg.protobuf }),
    latest: h("input", { type: "checkbox", checked: cfg.sendLatestSa }),
    saveHistory: h("input", { type: "checkbox", checked: cfg.retention.saveHistory }),
    historyDays: num(cfg.retention.historyDays),
    fileDays: num(cfg.retention.fileDays),
  };
  return panel(
    "General",
    h(
      "div",
      { class: "body" },
      h(
        "form",
        {
          class: "fields",
          onsubmit: (e) => {
            e.preventDefault();
            submit((c) => {
              c.name = fields.name.value.trim();
              c.address = fields.address.value.trim();
              for (const k of ["tls", "tcp", "udp", "https", "enroll", "http"]) c.ports[k] = Number(fields[k].value);
              c.auth.allowAnonymous = fields.anon.checked;
              c.auth.defaultGroups = commaList(fields.groups.value);
              c.mapSources = fields.maps.checked;
              c.protobuf = fields.protobuf.checked;
              c.sendLatestSa = fields.latest.checked;
              c.retention.saveHistory = fields.saveHistory.checked;
              c.retention.historyDays = Number(fields.historyDays.value);
              c.retention.fileDays = Number(fields.fileDays.value);
            });
          },
        },
        field("Server name", fields.name),
        field(
          "Public address",
          fields.address,
          "Host name or IP address put in certificates and packages. Empty detects it.",
        ),
        field("Streaming TLS port", fields.tls),
        field("Streaming TCP port", fields.tcp, "0 turns the listener off."),
        field("UDP port", fields.udp),
        field("HTTPS port", fields.https),
        field("Enrollment port", fields.enroll),
        field("HTTP port", fields.http),
        field("Default groups", fields.groups),
        field("Anonymous access", fields.anon, "Lets unsigned clients on plain TCP and HTTP in."),
        field(
          "Maps for devices",
          fields.maps,
          "Adds Google and Esri maps to connection packages. They appear in the imagery list of ATAK and WinTAK and need internet.",
        ),
        field("TAK protocol (protobuf)", fields.protobuf),
        field("Send latest positions", fields.latest, "New clients receive the last known position of everyone."),
        field("Save message history", fields.saveHistory),
        field("Keep history (days)", fields.historyDays, "0 keeps history forever."),
        field("Keep files (days)", fields.fileDays, "0 keeps files until deleted."),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save settings")),
      ),
    ),
  );
}

function rawSettingsPanel(note, raw, submit) {
  return panel(
    "All settings (config.json)",
    h(
      "div",
      { class: "body" },
      h("p", { class: "hint" }, "Passwords are not shown and are kept when left out."),
      raw,
      h(
        "p",
        null,
        h(
          "button",
          {
            onclick: () => {
              let c;
              try {
                c = JSON.parse(raw.value);
              } catch (ex) {
                flash(note, "error", "The settings are not valid JSON: " + ex.message);
                return;
              }
              submit((config) => Object.assign(config, c));
            },
          },
          "Save all settings",
        ),
      ),
    ),
  );
}

function emailSettings(cfg, submit) {
  const input = (type, value, extra) =>
    h("input", Object.assign({ type, value: value == null ? "" : value }, extra || {}));

  const note = h("div");

  return panel(
    "Email and sign-up",
    h("div", { class: "body" }, note, emailSettingsForm(submit, input, cfg), testEmailForm(note, input)),
  );
}

function emailSettingsForm(submit, input, cfg) {
  const mail = cfg.email || {};
  const list = (v) => (v || []).join(", ");
  const fields = {
    enabled: h("input", { type: "checkbox", checked: !!mail.enabled }),
    host: input("text", mail.host),
    port: input("number", mail.port || "", { min: 0, max: MAX_PORT, placeholder: "587, or 465 for TLS" }),
    security: h(
      "select",
      null,
      [
        ["starttls", "STARTTLS"],
        ["tls", "TLS"],
        ["none", "None (local relay only)"],
      ].map(([v, t]) => h("option", { value: v, selected: mail.security === v }, t)),
    ),
    username: input("text", mail.username, { autocomplete: "off" }),
    password: input("password", "", { autocomplete: "new-password", placeholder: "Unchanged" }),
    from: input("text", mail.from, { placeholder: "JTAK Server <tak@example.com>" }),
    publicUrl: input("text", mail.publicUrl, { placeholder: "https://tak.example.com:8443" }),
    allowReg: h("input", { type: "checkbox", checked: !!mail.allowRegistration }),
    approve: h("input", { type: "checkbox", checked: !!mail.approveRegistrations }),
    allowed: input("text", list(mail.allowedDomains)),
    blocked: input("text", list(mail.blockedDomains)),
    groups: input("text", list(mail.registrationGroups)),
  };
  return h(
    "form",
    {
      class: "fields",
      onsubmit: (e) => {
        e.preventDefault();
        const email = {
          enabled: fields.enabled.checked,
          host: fields.host.value.trim(),
          port: Number(fields.port.value) || 0,
          security: fields.security.value,
          username: fields.username.value.trim(),
          from: fields.from.value.trim(),
          publicUrl: fields.publicUrl.value.trim(),
          allowRegistration: fields.allowReg.checked,
          approveRegistrations: fields.approve.checked,
          allowedDomains: commaList(fields.allowed.value),
          blockedDomains: commaList(fields.blocked.value),
          registrationGroups: commaList(fields.groups.value),
        };
        if (fields.password.value) email.password = fields.password.value;
        submit((c) => {
          c.email = Object.assign({}, c.email, email);
        });
      },
    },
    field("Send email", fields.enabled),
    field("Mail server", fields.host),
    field("Port", fields.port, "Empty uses 587, or 465 with TLS."),
    field("Encryption", fields.security),
    field("User name", fields.username),
    field("Password", fields.password, "Leave empty to keep the saved password."),
    field("From address", fields.from),
    field(
      "Public address",
      fields.publicUrl,
      "Where links in emails point. Empty uses the address the request came in on.",
    ),
    field("Allow sign-up", fields.allowReg, "Anyone with an allowed email address can create an account."),
    field("Approve new accounts", fields.approve, "An administrator approves each new account before it can sign in."),
    field("Allowed domains", fields.allowed, "Comma separated. Empty allows every domain not blocked."),
    field("Blocked domains", fields.blocked),
    field("Groups for new accounts", fields.groups),
    h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save email settings")),
  );
}

function testEmailForm(note, input) {
  const testTo = input("email", "", { autocomplete: "email" });
  return h(
    "form",
    {
      class: "fields",
      onsubmit: async (e) => {
        e.preventDefault();
        try {
          await api("POST", "/api/settings/email/test", { to: testTo.value.trim() });
          flash(note, "ok", "Test message sent to " + testTo.value.trim() + ".");
        } catch (ex) {
          flash(note, "error", ex.message);
        }
      },
    },
    field("Send a test to", testTo, "Save the settings first."),
    h("div", { class: "actions" }, h("button", { type: "submit" }, "Send test message")),
  );
}
